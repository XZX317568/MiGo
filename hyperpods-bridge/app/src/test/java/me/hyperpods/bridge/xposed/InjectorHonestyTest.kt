package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 20261021-injector1：注入器里那批「假成功 / 静默失效」的守卫。
 *
 * 默认门禁钉关键接线；实际弹窗和 Handler 行为另由 src/renderTest 中的宿主回放验证。
 */
class InjectorHonestyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun source(name: String) = File(module(),
        "src/main/java/me/hyperpods/bridge/xposed/$name.kt").readText()
    private val src: String get() = source("FeatureUiInjector")

    /** 三个注入入口必须遍历 clazz.methods（findAndHookMethod 只查 declared，继承的挂不上）。 */
    @Test
    fun theFragmentEntryPointsAreHookedThroughAllMethods() {
        assertTrue(src.contains("for (method in clazz.methods)"))
        assertTrue("没挂上要留日志", src.contains("NOT hooked (inherited or renamed?)"))
        assertTrue(src.contains("fragment.\$m hook failed"))
    }

    /** 插件类改名时 installed 照样会打，必须带上实际接线数。 */
    @Test
    fun theInstallLogReportsWhatWasActuallyWired() {
        assertTrue(src.contains("wearHooks=\$wearHooks fragment=\$fragmentWired"))
        assertTrue("找不到类要留日志", src.contains("class not found: \$WEAR_CTRL"))
        assertTrue(src.contains("class not found: \$AIRPODS_FRAGMENT"))
        assertTrue("0 个佩戴钩子要留日志", src.contains("wear pref 0 hooks"))
    }

    @Test fun findConfirmationCarriesItsOriginalControlAndSessionToThePlayer() {
        val device = source("NativeDeviceActions")
        val find = device.substringAfter("fun showFindAirPods(").substringBefore("private fun startNativeFind(")
        assertTrue(find.contains("val expectedSession = host.controlSession()"))
        assertTrue(find.contains("val expectedPhysical = try {"))
        assertTrue(find.contains("NativeUiSnapshotTransaction.read(c)"))
        assertTrue(find.contains("confirmFindAirPod(ctx, which == 0, c, expectedSession, expectedPhysical?.sessionId)"))
        assertTrue(find.contains("startNativeFind(ctx, left, expectedControl, expectedSession, expectedPhysicalSession)"))
        val start = device.substringAfter("private fun startNativeFind(")
        // 提示音按播放 token 播放/停止；旧的按名字停止已被 token API 取代。
        val play = start.indexOf("AudioPlayer.playFindMyToneSession(")
        assertTrue("提示音必须走 token 播放 API", play >= 0)
        assertEquals("一次确认只起一次播放", 1, Regex(Regex.escape("AudioPlayer.playFindMyToneSession("))
            .findAll(start).count())
        assertFalse("不得回退到无 token 的旧播放器", start.contains("AudioPlayer.playFindMyTone("))
        // 播放之前必须逐个过完安全检查，任一缺失都等于"假成功"。
        assertTrue("control 为空须先提示并返回",
            start.indexOf("host.control ?: run {") in 0 until play)
        assertTrue("control 已被替换或会话已变时须拒绝",
            start.indexOf("c !== expectedControl || host.controlSession() != expectedSession") in 0 until play)
        assertTrue("物理会话已变化时须在替换当前播放器前拒绝旧确认",
            start.indexOf("physical.sessionId != expectedPhysicalSession") in
                0 until start.indexOf("stopNativeFind()"))
        assertTrue("佩戴中的耳机不许响提示音（须在播放前判断）",
            start.indexOf("FindWearSafety.isWorn(") in 0 until play)
        val app = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        val appStart = app.substringAfter("private fun startFindChannel(")
        val appPlay = appStart.indexOf("AudioPlayer.playFindMyToneSession(")
        assertTrue("App 侧同样只经 token 播放 API", appPlay >= 0)
        assertTrue("App 侧 control 已断开或已被替换时须拒绝",
            appStart.indexOf("HpControlBus.api !== expectedControl") in 0 until appPlay)
        assertTrue(appStart.indexOf("HpControlBus.sessionToken() != expectedSession") in 0 until appPlay)
        assertTrue("目标地址失效时须在播放前拒绝",
            appStart.indexOf("isFindTargetAddress(address)") in 0 until appPlay)
        assertTrue(appStart.indexOf("physical.sessionId != expectedPhysicalSession") in 0 until appPlay)
        assertTrue("佩戴中的耳机不许响提示音（App 侧也须在播放前判断）",
            appStart.indexOf("FindWearSafety.isWorn(") in 0 until appPlay)
    }

    /** 查找提示音：control 为空时不能说"点了没反应"。 */
    @Test
    fun theFindToneRequestFailsVisibly() {
        assertTrue(source("NativeDeviceActions").contains("find tone: control 为空，提示后返回"))
    }

    /** 一次同步里抛异常不能整段静默。 */
    @Test
    fun aFailedSyncLeavesATrace() {
        assertTrue(source("NativeFeatureStateRenderer").contains("sync prefs aborted:"))
        assertTrue(source("NativeFeatureStateRenderer").contains("sync eq row:"))
    }

    /** 死代码清掉：从未赋值的弹窗字段、每 500ms 自投递的空轮询。 */
    @Test
    fun deadDialogFieldAndEmptyPollAreGone() {
        assertFalse("openDialog 从未被赋值过", src.contains("private var openDialog"))
        assertFalse("空转轮询要删掉", src.contains("// AIDL has no getStatus"))
    }

    /** 原生卡的 order 加偏移不许溢出。 */
    @Test
    fun theOrderShiftCannotOverflow() {
        assertTrue(source("NativeFeaturePreferences").contains("o <= Int.MAX_VALUE - ROOM_SHIFT"))
        assertFalse(source("NativeFeaturePreferences").contains("o != Int.MAX_VALUE"))
    }
}
