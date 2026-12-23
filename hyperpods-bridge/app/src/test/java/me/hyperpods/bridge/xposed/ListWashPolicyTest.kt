package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.roundToInt

class ListWashPolicyTest {
    private fun white(alpha: Float): Int {
        val a = (alpha * 255f).roundToInt().coerceIn(0, 255)
        return (a shl 24) or 0x00FFFFFF
    }

    @Test fun `white at 26 percent is a wash layer at night`() {
        val argb = white(0.26f)
        assertEquals(ListWashPolicy.Action.REMOVE, ListWashPolicy.action(night = true, argb))
    }

    @Test fun `washed card colors restore to the healthy card at night`() {
        assertEquals(ListWashPolicy.HEALTHY_CARD, ListWashPolicy.restoredCard(true, 0xFF434343.toInt()))
        assertEquals(ListWashPolicy.HEALTHY_CARD, ListWashPolicy.restoredCard(true, 0xFF5E5E5E.toInt()))
        assertEquals(ListWashPolicy.Action.RESTORE, ListWashPolicy.action(true, 0xFF434343.toInt()))
        assertEquals(ListWashPolicy.Action.RESTORE, ListWashPolicy.action(true, 0xFF5E5E5E.toInt()))
    }

    @Test fun `healthy card and black are left alone`() {
        assertEquals(ListWashPolicy.Action.NONE, ListWashPolicy.action(true, 0xFF242424.toInt()))
        assertEquals(ListWashPolicy.Action.NONE, ListWashPolicy.action(true, 0xFF000000.toInt()))
        assertNull(ListWashPolicy.restoredCard(true, 0xFF242424.toInt()))
        assertNull(ListWashPolicy.restoredCard(true, 0xFF000000.toInt()))
    }

    @Test fun `day mode changes nothing`() {
        assertEquals(ListWashPolicy.Action.NONE, ListWashPolicy.action(false, white(0.26f)))
        assertEquals(ListWashPolicy.Action.NONE, ListWashPolicy.action(false, 0xFF434343.toInt()))
        assertEquals(ListWashPolicy.Action.NONE, ListWashPolicy.action(false, 0xFF5E5E5E.toInt()))
        assertNull(ListWashPolicy.restoredCard(false, 0xFF434343.toInt()))
        assertNull(ListWashPolicy.restoredCard(false, 0xFF5E5E5E.toInt()))
    }
}
