package me.hyperpods.bridge.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * AACP on/off 值的解码边界:**只有 01/02 是定义有效的布尔**。
 *
 * 真机意义:0x34/0x1B 这类开关的 status 表里,0x00 与未记录值都**未定义**为有效布尔 ——
 * 它们不能被解释成 false。若把 0x00 当成"关",「允许关闭」会看着是关的,从而把一次合法的
 * Off 挡在门外(见 -5 分支)。读取方必须能区分"读到关闭" 与 "没有可用的有效读回"。
 */
class BooleanControlValueTest {

    @Test
    fun `01 decodes to on`() {
        assertEquals(true, BooleanControlValue.decode(byteArrayOf(0x01)))
    }

    @Test
    fun `02 decodes to a real false`() {
        val decoded = BooleanControlValue.decode(byteArrayOf(0x02))
        assertEquals(false, decoded)
        assertFalse("0x02 is a defined readback, so it is not missing", decoded == null)
    }

    @Test
    fun `only the first byte is significant`() {
        // 控制命令的 value 只有首字节有效,尾部 padding 不影响判定。
        assertEquals(true, BooleanControlValue.decode(byteArrayOf(0x01, 0x00, 0x00, 0x00)))
        assertEquals(false, BooleanControlValue.decode(byteArrayOf(0x02, 0x00, 0x00, 0x00)))
    }

    @Test
    fun `empty has no usable readback`() {
        assertNull(BooleanControlValue.decode(ByteArray(0)))
    }

    @Test
    fun `zero is not a defined boolean`() {
        assertNull("0x00 is undefined as a boolean, not a false", BooleanControlValue.decode(byteArrayOf(0x00)))
        assertNull(BooleanControlValue.decode(byteArrayOf(0x00, 0x00, 0x00, 0x00)))
    }

    @Test
    fun `unknown values have no readback`() {
        for (b in listOf(0x03, 0x04, 0x34, 0x0d, 0xff)) {
            assertNull("0x" + b.toString(16) + " is not defined as a boolean",
                BooleanControlValue.decode(byteArrayOf(b.toByte())))
        }
    }
}