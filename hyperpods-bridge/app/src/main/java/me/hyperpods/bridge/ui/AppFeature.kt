package me.hyperpods.bridge.ui

/**
 * 布局里 `app:hpFeature` 的**唯一解析入口**（纯 Kotlin，可单测）。
 *
 * 为什么要有这层：行视图不该认识 AIDL 的方法名。布局只写"这一行是什么能力"，
 * 具体打哪个 Binder 方法由 [IosRow] 按这里的分类去派发。
 * 拼错的 feature 名**编译不报错**（它只是个字符串），所以 [AppFeatureTest] 会把
 * 三个资源目录里出现过的 feature 全捞出来，逐个要求解析成功 —— 写错一个就红。
 *
 * 语法：
 *   toggle:<id>   服务端 BoolFeature 表里的一行（getToggle/setToggle）
 *   choice:<id>   服务端 ChoiceFeature 表里的一行（getChoice/setChoice）
 *   switch:<name> / slider:<name> / action:<name> / info:<name>  固定功能，名字见下面的集合
 */
internal sealed class AppFeature {

    /** 通用开关：id 必须存在于服务端的 BoolFeature 表（测试会交叉验）。 */
    data class Toggle(val id: String) : AppFeature()

    /** 通用选项：id 必须存在于服务端的 ChoiceFeature 表（测试会交叉验）。 */
    data class Choice(val id: String) : AppFeature()

    /** 固定功能通道：名字必须落在下面的集合里（测试会验）。 */
    data class Named(val name: String) : AppFeature()

    companion object {
        const val PREFIX_TOGGLE = "toggle:"
        const val PREFIX_CHOICE = "choice:"
        const val PREFIX_SWITCH = "switch:"
        const val PREFIX_SLIDER = "slider:"
        const val PREFIX_ACTION = "action:"
        const val PREFIX_INFO = "info:"

        /** 固定设备开关。 */
        val SWITCHES: Set<String> = setOf(
            "adaptive_volume",   // 个性化音量
            "conversation",      // 对话感知
            "eq_enabled",        // 自定义均衡器
            "hearing_aid",       // 听力辅助模式（两个字节一起写，走 isHearingAidEnabled）
            "ear_detection",     // 自动人耳检测（系统页也有，这里保留入口）
            "in_case_tone",      // 启用充电盒声音（要先看充电盒在不在）
            "multi_device",      // 双设备连接
            "auto_connect",      // 自动连接
            // 手机本地提醒：只读写本机偏好，不发 AACP、不启动连接。
            // 必须同时登记进 [LOCAL_SWITCHES]，否则断连/型号未知时会被
            // DeviceConfigGate 置灰、被 AppRowVisibility 收起。
            "case_low_battery_alert",
            "lid_popup_enabled",
            "lid_island_enabled",
            "peer_island_enabled"
        )

        /**
         * **不碰耳机**的本地开关。设备控件要「连着耳机」才可点、型号未知时整行收起；
         * 这两道闸对本地设置都是错的 —— 它们正是断连时用户还想改的东西。
         *
         * 这里的名字必须也出现在 [SWITCHES]（布局写 `switch:<名字>`）。
         */
        val LOCAL_CHOICES: Set<String> = setOf("stem_single", "stem_double", "stem_triple")

        val LOCAL_SWITCHES: Set<String> = setOf(
            "auto_connect",
            "case_low_battery_alert", // 充电盒低电量提醒
            "lid_popup_enabled",
            "lid_island_enabled",
            "peer_island_enabled"
        )

        /** 固定滑杆。 */
        val SLIDERS: Set<String> = setOf(
            "adaptive_strength", // 自适应音频强度 0..100
            "chime_volume",      // 提示声音量     0..100
            // eq_low/mid/high 已由 IosEqGraph 曲线图取代（appui19），名字先留着：
            // AIDL 的 getCustomEqLow/Mid/High 还在，将来若要做"数值输入"还可以用。
            "eq_low", "eq_mid", "eq_high"
        )

        /** 固定选项（值列表 + 读写都是具名的，进不了通用 ChoiceFeature 表）。 */
        val CHOICES: Set<String> = setOf(
            "mic_mode", "press_hold_left", "press_hold_right",
            "stem_single", "stem_double", "stem_triple"
        )

        /** 只读信息行。 */
        val INFOS: Set<String> = setOf(
            "about_name", "about_model", "about_firmware", "about_serial", "lab_status",
            // 自有「连接与排障」页的自检状态行（读系统权限/电池优化状态，不走 AIDL）
            "daily_readiness",
            // 注入侧上报的「宿主接线」健康（OI-K167；读注入进程落的 prefs，不走 AIDL）
            "host_wiring",
            // 自有「关于 HyperPods」页里的版本行（BuildConfig.VERSION_NAME；不走 AIDL）
            "app_version"
        )

        /** 动作行（点了做一件事，没有状态）。 */
        val ACTIONS: Set<String> = setOf(
            // ⚠️ 这里只放**真的会被 `runRowAction` 处理**的名字（每个都对应 MainActivity 里的
            // `ACTION_<大写>` 常量）。原来的 "rename" 不属于这一类：重命名入口走的是
            // `app:hpDialog="rename"`（`IosRow.DIALOG_RENAME`），没有任何布局写 `action:rename`，
            // 留在集合里只会让人以为写了就能点。守卫见 `DispatchCoverageTest`。
            "reconnect", "system_settings", "find_pods", "find_case",
            "takeover", "patch_widget", "eq_reset",
            "support_developer", "check_updates", "open_github", "preference_transfer",
            // 「连接与排障」自检卡：三个系统页入口（与型号无关，断连也要能用）
            "background_unrestricted", "autostart", "notifications",
            "choose_paired_airpods", "compatibility", "diagnostic_report",
            "assistant_root_test", "transparency_tuning"
        )

        /** 全部具名通道 —— 用于"布局引用的名字没拼错"这条断言。 */
        val NAMED: Set<String> = SWITCHES + SLIDERS + CHOICES + INFOS + ACTIONS

        /**
         * 解析一行布局里的 feature 串。返回 null = 不认识的写法（测试会失败，运行时按"无能力"处理）。
         * 不抛异常：注入/渲染发生在 UI 线程，宁可这一行退化成静态行，也不要整个页面崩掉。
         */
        fun parse(raw: String?): AppFeature? {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return null
            return when {
                s.startsWith(PREFIX_TOGGLE) -> Toggle(s.removePrefix(PREFIX_TOGGLE))
                s.startsWith(PREFIX_CHOICE) -> {
                    // ⚠ "choice:" 底下住着两种东西：通用 ChoiceFeature（getChoice/setChoice）和
                    // 具名选项（麦克风、按住左/右、按压次数——它们各有独立 AIDL 方法）。
                    // 两者在布局里都写成 choice:xxx，靠**名字**区分；写错名字的后果是那一行变成死行
                    // （AppChoiceTable 查不到值列表 → 点开是空弹窗），所以这里必须判准，
                    // AppUiResourceTest 也会逐个核对 id 归属。
                    val id = s.removePrefix(PREFIX_CHOICE)
                    if (id in CHOICES) Named(id) else Choice(id)
                }
                s.startsWith(PREFIX_SWITCH) ||
                    s.startsWith(PREFIX_SLIDER) ||
                    s.startsWith(PREFIX_ACTION) ||
                    s.startsWith(PREFIX_INFO) -> {
                    val name = s.substringAfter(':')
                    if (name in NAMED) Named(name) else null
                }
                else -> null
            }
        }
    }
}
