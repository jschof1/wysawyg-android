package com.cragnet.wysawyg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRouteSelectorTest {
    private val builtInMic = AudioEndpoint(id = 1, type = AudioRouteSelector.TYPE_BUILTIN_MIC)
    private val wiredHeadset = AudioEndpoint(id = 2, type = AudioRouteSelector.TYPE_WIRED_HEADSET)
    private val usbHeadset = AudioEndpoint(id = 3, type = AudioRouteSelector.TYPE_USB_HEADSET)
    private val usbDevice = AudioEndpoint(id = 4, type = AudioRouteSelector.TYPE_USB_DEVICE)
    private val btScoComm = AudioEndpoint(id = 10, type = AudioRouteSelector.TYPE_BLUETOOTH_SCO, address = "AA:BB:CC:DD:EE:01")
    private val btScoInput = AudioEndpoint(id = 11, type = AudioRouteSelector.TYPE_BLUETOOTH_SCO, address = "AA:BB:CC:DD:EE:01")
    private val btScoOtherInput = AudioEndpoint(id = 12, type = AudioRouteSelector.TYPE_BLUETOOTH_SCO, address = "AA:BB:CC:DD:EE:02")
    private val bleComm = AudioEndpoint(id = 20, type = AudioRouteSelector.TYPE_BLE_HEADSET, address = "11:22:33:44:55:66")
    private val bleInput = AudioEndpoint(id = 21, type = AudioRouteSelector.TYPE_BLE_HEADSET, address = "11:22:33:44:55:66")

    @Test fun selectsBluetoothScoCommunicationDeviceAndMatchingInput() {
        val choice = AudioRouteSelector.select(
            inputs = listOf(builtInMic, btScoOtherInput, btScoInput),
            communicationDevices = listOf(btScoComm),
            scoOffCallAvailable = true
        )
        assertEquals(RouteKind.BLUETOOTH_SCO, choice.kind)
        assertEquals(btScoComm.id, choice.communicationDeviceId)
        assertEquals(btScoInput.id, choice.preferredInputId)
        assertTrue(choice.usesCommunicationRoute)
    }

    @Test fun prefersBleAudioHeadsetOverClassicScoWhenBothAvailable() {
        val choice = AudioRouteSelector.select(
            inputs = listOf(builtInMic, btScoInput, bleInput),
            communicationDevices = listOf(btScoComm, bleComm),
            scoOffCallAvailable = true
        )
        assertEquals(RouteKind.BLE_HEADSET, choice.kind)
        assertEquals(bleComm.id, choice.communicationDeviceId)
        assertEquals(bleInput.id, choice.preferredInputId)
        assertTrue(choice.usesCommunicationRoute)
    }

    @Test fun selectsWiredHeadsetOverBluetoothWithoutCommunicationMode() {
        val choice = AudioRouteSelector.select(
            inputs = listOf(builtInMic, wiredHeadset, btScoInput),
            communicationDevices = listOf(btScoComm),
            scoOffCallAvailable = true
        )
        assertEquals(RouteKind.WIRED_HEADSET, choice.kind)
        assertNull(choice.communicationDeviceId)
        assertEquals(wiredHeadset.id, choice.preferredInputId)
        assertFalse(choice.usesCommunicationRoute)
    }

    @Test fun selectsUsbHeadsetAndFallsBackToUsbInputDevice() {
        val usbHeadsetChoice = AudioRouteSelector.select(
            inputs = listOf(builtInMic, usbDevice, usbHeadset),
            communicationDevices = listOf(btScoComm),
            scoOffCallAvailable = true
        )
        assertEquals(RouteKind.USB_HEADSET, usbHeadsetChoice.kind)
        assertEquals(usbHeadset.id, usbHeadsetChoice.preferredInputId)
        assertFalse(usbHeadsetChoice.usesCommunicationRoute)

        val usbDongleChoice = AudioRouteSelector.select(
            inputs = listOf(builtInMic, usbDevice),
            communicationDevices = emptyList(),
            scoOffCallAvailable = false
        )
        assertEquals(RouteKind.USB_HEADSET, usbDongleChoice.kind)
        assertEquals(usbDevice.id, usbDongleChoice.preferredInputId)
    }

    @Test fun usesLegacyScoPathWhenCommunicationDeviceListIsEmpty() {
        val choice = AudioRouteSelector.select(
            inputs = listOf(builtInMic, btScoInput),
            communicationDevices = emptyList(),
            scoOffCallAvailable = true
        )
        assertEquals(RouteKind.BLUETOOTH_SCO, choice.kind)
        assertNull(choice.communicationDeviceId)
        assertEquals(btScoInput.id, choice.preferredInputId)
        assertTrue(choice.usesCommunicationRoute)
    }

    @Test fun ignoresLegacyScoWhenNotAvailableOffCall() {
        val choice = AudioRouteSelector.select(
            inputs = listOf(builtInMic, btScoInput),
            communicationDevices = emptyList(),
            scoOffCallAvailable = false
        )
        assertEquals(RouteKind.DEFAULT, choice.kind)
        assertFalse(choice.usesCommunicationRoute)
    }

    @Test fun fallsBackToDefaultWhenOnlyBuiltInMicOrOutputOnlyHeadphonesConnected() {
        val outputOnlyHeadphones = AudioEndpoint(id = 30, type = 4) // TYPE_WIRED_HEADPHONES
        val a2dpOnly = AudioEndpoint(id = 31, type = 8) // TYPE_BLUETOOTH_A2DP
        val choice = AudioRouteSelector.select(
            inputs = listOf(builtInMic),
            communicationDevices = listOf(outputOnlyHeadphones, a2dpOnly),
            scoOffCallAvailable = true
        )
        assertEquals(RouteKind.DEFAULT, choice.kind)
        assertNull(choice.communicationDeviceId)
        assertNull(choice.preferredInputId)
    }

    @Test fun matchesBluetoothCommunicationDeviceEvenIfInputAppearsAfterRouteConnects() {
        val choice = AudioRouteSelector.select(
            inputs = listOf(builtInMic),
            communicationDevices = listOf(btScoComm),
            scoOffCallAvailable = true
        )
        assertEquals(RouteKind.BLUETOOTH_SCO, choice.kind)
        assertEquals(btScoComm.id, choice.communicationDeviceId)
        assertNull(choice.preferredInputId)
        assertTrue(choice.usesCommunicationRoute)
    }
}
