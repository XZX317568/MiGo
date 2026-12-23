package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.BuildConfig
import java.io.File

/**
 * 融合设备中心那排噪声按钮的**形态守卫**（2026-10-19 用户口径）：
 * 「把里面的关闭模式替换成自适应，自适应放在中间，降噪放在右边，那个快捷设置删掉」。
 *
 * 钉住三件事，防止以后又"顺手加回去"：
 *  1. 只保留 **通透 / 自适应 / 降噪** 三个格（不再有"关闭"这一格）；
 *  2. 三格的点击由我们接管（宿主自己的门禁在进入 setNoiseCancelling 之前就死了）；
 *  3. **不再**往卡片里插「HyperPods 快捷设置」入口行。
 */
class CirculateEntryStyleTest {

    @Test
    fun `adaptive icon follows the host colour convention`() {
        // 宿主规则（实测）：未选中纯白 #ffffffff，选中蓝 #ff3482ff。
        val off = resource("res/drawable/hp_hub_adaptive_off.xml")
        val on = resource("res/drawable/hp_hub_adaptive_on.xml")
        if (BuildConfig.PUBLIC_ARTWORK) {
            assertTrue(off.contains("@drawable/hp_public_adaptive"))
            assertTrue(on.contains("@drawable/hp_public_adaptive"))
            val injector = source("xposed/CirculateInjector.kt")
            assertTrue("公共几何图标按宿主深浅色与选中态着色", injector.contains("loadHubAdaptiveIcon(moduleContext, night = NightMode.isNight(context))"))
            val icon = injector.substringAfter("internal fun loadHubAdaptiveIcon(")
            assertTrue(icon.contains("BuildConfig.PUBLIC_ARTWORK"))
            assertTrue(icon.contains("android.R.attr.state_selected"))
            assertTrue(icon.contains("HUB_ADAPTIVE_SELECTED_COLOR, hubAdaptiveUnselectedColor(night)"))
            assertFalse(off.contains("android:pathData"))
            assertFalse(on.contains("android:pathData"))
        } else {
            assertTrue("未选中必须是纯白", off.contains("#ffffffff"))
            assertFalse("未选中不能还是蓝色", off.contains("#ff3482ff"))
            assertTrue("选中必须是宿主同一个蓝", on.contains("#ff3482ff"))
            assertFalse("选中不能是白色", on.contains("#ffffffff"))
        }
        assertTrue(
            "选择器按 state_selected 切换（与宿主一致）",
            resource("res/drawable/hp_hub_adaptive_selector.xml").contains("state_selected")
        )
        assertTrue("深色未选中保持纯白", hubAdaptiveUnselectedColor(night = true) == 0xffffffff.toInt())
        assertTrue("浅色未选中切暗灰避免白底隐身", hubAdaptiveUnselectedColor(night = false) == 0x99000000.toInt())
    }

    @Test
    fun `the volume row is entirely the host's business`() {
        val text = source("xposed/CirculateInjector.kt")
        // 2026-10-19：给喇叭图标补分档的实验被用户否掉了 —— 宿主那张白色填充会把图标盖住，
        // 观感反而更差。这里钉住"这一行我们不碰"，别再顺手加回去。
        assertFalse("不得接管音量行", text.contains("wireVolumeRow"))
        assertFalse("不得碰宿主的音量图标资源", text.contains("miplay_detail_volume"))
        assertFalse("不得接管触摸", text.contains("setOnTouchListener"))
        assertFalse("不得常驻轮询音量", text.contains("VOLUME_TICK_MS"))
    }

    @Test
    fun `the card mirrors modes switched somewhere else`() {
        val text = source("xposed/CirculateInjector.kt")
        // 用户 2026-10-19：在设置页/App 里切了模式，卡片高亮不跟。
        // 宿主不会自己刷新（它的通道被我们接管），所以要主动问控制服务再镜像回去。
        val mirror = text.substringAfter("private fun mirrorOnce(root: View)")
            .substringBefore("private fun showPendingMode(")
        assertTrue("只镜像该卡片原会话的原子模式快照",
            mirror.contains("val support = ownedRoots[root] ?: return") &&
                mirror.contains("val snapshot = DeviceSupport.snapshot(api, support)"))
        assertTrue("读取后仍须属于原绑定和接管代次",
            mirror.contains("control !== api || ownershipEpochs[root] != epoch"))
        assertTrue("产品图复用本次已接受的身份验证",
            mirror.contains("NativeDeviceArt.hub(root, api, verified = support)"))
        assertTrue("共享操作状态也必须来自同一快照",
            mirror.contains("feedback.observe(snapshot, android.os.SystemClock.uptimeMillis())"))
        assertTrue("优先跟随当前共享操作，旧服务才读取快照模式",
            mirror.contains("val mode = if (shared != null) shared.mode ?: -1 else snapshot?.intValues?.get(\"noise_mode\") ?: -1"))
        assertFalse("不能读取未绑定卡片身份的全局模式", text.contains("api.noiseMode"))
        assertTrue("要按推送可用性周期性镜像", text.contains("HubMirrorPolicy.pollIntervalMs(pushRegistered)"))
        // The owned observer now closes its timer and visibility listeners together.
        assertTrue("卡片撤回时要关闭观察器", text.contains("mirrorPollers.remove(root)?.close()"))
        val lifecycle = text.substringAfter("private class ModeMirror(").substringBefore("private fun mirrorOnce(")
        assertTrue("关闭必须取消定时任务", lifecycle.contains("handler.removeCallbacks(this)"))
        assertTrue("关闭必须解除可见性监听", lifecycle.contains("visibility.clear()"))
        assertTrue("失去原会话接管权也必须停", text.contains("view == null || !view.isAttachedToWindow || !owns(view)"))
        assertTrue("点完不要立刻被回拉", text.contains("MIRROR_TAP_GRACE_MS"))
        assertTrue(
            "首帧就要定死高亮（否则会先自适应再跳一下）",
            text.contains("initialMode(root, admission.snapshot)") && text.contains("lastKnownMode")
        )
        val admission = text.substringAfter("private fun readAdmission(").substringBefore("private fun owns(")
        assertTrue("准入仍验证当前物理会话", admission.contains("DeviceSupport.snapshot(api, support)"))
        val initial = text.substringAfter("private fun initialMode(").substringBefore("private var modeTapGeneration")
        assertFalse("首帧不得再次查询服务", initial.contains("DeviceSupport.snapshot("))
    }

    private fun resource(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = if (BuildConfig.PUBLIC_ARTWORK)
                File(dir, "build/generated/publicArtwork/$path") else File(dir, "src/main/$path")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("resource not found: $path")
    }

    private fun source(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/$path")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("Android source not found: $path")
    }

    @Test
    fun `the off cell is replaced by adaptive in the middle`() {
        val text = source("xposed/CirculateInjector.kt")
        assertTrue("必须把中格改名为自适应", text.contains("LABEL_ADAPTIVE = \"自适应\""))
        assertTrue("必须把原关闭格改名为降噪", text.contains("LABEL_OFF = \"关闭\""))
        assertTrue("改名逻辑必须在", text.contains("restyleCells("))
        assertTrue("改完要能接管点击", text.contains("setOnClickListener"))
        assertTrue("高亮仍由宿主画，我们只镜像状态位", text.contains("isSelected = selected"))
    }

    @Test
    fun `adaptive cell uses our icon and the anc cell uses the host's own anchor icon`() {
        val text = source("xposed/CirculateInjector.kt")
        assertTrue("中格必须换成我们自己的自适应图标", text.contains("hp_hub_adaptive_selector"))
        assertTrue(
            "右格必须换回宿主自己的降噪图标（别自己画）",
            text.contains("headset_noise_cancel_selector")
        )
        assertTrue(
            "宿主刷新会重设图标，必须在 setToolIcon 之后再改回来",
            text.contains("override fun afterHookedMethod(param: MethodHookParam)") &&
                text.contains("applyCellIcon(ctx, label, cell)")
        )
    }

    @Test
    fun `the quick-settings entry row is gone`() {
        val text = source("xposed/CirculateInjector.kt")
        assertFalse("不得再插「HyperPods 快捷设置」那一行", text.contains("qs_entry"))
        assertFalse("不得再有插行逻辑", text.contains("addView(row"))
        assertFalse("不得再引用面板 Activity", text.contains("QuickSettingsActivity"))
    }

    /**
     * 2026-10-24 用户："设备卡片之前我记得有模式切换按钮啊" —— 不是记错。
     * 宿主 18.2.2.1 这一版不再画「噪声控制」，我们的接管因此整段 miss。
     * 现在要能用宿主自己的格子补回这三格，并且宿主恢复时自动让位。
     */
    @Test
    fun `the row is rebuilt with the host's own cells when the host omits it`() {
        val text = source("xposed/CirculateInjector.kt")
        assertTrue("宿主不画时要补一行", text.contains("ensureFallbackSection"))
        assertTrue(
            "补的行必须用宿主自己的格子（不要自绘按钮）",
            text.contains("newHostCell") && text.contains("CELL_CLASS")
        )
        assertTrue("要插在「更多设置」上方", text.contains("MORE_SETTINGS"))
        assertTrue("宿主自己画出来时要摘掉我们那行", text.contains("removeFallbackSection"))
        assertTrue("按标记去重，避免每次布局都叠一行", text.contains("TAG_FALLBACK_SECTION"))
        assertTrue("三格顺序固定为 通透 / 自适应 / 降噪", text.contains("listOf(LABEL_TRANSPARENCY, LABEL_ADAPTIVE, LABEL_ANC)"))
        assertTrue(
            "格子构造要依次尝试 Context / AttributeSet / defStyle",
            text.contains("AttributeSet::class.java") && text.contains("Int::class.javaPrimitiveType")
        )
    }

    @Test
    fun `the status-bar card window is still reached through WindowManager addView`() {
        val text = source("xposed/CirculateInjector.kt")
        assertTrue(
            "卡片是 MLCard 窗口（Service addView，无 Activity），必须单独挂",
            text.contains("WindowManagerImpl")
        )
        assertTrue("挂不上要留 miss 日志，不许静默", text.contains("hook=miss WindowManagerImpl.addView"))
        assertFalse("不得挂类加载路径", text.contains("loadClass"))
    }
}
