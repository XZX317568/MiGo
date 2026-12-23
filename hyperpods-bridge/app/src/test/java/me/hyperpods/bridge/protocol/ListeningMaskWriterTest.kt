package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.*
import org.junit.Test

class ListeningMaskWriterTest {
    @Test fun failuresNeverSaveOrReplay() {
        for (throws in listOf(false, true)) {
            val saved = mutableListOf<Int>()
            var sends = 0
            val writer = ListeningMaskWriter({ sends++; if (throws) error("socket lost"); false }, { saved.add(it) })
            assertEquals(AirPodsResult.ERR_PROTOCOL, writer.write(15, true, 15, true))
            assertEquals(1, sends)
            assertTrue(saved.isEmpty())
        }
    }
    @Test fun disconnectedDoesNotWriteOrSave() {
        val writer = ListeningMaskWriter({ fail("must not send"); false }, { fail("must not save") })
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, writer.write(15, true, 15, false))
    }
    @Test fun successSavesEffectiveMaskAfterOneWrite() {
        val events = mutableListOf<String>()
        val writer = ListeningMaskWriter({ events.add("send:$it"); true }, { events.add("save:$it") })
        assertEquals(AirPodsResult.OK, writer.write(15, false, 7, true))
        assertEquals(listOf("send:6", "save:6"), events)
    }
    @Test fun forbiddenAndUnsupportedModesDoNotCountTowardMinimum() {
        val writer = ListeningMaskWriter({ fail("must not send"); false }, { fail("must not save") })
        assertEquals(AirPodsResult.ERR_INVALID_ARG, writer.write(3, false, 15, true))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, writer.write(10, true, 7, true))
        assertEquals(AirPodsResult.ERR_INVALID_ARG, writer.write(15, true, 0, true))
    }
    @Test fun knownModelMasksExcludeUnsupportedAdaptiveAndUnknownHasNoModes() {
        for (model in listOf("A2084", "A3049", "A1914", "unknown")) {
            val capabilities = AirPodsModels.of(model)
            val supported = capabilities.listeningModeMask()
            assertEquals(when(model) { "A2084" -> 7; "A3049" -> 15; "A1914" -> 0; else -> 0 }, supported)
            assertEquals(supported and 14, LongPressMaskPolicy.gate(15, false, supported))
        }
    }
}
