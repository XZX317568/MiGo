package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import org.junit.Assert.*
import org.junit.Test

class AdaptiveStrengthWriterTest {
    /** 2026-10-15：raw 与界面值**同向**（用户实测方向原先反了）。 */
    @Test fun savesOnlyAfterTransportSuccessAndSendsTheUiValueUnchanged() {
        val events = arrayListOf<String>()
        val writer = AdaptiveStrengthWriter({ events.add("send:$it"); true }, { events.add("save:$it") })
        assertEquals(0, writer.write(72, true, true, true))
        assertEquals(listOf("send:72", "save:72"), events)
    }
    @Test fun failurePreservesPreviousSetting() {
        var saved = 34
        val writer = AdaptiveStrengthWriter({ false }, { saved = it })
        assertEquals(AirPodsResult.ERR_PROTOCOL, writer.write(72, true, true, true))
        assertEquals(34, saved)
    }
    @Test fun disconnectedHandshakeAndUnsupportedNeverSendOrSave() {
        val writer = AdaptiveStrengthWriter({ fail("send"); false }, { fail("save") })
        assertEquals(AirPodsResult.ERR_NOT_CONNECTED, writer.write(50, false, true, true))
        assertEquals(AirPodsResult.ERR_NOT_READY, writer.write(50, true, false, true))
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, writer.write(50, true, true, false))
    }
    @Test fun clampsBothEndsWithoutChangingDirection() {
        val raw = arrayListOf<Int>()
        val writer = AdaptiveStrengthWriter({ raw.add(it); true }, {})
        writer.write(-20, true, true, true)
        writer.write(120, true, true, true)
        // 0 = 最多环境声、100 = 更强降噪，与界面同向
        assertEquals(listOf(0, 100), raw)
    }
    @Test fun transportExceptionDoesNotSave() {
        val writer = AdaptiveStrengthWriter({ throw IllegalStateException() }, { fail("save") })
        assertEquals(AirPodsResult.ERR_PROTOCOL, writer.write(50, true, true, true))
    }
}
