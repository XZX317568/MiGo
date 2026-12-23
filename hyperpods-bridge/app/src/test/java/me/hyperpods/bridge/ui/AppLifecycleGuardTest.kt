package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * App 生命周期/多实例的四处静默失效（2026-10-21 只读子代理审查 `MainActivity.kt`）。
 *
 * 默认门禁钉源码接线；真实 Activity 的绑定/回收由可选 hpUiRender 的
 * UiServiceBindingLifecycleTest 覆盖。
 */
class AppLifecycleGuardTest {

    private val main: String
        get() = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)

    private fun body(sig: String): String {
        val text = main
        val i = text.indexOf(sig)
        assertTrue("找不到 " + sig, i >= 0)
        val j = Regex("(?m)^ {4}(?:///|/\\*\\*|@|private |internal |override |fun )")
            .find(text, i + sig.length)?.range?.first ?: text.length
        return text.substring(i, j)
    }

    @Test
    fun stateEventRefreshInvalidatesTheConnectionCacheBeforeReadingIt() {
        val refresh = body("private val stateRefresh = Runnable {")
        val invalidation = refresh.indexOf("HpControlBus.invalidateConnectionRead()")
        val render = refresh.indexOf("refresh()")
        assertTrue("合并回调先失效短缓存，首次连接不滞留在正在连接", invalidation >= 0 && render > invalidation)
    }

    /** 首次启动拒绝蓝牙权限 → 去系统设置授予 → 返回（实例不重建）。没有恢复点就永远绑不上。 */
    @Test
    fun resumingWithGrantedPermissionsRebindsTheService() {
        val resume = body("override fun onResume() {")
        assertTrue(
            "onResume 必须有幂等恢复：授权接续后重连，否则 control 为空且没绑上才补一次",
            resume.contains("connectAfterPermission && hasBluetoothPermissions()") &&
                resume.contains("control == null && !serviceBound && hasBluetoothPermissions()")
        )
        assertTrue("恢复动作就是 startAndBind", resume.contains("startAndBind()"))
    }

    /** 两个实例并存时，先退出的那个不能把进程内单例总线清空。 */
    @Test
    fun onlyTheLastActivityInstanceDetachesTheControlBus() {
        assertTrue("要有实例计数", main.contains("private var liveInstances = 0"))
        assertTrue("只有最后一个实例才 detach", main.contains("if (liveInstances <= 0) HpControlBus.attach(null)"))
        val destroy = body("override fun onDestroy() {")
        assertTrue("onDestroy 走 untrackActivityInstance", destroy.contains("untrackActivityInstance()"))
        assertTrue("存活实例在 onStart 按自己的 control 补挂", main.contains("if (!HpControlBus.isBound) control?.let { HpControlBus.attach(it, live = previewControl() == null) }"))
    }

    @Test fun findPlaybackCleanupBelongsToThisActivitysSession() {
        val destroy = body("override fun onDestroy() {")
        assertTrue(destroy.contains("stopFindPlayback(showFinishedToast = false)"))
        assertFalse("旧实例退出不能全局停掉另一个实例", main.contains("AudioPlayer.stopAll()"))
        val start = body("private fun startFindChannel(")
        assertTrue(start.contains("AudioPlayer.playFindMyToneSession(this, address, left, right)"))
        assertTrue(start.contains("findPlaybackToken = playbackToken"))
        val stop = body("private fun stopFindPlayback(showFinishedToast: Boolean) {")
        assertTrue(stop.contains("findPlaybackToken = null"))
        assertTrue(stop.contains("AudioPlayer.stopSession(playbackToken)"))
        val click = body("private fun onFindChannelClicked(channel: Int) {")
        assertTrue("点旧播放行前先清失效会话", click.indexOf("!ownsFindPlayback()") in
            0 until click.indexOf("findPlayingChannel == channel"))
        val watch = body("private val findRouteWatch = object : Runnable {")
        assertTrue(watch.contains("if (!ownsFindPlayback())"))
    }

    /** 没有控制通道时按「完成」，原来什么都不说（页面不关、名字不改）。 */
    @Test
    fun renamingWithoutAControlChannelFailsVisibly() {
        val commit = body("private fun commitRename() {")
        assertFalse("不许再静默 return", commit.contains("val c = control ?: return"))
        assertTrue("要按「没连上」如实提示", commit.contains("AirPodsResult.ERR_NOT_READY"))
    }

    /** Only the system official battery widget remains; App widget pinning is retired. */
    @Test
    fun theRetiredWidgetCannotBePinnedFromTheApp() {
        assertFalse(main.contains("requestPinBatteryWidget"))
        assertFalse(main.contains("requestPinAppWidget"))
        assertFalse(main.contains("ACTION_ADD_WIDGET"))
    }

    /**
     * 暂时断开时 Android 保留注册；主动重试先解绑再绑。null/dead binder 同样释放注册，
     * 最多重试两次，连上后计数归零。
     */
    @Test
    fun aDeadControlServiceIsRebound() {
        val conn = body("private val conn = object : ServiceConnection {")
        assertTrue("断开要重绑", conn.contains("scheduleRebind()"))
        assertTrue("null binder 也要重绑", conn.contains("override fun onNullBinding("))
        assertTrue("dead binder 也要解绑重绑", conn.contains("override fun onBindingDied("))
        assertTrue("迟到回调不能复活已销毁页面", conn.contains("isFinishing || isDestroyed"))
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue("重绑要有上限", main.contains("MAX_REBINDS"))
        assertTrue("连上后计数归零", main.indexOf("rebindAttempts = 0") in 0 until main.indexOf("private fun scheduleRebind()"))
    }

    @Test
    fun acceptedServiceBindingIsOwnedBeforeTheBinderCallback() {
        val start = body("private fun startAndBind() {")
        assertTrue("注册与就绪必须分开", main.contains("private var serviceBindingRegistered = false"))
        assertTrue("不能在回调到达前重复注册", start.contains("if (!serviceBindingRegistered)"))
        assertTrue("保存 bindService 的接收结果", start.contains("serviceBindingRegistered = runCatching"))
        assertTrue("受理但没回调的绑定有界结束", start.contains("bindingTimeout, BIND_TIMEOUT_MS"))
        val destroy = body("override fun onDestroy() {")
        assertTrue("没拿到 Binder 的注册也必须解绑", destroy.contains("if (serviceBindingRegistered)"))
        assertTrue(destroy.contains("unbindService(conn)"))
    }

    @Test
    fun backgroundBindingRetryCannotStartAForegroundService() {
        val schedule = body("private fun scheduleRebind() {")
        assertTrue(schedule.contains("!feedbackVisible"))
        val stop = body("override fun onStop() {")
        assertTrue(stop.contains("removeCallbacks(rebindRunnable)"))
        val start = body("private fun startAndBind() {")
        assertTrue(start.contains("val started = runCatching"))
        assertTrue(start.contains("if (!started)"))
    }

    /** 听力辅助行只在主页存在：先判空，别再白读一次主线程 Binder。 */
    @Test
    fun theHearingRowIsCheckedForExistenceBeforeItIsRead() {
        val row = body("private fun refreshHearingRow() {")
        val guard = row.indexOf("val row = rowHearingAid ?: return")
        val read = row.indexOf("HpControlBus.setting(\"hearing_aid\")")
        assertTrue("必须先判空", guard >= 0 && read > guard)
    }
}
