package com.cragnet.wysawyg

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/** The foreground service owns this recorder; closing it preserves every written PCM buffer. */
class AudioRecorder(private val context: Context) {
    private var recordingThread: Thread? = null
    private val starting = AtomicBoolean(false)
    private val startCancelled = AtomicBoolean(false)
    @Volatile private var isRecording = false
    @Volatile var level = 0f
        private set
    @Volatile var recordingError: Exception? = null
        private set
    val recording: Boolean get() = isRecording
    val hasWriter: Boolean get() = recordingThread?.isAlive == true

    fun start(store: DurablePcmStore, capture: DurablePcmStore.Capture) {
        check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "Allow microphone access in Speakeasy settings before recording"
        }
        synchronized(this) {
            check(recordingThread == null && !starting.get()) { "Recording already active" }
            starting.set(true)
            startCancelled.set(false)
        }
        var route: AudioRoute? = null
        var recorder: AudioRecord? = null
        var writer: DurablePcmStore.Writer? = null
        try {
            val acquiredRoute = AudioRoute.acquire(context, startCancelled)
            route = acquiredRoute
            check(!startCancelled.get()) { "Recording stopped before microphone was ready" }

            val bufferSize = AudioRecord.getMinBufferSize(
                DurablePcmStore.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(DurablePcmStore.BYTES_PER_SECOND * 2)

            var activeRecorder = createAudioRecordOrNull(acquiredRoute.audioSource, bufferSize, acquiredRoute.preferredDevice)
            if (activeRecorder == null && acquiredRoute.usesCommunicationRoute) {
                acquiredRoute.releaseCommunicationRoute()
                WysawygLogger.i("Bluetooth microphone failed to initialize; falling back to default microphone")
                activeRecorder = createAudioRecordOrNull(MediaRecorder.AudioSource.MIC, bufferSize, null)
            }
            recorder = activeRecorder
            val initializedRecorder = checkNotNull(activeRecorder) { "Microphone not available" }

            val openedWriter = store.openWriter(capture)
            writer = openedWriter
            val started = runCatching {
                initializedRecorder.startRecording()
                initializedRecorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
            }.getOrDefault(false)
            val finalRecorder = if (!started && acquiredRoute.usesCommunicationRoute) {
                runCatching { initializedRecorder.stop() }
                runCatching { initializedRecorder.release() }
                acquiredRoute.releaseCommunicationRoute()
                WysawygLogger.i("Bluetooth microphone did not start; falling back to default microphone")
                val fallback = createAudioRecordOrNull(MediaRecorder.AudioSource.MIC, bufferSize, null)
                recorder = fallback
                val readyFallback = checkNotNull(fallback) { "Microphone not available" }
                readyFallback.startRecording()
                check(readyFallback.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone not available" }
                readyFallback
            } else {
                check(started) { "Microphone not available" }
                initializedRecorder
            }

            synchronized(this) {
                check(!startCancelled.get()) { "Recording stopped before microphone was ready" }
                recordingError = null
                isRecording = true
                val startedRecorder = finalRecorder
                val startedWriter = openedWriter
                val startedRoute = acquiredRoute
                // Ownership transfers to the recording thread once started.
                recorder = null
                writer = null
                route = null
                recordingThread = Thread {
                    val buffer = ByteArray(4096)
                    val threadStartedAt = SystemClock.elapsedRealtime()
                    var silencedSince = 0L
                    var loggedRoute = false
                    try {
                        startedWriter.use {
                            while (isRecording) {
                                if (Build.VERSION.SDK_INT >= 29) {
                                    val silenced = startedRecorder.activeRecordingConfiguration?.isClientSilenced == true
                                    if (silenced) {
                                        val now = SystemClock.elapsedRealtime()
                                        if (silencedSince == 0L) silencedSince = now
                                        if (now - threadStartedAt >= SILENCE_GRACE_MS && now - silencedSince >= SILENCE_GRACE_MS) {
                                            error("Android interrupted microphone access")
                                        }
                                    } else {
                                        silencedSince = 0L
                                    }
                                }
                                val read = startedRecorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                                when {
                                    read > 0 -> {
                                        if (!loggedRoute) {
                                            loggedRoute = true
                                            val routedType = runCatching { startedRecorder.routedDevice?.type }.getOrNull()
                                            WysawygLogger.i("Capturing audio from ${AudioRouteSelector.deviceTypeLabel(routedType)}")
                                        }
                                        startedWriter.append(buffer, read)
                                        level = PcmLevel.normalized(buffer, read)
                                    }
                                    read < 0 -> error("Microphone read failed ($read)")
                                    else -> Thread.sleep(10)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        recordingError = e
                    } finally {
                        isRecording = false
                        level = 0f
                        runCatching { startedRecorder.stop() }
                        runCatching { startedRecorder.release() }
                        runCatching { startedRoute.release() }
                    }
                }.apply { name = "WysawygAudio"; start() }
            }
        } catch (e: Exception) {
            runCatching { writer?.close() }
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            runCatching { route?.release() }
            throw e
        } finally {
            starting.set(false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecordOrNull(audioSource: Int, bufferSize: Int, preferredDevice: AudioDeviceInfo?): AudioRecord? {
        val record = runCatching {
            val format = AudioFormat.Builder()
                .setSampleRate(DurablePcmStore.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            AudioRecord.Builder()
                .setAudioSource(audioSource)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .build()
        }.getOrNull() ?: return null
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            return null
        }
        if (preferredDevice != null) {
            runCatching { record.setPreferredDevice(preferredDevice) }
        }
        return record
    }

    fun stop() {
        startCancelled.set(true)
        isRecording = false
        synchronized(this) {
            // Re-assert inside the lock so a concurrent start() cannot leave isRecording = true.
            isRecording = false
            recordingThread?.join(5000)
            check(recordingThread?.isAlive != true) { "Recording is still stopping; audio retained" }
            recordingThread = null
            level = 0f
        }
    }

    fun close() = stop()

    companion object {
        private const val SILENCE_GRACE_MS = 400L
    }
}
