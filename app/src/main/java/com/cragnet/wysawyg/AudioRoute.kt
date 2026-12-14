package com.cragnet.wysawyg

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class AudioEndpoint(
    val id: Int,
    val type: Int,
    val address: String = ""
)

internal enum class RouteKind {
    WIRED_HEADSET,
    USB_HEADSET,
    BLE_HEADSET,
    BLUETOOTH_SCO,
    DEFAULT
}

internal data class RouteChoice(
    val kind: RouteKind,
    val communicationDeviceId: Int? = null,
    val preferredInputId: Int? = null
) {
    val usesCommunicationRoute: Boolean
        get() = kind == RouteKind.BLE_HEADSET || kind == RouteKind.BLUETOOTH_SCO
}

/** Pure device selection policy for headset/earphone microphones; tested directly on the JVM. */
internal object AudioRouteSelector {
    // Matches android.media.AudioDeviceInfo constants (verified against API 36).
    const val TYPE_WIRED_HEADSET = 3
    const val TYPE_BLUETOOTH_SCO = 7
    const val TYPE_USB_DEVICE = 11
    const val TYPE_BUILTIN_MIC = 15
    const val TYPE_USB_HEADSET = 22
    const val TYPE_BLE_HEADSET = 26

    fun select(
        inputs: List<AudioEndpoint>,
        communicationDevices: List<AudioEndpoint>,
        scoOffCallAvailable: Boolean
    ): RouteChoice {
        inputs.firstOrNull { it.type == TYPE_WIRED_HEADSET }?.let { wired ->
            return RouteChoice(RouteKind.WIRED_HEADSET, preferredInputId = wired.id)
        }
        val usbInput = inputs.firstOrNull { it.type == TYPE_USB_HEADSET }
            ?: inputs.firstOrNull { it.type == TYPE_USB_DEVICE }
        if (usbInput != null) {
            return RouteChoice(RouteKind.USB_HEADSET, preferredInputId = usbInput.id)
        }
        communicationDevices.firstOrNull { it.type == TYPE_BLE_HEADSET }?.let { comm ->
            val input = matchInput(inputs, TYPE_BLE_HEADSET, comm.address)
            return RouteChoice(RouteKind.BLE_HEADSET, communicationDeviceId = comm.id, preferredInputId = input?.id)
        }
        communicationDevices.firstOrNull { it.type == TYPE_BLUETOOTH_SCO }?.let { comm ->
            val input = matchInput(inputs, TYPE_BLUETOOTH_SCO, comm.address)
            return RouteChoice(RouteKind.BLUETOOTH_SCO, communicationDeviceId = comm.id, preferredInputId = input?.id)
        }
        if (communicationDevices.isEmpty() && scoOffCallAvailable) {
            inputs.firstOrNull { it.type == TYPE_BLUETOOTH_SCO }?.let { scoInput ->
                return RouteChoice(RouteKind.BLUETOOTH_SCO, preferredInputId = scoInput.id)
            }
        }
        return RouteChoice(RouteKind.DEFAULT)
    }

    fun matchInput(inputs: List<AudioEndpoint>, type: Int, preferredAddress: String): AudioEndpoint? {
        val matchingType = inputs.filter { it.type == type }
        if (matchingType.isEmpty()) return null
        if (preferredAddress.isNotBlank()) {
            matchingType.firstOrNull { it.address == preferredAddress }?.let { return it }
        }
        return matchingType.first()
    }

    fun deviceTypeLabel(type: Int?): String = when (type) {
        TYPE_WIRED_HEADSET -> "wired_headset"
        TYPE_USB_HEADSET -> "usb_headset"
        TYPE_USB_DEVICE -> "usb_device"
        TYPE_BLE_HEADSET -> "ble_headset"
        TYPE_BLUETOOTH_SCO -> "bluetooth_sco"
        TYPE_BUILTIN_MIC -> "builtin_mic"
        null -> "unknown"
        else -> "type_$type"
    }
}

/**
 * Manages earphone/headset audio routing and transient audio focus for one recording session.
 * Always call [release] once recording ends so Bluetooth earphones return to normal media playback.
 */
internal class AudioRoute private constructor(
    private val audioManager: AudioManager?,
    val kind: RouteKind,
    val audioSource: Int,
    val preferredDevice: AudioDeviceInfo?,
    private val previousMode: Int?,
    private val legacyScoStarted: Boolean,
    private val communicationDeviceSet: Boolean,
    private val focusRequest: AudioFocusRequest?
) {
    private val communicationReleased = AtomicBoolean(!communicationDeviceSet && !legacyScoStarted)
    private val released = AtomicBoolean(false)

    val usesCommunicationRoute: Boolean
        get() = kind == RouteKind.BLE_HEADSET || kind == RouteKind.BLUETOOTH_SCO

    /** Releases Bluetooth communication routing while keeping audio focus for a built-in mic fallback. */
    fun releaseCommunicationRoute() {
        if (!communicationReleased.compareAndSet(false, true)) return
        val manager = audioManager ?: return
        if (communicationDeviceSet && Build.VERSION.SDK_INT >= 31) {
            runCatching { manager.clearCommunicationDevice() }
        }
        if (legacyScoStarted) {
            @Suppress("DEPRECATION")
            runCatching {
                manager.isBluetoothScoOn = false
                manager.stopBluetoothSco()
            }
        }
        previousMode?.let { mode ->
            runCatching { manager.mode = mode }
        }
    }

    /** Idempotently restores audio routing, mode, and focus. */
    fun release() {
        releaseCommunicationRoute()
        if (!released.compareAndSet(false, true)) return
        val manager = audioManager ?: return
        focusRequest?.let { request ->
            runCatching { manager.abandonAudioFocusRequest(request) }
        }
    }

    companion object {
        private const val ROUTE_TIMEOUT_MS = 2500L
        private const val POLL_INTERVAL_MS = 50L

        fun acquire(context: Context, cancelled: AtomicBoolean): AudioRoute {
            val manager = context.getSystemService(AudioManager::class.java)
                ?: return defaultRoute(null, null)
            val focusRequest = requestFocus(manager)
            val inputDevices = runCatching { manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() }
                .getOrDefault(emptyList())
            val commDevices = if (Build.VERSION.SDK_INT >= 31) {
                runCatching { manager.availableCommunicationDevices }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            @Suppress("DEPRECATION")
            val scoOffCall = runCatching { manager.isBluetoothScoAvailableOffCall }.getOrDefault(false)

            val choice = AudioRouteSelector.select(
                inputs = inputDevices.map(::toEndpoint),
                communicationDevices = commDevices.map(::toEndpoint),
                scoOffCallAvailable = scoOffCall
            )

            return when (choice.kind) {
                RouteKind.WIRED_HEADSET, RouteKind.USB_HEADSET -> {
                    val preferred = inputDevices.firstOrNull { it.id == choice.preferredInputId }
                    WysawygLogger.i("Audio route selected: ${choice.kind.name.lowercase()} (${AudioRouteSelector.deviceTypeLabel(preferred?.type)})")
                    AudioRoute(
                        audioManager = manager,
                        kind = choice.kind,
                        audioSource = MediaRecorder.AudioSource.MIC,
                        preferredDevice = preferred,
                        previousMode = null,
                        legacyScoStarted = false,
                        communicationDeviceSet = false,
                        focusRequest = focusRequest
                    )
                }
                RouteKind.BLE_HEADSET, RouteKind.BLUETOOTH_SCO -> {
                    if (Build.VERSION.SDK_INT >= 31) {
                        val target = commDevices.firstOrNull { it.id == choice.communicationDeviceId }
                        if (target != null) {
                            acquireModernBluetooth(manager, choice.kind, target, focusRequest, cancelled)
                        } else {
                            defaultRoute(manager, focusRequest)
                        }
                    } else {
                        acquireLegacySco(context, manager, focusRequest, cancelled)
                    }
                }
                RouteKind.DEFAULT -> defaultRoute(manager, focusRequest)
            }
        }

        private fun defaultRoute(manager: AudioManager?, focusRequest: AudioFocusRequest?): AudioRoute =
            AudioRoute(
                audioManager = manager,
                kind = RouteKind.DEFAULT,
                audioSource = MediaRecorder.AudioSource.MIC,
                preferredDevice = null,
                previousMode = null,
                legacyScoStarted = false,
                communicationDeviceSet = false,
                focusRequest = focusRequest
            )

        private fun requestFocus(manager: AudioManager): AudioFocusRequest? {
            return runCatching {
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener { /* AudioRecord tracks actual silencing via AudioRecordingConfiguration. */ }
                    .build()
                val granted = manager.requestAudioFocus(request)
                if (granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) request else null
            }.getOrNull()
        }

        private fun toEndpoint(device: AudioDeviceInfo): AudioEndpoint {
            val address = if (Build.VERSION.SDK_INT >= 28) runCatching { device.address.orEmpty() }.getOrDefault("") else ""
            return AudioEndpoint(id = device.id, type = device.type, address = address)
        }

        private fun acquireModernBluetooth(
            manager: AudioManager,
            kind: RouteKind,
            target: AudioDeviceInfo,
            focusRequest: AudioFocusRequest?,
            cancelled: AtomicBoolean
        ): AudioRoute {
            if (Build.VERSION.SDK_INT < 31) return defaultRoute(manager, focusRequest)
            val previousMode = runCatching { manager.mode }.getOrNull()
            if (previousMode != null && previousMode != AudioManager.MODE_NORMAL) {
                WysawygLogger.i("Audio mode busy ($previousMode); skipping Bluetooth route override")
                return defaultRoute(manager, focusRequest)
            }
            val latch = CountDownLatch(1)
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                if (device?.id == target.id) latch.countDown()
            }
            var listenerRegistered = false
            var requested = false
            try {
                runCatching { manager.mode = AudioManager.MODE_IN_COMMUNICATION }
                runCatching {
                    manager.addOnCommunicationDeviceChangedListener({ runnable -> runnable.run() }, listener)
                    listenerRegistered = true
                }
                requested = runCatching { manager.setCommunicationDevice(target) }
                    .onFailure { WysawygLogger.i("Bluetooth communication route rejected: ${it.javaClass.simpleName}") }
                    .getOrDefault(false)
                if (!requested) {
                    cleanupModernBluetooth(manager, previousMode, clearDevice = false)
                    return defaultRoute(manager, focusRequest)
                }

                val deadline = SystemClock.elapsedRealtime() + ROUTE_TIMEOUT_MS
                var connected = runCatching { manager.communicationDevice?.id == target.id }.getOrDefault(false)
                while (!connected && !cancelled.get() && SystemClock.elapsedRealtime() < deadline) {
                    val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtMost(POLL_INTERVAL_MS)
                    if (remaining > 0) {
                        try {
                            latch.await(remaining, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                    connected = runCatching { manager.communicationDevice?.id == target.id }.getOrDefault(false)
                }

                if (!connected || cancelled.get()) {
                    WysawygLogger.i("Bluetooth route did not connect (${kind.name.lowercase()}); using default microphone")
                    cleanupModernBluetooth(manager, previousMode, clearDevice = true)
                    return defaultRoute(manager, focusRequest)
                }

                // Re-query input devices after the Bluetooth route connects; some headsets expose their source only once active.
                val liveInputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() }
                    .getOrDefault(emptyList())
                val targetAddress = runCatching { target.address.orEmpty() }.getOrDefault("")
                val matchedId = AudioRouteSelector.matchInput(liveInputs.map(::toEndpoint), target.type, targetAddress)?.id
                val preferredInput = liveInputs.firstOrNull { it.id == matchedId }
                WysawygLogger.i("Audio route active: ${kind.name.lowercase()} (input=${AudioRouteSelector.deviceTypeLabel(preferredInput?.type)})")
                return AudioRoute(
                    audioManager = manager,
                    kind = kind,
                    audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    preferredDevice = preferredInput,
                    previousMode = previousMode,
                    legacyScoStarted = false,
                    communicationDeviceSet = true,
                    focusRequest = focusRequest
                )
            } finally {
                if (listenerRegistered) {
                    runCatching { manager.removeOnCommunicationDeviceChangedListener(listener) }
                }
            }
        }

        private fun cleanupModernBluetooth(manager: AudioManager, previousMode: Int?, clearDevice: Boolean) {
            if (clearDevice && Build.VERSION.SDK_INT >= 31) {
                runCatching { manager.clearCommunicationDevice() }
            }
            if (previousMode != null) {
                runCatching { manager.mode = previousMode }
            }
        }

        @Suppress("DEPRECATION")
        private fun acquireLegacySco(
            context: Context,
            manager: AudioManager,
            focusRequest: AudioFocusRequest?,
            cancelled: AtomicBoolean
        ): AudioRoute {
            val appContext = context.applicationContext
            val previousMode = runCatching { manager.mode }.getOrNull()
            if (previousMode != null && previousMode != AudioManager.MODE_NORMAL) {
                WysawygLogger.i("Audio mode busy ($previousMode); skipping legacy Bluetooth SCO")
                return defaultRoute(manager, focusRequest)
            }
            val connected = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (isInitialStickyBroadcast) return
                    val state = intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
                    if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                        connected.set(true)
                        latch.countDown()
                    }
                }
            }
            var registered = false
            try {
                runCatching {
                    appContext.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
                    registered = true
                }
                runCatching {
                    manager.mode = AudioManager.MODE_IN_COMMUNICATION
                    manager.startBluetoothSco()
                    manager.isBluetoothScoOn = true
                }.onFailure {
                    WysawygLogger.i("Legacy Bluetooth SCO failed to start: ${it.javaClass.simpleName}")
                    cleanupLegacySco(manager, previousMode)
                    return defaultRoute(manager, focusRequest)
                }

                val deadline = SystemClock.elapsedRealtime() + ROUTE_TIMEOUT_MS
                while (!connected.get() && !cancelled.get() && SystemClock.elapsedRealtime() < deadline) {
                    val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtMost(POLL_INTERVAL_MS)
                    if (remaining > 0) {
                        try {
                            latch.await(remaining, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }

                if (!connected.get() || cancelled.get()) {
                    WysawygLogger.i("Legacy Bluetooth SCO did not connect; using default microphone")
                    cleanupLegacySco(manager, previousMode)
                    return defaultRoute(manager, focusRequest)
                }

                val liveInputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() }
                    .getOrDefault(emptyList())
                val preferredInput = liveInputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                WysawygLogger.i("Audio route active: bluetooth_sco_legacy")
                return AudioRoute(
                    audioManager = manager,
                    kind = RouteKind.BLUETOOTH_SCO,
                    audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    preferredDevice = preferredInput,
                    previousMode = previousMode,
                    legacyScoStarted = true,
                    communicationDeviceSet = false,
                    focusRequest = focusRequest
                )
            } finally {
                if (registered) {
                    runCatching { appContext.unregisterReceiver(receiver) }
                }
            }
        }

        @Suppress("DEPRECATION")
        private fun cleanupLegacySco(manager: AudioManager, previousMode: Int?) {
            runCatching {
                manager.isBluetoothScoOn = false
                manager.stopBluetoothSco()
            }
            if (previousMode != null) {
                runCatching { manager.mode = previousMode }
            }
        }
    }
}
