package me.hyperpods.bridge.xposed

import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** 20261021-settingshonest1：注入侧"记了账却没画"与"日志谎称注册成功"。 */
class SettingsHonestyTest {

    private val src: String
        get() = SourceTree.unit(SourceUnit.SETTINGS_INJECTOR)

    /** 自适应格还没造出来时不能记"已画"，否则整排永远不会被补画。 */
    @Test
    fun aMissingAdaptiveCellIsNotRecordedAsPainted() {
        val paint = src.substringAfter("val adaptive = findByTag(parent, ADAPTIVE_TAG)")
            .substringBefore("// 2) Native three")
        val guard = paint.indexOf("if (wantAdaptive && adaptive == null)")
        val record = paint.indexOf("lastUiAncCode = uiCode")
        assertTrue("要有「格子不在就延后」的分支", guard >= 0)
        assertTrue("记账必须在判断之后", record > guard)
        assertTrue(paint.contains("paint deferred: adaptive cell missing"))
    }

    /** 机型不支持自适应音频时不许造第 4 格（否则是一个点不动的「自适应」）。 */
    @Test
    fun theAdaptiveCellIsGatedOnTheHeadsetCapability() {
        assertTrue(src.contains("private fun adaptiveAudioSupported(): Boolean"))
        assertTrue(src.contains("supports(Capability.ADAPTIVE_AUDIO)"))
        assertTrue(src.contains("AirPodsModels.of(model)"))
        val sites = Regex("if \\(!adaptiveAudioSupported\\(\\)\\) return").findAll(src).count()
        assertTrue("两处造格入口都要判（现在是 $sites 处）", sites >= 2)
    }

    /** 注册失败不许再打 "registered"，并且要留补注册入口。 */
    @Test
    fun theStateCallbackRegistrationTellsTheTruth() {
        val register = src.substringAfter("private fun registerStateCallbackAsync()")
            .substringBefore("private fun notifySurfaceAsync(")
        assertTrue(register.contains("serviceWorker.execute"))
        assertTrue(register.contains("val result = runCatching { api.registerCallback(callback) }"))
        assertTrue(register.contains("if (control !== api || stateCallback !== callback) return@post"))
        assertTrue(register.contains("stateCallbackRegistered = result.isSuccess"))
        assertTrue("失败要如实记", src.contains("state callback registration FAILED"))
        val consume = src.substringAfter("private fun consumeServiceState()")
            .substringBefore("private fun reportHostWiringToService(")
        assertTrue("失败后状态推送要重试注册",
            consume.contains("if (!stateCallbackRegistered) registerStateCallbackAsync()"))
    }

    /** The host may construct and update its controller on a HandlerThread. */
    @Test
    fun nativeControllerHooksStopBeforeWorkerThreadUiWork() {
        val hooks = src.substringAfter("private fun hookAncController(")
            .substringBefore("// Route ALL modes through HyperPods")
        assertTrue("all four observation hooks must stop after queuing a worker event",
            Regex(Regex.escape("if (!observeController(param.thisObject)) return")).findAll(hooks).count() == 4)
        val admission = src.substringAfter("private fun authorized(").substringBefore("private fun captureRow(")
        assertTrue(admission.contains("if (Looper.myLooper() != Looper.getMainLooper()) return false"))
        val observation = src.substringAfter("private fun observeController(").substringBefore("private fun controllerActivity(")
        assertTrue(observation.contains("controllerHandler.post"))
        val withdraw = src.substringAfter("private fun withdrawAdaptive()").substringBefore("private fun authorized(")
        assertTrue("withdrawing old paint must retain later native observations", !withdraw.contains("controllerHandler"))
    }

    /** 颜色采样必须在 forceNativeDrawables 之前。 */
    @Test
    fun theTextColorIsSampledBeforeItIsOverwritten() {
        val paint = src.substringAfter("callUpdateView(controller, ctx, systemAnc)")
            .substringBefore("// 3) Adaptive chrome")
        val sample = paint.indexOf("refreshTextColorCache(")
        val force = paint.indexOf("forceNativeDrawables(")
        assertTrue("两处都要在", sample >= 0 && force >= 0)
        assertTrue("采样要在写死色值之前", sample < force)
    }

    /** 冷启动闸门刚打开时：无注入态不许误清 mainHandler，且必须补报一次宿主接线。 */
    @Test
    fun supportChangeGuardsColdStartWithdrawalAndReReportsWiring() {
        val bind = src.substringAfter("private fun bindSupport(")
            .substringBefore("private fun withdrawAdaptive()")
        assertTrue("冷启动空状态不能直接 withdrawAdaptive 清掉延迟回调",
            bind.contains("if (hadAdaptiveState) withdrawAdaptive()"))
        assertTrue("闸门打开后必须补报宿主接线",
            bind.contains("SystemEnhancementGate.isEnabled(reportCtx)") &&
                bind.contains("reportHostWiringToService(reportCtx)"))
    }

    /** 服务重绑回调必须独立于 UI mainHandler，防止 withdrawAdaptive 静默取消重绑。 */
    @Test
    fun serviceRebindSurvivesAdaptiveWithdrawal() {
        val schedule = src.substringAfter("private fun scheduleRebind(")
            .substringBefore("private fun newConnection()")
        assertTrue("scheduleRebind 必须走 serviceResultHandler",
            schedule.contains("serviceResultHandler.postDelayed(task") &&
                !schedule.contains("mainHandler.postDelayed("))
        val pause = src.substringAfter("internal fun pausePageForActivity(")
            .substringBefore("fun releasePageForActivity(")
        assertTrue("pausePageForActivity 必须显式取消 pendingRebind",
            pause.contains("pendingRebind?.let(serviceResultHandler::removeCallbacks)"))
        val release = src.substringAfter("private fun releasePage()")
            .substringBefore("private fun ensureService(")
        assertTrue("releasePage 必须显式取消 pendingRebind",
            release.contains("pendingRebind?.let(serviceResultHandler::removeCallbacks)"))
    }
}
