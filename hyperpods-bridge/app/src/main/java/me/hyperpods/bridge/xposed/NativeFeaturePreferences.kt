package me.hyperpods.bridge.xposed

import android.content.Context
import android.provider.Settings
import java.lang.ref.WeakReference
import java.util.concurrent.Executor
import de.robv.android.xposed.XposedHelpers

import me.hyperpods.bridge.xposed.NativeDialogFactory.uiCtx
import me.hyperpods.bridge.xposed.NativeFeatureLog.log
import me.hyperpods.bridge.xposed.NativePreferenceAccess.findAny
import me.hyperpods.bridge.xposed.NativePreferenceAccess.childCount
import me.hyperpods.bridge.xposed.NativePreferenceAccess.orderOf
import me.hyperpods.bridge.xposed.NativePreferenceAccess.findContext

/** Keep the successful host choice, not a Fragment, Context or failed lookup.
 * An OEM plugin can be reloaded under a different loader in the same process. */
internal class NativePreferenceType(private vararg val names: String) {
    private class Hit(loader: ClassLoader, type: Class<*>) {
        val owner = WeakReference(loader)
        val value = WeakReference(type)
    }
    @Volatile private var hit: Hit? = null

    fun cached(loader: ClassLoader): Class<*>? =
        hit?.takeIf { it.owner.get() === loader }?.value?.get()

    fun resolve(loader: ClassLoader): Class<*>? {
        cached(loader)?.let { return it }
        for (name in names) {
            val type = runCatching { Class.forName(name, false, loader) }.getOrNull() ?: continue
            hit = Hit(loader, type)
            return type
        }
        return null
    }
}

/** Builds and places the original host Preferences; does not own a page or Binder. */
internal class NativeFeaturePreferences(
    private val readControl: () -> NativeUiValues?,
    private val syncPreferenceStates: (Any) -> Unit,
    private val onAction: (String, Context, Any) -> Unit,
    private val applyFeature: (Context, Feature, Boolean) -> Boolean,
    private val applyBoolToggle: (Context, Any, String, Boolean) -> Boolean,
    private val installNavigation: (Any, Context, Any, Class<*>, Class<*>?, Map<String, Any?>, Int, NativeDetailContent) -> Unit,
    private val onAdoptedRename: (AdoptedRename) -> Unit = {}
) {
    private val plain = NativePreferenceType("miuix.preference.Preference", "androidx.preference.Preference")
    private val toggle = NativePreferenceType(
        "miuix.preference.SwitchPreferenceCompat", "miuix.preference.SwitchPreference",
        "miuix.preference.CheckBoxPreference", "androidx.preference.SwitchPreferenceCompat",
        "androidx.preference.SwitchPreference", "androidx.preference.CheckBoxPreference"
    )
    private val categoryType = NativePreferenceType(
        "miuix.preference.PreferenceCategory", "androidx.preference.PreferenceCategory"
    )

    // Metadata only: no class initialization, view access, or waiting on the UI thread.
    fun prepareTypes(loader: ClassLoader, worker: Executor) {
        if (plain.cached(loader) != null && toggle.cached(loader) != null) return
        worker.execute {
            plain.resolve(loader)
            toggle.resolve(loader)
        }
    }

    /** Return the host's click handler only while our replacement is still installed. */
    internal class AdoptedRename(row: Any, private val originalClick: Any?, bridgeClick: Any) {
        val row = java.lang.ref.WeakReference(row)
        private val replacement = java.lang.ref.WeakReference(bridgeClick)

        fun release() {
            val pref = row.get() ?: return
            val click = replacement.get() ?: return
            if (XposedHelpers.callMethod(pref, "getOnPreferenceClickListener") === click) {
                XposedHelpers.callMethod(pref, "setOnPreferenceClickListener", originalClick)
            }
        }
    }

    private val control: NativeUiValues? get() = readControl()
    private val LEGACY_LPC_KEYS = listOf(
        "hyperpods_long_press_cycle", "hyperpods_lpc_off", "hyperpods_lpc_anc",
        "hyperpods_lpc_trans", "hyperpods_lpc_adaptive"
    )
    private val KEY_SWITCH_CONFIG = "switchConfig"
    /**
     * 接管页面原生的「重命名」行，避免页面上出现**两个改名入口**。
     *
     * 原生那行只改本机蓝牙别名；本模块的改名会通过 AACP 写进耳机固件**并**同步别名 —— 能力更强，
     * 所以优先复用原生位置：找到标题为「重命名」的 preference，把它的点击换成我们的弹窗，
     * 并把副标题改如实（原副标题"修改后的耳机名称仅在本设备生效"对本模块已不准确）。
     *
     * 返回 true = 接管成功（调用方就不要再加自己的「名称」行）。
     * **任何失败都返回 false**，保证页面上至少还有一个可用的改名入口。
     */
    private fun adoptNativeRename(ctx: Context, screen: Any, wire: (Any) -> Any?): Boolean {
        return try {
            val groups = ArrayDeque<Pair<Any, Int>>()
            groups.addLast(screen to 0)
            var visited = 0
            while (groups.isNotEmpty() && visited < 200) {
                val (g, depth) = groups.removeFirst()
                val n = childCount(g)
                for (i in 0 until n) {
                    val p = try {
                        XposedHelpers.callMethod(g, "getPreference", i)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    if (++visited > 200) break
                    if (depth < 6 && NativePreferenceAccess.isGroup(p)) groups.addLast(p to (depth + 1))
                    val title = try {
                        XposedHelpers.callMethod(p, "getTitle")?.toString()
                    } catch (_: Throwable) {
                        null
                    }
                    val key = try {
                        XposedHelpers.callMethod(p, "getKey") as? String
                    } catch (_: Throwable) {
                        null
                    }
                    // 自己注入的「名称」行（KEY_RENAME）不能被当成原生行接管，否则摘要会被改来改去。
                    if (key == KEY_RENAME) continue
                    // 「重命名」是原生标题；页面重载后再进来时它已经被我们改成「名称」了，两种都认。
                    val isNativeRename = title == "重命名" || title == "名称" ||
                        title.equals("Rename", ignoreCase = true) || title.equals("Name", ignoreCase = true)
                    if (!isNativeRename) continue
                    val originalClick = XposedHelpers.callMethod(p, "getOnPreferenceClickListener")
                    val replacement = wire(p) ?: return false
                    onAdoptedRename(AdoptedRename(p, originalClick, replacement))
                    // Apple 那一行叫「名称」（值就是设备名）；原生叫「重命名」。
                    // 用户 2026-10-04：布局照 Apple，样式保持小米原生 —— 所以只改文案，控件不动。
                    try {
                        XposedHelpers.callMethod(p, "setTitle", ModuleStrings.resolve(ctx, "row_name") as CharSequence)
                    } catch (_: Throwable) {
                    }
                    try {
                        XposedHelpers.callMethod(
                            p, "setSummary", ModuleStrings.resolve(ctx, "row_rename_inject_sub") as CharSequence
                        )
                    } catch (_: Throwable) {
                    }
                    log("adopt: 已接管原生「重命名」行（不再另加入口）")
                    return true
                }
            }
            log("adopt: 没找到原生「重命名」行，仍由本模块另加入口")
            false
        } catch (t: Throwable) {
            log("adopt 原生重命名失败: ${t.javaClass.simpleName} ${t.message}")
            false
        }
    }

    /**
     * Inject into 功能设置 (switchConfig) — Apple 式分区：
     *  名称 · 噪声控制 · 音频与路径 · 控制与手势 · 无障碍 · 听力健康 · 电池 · 查找 · 关于
     *  + 「更多设置」入口（自有段：手势 / 通话 / 连接）
     *
     * 顺序与出处见 [GROUP_TITLES] / [SECTION_APPLE_SOURCE]（2026-10-11 起逐段照官方 iPad 截图）。
     * Apple-like：行数少的短副标题、值放右侧、按用途分区。
     * 分区建不出来（PreferenceCategory 不可用）时自动退回平铺。
     *
     * 每次都补齐**缺失**的 key（旧版提前 return 曾漏掉双设备连接）。
     */
    fun build(fragment: Any, ctx: Context) {
        val screen = try {
            XposedHelpers.callMethod(fragment, "getPreferenceScreen")
        } catch (_: Throwable) {
            null
        } ?: run {
            // 挑刺第 10 轮：这是 native 页的**可达**早退路径（拿不到 PreferenceScreen 就什么都不注入）。
            // 原先静默 return，一行日志都不打 —— 表现为「模块装上了但该页什么都没有」，而日志里
            // 找不到原因。与 hookAncController 的静默 return 同族，这里补上。
            log("nativePage: fragment.getPreferenceScreen() 返回 null —— 本页不注入任何内容")
            return
        }

        removeLegacyLongPressPrefs(screen)

        fun hasKey(key: String): Boolean = findAny(screen, key) != null

        val needRename = !hasKey(KEY_RENAME)
        val needFindCase = false // No validated case-finding path is exposed in this release.

        val category = try {
            XposedHelpers.callMethod(screen, "findPreference", KEY_SWITCH_CONFIG)
        } catch (_: Throwable) {
            null
        }
        val switchParent = category ?: screen
        val loader = fragment.javaClass.classLoader ?: return
        val switchType by lazy(LazyThreadSafetyMode.NONE) { toggle.resolve(loader) }
        val plainPrefClass = plain.resolve(loader)
            ?: switchType
            ?: run {
                log("no Preference class — cannot inject")
                return
            }
        val checkBoxClass by lazy(LazyThreadSafetyMode.NONE) { switchType ?: plainPrefClass }

        // Apple 式分区：设备(名称) / 噪声控制 / 音频与路径 / 控制与手势 / 无障碍 / 听力健康 / 电池 / 查找 /
        // 关于，然后是折叠入口 + 自有段（顺序见 [GROUP_TITLES]）。
        // 关键：分区挂在**根 PreferenceScreen**（与「功能设置」平级），不嵌套进去。
        // 实测：嵌套分区的卡片底色在深色模式会比顶层卡浅一档（#434343 vs #242424），
        // 浅色模式两者都是纯白所以看不出来。挂根上即与原生卡同色。
        //
        // 位置（2026-10-04 两次实测后的结论）：**只能排在「功能设置」之后**。
        // root 上真实的卡表（日志 `root cards:`）：renameConfig=1 switchConfig=2 profile_container=3 findConfig=4 ?=5
        // 试过把我们的块插到「功能设置」**之前**（连它一起往后挪 100）：插件会把 switchConfig 的 order 重新
        // 压回 2，且连带把 profile/find 的位移一起还原 —— 结果是我们的卡片和原生卡片逐张交错
        // （实测顺序：功能设置 → 噪声控制 → 通话音频 → 音频 → 在查找中显示 …）。
        // 所以只挪 profile/find 那些（它们认位移），我们的块取「功能设置」原位之后。
        val scOrder = category?.let { orderOf(it) }
        makeRoomAfter(screen, category)
        val grpBase = (scOrder ?: 9990) + 1
        // 2026-10-11：「关于」不再单独抢"最后一个 order"。官方段（含「关于」）整段排在折叠入口之前，
        // 自有段收在入口下面 —— 顺序完全由 GROUP_TITLES 决定，所以这里不再给任何一段开小灶。

        // 分类页面继续使用宿主 PreferenceCategory、适配器与主题。
        //
        // Host screens have no automatic back stack. NativePreferenceNavigator owns it
        // while retaining the host's preference adapter, rows, theme and scroll state.
        val categoryClass = categoryType.resolve(loader)
        val details = NativeDetailContent()
        val groups = LinkedHashMap<String, Any?>()
        val existing = ROW_LAYOUT.keys.filterTo(hashSetOf(), ::hasKey)
        val retained = existing.mapTo(hashSetOf(), ::sectionOf)
        GROUP_TITLES.entries.forEachIndexed { i, (section, title) ->
            val page = NativeDetailContent.pageFor(section)
            val groupKey = groupKeyOf(section)
            // A stock header already owns the selector. Retain existing inline rows
            // for hosts that supply them, but never create a vacant card on home.
            if (section == SEC_LISTEN && section !in retained && !hasKey(groupKey)) return@forEachIndexed
            fun createGroup(target: Any, label: String?) = ensureGroup(
                target, target, ctx, categoryClass, groupKey,
                label?.let { ModuleStrings.resolve(ctx, it) }, grpBase + i
            )
            if (categoryClass != null && page != null && !NativeDetailContent.needsHostGroup(section) &&
                section !in retained && !hasKey(groupKey)) {
                details.defer(page, groupKey) { target ->
                    val omitHeading = target !== screen && PAGE_CONTENTS.getValue(page).first() == section &&
                        title == NAV_TITLE[page]
                    groups[section] = createGroup(target, if (omitHeading) null else title) ?: target
                }
            } else {
                groups[section] = createGroup(screen, title)
            }
        }
        fun detail(key: String, create: () -> Unit) {
            if (key in existing) return
            val section = sectionOf(key)
            val page = NativeDetailContent.pageFor(section)
            if (page == null || (groups[section] == null && !details.isPending(groupKeyOf(section)))) {
                create()
            } else {
                details.defer(page, key) { create() }
            }
        }
        fun parentFor(section: String): Any = groups[section] ?: switchParent

        /** 行的落位：分区取自 ROW_LAYOUT，拿不到分区（PreferenceCategory 建不出来）时退回平铺。 */
        fun parentOfRow(key: String): Any = parentFor(sectionOf(key))

        val changeListenerClass = try {
            XposedHelpers.findClass(
                "androidx.preference.Preference\$OnPreferenceChangeListener",
                fragment.javaClass.classLoader
            )
        } catch (t: Throwable) {
            log("OnPreferenceChangeListener not found: $t")
            null
        }
        val clickListenerClass = try {
            XposedHelpers.findClass(
                "androidx.preference.Preference\$OnPreferenceClickListener",
                fragment.javaClass.classLoader
            )
        } catch (_: Throwable) {
            null
        }

        fun addTo(parent: Any, pref: Any) {
            try {
                XposedHelpers.callMethod(parent, "addPreference", pref)
            } catch (_: Throwable) {
                try {
                    XposedHelpers.callMethod(screen, "addPreference", pref)
                } catch (t: Throwable) {
                    log("addPreference fail: $t")
                }
            }
        }

        fun addToggle(
            parent: Any,
            key: String,
            title: String,
            summary: String,
            feature: Feature,
            order: Int
        ) {
            if (hasKey(key)) return
            if (changeListenerClass == null) {
                log("skip toggle $key — no change listener")
                return
            }
            val pref = newPreference(checkBoxClass, ctx)
            XposedHelpers.callMethod(pref, "setKey", key)
            XposedHelpers.callMethod(pref, "setTitle", title as CharSequence)
            XposedHelpers.callMethod(pref, "setSummary", summary as CharSequence)
            XposedHelpers.callMethod(pref, "setPersistent", false)
            try {
                XposedHelpers.callMethod(pref, "setOrder", order)
            } catch (_: Throwable) {
            }
            val listener = java.lang.reflect.Proxy.newProxyInstance(
                changeListenerClass.classLoader,
                arrayOf(changeListenerClass)
            ) { self, method, args ->
                HostProxies.objectMethod(self, method, args).let { if (it !== HostProxies.UNHANDLED) return@newProxyInstance it }
                if (method.name == "onPreferenceChange") {
                    val enabled = args?.getOrNull(1) as? Boolean ?: return@newProxyInstance false
                    if (feature.settingId?.let { control?.setting(it)?.booleanValue() == null } == true) {
                        onAction("unread-feature:${feature.name}", ctx, screen)
                        return@newProxyInstance false
                    }
                    // 异步提交后由会话快照刷新开关，宿主不提前保存点击值。
                    applyFeature(ctx, feature, enabled)
                } else null
            }
            XposedHelpers.callMethod(pref, "setOnPreferenceChangeListener", listener)
            addTo(parent, pref)
        }

        /**
         * A switch backed by the table-driven on/off AACP settings (AIDL setToggle), rather than
         * by the Feature enum the older toggles use.
         */
        fun addBoolToggle(parent: Any, item: BoolToggleUi, order: Int) {
            val key = "hyperpods_toggle_${item.id}"
            if (hasKey(key)) return
            if (changeListenerClass == null) {
                log("skip toggle ${item.id} — no change listener")
                return
            }
            // Everything in here is reflection into the host's preference classes; an exception
            // escaping back into the Xposed hook takes down the whole Settings app.
            try {
                val pref = newPreference(checkBoxClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", key)
                XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, item.title) as CharSequence)
                XposedHelpers.callMethod(pref, "setSummary", ModuleStrings.resolve(ctx, item.summary) as CharSequence)
                if (item.id == LOCAL_LID_POPUP_ID || item.id == LOCAL_LID_ISLAND_ID) {
                    runCatching { XposedHelpers.callMethod(pref, "setSingleLineTitle", false) }
                }
                XposedHelpers.callMethod(pref, "setPersistent", false)
                try {
                    XposedHelpers.callMethod(pref, "setOrder", order)
                } catch (_: Throwable) {
                }
                val listener = java.lang.reflect.Proxy.newProxyInstance(
                    changeListenerClass.classLoader,
                    arrayOf(changeListenerClass)
                ) { self, method, args ->
                    HostProxies.objectMethod(self, method, args).let { if (it !== HostProxies.UNHANDLED) return@newProxyInstance it }
                    if (method.name == "onPreferenceChange") {
                        val enabled = args?.getOrNull(1) as? Boolean
                            ?: return@newProxyInstance false
                        if (runCatching { control?.getToggle(item.id) }.getOrNull() == null) {
                            onAction("unread-toggle:${item.id}", ctx, screen)
                            return@newProxyInstance false
                        }
                        applyBoolToggle(ctx, screen, item.id, item.deviceValue(enabled))
                    } else null
                }
                XposedHelpers.callMethod(pref, "setOnPreferenceChangeListener", listener)
                addTo(parent, pref)
            } catch (t: Throwable) {
                log("toggle pref ${item.id}: ${t.javaClass.simpleName} ${t.message}")
            }
        }

        fun wireClick(pref: Any, onClick: () -> Unit): Any? {
            if (clickListenerClass != null) {
                val click = java.lang.reflect.Proxy.newProxyInstance(
                    clickListenerClass.classLoader,
                    arrayOf(clickListenerClass)
                ) { self, method, args ->
                    HostProxies.objectMethod(self, method, args).let { if (it !== HostProxies.UNHANDLED) return@newProxyInstance it }
                    if (method.name == "onPreferenceClick") {
                        // 弹窗一律底部弹出（原生行为），不再记录触摸点做锚定
                        // 点击里会建弹窗（含反射调用），任何异常都不能穿出去 —— 否则设置进程直接崩
                        try {
                            onClick()
                        } catch (t: Throwable) {
                            log("pref click 失败: ${t.javaClass.simpleName} ${t.message}")
                        }
                        true
                    } else null
                }
                XposedHelpers.callMethod(pref, "setOnPreferenceClickListener", click)
                return click
            }
            return null
        }

        // 原生页面自己就有一行「重命名」；能接管它就不要再加一个入口（否则页面上两个改名入口）。
        // 必须放在 wireClick 定义之后（局部函数作用域），接管失败则退回自己加。

        /** A row that opens a single-choice dialog for one of the value-list settings. */
        fun addChoiceRow(parent: Any, item: ChoiceUi, order: Int) {
            val key = "hyperpods_choice_${item.id}"
            if (hasKey(key)) return
            try {
                val pref = newPreference(plainPrefClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", key)
                XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, item.title) as CharSequence)
                // 刚建出来的行还不知道当前值：写「未读取」而不是第一个选项 —— 那等于断言
                // "当前就是默认"，是猜的（与弹窗里"未知值不预选"同一口径）。
                XposedHelpers.callMethod(
                    pref, "setSummary",
                    ModuleStrings.resolve(ctx, "device_info_unread") as CharSequence
                )
                XposedHelpers.callMethod(pref, "setPersistent", false)
                try {
                    XposedHelpers.callMethod(pref, "setOrder", order)
                } catch (_: Throwable) {
                }
                wireClick(pref) { onAction("choice:${item.id}", uiCtx(ctx), screen) }
                addTo(parent, pref)
            } catch (t: Throwable) {
                log("choice pref ${item.id}: $t")
            }
        }

        val adoptedRename = adoptNativeRename(ctx, screen) { p ->
            wireClick(p) { onAction(KEY_RENAME, uiCtx(ctx), screen) }
        }

        // 名称（Apple：设备名置顶）——直接挂在 功能设置 下，不属于任何子分区
        if (needRename && !adoptedRename) {
            try {
                val pref = newPreference(plainPrefClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", KEY_RENAME)
                XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, "row_name") as CharSequence)
                XposedHelpers.callMethod(pref, "setSummary", "AirPods" as CharSequence)
                XposedHelpers.callMethod(pref, "setPersistent", false)
                try {
                    XposedHelpers.callMethod(pref, "setOrder", orderOfRow(KEY_RENAME))
                } catch (_: Throwable) {
                }
                wireClick(pref) { onAction(KEY_RENAME, uiCtx(ctx), screen) }
                addTo(parentOfRow(KEY_RENAME), pref)
            } catch (t: Throwable) {
                log("rename pref: $t")
            }
        }
        detail(KEY_FIND) {
            try {
                val pref = newPreference(plainPrefClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", KEY_FIND)
                // 2026-10-11：官方主页那张卡的入口行就叫「查找」（ipad-01），此前我们写「查找耳机」。
                XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, "sec_find") as CharSequence)
                XposedHelpers.callMethod(
                    pref,
                    "setSummary",
                    ModuleStrings.resolve(ctx, "inject_find_pods_connect_tone") as CharSequence
                )
                XposedHelpers.callMethod(pref, "setPersistent", false)
                try {
                    XposedHelpers.callMethod(pref, "setOrder", orderOfRow(KEY_FIND))
                } catch (_: Throwable) {
                }
                wireClick(pref) { onAction(KEY_FIND, uiCtx(ctx), screen) }
                addTo(parentOfRow(KEY_FIND), pref)
            } catch (t: Throwable) {
                log("find pref: $t")
            }
        }
        if (needFindCase) {
            try {
                val pref = newPreference(plainPrefClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", KEY_FIND_CASE)
                XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, "inject_find_case_experimental") as CharSequence)
                XposedHelpers.callMethod(
                    pref,
                    "setSummary",
                    ModuleStrings.resolve(ctx, "inject_find_case_firmware_silent") as CharSequence
                )
                XposedHelpers.callMethod(pref, "setPersistent", false)
                try {
                    XposedHelpers.callMethod(pref, "setOrder", orderOfRow(KEY_FIND_CASE))
                } catch (_: Throwable) {
                }
                wireClick(pref) { onAction(KEY_FIND_CASE, uiCtx(ctx), screen) }
                addTo(parentOfRow(KEY_FIND_CASE), pref)
            } catch (t: Throwable) {
                log("find case pref: $t")
            }
        }

        // 自动人耳检测：官方 108764 明确它属于「音频与路径」页，而 AIDL 里的
        // isEarDetectionEnabled / setEarDetectionEnabled 早就在（原生「佩戴检测」那条 hook 一直在用它），
        // 只是注入页从来没建过这一行 —— 2026-10-11 补上。
        // 副标题逐字抄官方截图 ipad-03：「将 AirPods 放入耳中时，自动从连接的设备传输音频路径。」
        detail(KEY_EAR_DETECTION) {
            addToggle(
                parentOfRow(KEY_EAR_DETECTION),
                KEY_EAR_DETECTION,
                ModuleStrings.resolve(ctx, "row_ear_detection"),
                ModuleStrings.resolve(ctx, "row_ear_detection_inject_sub"),
                Feature.EAR_DETECTION,
                orderOfRow(KEY_EAR_DETECTION)
            )
        }

        detail(KEY_MIC) {
            try {
                val pref = newPreference(plainPrefClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", KEY_MIC)
                XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, "row_mic") as CharSequence)
                XposedHelpers.callMethod(pref, "setSummary", ModuleStrings.resolve(ctx, "mic_auto") as CharSequence)
                XposedHelpers.callMethod(pref, "setPersistent", false)
                try {
                    XposedHelpers.callMethod(pref, "setOrder", orderOfRow(KEY_MIC))
                } catch (_: Throwable) {
                }
                wireClick(pref) { onAction(KEY_MIC, uiCtx(ctx), screen) }
                addTo(parentOfRow(KEY_MIC), pref)
            } catch (t: Throwable) {
                log("mic pref: $t")
            }
        }
        detail(KEY_IN_CASE_TONE) {
            addToggle(
                parentOfRow(KEY_IN_CASE_TONE),
                KEY_IN_CASE_TONE,
                ModuleStrings.resolve(ctx, "row_in_case_tone"),
                ModuleStrings.resolve(ctx, "row_in_case_tone_inject_sub"),
                Feature.IN_CASE_TONE,
                orderOfRow(KEY_IN_CASE_TONE)
            )
        }
        // The chime loudness used to be hard-coded to 0x50; give it the same slider treatment
        // Apple has, next to the switch that gates it.
        detail(KEY_CHIME_VOLUME) {
            try {
                val pref = newPreference(plainPrefClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", KEY_CHIME_VOLUME)
                // 2026-10-11：官方中文是「提示声音量」（ipad-09 分区标题 + 脚注），此前我们写「提示音音量」。
                XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, "row_chime_volume") as CharSequence)
                XposedHelpers.callMethod(pref, "setSummary", ModuleStrings.resolve(ctx, "device_info_unread") as CharSequence)
                XposedHelpers.callMethod(pref, "setPersistent", false)
                try {
                    XposedHelpers.callMethod(pref, "setOrder", orderOfRow(KEY_CHIME_VOLUME))
                } catch (_: Throwable) {
                }
                wireClick(pref) { onAction(KEY_CHIME_VOLUME, uiCtx(ctx), screen) }
                addTo(parentOfRow(KEY_CHIME_VOLUME), pref)
            } catch (t: Throwable) {
                log("chime volume pref: $t")
            }
        }

        // Table-driven on/off settings. The first two are audio-ish, the rest control-ish — same split
        // Apple uses. Rows the attached model cannot honour are hidden entirely (see supportedModelCaps).
        // Build once, then hide reversibly. INFORMATION can arrive after all injection retries.
        BOOL_TOGGLE_UI.forEach { item ->
            val key = toggleKey(item.id)
            detail(key) { addBoolToggle(parentOfRow(key), item, orderOfRow(key)) }
        }
        // Local phone preference: no AACP capability requirement and no connection request.
        detail(KEY_CASE_ALERT) {
            addBoolToggle(parentOfRow(KEY_CASE_ALERT),
                BoolToggleUi(LOCAL_CASE_ALERT_ID, "row_case_low_battery_alert", "row_case_low_battery_alert_sub"),
                orderOfRow(KEY_CASE_ALERT))
        }
        detail(KEY_LID_POPUP) {
            addBoolToggle(parentOfRow(KEY_LID_POPUP),
                BoolToggleUi(LOCAL_LID_POPUP_ID, "row_lid_popup", "row_lid_popup_sub"),
                orderOfRow(KEY_LID_POPUP))
        }
        detail(KEY_LID_ISLAND) {
            addBoolToggle(parentOfRow(KEY_LID_ISLAND),
                BoolToggleUi(LOCAL_LID_ISLAND_ID, "row_lid_island", "row_lid_island_sub"),
                orderOfRow(KEY_LID_ISLAND))
        }
        CHOICE_UI.forEach { item ->
            val key = choiceKey(item.id)
            detail(key) { addChoiceRow(parentOfRow(key), item, orderOfRow(key)) }
        }
        // Hearing Aid is a two-byte command, so it does not fit the on/off table.
        detail(KEY_HEARING_AID_UI) {
            addToggle(
                parentOfRow(KEY_HEARING_AID_UI),
                KEY_HEARING_AID_UI,
                ModuleStrings.resolve(ctx, "row_hearing_aid_switch"),
                ModuleStrings.resolve(ctx, "row_hearing_aid_inject_sub"),
                Feature.HEARING_AID,
                orderOfRow(KEY_HEARING_AID_UI)
            )
        }

        detail(KEY_CONVERSATION) {
            addToggle(
                parentOfRow(KEY_CONVERSATION),
                KEY_CONVERSATION,
                ModuleStrings.resolve(ctx, "row_conversation"),
                ModuleStrings.resolve(ctx, "row_conversation_sub"),
                Feature.CONVERSATION,
                orderOfRow(KEY_CONVERSATION)
            )
        }
        detail(KEY_ADAPTIVE_VOLUME) {
            addToggle(
                parentOfRow(KEY_ADAPTIVE_VOLUME),
                KEY_ADAPTIVE_VOLUME,
                ModuleStrings.resolve(ctx, "row_adaptive_volume"),
                ModuleStrings.resolve(ctx, "row_adaptive_volume_inject_sub"),
                Feature.ADAPTIVE_VOLUME,
                orderOfRow(KEY_ADAPTIVE_VOLUME)
            )
        }
        detail(KEY_EQUALIZER) {
            try {
                val pref = newPreference(plainPrefClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", KEY_EQUALIZER)
                XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, "row_equalizer") as CharSequence)
                XposedHelpers.callMethod(
                    pref,
                    "setSummary",
                    ModuleStrings.resolve(ctx, "device_info_unread") as CharSequence
                )
                XposedHelpers.callMethod(pref, "setPersistent", false)
                try {
                    XposedHelpers.callMethod(pref, "setOrder", orderOfRow(KEY_EQUALIZER))
                } catch (_: Throwable) {
                }
                wireClick(pref) { onAction(KEY_EQUALIZER, uiCtx(ctx), screen) }
                addTo(parentOfRow(KEY_EQUALIZER), pref)
            } catch (t: Throwable) {
                log("equalizer pref: $t")
            }
        }

        for ((key, title) in listOf(
            KEY_CONTROLS_GESTURES to "row_side_left",
            KEY_HOLD_RIGHT to "row_side_right",
            KEY_STEM_ACTIONS to "sec_press_actions"
        )) {
            detail(key) {
                try {
                    val pref = newPreference(plainPrefClass, ctx)
                    XposedHelpers.callMethod(pref, "setKey", key)
                    XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, title) as CharSequence)
                    if (key == KEY_STEM_ACTIONS) {
                        XposedHelpers.callMethod(pref, "setSummary", ModuleStrings.resolve(ctx, "row_stem_actions_sub") as CharSequence)
                    }
                    XposedHelpers.callMethod(pref, "setPersistent", false)
                    XposedHelpers.callMethod(pref, "setOrder", orderOfRow(key))
                    wireClick(pref) { onAction(key, uiCtx(ctx), screen) }
                    addTo(parentOfRow(key), pref)
                } catch (t: Throwable) {
                    log("gesture pref $key: $t")
                }
            }
        }

        detail(KEY_HEAD_GESTURES) {
            try {
                val pref = newPreference(plainPrefClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", KEY_HEAD_GESTURES)
                XposedHelpers.callMethod(pref, "setTitle", ModuleStrings.resolve(ctx, "head_title") as CharSequence)
                XposedHelpers.callMethod(pref, "setSummary", ModuleStrings.resolve(ctx, "row_head_gestures_sub") as CharSequence)
                XposedHelpers.callMethod(pref, "setPersistent", false)
                XposedHelpers.callMethod(pref, "setOrder", orderOfRow(KEY_HEAD_GESTURES))
                wireClick(pref) { onAction(KEY_HEAD_GESTURES, uiCtx(ctx), screen) }
                addTo(parentOfRow(KEY_HEAD_GESTURES), pref)
            } catch (t: Throwable) {
                log("head gesture preference: ${t.javaClass.simpleName}")
            }
        }

        // 双设备（手机 + iPad）— always attempt if missing
        detail(KEY_MULTI_DEVICE) {
            addToggle(
                parentOfRow(KEY_MULTI_DEVICE),
                KEY_MULTI_DEVICE,
                ModuleStrings.resolve(ctx, "row_multi_device"),
                ModuleStrings.resolve(ctx, "inject_dual_device_sub"),
                Feature.MULTI_DEVICE,
                orderOfRow(KEY_MULTI_DEVICE)
            )
        }
        detail(KEY_AUTO_CONNECT) {
            addToggle(
                parentOfRow(KEY_AUTO_CONNECT),
                KEY_AUTO_CONNECT,
                ModuleStrings.resolve(ctx, "row_auto_connect"),
                ModuleStrings.resolve(ctx, "inject_auto_connect_sub"),
                Feature.AUTO_CONNECT,
                orderOfRow(KEY_AUTO_CONNECT)
            )
        }
        // 用户明确要求：不需要「抢占到此手机」，保持官方原生条目；
        // 「切换的聆听模式」已内联在左/右子页中，移除重复独立入口。
        for (legacyKey in listOf(KEY_TAKEOVER, KEY_HOLD_MODES)) {
            findAny(screen, legacyKey)?.let { p ->
                try {
                    val parent = XposedHelpers.callMethod(p, "getParent")
                    if (parent != null) {
                        XposedHelpers.callMethod(parent, "removePreference", p)
                    } else {
                        XposedHelpers.callMethod(screen, "removePreference", p)
                    }
                    log("removed $legacyKey per user request")
                } catch (_: Throwable) {
                }
            }
        }

        // 旧版本已经注入过的条目按新布局搬迁 **并重排**（升级后与全新安装看到的排布一致）。
        // 顺序完全由 ROW_LAYOUT 决定，不再散在十几处 adoptInto 调用里。
        for ((section, group) in groups) {
            if (group == null) continue
            ROW_LAYOUT.entries
                .filter { it.value.first == section && it.key in existing }
                .sortedBy { it.value.second }
                .forEach { (key, spec) -> adoptInto(screen, group, listOf(key), spec.second) }
        }

        // 升级路径：旧版把「个性化音量 / 对话感知 / 均衡器」放在独立的「音频」卡（SEC_AUDIO）。
        // 这一版它们已在 ROW_LAYOUT 里落进「音频与路径」（上面那轮 adoptInto 已经把行搬走了），
        // 旧卡会剩一张**空标题卡** —— 显式摘掉。必须在这轮搬迁**之后**做，否则会把里面的行一起带走。
        dropLegacyEmptyGroup(screen, groupKeyOf(SEC_AUDIO))

        // ── 「关于」：Apple 页底的只读信息（型号名称 / 型号 / 序列号 / 版本）──────────────────
        // Apple 的 AirPods 页最下面就是这四行（ipad-02，版本那行是带 › 的导航行；我们只读显示版本号）；
        // 只读行不挂点击监听（挂了 MIUIX 会画箭头），值放摘要里 —— 与页面上其它小米原生只读行同一种写法。
        fun addInfoRow(key: String, title: String, value: String) {
            if (hasKey(key)) return
            try {
                val pref = newPreference(plainPrefClass, ctx)
                XposedHelpers.callMethod(pref, "setKey", key)
                XposedHelpers.callMethod(pref, "setTitle", title as CharSequence)
                XposedHelpers.callMethod(pref, "setSummary", value.ifBlank { ModuleStrings.resolve(ctx, "device_info_unread") } as CharSequence)
                XposedHelpers.callMethod(pref, "setPersistent", false)
                try {
                    XposedHelpers.callMethod(pref, "setOrder", orderOfRow(key))
                } catch (_: Throwable) {
                }
                addTo(parentOfRow(key), pref)
            } catch (t: Throwable) {
                log("info pref $key: ${t.javaClass.simpleName} ${t.message}")
            }
        }
        // Disconnected or unread fields are not evidence about the current device.
        val initialInfo = readControl()
        fun readInfo(block: (NativeUiValues) -> String): String = try {
            if (initialInfo?.isConnected == true) block(initialInfo).trim() else ""
        } catch (_: Throwable) {
            ""
        }
        // 顺序照官方 ipad-02：型号名称 → 型号 → 序列号 → 版本（版本在最后一行）。
        addInfoRow(KEY_ABOUT_NAME, ModuleStrings.resolve(ctx, "row_about_name"), readInfo { it.modelName.orEmpty() })
        addInfoRow(KEY_ABOUT_MODEL, ModuleStrings.resolve(ctx, "row_about_model"), readInfo { it.modelNumber.orEmpty() })
        addInfoRow(KEY_ABOUT_SERIAL, ModuleStrings.resolve(ctx, "row_about_serial"), readInfo { it.serialNumber.orEmpty() })
        // 2026-10-11：官方那一行叫「版本」（此前我们写「固件版本」）
        addInfoRow(KEY_ABOUT_FIRMWARE, ModuleStrings.resolve(ctx, "row_about_firmware"), readInfo { it.firmwareVersion.orEmpty() })

        installNavigation(fragment, ctx, screen, plainPrefClass, categoryClass, groups, grpBase, details)
        syncPreferenceStates(screen)
        log(
            "prefs ready in 功能设置 (sections: ${GROUP_TITLES.keys.joinToString("/")}) " +
                "build=${FeatureUiInjector.BUILD_MARK}"
        )
    }

    /**
     * 在 功能设置 里建一个 Apple 式分区标题（title=null 即无标题，只求一张卡片）。
     * 返回 null = 拿不到 PreferenceCategory 类 → 调用方退回平铺，功能不受影响。
     */
    private fun ensureGroup(
        screen: Any,
        switchParent: Any,
        ctx: Context,
        categoryClass: Class<*>?,
        key: String,
        title: String?,
        order: Int
    ): Any? {
        val cls = categoryClass ?: run {
            log("no PreferenceCategory class — keep flat layout")
            return null
        }
        findAny(screen, key)?.let { existing ->
            // 分区已存在：顺序仍以本文件为准（布局改版后升级用户也能拿到新顺序）。
            try {
                XposedHelpers.callMethod(existing, "setOrder", order)
                XposedHelpers.callMethod(existing, "setTitle", title as CharSequence?)
            } catch (_: Throwable) {
            }
            return existing
        }
        return try {
            val g = newPreference(cls, ctx)
            XposedHelpers.callMethod(g, "setKey", key)
            if (title != null) {
                XposedHelpers.callMethod(g, "setTitle", title as CharSequence)
            }
            XposedHelpers.callMethod(g, "setPersistent", false)
            try {
                XposedHelpers.callMethod(g, "setOrder", order)
            } catch (_: Throwable) {
            }
            XposedHelpers.callMethod(switchParent, "addPreference", g)
            g
        } catch (t: Throwable) {
            log("group $title fail: $t")
            null
        }
    }

    /**
     * 把已存在的条目移进分区；已在目标分区内则不动。
     * [order] 非空时顺带把分区内顺序改成新布局的号（否则升级后仍按旧编号排，重排等于没做）。
     * 摘除后若挂不进目标分区，必须**放回原 parent**——否则条目既不在原树也不在新树，
     * 会直接从 UI 消失（findPreference 也找不到 → 每轮再 new 一个孤儿）。
     */
    private fun adoptInto(screen: Any, group: Any, keys: List<String>, order: Int? = null) {
        for (k in keys) {
            try {
                val p = findAny(screen, k) ?: continue
                val parent = try {
                    XposedHelpers.callMethod(p, "getParent")
                } catch (_: Throwable) {
                    null
                }
                if (parent === group) {
                    // 已经在正确的卡片里：只补一次顺序，不动挂载关系。
                    if (order != null) {
                        try {
                            XposedHelpers.callMethod(p, "setOrder", order)
                        } catch (_: Throwable) {
                        }
                    }
                    continue
                }
                try {
                    if (parent != null) {
                        XposedHelpers.callMethod(parent, "removePreference", p)
                    } else {
                        XposedHelpers.callMethod(screen, "removePreference", p)
                    }
                } catch (_: Throwable) {
                }
                try {
                    XposedHelpers.callMethod(group, "addPreference", p)
                    if (order != null) {
                        try {
                            XposedHelpers.callMethod(p, "setOrder", order)
                        } catch (_: Throwable) {
                        }
                    }
                } catch (t: Throwable) {
                    log("move $k into group fail: $t")
                    try {
                        if (parent != null) {
                            XposedHelpers.callMethod(parent, "addPreference", p)
                        } else {
                            XposedHelpers.callMethod(screen, "addPreference", p)
                        }
                    } catch (t2: Throwable) {
                        log("restore $k fail: $t2")
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 给「功能设置」之后要插入的我们那十几张分区卡腾出**连续**位置。
     *
     * 为什么需要：直接取 sc+1..sc+13 会和小米同级卡片的 order 撞在一起（实测 root 上
     * `renameConfig=1 switchConfig=2 profile_container=3 findConfig=4 ?=5`），
     * 撞号的表现是顺序随机。这里把小米自己的同级卡片（order > sc 且非 MAX_VALUE）统一 +[ROOM_SHIFT]。
     *
     * ⚠ **不要动「功能设置」自己（switchConfig）的 order**：实测把它一起往后挪，插件会把它的 order
     * 压回原位并连带还原其余位移，页面变成我们的卡片与原生卡片逐张交错。
     *
     * 只做一次：我们的分区已存在时不再调整，避免每轮注入重复位移。
     */
    private fun makeRoomAfter(screen: Any, category: Any?) {
        if (category == null) return
        if (findAny(screen, KEY_GRP_AUDIO) != null || findAny(screen, KEY_GRP_DEVICE) != null) return
        val sc = orderOf(category) ?: return
        try {
            val n = XposedHelpers.callMethod(screen, "getPreferenceCount") as Int
            for (i in 0 until n) {
                val p = try {
                    XposedHelpers.callMethod(screen, "getPreference", i)
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (p === category) continue
                val k = try {
                    XposedHelpers.callMethod(p, "getKey") as? String
                } catch (_: Throwable) {
                    null
                }
                if (k != null && k.startsWith("hyperpods_")) continue
                val o = orderOf(p) ?: continue
                // 上界必须留出 ROOM_SHIFT：只排除 Int.MAX_VALUE 时，o 落在 [MAX-19, MAX-1]
                // 会让 o + ROOM_SHIFT 溢出成负数 —— 那张原生卡会跳到页面最顶（本该排最后），
                // 而日志还写着 moved 成功。
                if (o > sc && o <= Int.MAX_VALUE - ROOM_SHIFT) {
                    try {
                        XposedHelpers.callMethod(p, "setOrder", o + ROOM_SHIFT)
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 建 Preference 子类实例。
     * 不能只按参数的运行时类型找构造器：这里的 ctx 常常是 JavaActivity，
     * 而得命中形参 `Context` 的构造器（实测 miuix.preference.PreferenceCategory
     * 也没有单参 (Context) 构造器 → 需按形参表逐个试）。
     */
    private fun newPreference(cls: Class<*>, ctx: Context): Any =
        HostUiReflection.newWithContext(cls, ctx).also { preference ->
            // Let the host wrap titles at large text sizes instead of losing the setting name.
            runCatching { XposedHelpers.callMethod(preference, "setSingleLineTitle", false) }
        }
    /**
     * 摘掉一张**已废弃的旧分区卡**（升级用户页面上还留着的那种）。
     *
     * 用例（2026-10-11）：老版本的「音频」卡（`groupKeyOf(SEC_AUDIO)`）随本次重排并入「音频与路径」，
     * 卡里的三行已被 adoptInto 搬走 —— 剩下的空标题卡不清掉就会一直挂在页面上。
     * **只能在这轮搬迁之后调用**。找不到（全新安装）时是空操作，幂等。
     */
    fun dropLegacyEmptyGroup(screen: Any, key: String) {
        try {
            val g = findAny(screen, key) ?: return
            val parent = try {
                XposedHelpers.callMethod(g, "getParent")
            } catch (_: Throwable) {
                null
            }
            if (parent != null) {
                XposedHelpers.callMethod(parent, "removePreference", g)
            } else {
                XposedHelpers.callMethod(screen, "removePreference", g)
            }
            log("removed legacy group $key")
        } catch (t: Throwable) {
            log("drop legacy group $key: ${t.javaClass.simpleName} ${t.message}")
        }
    }

    private fun removeLegacyLongPressPrefs(screen: Any) {
        for (key in LEGACY_LPC_KEYS) {
            try {
                val p = XposedHelpers.callMethod(screen, "findPreference", key) ?: continue
                val parent = try {
                    XposedHelpers.callMethod(p, "getParent")
                } catch (_: Throwable) {
                    null
                }
                if (parent != null) {
                    XposedHelpers.callMethod(parent, "removePreference", p)
                } else {
                    XposedHelpers.callMethod(screen, "removePreference", p)
                }
                log("removed legacy pref $key")
            } catch (_: Throwable) {
            }
        }
    }
}

/** Host reflection shared by construction and rendering. */
internal object NativePreferenceAccess {
    private val widgetLayouts = java.util.WeakHashMap<Any, Int>()

    /** Unknown is a missing value, not a disabled Off switch. Restore the host widget on readback. */
    fun setCheckedKnown(preference: Any, value: Boolean?) {
        val current = runCatching { XposedHelpers.callMethod(preference, "getWidgetLayoutResource") as? Int }.getOrNull()
        if (value == null) {
            if (current != null && current != 0) {
                widgetLayouts[preference] = current
                XposedHelpers.callMethod(preference, "setWidgetLayoutResource", 0)
                runCatching { XposedHelpers.callMethod(preference, "notifyChanged") }
            }
        } else {
            widgetLayouts.remove(preference)?.let {
                XposedHelpers.callMethod(preference, "setWidgetLayoutResource", it)
                runCatching { XposedHelpers.callMethod(preference, "notifyChanged") }
            }
            setIfChanged(preference, "Checked", value)
        }
    }

    /** Compare the actual host state, not capture timestamps or a second remembered UI model. */
    fun setIfChanged(preference: Any, property: String, value: Any?) {
        val getter = when (property) {
            "Summary", "Title" -> "get$property"
            else -> "is$property"
        }
        val before = runCatching { XposedHelpers.callMethod(preference, getter) }
        if (before.isSuccess && if (property == "Summary" || property == "Title") before.getOrNull()?.toString() == value?.toString()
            else before.getOrNull() == value) return
        XposedHelpers.callMethod(preference, "set$property", value)
    }

    fun findAny(screen: Any, key: String): Any? = try {
        XposedHelpers.callMethod(screen, "findPreference", key)
    } catch (_: Throwable) {
        null
    }

    /** 读某个 Preference 的 order（失败返回 null）。 */
    fun orderOf(p: Any): Int? = try {
        XposedHelpers.callMethod(p, "getOrder") as? Int
    } catch (_: Throwable) {
        null
    }

    /** 一张卡里有多少行（拿不到返回 0；只用于日志与折叠统计）。 */
    fun childCount(group: Any): Int = groupSize(group) ?: 0

    // Use the host class hierarchy, not an app-side AndroidX cast. Avoid an exception
    // for every leaf during the initial snapshot, native rename search and restore.
    fun isGroup(node: Any): Boolean {
        var type: Class<*>? = node.javaClass
        while (type != null) {
            when (type.name) {
                "androidx.preference.PreferenceGroup", "android.preference.PreferenceGroup" -> return true
                "androidx.preference.Preference", "android.preference.Preference" -> return false
            }
            type = type.superclass
        }
        return runCatching { node.javaClass.getMethod("getPreferenceCount") }.isSuccess
    }

    fun groupSize(node: Any): Int? = if (!isGroup(node)) null else runCatching {
        XposedHelpers.callMethod(node, "getPreferenceCount") as? Int
    }.getOrNull()

    fun findContext(obj: Any?): Context? {
        // thisObject 来自 Xposed 的 param，是 Java 平台类型：static 方法 hook 进来时为 null。
        // 收 Any? + 开头判空，比在每个调用点写 ?: return 更省事，也避免 obj.javaClass 的 NPE。
        if (obj == null) return null
        if (obj is Context) return obj
        for (f in listOf("mContext", "mActivity", "context", "activity")) {
            try {
                when (val v = HostViewQuery.getFieldAny(obj, f)) {
                    is Context -> return v
                    is java.lang.ref.WeakReference<*> -> (v.get() as? Context)?.let { return it }
                }
            } catch (_: Throwable) {
            }
        }
        for (m in listOf("getContext", "requireContext", "getActivity")) {
            try {
                val v = obj.javaClass.getMethod(m).invoke(obj)
                if (v is Context) return v
            } catch (_: Throwable) {
            }
        }
        return null
    }
}
