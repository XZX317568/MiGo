package me.hyperpods.bridge.protocol

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

class RenameOfflineNoticeTest {
    @Test
    fun connectedCopyNamesTheBuds() {
        assertEquals("已发送重命名请求：客厅", RenameOfflineNotice.message(true, true, "客厅"))
    }

    @Test
    fun offlineRenameNeverPromisesAReconnectWrite() {
        val text = RenameOfflineNotice.message(false, false, "客厅")
        assertFalse(text.contains("连接后写入耳机"))
        assertTrue(text.contains("不会在重连后写入"))
    }

    @Test
    fun multiDeviceOfflineDoesNotPromiseAWrite() {
        val text = RenameOfflineNotice.message(false, true, "客厅")
        assertFalse(text.contains("连接后写入耳机"))
        assertTrue(text.contains("不会写入耳机") || text.contains("不会在重连后写入") || text.contains("重连不会"))
    }

    @Test
    fun bothSurfacesUseTheNoticeAndFindCaseChecksTheStart() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val injector = source("src/main/java/me/hyperpods/bridge/xposed/NativeDeviceActions.kt")
        val find = source("src/main/java/me/hyperpods/bridge/protocol/FindMyCaseSound.kt")
        assertTrue(session.contains("RenameOfflineNotice.message(connected, multiDeviceEnabled, trimmed)"))
        assertTrue(injector.contains("RenameOfflineNotice.message(false, multi, name)"))
        assertTrue(session.contains("if (!started)"))
        assertTrue(session.contains("return AirPodsResult.ERR_NOT_READY"))
        assertTrue(find.contains("fun play(bondedAddress: String? = null, onStatus: (String) -> Unit): Boolean"))
        assertFalse(session.contains("post-connect rename send failed"))
        assertFalse(
            "断连文案不能再无条件承诺写入耳机",
            session.contains("else \"名称已保存，连接后写入耳机\"")
        )
    }

    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val nested = File(dir, relative)
            if (nested.isFile) return nested.readText()
            val underApp = File(dir, "app/$relative")
            if (underApp.isFile) return underApp.readText()
            dir = dir.parentFile
        }
        throw AssertionError("找不到 $relative")
    }
}
