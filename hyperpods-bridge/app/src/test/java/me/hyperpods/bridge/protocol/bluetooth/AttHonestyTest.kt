package me.hyperpods.bridge.protocol.bluetooth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261021-atthonesty1：ATT 通道的"假成功"与陈旧应答（当前 attSocket 从未赋值，属接入即触发）。 */
class AttHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val att: String
        get() = File(
            module(),
            "src/main/java/me/hyperpods/bridge/protocol/bluetooth/ATTManager.kt"
        ).readText()

    /** 写失败也要有返回值，缓存只能写"确认过"的值。 */
    @Test
    fun aWriteIsOnlyCachedAfterTheAck() {
        assertTrue("写要返回 Boolean", att.contains("timeoutMillis: Long = 2000): Boolean"))
        val write = att.substringAfter("fun writeCharacteristic(handle: Byte").substringBefore("fun disconnected()")
        assertFalse("不许先落缓存", write.contains("characteristicList[handle] = data\n"))
        assertTrue("确认后才落缓存", write.contains("firstOrNull { it.value == handle.toInt() }"))
    }

    /** 超时要排空队列，否则迟到的应答会被下一次请求当成自己的。 */
    @Test
    fun aTimedOutRequestDropsItsStaleAnswers() {
        val wait = att.substringAfter("private fun waitForResponse(")
        assertTrue(wait.contains("queue.clear()"))
    }

    /** 断开要把 attSocket 复位，并清掉队列与缓存。 */
    @Test
    fun disconnectingResetsTheSocket() {
        val disc = att.substringAfter("fun disconnected()").substringBefore("}")
        assertTrue("要清队列", disc.contains("responseQueues.clear()"))
        assertTrue("要复位 attSocket", disc.contains("BluetoothConnectionManager.attSocket = null"))
        val manager = File(
            module(),
            "src/main/java/me/hyperpods/bridge/protocol/bluetooth/BluetoothConnectionManager.kt"
        ).readText()
        assertTrue("attSocket 要 volatile", manager.contains("@Volatile var attSocket"))
    }
}