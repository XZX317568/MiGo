package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** Guards the Android wiring; the live reconnect log verifies which branch actually executes. */
class MultipointSettingsGuardTest {
    private fun source(): String =
        SourceTree.unit(SourceUnit.PROTOCOL_SESSION)


    @Test fun passiveReconnectCannotReplaySavedNameOverThePeerName() {
        val text = source()
        val connect = text.substringAfter("private fun connectDevice(")
            .substringBefore("private fun isCurrentControlSession(")
        assertFalse(connect.contains("sendRename("))
        val admission = text.substringAfter("private fun tryControlAdmission(")
            .substringBefore("private fun startHandshake(")
        val attach = text.substringAfter("private fun mayAttachCurrentAudio()")
            .substringBefore("val connectedDeviceAddress:")
        assertTrue(attach.contains("!mayAttachAudioForControl(multiDeviceDesired)"))
        assertFalse("reconnect never replays a remembered name", admission.contains("aacp.sendRename("))
        assertTrue(admission.indexOf("controlReady = true") < admission.indexOf("if (mayAttachCurrentAudio())"))
    }



    @Test fun sharedReadbackUpdatesValuesWithoutWritingOrTakingAudio() {
        val f = SessionSettingsControllerTest.Fixture()
        for (choice in ChoiceFeature.entries) {
            f.report(choice.cmd.value.toInt(), choice.values.last())
            if (choice == ChoiceFeature.CROWN_ROTATION) assertFalse(f.prefs.saved.containsKey(choice.prefKey))
            else assertEquals(choice.values.lastIndex, f.prefs.saved[choice.prefKey])
        }
        f.report(0x01, 2); assertEquals(2, f.state.micMode)
        f.report(me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.ControlCommandIdentifiers.CONVERSATION_DETECT_CONFIG.value.toInt(), 1)
        assertTrue(f.state.conversational)
        f.report(me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.ControlCommandIdentifiers.ADAPTIVE_VOLUME_CONFIG.value.toInt(), 1)
        assertTrue(f.state.adaptiveVolume)
        f.report(0x2e, 43); assertEquals(43, f.state.adaptiveAncStrength)
        f.report(0x2e, 101); assertEquals(43, f.state.adaptiveAncStrength)
        assertTrue(f.wire.commands.isEmpty()); assertTrue(f.wire.eq.isEmpty())
        assertEquals(0, f.starts)
    }
}
