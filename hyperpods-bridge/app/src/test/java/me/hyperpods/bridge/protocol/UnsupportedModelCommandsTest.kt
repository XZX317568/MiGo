package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Test

/** Replay real setters with no transport or preferences: rejected commands must not touch either. */
class UnsupportedModelCommandsTest {
    private fun session(number: String): ProtocolSession {
        // Android 的编译类路径没有 sun.misc；测试 JVM 可通过反射使用，避免引入编译期依赖。
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val instance = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(field.get(null), ProtocolSession::class.java) as ProtocolSession
        val state = SessionState().also { it.modelNumber = number; it.connected = true; it.controlReady = true }
        ProtocolSession::class.java.getDeclaredField("state").apply { isAccessible = true }.set(instance, state)
        ProtocolSession::class.java.getDeclaredField("aacp").apply { isAccessible = true }
            .set(instance, me.hyperpods.bridge.protocol.bluetooth.AACPManager())
        val factory = ProtocolSession::class.java.getDeclaredMethod("createSettingsController").apply { isAccessible = true }
        ProtocolSession::class.java.getDeclaredField("settingsController\$delegate").apply { isAccessible = true }
            .set(instance, lazy { factory.invoke(instance) })
        return instance
    }

    @Test fun maxRejectsEarbudAndCaseCommandsBeforeAnyIo() {
        for (number in listOf("A2096", "A3184", "A3454")) {
            val s = session(number)
            for (code in listOf(s.setMicMode(1), s.setInCaseToneEnabled(true), s.setInCaseToneVolume(50),
                s.setHearingAidEnabled(true), s.setPressHoldLeft(1), s.setStemPressAction(0, 3),
                s.setBoolFeature("one_bud_anc", true), s.setBoolFeature("hrm", true),
                s.setBoolFeature("volume_swipe", true), s.playCaseFindSound())) {
                assertEquals(number, AirPodsResult.ERR_UNSUPPORTED, code)
            }
        }
    }

    @Test fun incompatibleNoiseModesAndCrownNeverReachTheWriter() {
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, session("A1914").setNoiseMode(NoiseMode.TRANSPARENCY))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, session("A1914").setNoiseMode(NoiseMode.ADAPTIVE))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, session("A1914").setNoiseMode(4))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, session("A2565").setNoiseMode(NoiseMode.NOISE_CANCELLATION))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, session("A2096").setNoiseMode(NoiseMode.ADAPTIVE))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, session("A3049").setChoiceFeature("crown_rotation", 1))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, session("A3053").setAdaptiveVolume(true))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, session("").setChoiceFeature("crown_rotation", 0))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, session("A3049").setChoiceFeature("crown_rotation", 5))
    }
    @Test fun maxAndLegacyAncNeverInheritProOffPermission() {
        for (number in listOf("A3056", "A3531", "A2084")) {
            assertEquals(true, session(number).boolFeature("allow_off"))
            assertEquals(AirPodsResult.ERR_UNSUPPORTED, session(number).setBoolFeature("allow_off", false))
        }
        assertEquals(AirPodsResult.ERR_INVALID_ARG, session("A3454").setPressHoldLeft(-1))
    }

    @Test fun beatsNeverReceiveSavedAirPodsOnlyCommands() {
        for (model in BeatsModels.all) {
            val s = session(model.modelNumbers.first())
            for (code in listOf(s.setChoiceFeature("crown_rotation", 1), s.setBoolFeature("hrm", true),
                s.setBoolFeature("allow_off", false), s.setInCaseToneEnabled(true),
                s.setToneVolume(50))) {
                assertEquals(model.name, AirPodsResult.ERR_UNSUPPORTED, code)
            }
        }
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, session("A3140").setEarDetection(true))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, session("A3140").setNoiseMode(NoiseMode.NOISE_CANCELLATION))
    }

}
