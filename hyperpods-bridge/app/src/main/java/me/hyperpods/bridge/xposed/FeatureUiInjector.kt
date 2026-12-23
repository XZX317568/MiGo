package me.hyperpods.bridge.xposed

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.service.HostWiringHealth
import me.hyperpods.bridge.protocol.FeatureCatalog

import me.hyperpods.bridge.xposed.NativePreferenceAccess.findContext
import me.hyperpods.bridge.xposed.NativeFeatureLog.log

/**
 * HyperOS AirPods 系统页增强：
 *  - 佩戴检测 → AACP
 *  - 对话感知 / 自适应音量 / **控制与手势** → 功能设置 switchConfig
 *  - 控制与手势 UI 对齐 iOS 参考图，支持深浅色
 */
object FeatureUiInjector {

    /**
     * 构建标记 —— 每次改动代码时同步改这里。
     *
     * 为什么需要：`adb install` 之后 LSPosed 可能仍在跑**缓存里的旧 dex**（实测过两次），
     * 必须 force-stop「设置」两次才会换成新 dex。而当某次改动本身没新增日志行时，
     * 就无法判断当前跑的到底是哪一版。把它打进每轮注入必出的那行日志里，
     * 装完机只要 `logcat | grep build=` 就能确认新 dex 是否真的加载了。
     *
     * 历史逐构建记录见 CHANGELOG.md。
     */
    internal const val BUILD_MARK = "20261223-slimopt1"

    private const val WEAR_CTRL = HostAnchors.WEAR_CTRL
    private const val AIRPODS_FRAGMENT = HostAnchors.AIRPODS_FRAGMENT
    private val pageSession = NativeFeaturePageSession(::installNavigationHooks)

    fun releasePage() = pageSession.releasePage()
    fun refreshListeningPresentation() = pageSession.refreshListeningPresentation()

    private fun installNavigationHooks(activity: android.app.Activity) {
        for (name in listOf("onBackPressed", "onOptionsItemSelected", "onSupportNavigateUp", "onNavigateUp")) {
            activity.javaClass.methods.filter { it.name == name }.forEach { method ->
                HookRegistration.hookMethod("FeatureUiInjector.navigation", method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val owner = pageSession.activeFragment?.let {
                            runCatching { XposedHelpers.callMethod(it, "getActivity") }.getOrNull()
                        }
                        if (param.thisObject !== owner) return
                        if (name == "onOptionsItemSelected" &&
                            (param.args.firstOrNull() as? android.view.MenuItem)?.itemId != android.R.id.home) return
                        if (pageSession.nativeNavigator?.back() == true) {
                            param.result = if (method.returnType == Boolean::class.javaPrimitiveType) true else null
                        }
                    }
                })
            }
        }
    }
    /** 实际接上的钩子数：插件类改名时"installed"日志会照旧出现，靠这两个值说实话。 */
    @Volatile private var wearHooks = 0
    @Volatile private var fragmentWired = false

    /** 页面注入是否真的跑成功过（OI-K167 的「自愈」判据，比 fragment 钩子更贴近用户可见效果）。 */
    @Volatile private var pageInjected = false

    /** SettingsInjector 成功把我们的行注入宿主页面后调用。 */
    internal fun notePageInjected() { pageInjected = true }

    /** OI-K167：页面注入链是否真的接上（fragment 钩子，或页面注入已成功）。 */
    internal fun hostWiringOk(): Boolean = HostWiringHealth.wired(fragmentWired, pageInjected)

    /** OI-K167：诊断摘要（App 不直接展示原文，仅便于日志/排查对得上）。 */
    internal fun hostWiringDetail(): String =
        "fragment=$fragmentWired wearHooks=$wearHooks build=$BUILD_MARK"
    fun installWithClassLoader(packageName: String, classLoader: ClassLoader) {
        if (packageName != "com.android.settings") return
        tryHook(classLoader)
        try {
            HookRegistration.findAndHookMethod("FeatureUiInjector",
                ClassLoader::class.java, "loadClass", String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val name = param.args[0] as? String ?: return
                        if (name == WEAR_CTRL || name == AIRPODS_FRAGMENT) {
                            val loaded = param.result as? Class<*> ?: return
                            tryHook(loaded.classLoader ?: classLoader)
                        }
                    }
                }
            )
        } catch (_: Throwable) {
        }
        // 这行无条件打「installed」是必要的（它证明跑的是哪个 dex），但必须带上**实际接线数**：
        // 类名失配时它同样是 installed，只有后面的 wearHooks/fragment 能说清"装上了但没接上"。
        log("FeatureUiInjector installed (features + controls/gestures) build=$BUILD_MARK " +
            "wearHooks=$wearHooks fragment=$fragmentWired")
    }

    private fun tryHook(cl: ClassLoader) {
        // 整体兜底：下面拿 clazz.declaredMethods / .methods 时，若方法签名里引用的类
        // 不在当前 classloader 上会抛 NoClassDefFoundError（Error，外层只接住了
        // findClass 的失败），这属于"装模块"阶段，一次抛出就可能带崩设置进程。
        try {
            wearHooks = hookWearDetection(cl)
            fragmentWired = hookFragment(cl)
            log("injection wired: wearHooks=$wearHooks fragment=$fragmentWired")
        } catch (t: Throwable) {
            log("tryHook fail: ${t.javaClass.simpleName} ${t.message}")
        }
    }

    /** 系统「佩戴检测」→ HyperPods AACP。@return 实际挂上的钩子数（0 = 没接上）。 */
    private fun hookWearDetection(cl: ClassLoader): Int {
        val clazz = try {
            XposedHelpers.findClass(WEAR_CTRL, cl)
        } catch (t: Throwable) {
            // 原先静默 return：插件类改名 / LSPosed 给了旧 dex 时，模块零注入零 hook，
            // 而日志里只有一行「installed」看起来一切正常 —— 用户只觉得"模块没用"。
            log("class not found: $WEAR_CTRL (${t.javaClass.simpleName}) — 佩戴检测同步不可用")
            return 0
        }
        log("hooking WearDetectionController")
        var hooked = 0

        for (method in clazz.declaredMethods) {
            val n = method.name
            val pts = method.parameterTypes
            val isPrefChange =
                (n.contains("addPreference") && n.contains("lambda") && pts.size == 2) ||
                    (pts.size == 2 &&
                        pts[0].name.contains("Preference") &&
                        method.returnType == Boolean::class.javaPrimitiveType)
            if (isPrefChange) {
                try {
                    HookRegistration.hookMethod("FeatureUiInjector", method, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!pageSession.owns(param.thisObject)) return
                            val enabled = coerceBool(param.args.getOrNull(1)) ?: return
                            // 先拿 context 再打「已下发」：原来顺序反了，取不到 context 时
                            // 日志已经宣称下发成功，而原生开关其实静默失效。
                            val ctx = findContext(param.thisObject) ?: run {
                                log("佩戴检测 → $enabled 但拿不到 context，未下发")
                                return
                            }
                            log("佩戴检测 → $enabled")
                            pageSession.applyFeature(ctx, Feature.EAR_DETECTION, enabled)
                        }
                    })
                    log("hooked wear pref ${method.name}")
                    hooked++
                } catch (t: Throwable) {
                    log("wear pref hook fail: $t")
                }
            }
            // State-context setters also run during page initialization. Only the
            // preference-change listener above represents a user changing this setting.
        }
        if (hooked == 0) {
            log("wear pref 0 hooks — 原生「佩戴检测」开关不会同步到耳机（lambda 签名变了？）")
        }
        return hooked
    }

    private fun coerceBool(v: Any?): Boolean? = when (v) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> v.equals("true", true) || v == "1" || v == "01"
        else -> null
    }

    private fun hookFragment(cl: ClassLoader): Boolean {
        val clazz = try {
            XposedHelpers.findClass(AIRPODS_FRAGMENT, cl)
        } catch (t: Throwable) {
            log("class not found: $AIRPODS_FRAGMENT (${t.javaClass.simpleName}) — 页面注入不可用")
            return false
        }
        clazz.methods.firstOrNull { it.name == "onSaveInstanceState" && it.parameterTypes.size == 1 }?.let { method ->
            HookRegistration.hookMethod("FeatureUiInjector.navigationSave", method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (pageSession.activeFragment === param.thisObject) {
                        (param.args[0] as? android.os.Bundle)?.putBundle("hyperpods_navigation", pageSession.nativeNavigator?.save())
                    }
                }
            })
        }
        clazz.methods.filter { it.name in setOf("onContentInsetChanged", "onConfigurationChanged") &&
            it.parameterTypes.size == 1 }.forEach { method ->
            HookRegistration.hookMethod("FeatureUiInjector.geometry", method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (pageSession.activeFragment === param.thisObject) pageSession.nativeNavigator?.onHostGeometryChanged()
                }
            })
        }
        // 宿主 onResume/refreshProfiles 仍要找主页的原生行；当前展示查找子页不等于那些行不存在。
        // 只补宿主未命中的查找，避免它创建重复音频开关并破坏 MIUIX 卡片分组。
        // 20261031-listwash4：只搜 screen，不递归调用 fragment.findPreference。
        clazz.methods.filter { it.name == "findPreference" && it.parameterTypes.size == 1 &&
            it.parameterTypes[0] == CharSequence::class.java }.forEach { method ->
            HookRegistration.hookMethod("FeatureUiInjector.navigationLookup", method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.thisObject !== pageSession.activeFragment || param.hasThrowable() || param.result != null) return
                    runCatching { pageSession.nativeNavigator?.find(param.args[0] as? CharSequence) }.getOrNull()?.let {
                        param.result = it
                    }
                }
            })
        }
        clazz.methods.firstOrNull { it.name == "onPause" && it.parameterTypes.isEmpty() }?.let { method ->
            HookRegistration.hookMethod("FeatureUiInjector.pauseFind", method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (pageSession.activeFragment === param.thisObject) {
                        pageSession.pause()
                    }
                }
            })
        }
        // onDestroyView is often inherited rather than declared on the plugin fragment.
        clazz.methods.firstOrNull { it.name == "onDestroyView" && it.parameterTypes.isEmpty() }?.let { method ->
            try {
                HookRegistration.hookMethod("FeatureUiInjector.destroyView", method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (pageSession.activeFragment !== param.thisObject) return
                        val activity = runCatching {
                            XposedHelpers.callMethod(param.thisObject, "getActivity") as? android.app.Activity
                        }.getOrNull()
                        releasePage()
                        SettingsInjector.releasePageForActivity(activity)
                    }
                })
            } catch (t: Throwable) {
                log("fragment destroy hook failed: $t")
            }
        }
        var hookedTotal = 0
        for (m in listOf("onResume", "onViewCreated", "onCreatePreferences")) {
            var hooked = 0
            try {
                // Xposed 的 findAndHookMethod 只查 **declared** 方法，继承来的入口根本不查 ——
                // 同文件上面 onPause 那两处早就改成遍历 clazz.methods 了（那里注释写着
                // onDestroyView 就是被继承的）。三个入口若在插件侧被继承，整页零注入，
                // 而原先是空 catch，日志里连一行失败都没有。
                for (method in clazz.methods) {
                    if (method.name != m) continue
                    HookRegistration.hookMethod("FeatureUiInjector", method, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val savedState = when (m) {
                                "onViewCreated" -> param.args.getOrNull(1) as? android.os.Bundle
                                "onCreatePreferences" -> param.args.getOrNull(0) as? android.os.Bundle
                                else -> null
                            }
                            savedState?.getBundle("hyperpods_navigation")?.let {
                                pageSession.restoreNavigation(param.thisObject, it)
                            }
                            pageSession.onFragmentUi(param.thisObject)
                        }
                    })
                    hooked++
                }
            } catch (t: Throwable) {
                log("fragment.$m hook failed: ${t.javaClass.simpleName} ${t.message}")
            }
            if (hooked == 0) {
                log("fragment.$m NOT hooked (inherited or renamed?) — this entry will not inject")
            } else {
                hookedTotal += hooked
                log("hooked fragment.$m x$hooked")
            }
        }
        // OI-K167 复核 M3：类解析成功 ≠ 真的钩上。零钩住必须返回 false，否则会假绿。
        return hookedTotal > 0
    }

    internal fun applyFeatureAccepted(code: Int): Boolean = code == AirPodsResult.OK

    /** 还原要两步都成功。关掉自定义失败时，不能再拿后面把频段写成 50 的成功码冒充整次还原。 */
    internal fun eqResetCode(turnOff: Int, flatten: Int): Int =
        if (turnOff != AirPodsResult.OK) turnOff else flatten
}

internal val NAMED_CAPABILITY_UI: Map<String, String> = listOf(
    "adaptive_volume", "conversation", "adaptive_strength", "in_case_tone", "mic_mode",
    "press_hold_left", "press_hold_right", "stem_single", "stem_double", "stem_triple"
).associateWith { FeatureCatalog.requirements.getValue(it).name }

internal data class BoolToggleUi(
    val id: String,
    val title: String,
    val summary: String,
    val inverted: Boolean = false
) {
    val capability: String? = FeatureCatalog.capabilityOf(id)?.name
    fun checkedValue(deviceValue: Boolean): Boolean = if (inverted) !deviceValue else deviceValue
    fun deviceValue(checked: Boolean): Boolean = if (inverted) !checked else checked
}

/**
 * 落位（分区 + 分区内顺序）不在这里，统一在 [ROW_LAYOUT] ——
 * 以前这张表用 `audio: Boolean` 二选一决定进「音频」还是「控制」，
 * 于是 13 个开关里 10 个全挤在「控制」一张卡上。
 * 2026-10-11：独立的「音频」段已并入「音频与路径」（[SEC_TONE]），这张表只留文案。
 */
internal val BOOL_TOGGLE_UI: List<BoolToggleUi> = listOf(
    // LISTENING_MODE: the first two generations have no ANC at all (capabilities = emptySet),
    // so 「一只 AirPod 入耳时使用降噪」 must not be offered on them.
    // 2026-10-11：名字与副标题都照官方截图逐字抄（docs/apple-ref/ipad-09-a11y-top.jpg 无障碍页：
    // 「一只 AirPod 入耳时使用降噪」/「允许仅一只 AirPod 在耳中时，进入降噪模式。」）。
    // 此前叫「单耳降噪」且被放在「噪声控制」段 —— 这一版两条都改对，仓库里挂了很久的 OI-H18 随之关闭。
    BoolToggleUi(
        "one_bud_anc", "row_one_bud_anc",
        "row_one_bud_anc_sub"
    ),
    // 官方叫「对话增强」（support.apple.com/zh-cn/102663）
    BoolToggleUi("hearing_assist", "row_hearing_assist", "row_hearing_assist_sub"),
    BoolToggleUi("volume_swipe", "row_volume_swipe", "row_volume_swipe_sub"),
    BoolToggleUi("software_mute", "row_software_mute", "row_software_mute_sub"),
    BoolToggleUi("sleep_detection", "row_sleep_detection", "row_sleep_detection_sub"),
    BoolToggleUi("auto_answer", "row_auto_answer", "row_auto_answer_sub"),
    BoolToggleUi("siri_multitone", "row_siri_multitone", "row_siri_multitone_sub"),
    BoolToggleUi("hrm", "row_hrm", "native_experimental_hrm_detail"),
    // 2026-10-23（OI-H2）：副标题与 App 的 row_ppe_sub 逐字一致。此前注入侧写「限制高音量时长，保护听力」、
    // App 侧写「限制媒体播放的最高音量」—— 同一个开关在两个界面说两件不同的事。
    // 取 App 那句：它更接近 PPE（0x37）的真实语义（限制**媒体播放**音量上限，不是 ATT 的「降低环境高音量」）。
    BoolToggleUi("ppe", "row_ppe", "row_ppe_sub"),
    BoolToggleUi(
        "dynamic_end_of_charge", "row_optimized_charging",
        // 2026-10-23（OI-H2）：与 App 的 row_optimized_charging_sub 逐字一致。
        // 此前注入侧多一句「（苹果默认开启）」—— 那是给我们自己看的实现注记，不该出现在用户界面上。
        "row_optimized_charging_sub"
    ),
    // 2026-10-15 nativeui30：按真实用途归类 —— 协议 0x2F HPS Gain Swipe 是「轻扫耳机柄调节环境声
    // 放大」，属助听那一套，不是控制手势；标题与副标题与 App 的 row_hps_gain_swipe 逐字一致
    // （CrossSurfaceCopyTest 按 "row_" + id 找到对），并补上一直缺的 HEARING_AID 门控。
    BoolToggleUi(
        "hps_gain_swipe", "row_hps_gain_swipe",
        "row_hps_gain_swipe_sub"
    ),

    BoolToggleUi("system_siri_message", "row_system_siri_message", "row_system_siri_message_sub")
)

/**
 * Wording for the value-list settings (ids of ChoiceFeature).
 *
 * 选项文案一律照官方截图逐字抄：
 *   · 按下速度        → 默认 / 较慢 / 最慢（ipad-10-a11y-bottom.jpg）
 *   · 按住时长        → 默认 / 较短 / 最短（同上）
 *   · 轻扫等待时间    → 默认 / 较长 / 最长（ipad-09-a11y-top.jpg 的「音量控制」段）
 */
internal data class ChoiceUi(
    val id: String,
    val title: String
) {
    val options: List<String> = FeatureCatalog.genericChoices.getValue(id)
    val capability: String? = FeatureCatalog.capabilityOf(id)?.name
}

internal val CHOICE_UI: List<ChoiceUi> = listOf(
    ChoiceUi("volume_swipe_interval", "row_volume_swipe_interval"),
    ChoiceUi("double_click_interval", "row_double_click_interval"),
    // 2026-10-11：官方是 默认/较短/最短（此前误写成默认/较慢/最慢）
    ChoiceUi("click_hold_interval", "row_click_hold_interval"),
)

/** Hearing Aid (0x2C) is filtered by this capability even though it is not in either table. */
internal val KEY_HEARING_AID_CAPABILITY = FeatureCatalog.requirements.getValue("hearing_aid").name

/**
 * Every capability name the settings screen filters on.
 *
 * Values come from the typed shared catalog; strings are used only at the remote capability
 * boundary. `AirPodsModelTest` pins the names this screen actually consumes.
 *
 * Declared after both tables on purpose: top-level properties initialise in order.
 */
internal val UI_CAPABILITY_NAMES: Set<String> =
    (BOOL_TOGGLE_UI.mapNotNull { it.capability } +
        CHOICE_UI.mapNotNull { it.capability } +
        KEY_HEARING_AID_CAPABILITY).toSet()


// ── 布局表（文件级声明）──────────────────────────────────────────────────────
// 这些表必须放在**对象外面**：`FeatureUiInjector` 是 object，静态初始化会创建 Handler/Looper，
// 单元测试（JVM + android.jar 存根）一读对象成员就 ExceptionInInitializerError。
// 与 UI_CAPABILITY_NAMES 同一套路：数据表留在顶层，测试才验得动。

    internal const val KEY_HEAD_GESTURES = "hyperpods_head_gestures"

    internal const val KEY_CONVERSATION = "hyperpods_conversation"
    internal const val KEY_ADAPTIVE_VOLUME = "hyperpods_adaptive_volume"
    internal const val KEY_CONTROLS_GESTURES = "hyperpods_controls_gestures"
    internal const val KEY_MULTI_DEVICE = "hyperpods_multi_device"
    internal const val KEY_AUTO_CONNECT = "hyperpods_auto_connect"
    internal const val KEY_TAKEOVER = "hyperpods_takeover"
    internal const val KEY_RENAME = "hyperpods_rename"
    internal const val KEY_FIND = "hyperpods_find"
    internal const val KEY_FIND_CASE = "hyperpods_find_case"
    internal const val KEY_MIC = "hyperpods_mic_mode"
    internal const val LOCAL_LID_POPUP_ID = "lid_popup_enabled"
    internal const val KEY_LID_POPUP = "hyperpods_toggle_lid_popup_enabled"
    internal const val LOCAL_LID_ISLAND_ID = "lid_island_enabled"
    internal const val KEY_LID_ISLAND = "hyperpods_toggle_lid_island_enabled"
    internal const val LOCAL_CASE_ALERT_ID = "case_low_battery_alert"
    internal const val KEY_CASE_ALERT = "hyperpods_toggle_case_low_battery_alert"
    /**
     * 自动人耳检测（AIDL `isEarDetectionEnabled` / `setEarDetectionEnabled`，走 [Feature.EAR_DETECTION]）。
     * 2026-10-11 补建：官方 108764 把它列在「音频与路径」页，注入页此前一直没有这一行（只有原生
     * 佩戴检测那条 hook 在替它转协议）。
     */
    internal const val KEY_EAR_DETECTION = "hyperpods_ear_detection"
    internal const val KEY_IN_CASE_TONE = "hyperpods_in_case_tone"
    internal const val KEY_CHIME_VOLUME = "hyperpods_chime_volume"
    internal const val KEY_HEARING_AID_UI = "hyperpods_hearing_aid"
    internal const val KEY_HOLD_RIGHT = "hyperpods_hold_right"
    internal const val KEY_HOLD_MODES = "hyperpods_hold_modes"
    internal const val KEY_STEM_ACTIONS = "hyperpods_stem_actions"
    internal const val KEY_EQUALIZER = "hyperpods_equalizer"

    // 「关于」卡片：Apple 页底的只读信息行
    internal const val KEY_ABOUT_NAME = "hyperpods_about_name"
    internal const val KEY_ABOUT_MODEL = "hyperpods_about_model"
    internal const val KEY_ABOUT_FIRMWARE = "hyperpods_about_firmware"
    internal const val KEY_ABOUT_SERIAL = "hyperpods_about_serial"

    // ── Apple 式分区（分区标题按 Apple 官方「AirPods 设置」页的叫法）──────────────
    // 分区 key：老的四张卡沿用原 key（升级后仍是同一张卡，不会变成两张）
    internal const val KEY_GRP_DEVICE = "hyperpods_grp_device"
    internal const val KEY_GRP_AUDIO = "hyperpods_grp_audio"
    internal const val KEY_GRP_CONTROL = "hyperpods_grp_control"
    internal const val KEY_GRP_FIND = "hyperpods_grp_find"
    internal const val KEY_GRP_CONNECT = "hyperpods_grp_connect"
    internal const val KEY_GRP_LISTEN = "hyperpods_grp_listen"
    internal const val KEY_GRP_TONE = "hyperpods_grp_tone"
    internal const val KEY_GRP_CALL = "hyperpods_grp_call"
    internal const val KEY_GRP_ADV = "hyperpods_grp_adv"
    // 2026-10-04 按 Apple 布局新拆的两张卡（听力健康 / 关于）
    internal const val KEY_GRP_A11Y = "hyperpods_grp_a11y"
    internal const val KEY_GRP_ABOUT = "hyperpods_grp_about"
    // 2026-10-19 layout2：「音量控制」从「音频与路径」里拆成同页的第二张卡（页内小标题）
    internal const val KEY_GRP_TONEVOL = "hyperpods_grp_tonevol"
    // 2026-10-29 a11ycards1：「听力健康」从「无障碍」卡里拆成同页的第二张卡（页内小标题）。
    // 新 key、不复用任何旧 key：升级时三行由 ROW_LAYOUT 的搬迁循环从 a11y 卡搬过来。
    internal const val KEY_GRP_HEARING = "hyperpods_grp_hearing"
    // 2026-10-10 按 Apple「无障碍」页新增的分区

    internal const val SEC_AUTOPLAY = "autoplay"
    internal const val SEC_STEM = "stem"
    internal const val SEC_ASSISTANT = "assistant"
    internal const val SEC_CASE = "case"
    internal const val SEC_PRESENTATION = "presentation"
    internal const val SEC_HEALTH = "health"
    internal const val SEC_DEVICE = "device"
    /**
     * **已废弃的分区**（2026-10-11）：个性化音量 / 对话感知 / 均衡器已并进「音频与路径」（[SEC_TONE]）。
     * 常量留着有两个用途：`groupKeyOf` 的穷尽性（测试按 `GROUP_TITLES` 逐个验），
     * 以及升级时把老用户页面上那张**空的「音频」卡**摘掉（[dropLegacyEmptyGroup]）。**不在 [GROUP_TITLES] 里**。
     */
    internal const val SEC_AUDIO = "audio"
    internal const val SEC_LISTEN = "listen"
    internal const val SEC_CONTROL = "control"
    /** 提到 internal 只是为了单测能按符号引用（同 groupKeyOf）—— 官方文案对齐需要它。 */
    internal const val SEC_TONE = "tone"
    /**
     * 「音量控制」—— 手势音量轻扫与等待时间，在「控制与手势」页独立成卡。
     * （见 [PAGE_CONTENTS]），不是主页上的独立入口。
     *
     * 依据：Apple 官方把「轻扫控制音量 + 等待时间」放在一个独立分组里（ipad-10 无障碍页底部
     * 那组「音量控制」就是这个分组的样式）。原先这两行混在 9 行卡末尾，看不出它们是"手势音量"一类。
     */
    internal const val SEC_TONE_VOL = "tonevol"
    /** 无障碍（Apple「无障碍」页 ipad-09/10：按下速度 / 按住时长 / 一只 AirPod 入耳时使用降噪 / 提示声音量）。 */
    internal const val SEC_A11Y = "a11y"
    /**
     * 「听力健康」—— 2026-10-29 a11ycards1 从 [SEC_A11Y] 拆出来，**仍是「无障碍」页里的第二张卡**
     * （见 [PAGE_CONTENTS]），不是主页上的独立入口（用户 2026-10-15 口径：听力健康收进无障碍，不再单独成页）。
     *
     * 依据：Apple 自己把助听与听力保护归在「听力健康」这一组（apple-hearing-health.png）。
     * 原先这三行接在按键与提示后面，8 行一张卡读不出"这几行是听力一类"。
     */
    internal const val SEC_HEARING = "hearing"
    internal const val SEC_CALL = "call"
    internal const val SEC_CONNECT = "connect"
    internal const val SEC_FIND = "find"
    internal const val SEC_ADV = "adv"
    internal const val SEC_ABOUT = "about"

    /**
     * 分区标题与**显示顺序** —— 2026-10-11 起**逐段照 Apple 官方 iPad 截图**排
     * （docs/apple-ref/ipad-01…10；用户要求"内容与顺序照 Apple 官方，样式保持澎湃原生"）：
     *
     *   官方主页（ipad-01/02）自上而下：
     *     名称 → 聆听模式（=我们的「噪声控制」）→ 音量 → ［音频与路径 › / 控制与手势 › / 无障碍 ›］
     *     → ［电池 › / 查找 ›］→ 听力健康 → 关于 → 贴合度 / 保障 / Beta / 断开 / 忽略（**跑不通，一律不建**）
     *
     *   2026-10-19 layout2（用户口径「收纳进去的功能排布不够优雅美观」）做了两处收敛：
     *   · **「更多设置」整张卡取消** —— 它只装得下「通话 / 连接」两行，自己却占一张 1 行卡，
     *     而这两段又是最常调的自有功能；现在它们各占主页目录里的**一行**（1 层可达）。
     *   · 「音量控制」从「音频与路径」段落里拆出成 [SEC_TONE_VOL]（同页第二张卡，带小标题）。
     *   2026-10-29 a11ycards1 同理：「听力健康」三行从「无障碍」拆出成 [SEC_HEARING]（同页第二张卡）。
     *   顺序仍是 `grpBase + index`；页面装配见 [PAGE_CONTENTS]。
     *
     *   2026-11-17：音频页收回麦克风与充电盒声音，电池页只留充电与低电量提醒，
     *   开盖弹窗和超级岛归系统显示。心率保留在实验页，依据写在 [SECTION_APPLE_SOURCE]。
     *
     * title = null 表示"只要一张卡片、不显示标题"（设备名那张）。
     */
    internal val GROUP_TITLES: LinkedHashMap<String, String?> = linkedMapOf(
        SEC_DEVICE to null,
        SEC_LISTEN to "sec_listening_modes",
        SEC_TONE to "review_listening",
        SEC_AUTOPLAY to "section_playback_routing",
        SEC_CASE to "section_sound_prompts",
        SEC_CONTROL to "sec_press_hold",
        SEC_STEM to "sec_press_and_head",
        SEC_TONE_VOL to "review_swipe",
        SEC_A11Y to "sec_a11y",
        SEC_HEARING to "sec_hearing_health",
        SEC_ADV to "section_battery_care",
        SEC_FIND to "sec_find",
        SEC_CONNECT to "sec_connectivity",
        SEC_CALL to "review_calls",
        SEC_ASSISTANT to "review_assistant",
        SEC_PRESENTATION to "section_lid_display",
        SEC_HEALTH to "native_health_experimental_title",
        SEC_ABOUT to "sec_about"
    )

    /**
     * 每个分区**凭什么这么叫 / 为什么存在** —— 目标是"按官方的来"，那就得能逐条说出出处。
     *
     * 取值两类：
     *   · `"Apple：…"` —— 官方材料里有对应的段（出处写进括号，原始材料见 docs/apple-ref/README.md）
     *   · `"自有：…"`   —— Apple 的界面里没有，是我们真能控制、故意加出来的（要能说出为什么）
     *
     * `SectionAppleSourceTest` 钉住它与 [GROUP_TITLES] **逐键同序**：加了分区却忘了说出处，测试就红。
     */
    internal val SECTION_APPLE_SOURCE: LinkedHashMap<String, String> = linkedMapOf(
        SEC_DEVICE to "Apple：设备名称与型号信息；沿用现有原生设备页。",
        SEC_LISTEN to "Apple：聆听模式；保留机型能力和关闭模式三态。",
        SEC_TONE to "Apple：用户 2026-11-17 录屏的音频与路径：个性化音量、对话感知、均衡器依次排列。",
        SEC_AUTOPLAY to "Apple：同一录屏的音频与路径：自动人耳检测、麦克风和入睡暂停；按播放与路径归组。",
        SEC_CASE to "Apple：同一录屏将充电盒声音放在音频与路径；保留已有控制与读回，不与电池提醒混放。",
        SEC_CONTROL to "Apple：按住 AirPods 左右耳操作（ipad-05）。",
        SEC_STEM to "自有：可用的按压次数映射与头部动作；按真实用途归控制与手势。",
        SEC_TONE_VOL to "Apple：轻扫控制音量与等待时间；沿用控制与手势归属，不在声音页或无障碍重复。",
        SEC_A11Y to "Apple：按下速度、按住时长、单耳降噪、提示声音量（ipad-09/10）。",
        SEC_HEARING to "Apple：对话增强与听力保护；已有独立控制与读回，保留在无障碍页。",
        SEC_ADV to "Apple：优化电池充电；同卡保留本机低电量提醒扩展，声音和系统显示分别归回各自页面。",
        SEC_FIND to "Apple：查找；沿用已验证的查找入口。",
        SEC_CONNECT to "自有：自动连接与双设备连接；独立连接入口，底层多设备策略保留。",
        SEC_CALL to "自有：自动接听与软件静音；按通话响应归组，麦克风已归回音频与路径。",
        SEC_ASSISTANT to "自有：语音助手提示音设置，与通话扩展同页。",
        SEC_PRESENTATION to "自有：开盖弹窗与超级岛电量；这是系统显示偏好，不是电池充电设置。",
        SEC_HEALTH to "自有：助听器、环境声轻扫与心率实验；保留机型、当前读回与实验标识。",
        SEC_ABOUT to "Apple：关于；型号名称、型号、序列号、固件版本。"
    )

    /** 表驱动开关/选项行的 pref key（注入与搬迁共用同一套命名，避免两处各写一份字符串）。 */
    internal fun toggleKey(id: String) = "hyperpods_toggle_$id"

    internal fun choiceKey(id: String) = "hyperpods_choice_$id"

    /**
     * 老版本「更多设置」折叠入口那张卡的 group key（**只给升级清理用**）。
     *
     * 2026-10-19 layout2 起折叠入口整卡取消，[GROUP_TITLES] 里已经没有 `more` 这一段；
     * 但老用户的页面上那张卡还在（同一进程里 group 按 key 复用），所以建完卡之后要显式摘掉
     * （[dropLegacyEmptyGroup]）。新装用户找不到它 → 空操作。
     */
    internal const val KEY_MORE = "hyperpods_more"

    /**
     * **分页装配表**：页面 key → 该页里放哪些分区（按页内顺序）。
     *
     * 键顺序 = 主页目录行的顺序。2026-11-17 按用户录屏整理：
     * 音频与路径 / 控制与手势 / 无障碍 → 电池 / 查找 → 连接 / 通话 / 系统显示 / 实验。
     * 三张目录卡由 [NAV_DIRECTORY_GROUPS] 表达，核心功能不再被扩展入口打断。
     *
     * 值的第一个分区**标题会被清空**（页标题由 ActionBar 给），后面的分区保留标题，
     * 于是同一个分区表既能表达"一页一张卡"，也能表达"一页两张卡"（音频与路径 + 音量控制、
     * 无障碍 + 听力健康）。
     *
     * 与 [GROUP_TITLES] 的关系由 `NavigationDirectoryTest` 钉住：除 device / listen / about
     * （留在主页或内联）之外的每个分区，必须恰好出现在这里一次。
     */
    internal val PAGE_CONTENTS: LinkedHashMap<String, List<String>> = linkedMapOf(
        "tone" to listOf(SEC_TONE, SEC_AUTOPLAY, SEC_CASE),
        "control" to listOf(SEC_CONTROL, SEC_STEM, SEC_TONE_VOL),
        "a11y" to listOf(SEC_A11Y, SEC_HEARING),
        "adv" to listOf(SEC_ADV),
        "find" to listOf(SEC_FIND),
        "connect" to listOf(SEC_CONNECT),
        "call" to listOf(SEC_CALL, SEC_ASSISTANT),
        "presentation" to listOf(SEC_PRESENTATION),
        "experiments" to listOf(SEC_HEALTH)
    )

    /**
     * 主页目录每一行的**副标题**（写死，不随状态变）。
     *
     * 每个目录入口带用途摘要，让用户在进入前知道里面有哪些设置；
     * 副标题照 MIUI 原生行的习惯给出"这一页里最常用的两三项"。
     * 刻意不放动态状态（百分比/开关态）：那样每帧都要重算，且长文案会把行撑到两行以上。
     *
     * `NavigationDirectoryTest` 钉住：键序与 [PAGE_CONTENTS] 一致、每条非空且 ≤ 14 字。
     */
    internal val NAV_TITLE: LinkedHashMap<String, String> = linkedMapOf(
        "tone" to "row_audio_routing",
        "control" to "row_controls_gestures",
        "a11y" to "sec_a11y",
        "adv" to "sec_battery",
        "find" to "sec_find",
        "connect" to "product_connections_title",
        "call" to "row_call_enhancement",
        "presentation" to "system_display_title",
        "experiments" to "native_experiments_title"
    )

    internal val NAV_SUMMARY: LinkedHashMap<String, String> = linkedMapOf(
        "tone" to "nav_summary_tone",
        "control" to "nav_summary_control",
        "a11y" to "nav_summary_a11y",
        "adv" to "nav_summary_adv",
        "find" to "nav_summary_find",
        "connect" to "nav_summary_connect",
        "call" to "nav_summary_call",
        "presentation" to "nav_summary_presentation",
        "experiments" to "nav_summary_experiments"
    )

    /**
     * 原生同级卡片往后挪多少，给我们这些分区卡让位（见 [makeRoomAfter]）。
     * 我们的块占 sc+1..sc+N，原生卡原本是 sc+1..sc+3 —— 挪太少会正好撞上我们靠后的几张，
     * 所以取 20（撞号的表现是两张卡顺序随机）。
     */
    internal const val ROOM_SHIFT = 20

    /** 主页三张目录卡：Apple 核心、设备维护、按用途命名的现有扩展。 */
    internal val NAV_DIRECTORY_GROUPS: LinkedHashMap<String, List<String>> = linkedMapOf(
        "core" to listOf("tone", "control", "a11y"),
        "care" to listOf("adv", "find"),
        "extensions" to listOf("connect", "call", "presentation", "experiments")
    )

    /**
     * 固定（非表驱动）行的 key 清单，**只给 `FeatureLayoutTest` 做"表 ↔ 代码"双向校验用**。
     * `ROW_LAYOUT` 里出现表里没有的开关 id（拼错）时，单向断言是抓不到的 —— 见审查 M4。
     */
    internal val FIXED_ROW_KEYS: List<String> = listOf(
        KEY_HEAD_GESTURES,
        KEY_RENAME,
        KEY_ABOUT_NAME,
        KEY_EQUALIZER,
        KEY_ADAPTIVE_VOLUME,
        KEY_CONVERSATION,
        KEY_MIC,
        KEY_EAR_DETECTION,
        KEY_IN_CASE_TONE,
        KEY_CASE_ALERT,
        KEY_LID_POPUP,
        KEY_LID_ISLAND,
        KEY_CHIME_VOLUME,
        KEY_HEARING_AID_UI,
        KEY_CONTROLS_GESTURES,
        KEY_HOLD_RIGHT,
        KEY_HOLD_MODES,
        KEY_STEM_ACTIONS,
        KEY_MULTI_DEVICE,
        KEY_AUTO_CONNECT,
        KEY_FIND,
        KEY_FIND_CASE,
        KEY_ABOUT_MODEL,
        KEY_ABOUT_FIRMWARE,
        KEY_ABOUT_SERIAL
    )

    /**
     * **布局的唯一事实来源**：每一行落在哪个分区、分区内的第几位。
     *
     * 以前这些数字散在十几处 `setOrder(142/160/200/240)` 里，同一个分区里
     * 音频(141..144)、开关(160+)、选项(200+)、听力辅助(240) 四段互不相干的编号混着用，
     * 结果就是「一坨」——看不见层次，也没法按频率调。
     * 现在统一成"分区内 100 起、逐行 +1"，`FeatureLayoutTest` 会验它不重不漏。
     *
     * 注意：能力过滤（Pro 3 才有心率/听力保护等）只影响**是否创建**，
     * 不影响这里的编号，所以空出来的号不会把顺序打乱。
     */
    internal val ROW_LAYOUT: Map<String, Pair<String, Int>> = linkedMapOf(
        KEY_RENAME to (SEC_DEVICE to 100),
        KEY_ADAPTIVE_VOLUME to (SEC_TONE to 100),
        KEY_CONVERSATION to (SEC_TONE to 101),
        KEY_EQUALIZER to (SEC_TONE to 102),
        KEY_EAR_DETECTION to (SEC_AUTOPLAY to 100),
        KEY_MIC to (SEC_AUTOPLAY to 101),
        toggleKey("sleep_detection") to (SEC_AUTOPLAY to 102),
        KEY_IN_CASE_TONE to (SEC_CASE to 100),
        KEY_CONTROLS_GESTURES to (SEC_CONTROL to 100),
        KEY_HOLD_RIGHT to (SEC_CONTROL to 101),
        KEY_HOLD_MODES to (SEC_CONTROL to 102),
        KEY_STEM_ACTIONS to (SEC_STEM to 100),
        KEY_HEAD_GESTURES to (SEC_STEM to 101),
        toggleKey("volume_swipe") to (SEC_TONE_VOL to 100),
        choiceKey("volume_swipe_interval") to (SEC_TONE_VOL to 101),
        choiceKey("double_click_interval") to (SEC_A11Y to 100),
        choiceKey("click_hold_interval") to (SEC_A11Y to 101),
        toggleKey("one_bud_anc") to (SEC_A11Y to 102),
        KEY_CHIME_VOLUME to (SEC_A11Y to 103),
        toggleKey("hearing_assist") to (SEC_HEARING to 100),
        toggleKey("ppe") to (SEC_HEARING to 101),
        toggleKey("dynamic_end_of_charge") to (SEC_ADV to 100),
        KEY_CASE_ALERT to (SEC_ADV to 101),
        KEY_FIND to (SEC_FIND to 100),
        KEY_FIND_CASE to (SEC_FIND to 101),
        KEY_AUTO_CONNECT to (SEC_CONNECT to 100),
        KEY_MULTI_DEVICE to (SEC_CONNECT to 101),
        toggleKey("auto_answer") to (SEC_CALL to 100),
        toggleKey("software_mute") to (SEC_CALL to 101),
        toggleKey("siri_multitone") to (SEC_ASSISTANT to 100),
        toggleKey("system_siri_message") to (SEC_ASSISTANT to 101),
        KEY_LID_POPUP to (SEC_PRESENTATION to 100),
        KEY_LID_ISLAND to (SEC_PRESENTATION to 101),
        KEY_HEARING_AID_UI to (SEC_HEALTH to 100),
        toggleKey("hps_gain_swipe") to (SEC_HEALTH to 101),
        toggleKey("hrm") to (SEC_HEALTH to 102),
        KEY_ABOUT_NAME to (SEC_ABOUT to 100),
        KEY_ABOUT_MODEL to (SEC_ABOUT to 101),
        KEY_ABOUT_SERIAL to (SEC_ABOUT to 102),
        KEY_ABOUT_FIRMWARE to (SEC_ABOUT to 103)
    )

    internal fun sectionOf(key: String): String = ROW_LAYOUT[key]?.first ?: SEC_CONTROL

    internal fun orderOfRow(key: String): Int = ROW_LAYOUT[key]?.second ?: 900

    /**
     * 分区 → 卡片 groupKey。
     *
     * ⚠️ `else` 兜底是 `KEY_GRP_ADV`：新加分区却忘了在这里登记时，**编译不报错**，
     * 那一卡会被静默并进「高级」。所以有专门的单测钉住这件事 ——
     * `GroupKeyExhaustivenessTest`（按 `GROUP_TITLES` 与 `ROW_LAYOUT` 两个方向逐个验），加分区时它会红。
     * 这也是它从 `private` 提到 `internal` 的唯一原因：测试要用（顶层函数，同模块测试源集可见）。
     */
    internal fun groupKeyOf(section: String): String = when (section) {
        SEC_AUTOPLAY -> "hyperpods_grp_autoplay"
        SEC_STEM -> "hyperpods_grp_stem"
        SEC_ASSISTANT -> "hyperpods_grp_assistant"
        SEC_CASE -> "hyperpods_grp_case"
        SEC_PRESENTATION -> "hyperpods_grp_presentation"
        SEC_HEALTH -> "hyperpods_grp_health"
        SEC_DEVICE -> KEY_GRP_DEVICE
        SEC_AUDIO -> KEY_GRP_AUDIO
        SEC_LISTEN -> KEY_GRP_LISTEN
        SEC_CONTROL -> KEY_GRP_CONTROL
        SEC_TONE -> KEY_GRP_TONE
        SEC_TONE_VOL -> KEY_GRP_TONEVOL
        SEC_A11Y -> KEY_GRP_A11Y
        SEC_HEARING -> KEY_GRP_HEARING
        SEC_CALL -> KEY_GRP_CALL
        SEC_CONNECT -> KEY_GRP_CONNECT
        SEC_FIND -> KEY_GRP_FIND
        SEC_ABOUT -> KEY_GRP_ABOUT
        else -> KEY_GRP_ADV
    }

