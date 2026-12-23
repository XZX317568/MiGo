package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 20261021-hubhonest1：融合设备中心注入器的假成功与死键。 */
class HubHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private val src: String
        get() = File(
            module(),
            "src/main/java/me/hyperpods/bridge/xposed/CirculateInjector.kt"
        ).readText()

    /** 没有控制通道时不许先画选中：纠正它的镜像轮询那一刻也读不到真值。 */
    @Test
    fun tappingWithoutAControlChannelIsNotPaintedAsSuccess() {
        val tap = src.substringAfter("private fun onNativeModeTap(").substringBefore("private fun startMirrorPoll(")
        assertTrue("要先判 control 为空", tap.contains("if (control == null)"))
        assertTrue("要提示而不是静默", tap.contains("UiCopy.modeStandbyRetry(context)"))
        assertTrue("判空必须在画高亮之前", tap.indexOf("if (control == null)") < tap.indexOf("mirrorSelection(cells, mode)"))
    }

    /** 绑定受理 ≠ 绑定成功：要有超时复位与 nullBinding 处理。 */
    @Test
    fun aBindThatNeverConnectsCanBeRetried() {
        assertTrue(src.contains("BIND_TIMEOUT_MS"))
        assertTrue(src.contains("control service bind timed out"))
        assertTrue(src.contains("override fun onNullBinding("))
    }

    /** 服务端对握手中的请求是异步接受的：OK 之后要读回真值确认。 */
    @Test
    fun anAsyncAcceptIsConfirmedByReadingBack() {
        assertTrue(src.contains("MODE_CONFIRM_CHECK_MS"))
        assertTrue(src.contains("native noise tap unconfirmed"))
        assertTrue(src.contains("UiCopy.modeUnconfirmed(context)"))
    }

    /** 宿主可能顶掉我们的点击监听：必须每次重装。 */
    @Test
    fun theCellClickListenersAreReinstalledOnEverySync() {
        assertFalse("不许再因为 wiredCells 命中就跳过装监听", src.contains("if (wiredCells[cell] == mode) continue"))
        assertTrue(src.contains("if (wiredCells[cell] != mode)"))
    }

    /** 镜像轮询不能强引用卡片视图（WeakHashMap 的 value 抓 key 等于没弱引用）。 */
    @Test
    fun theMirrorPollerDoesNotPinTheViewTree() {
        val lifecycle = src.substringAfter("private class ModeMirror(").substringBefore("private fun mirrorOnce(")
        assertTrue(lifecycle.contains("val rootRef = java.lang.ref.WeakReference(root)"))
        assertTrue("旧观察器不得移除接替者", lifecycle.contains("if (mirrorPollers[view] === this) mirrorPollers.remove(view)"))
        assertTrue("共享可见性观察器也须释放", lifecycle.contains("visibility.clear()"))
    }

    /** 后补进来的格子也要改名，否则「关闭」会带着 OFF 语义回来。 */
    @Test
    fun lateCellsAreStillRelabelled() {
        assertFalse("不许再用容器级 any 守卫整体 return", src.contains("if (cells.any { it.first == LABEL_ADAPTIVE }) return"))
        assertTrue(src.contains("// 全都改过了"))
    }
}
