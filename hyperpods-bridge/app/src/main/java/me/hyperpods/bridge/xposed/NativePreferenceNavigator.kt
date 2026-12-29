package me.hyperpods.bridge.xposed

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Proxy

private const val NAV_TAG = "HyperPods/Nav"

/** All preferences and screens are constructed with the host's class loader and theme. */
internal class NativePreferenceNavigator(
    private val fragment: Any,
    private val context: Context,
    private val root: Any,
    private val preferenceClass: Class<*>,
    private val categoryClass: Class<*>,
    private val onScreen: (Any) -> Unit,
    private val onLeave: () -> Unit,
    internal val details: NativeDetailContent = NativeDetailContent()
) {
    private inner class Page(val key: String, var title: CharSequence, initial: Any? = null,
                            var scroll: Parcelable? = null, var outerY: Int = 0,
                            var expandState: Int = 1, var outerTop: Int? = null) {
        var existingScreen: Any? = initial
            private set
        val screen: Any get() = existingScreen ?: call(manager, "createPreferenceScreen", context)!!.also {
            call(it, "setKey", "hyperpods_page_$key")
            existingScreen = it
        }
    }
    private val activity = XposedHelpers.callMethod(fragment, "getActivity") as Activity
    private val manager = XposedHelpers.callMethod(fragment, "getPreferenceManager")
    private val homeTitle = activity.title
    private val home = Page("home", homeTitle, root)
    private val pages = linkedMapOf("home" to home)
    private val stack = arrayListOf(home)
    private val moved = arrayListOf<Pair<Any, Any>>()
    /** 被搬进我们分区卡的**宿主行** → 原 parent（关闭时放回，宿主页面不留我们造成的位移）。 */
    private val movedHostRows = arrayListOf<Pair<Any, Any>>()
    /** 因为子项被搬空而临时隐藏的宿主分区（关闭时恢复可见性）。 */
    private val hiddenHostGroups = arrayListOf<Any>()
    private val titles = linkedMapOf<Any, CharSequence?>()
    private val added = arrayListOf<Any>()
    private val directoryCategories = arrayListOf<Any>()
    private val originalOrders = linkedMapOf<Any, Int>()
    private val refreshers = linkedMapOf<String, () -> Unit>()
    private val entries = linkedMapOf<String, MutableList<Any>>()
    private val dynamicPages = linkedMapOf<String, () -> Unit>()
    private val findCache = HashMap<String, java.lang.ref.WeakReference<Any>>()
    private var backRegistered = false
    private var closed = false
    private var transitioning = false
    private var restoreGeneration = 0L
    private var cancelPositionRestore: (() -> Unit)? = null
    private var restoreWideLayout: (() -> Unit)? = null
    private var removeWidthListener: (() -> Unit)? = null
    private var requestWidthUpdate: (() -> Unit)? = null
    private var sidebarView: View? = null
    private val hostViewport by lazy { discoverViewport() }
    private var shortPageSpring: NativeShortPageSpring? = null
    private var detailCoordinateView: View? = null
    private var detailOriginalPadding: NativeLayoutPolicy.Padding? = null
    private var restoreDetailInsets: (() -> Unit)? = null
    private var inlineListeningScreen: Any? = null
    private var inlineListeningView: View? = null
    private var inlineListeningGroup: Any? = null
    private var inlineBinding: NativePreferenceBinding? = null
    /** 「整片列表蒙灰」诊断：每次页面实例最多打 4 次内容区视图树（见 [dumpContentViews]）。 */
    private var overlayDiagCount = 0
    /** 同一轮发白只记一次。页面关掉之前不再重复打。 */
    private var washLogged = false
    private var washPass = false
    // Pre-draw is main-thread only and guarded against re-entry. Reuse the buffers
    // while re-reading the current surfaces and drawables on every pass.
    private val washNotes = ArrayList<String>(4)
    private val washProtected = ArrayList<View>(3)
    // 宿主与模块各有自己的 AndroidX，不能把宿主列表强转成模块的 RecyclerView。
    private var washList: ViewGroup? = null
    private var washObserver: ViewTreeObserver? = null
    private var washDrawWatch: ViewTreeObserver.OnPreDrawListener? = null
    private var washAttachWatch: View.OnAttachStateChangeListener? = null
    private var washFailureLogged = false
    private var washOverlayUnavailableLogged = false
    private var cardGroupDiagCount = 0
    private var washNight = false
    private var washNightCheckedAt = Long.MIN_VALUE
    private val headerCardRestores = arrayListOf<() -> Unit>()
    private var headerCardsChecked = false
    private val platformBack by lazy { android.window.OnBackInvokedCallback { back() } }

    val isHome: Boolean get() = stack.size == 1
    val currentScreen: Any get() = stack.last().screen

    internal data class Option(
        val title: String,
        val section: String,
        val checked: () -> Boolean,
        val visible: () -> Boolean = { true },
        val select: () -> Boolean
    )

    internal data class ChoiceRow(
        val title: String,
        val summary: (() -> CharSequence?)? = null,
        val icon: Drawable? = null,
        val checked: () -> Boolean,
        val enabled: () -> Boolean = { true },
        val visible: () -> Boolean = { true },
        val select: () -> Boolean
    )

    internal data class ChoiceGroup(
        val title: String? = null,
        val footer: (() -> CharSequence?)? = null,
        val visible: () -> Boolean = { true },
        val rows: List<ChoiceRow>
    )

    fun registerPage(key: String, create: () -> Unit) { dynamicPages[key] = create }

    /** Native grouped subpage supporting icons, subtitles, checkmarks and optional footers. */
    fun showChoicePage(key: String, title: String, groups: List<ChoiceGroup>) {
        if (pages.containsKey(key)) { open(key); return }
        val screen = call(manager, "createPreferenceScreen", context)!!
        call(screen, "setKey", "hyperpods_page_$key")
        pages[key] = Page(key, title, screen)
        val checkClass = runCatching {
            XposedHelpers.findClass("miuix.preference.CheckBoxPreference", preferenceClass.classLoader)
        }.getOrElse { XposedHelpers.findClass("androidx.preference.CheckBoxPreference", preferenceClass.classLoader) }
        val commentClass = runCatching {
            XposedHelpers.findClass("miuix.preference.CommentPreference", preferenceClass.classLoader)
        }.getOrNull()
        val listenerClass = XposedHelpers.findClass(
            "androidx.preference.Preference\$OnPreferenceChangeListener", preferenceClass.classLoader
        )
        val groupUpdates = arrayListOf<() -> Unit>()
        groups.forEachIndexed { groupIndex, groupSpec ->
            val group = HostUiReflection.newWithContext(categoryClass, context)
            call(group, "setKey", "hyperpods_choice_grp_${key}_$groupIndex")
            if (!groupSpec.title.isNullOrBlank()) call(group, "setTitle", groupSpec.title)
            call(screen, "addPreference", group)
            val rowBindings = groupSpec.rows.mapIndexed { rowIndex, row ->
                val pref = HostUiReflection.newWithContext(checkClass, context)
                call(pref, "setKey", "hyperpods_choice_row_${key}_${groupIndex}_$rowIndex")
                call(pref, "setTitle", row.title)
                runCatching { call(pref, "setSingleLineTitle", false) }
                if (row.icon != null) {
                    runCatching { call(pref, "setIcon", row.icon) }
                }
                call(pref, "setPersistent", false)
                call(pref, "setOnPreferenceChangeListener", Proxy.newProxyInstance(
                    listenerClass.classLoader, arrayOf(listenerClass)
                ) { self, method, args ->
                    HostProxies.objectMethod(self, method, args).let {
                        if (it !== HostProxies.UNHANDLED) return@newProxyInstance it
                    }
                    if (method.name != "onPreferenceChange") null else {
                        val allowed = runCatching { groupSpec.visible() && row.visible() && row.enabled() }.getOrDefault(false)
                        if (allowed) {
                            val ok = runCatching { row.select() }.getOrElse {
                                Log.w(NAV_TAG, "choice '${row.title}' 切换抛异常（宿主已兜住）", it)
                                false
                            }
                            if (!ok) Log.w(NAV_TAG, "choice '${row.title}' 切换返回 false，勾选按真实状态刷新")
                        }
                        refreshCurrent()
                        false
                    }
                })
                call(group, "addPreference", pref)
                pref to row
            }
            val footerPref = groupSpec.footer?.let {
                commentClass?.let { cls ->
                    runCatching {
                        HostUiReflection.newWithContext(cls, context).also { pref ->
                            call(pref, "setKey", "hyperpods_choice_footer_${key}_$groupIndex")
                            runCatching { call(pref, "setSelectable", false) }
                            call(pref, "setPersistent", false)
                            call(screen, "addPreference", pref)
                        }
                    }.getOrNull()
                }
            }
            groupUpdates += {
                val groupVisible = runCatching { groupSpec.visible() }.getOrDefault(false)
                rowBindings.forEach { (pref, row) ->
                    NativePreferenceAccess.setIfChanged(pref, "Checked", runCatching { row.checked() }.getOrDefault(false))
                    NativePreferenceAccess.setIfChanged(pref, "Enabled", runCatching { row.enabled() }.getOrDefault(false))
                    NativePreferenceAccess.setIfChanged(pref, "Visible", groupVisible && runCatching { row.visible() }.getOrDefault(false))
                    row.summary?.let { summaryProvider ->
                        val text = runCatching { summaryProvider() }.getOrNull()
                        runCatching { NativePreferenceAccess.setIfChanged(pref, "Summary", text) }
                    }
                }
                val showGroup = groupVisible && hasVisibleContent(group)
                NativePreferenceAccess.setIfChanged(group, "Visible", showGroup)
                if (footerPref != null) {
                    val footerText = if (showGroup) runCatching { groupSpec.footer?.invoke() }.getOrNull() else null
                    NativePreferenceAccess.setIfChanged(footerPref, "Title", footerText)
                    NativePreferenceAccess.setIfChanged(footerPref, "Visible", showGroup && !footerText.isNullOrBlank())
                }
            }
        }
        refreshers[key] = {
            groupUpdates.forEach { update -> runCatching { update() } }
        }
        open(key)
    }

    fun showOptions(key: String, title: String, enabled: () -> Boolean, options: List<Option>) {
        if (pages.containsKey(key)) { open(key); return }
        val screen = call(manager, "createPreferenceScreen", context)!!
        pages[key] = Page(key, title, screen)
        val checkClass = runCatching {
            XposedHelpers.findClass("miuix.preference.CheckBoxPreference", preferenceClass.classLoader)
        }.getOrElse { XposedHelpers.findClass("androidx.preference.CheckBoxPreference", preferenceClass.classLoader) }
        val listenerClass = XposedHelpers.findClass(
            "androidx.preference.Preference\$OnPreferenceChangeListener", preferenceClass.classLoader
        )
        val sections = linkedMapOf<String, Any>()
        val bindings = options.mapIndexed { index, option ->
            val group = sections.getOrPut(option.section) {
                HostUiReflection.newWithContext(categoryClass, context).also {
                    call(it, "setTitle", option.section)
                    call(screen, "addPreference", it)
                }
            }
            val pref = HostUiReflection.newWithContext(checkClass, context)
            call(pref, "setKey", "hyperpods_option_${key}_$index")
            call(pref, "setTitle", option.title)
            call(pref, "setPersistent", false)
            call(pref, "setOnPreferenceChangeListener", Proxy.newProxyInstance(
                listenerClass.classLoader, arrayOf(listenerClass)
            ) { self, method, args ->
                HostProxies.objectMethod(self, method, args).let { if (it !== HostProxies.UNHANDLED) return@newProxyInstance it }
                if (method.name != "onPreferenceChange") null else {
                    if (enabled() && option.visible()) {
                        // select() 返回 false / 抛异常 = 这一次真的没生效（未连接、设备不支持）。
                        // 原样做的话紧接着的 refreshCurrent() 会按 checked() 把勾选弹回去，用户看到
                        // "点了自己跳回来"而日志里一个字都没有。这里至少把失败记下来。
                        val ok = runCatching { option.select() }.getOrElse {
                            Log.w(NAV_TAG, "option '${option.title}' 切换抛异常（宿主已兜住）", it)
                            false
                        }
                        if (!ok) Log.w(NAV_TAG, "option '${option.title}' 切换返回 false，勾选会按真实状态回弹")
                    }
                    refreshCurrent()
                    false
                }
            })
            call(group, "addPreference", pref)
            pref to option
        }
        refreshers[key] = {
            bindings.forEach { (pref, option) ->
                NativePreferenceAccess.setIfChanged(pref, "Checked", runCatching { option.checked() }.getOrDefault(false))
                NativePreferenceAccess.setIfChanged(pref, "Enabled", runCatching { enabled() }.getOrDefault(false))
                NativePreferenceAccess.setIfChanged(pref, "Visible", runCatching { option.visible() }.getOrDefault(false))
            }
            sections.values.forEach { group -> NativePreferenceAccess.setIfChanged(group, "Visible", hasVisibleContent(group)) }
        }
        open(key)
    }

    /**
     * 刷新当前页的可视性。
     *
     * 挑刺第 7 轮（L3 的补点）：这个方法被 **preference 的 Proxy 直接调用**（见 [showOptions] 的
     * `onPreferenceChange`），而宿主是**系统设置进程** —— 这里只要有异常逃出去，就会带崩设置页。
     * 原先只有部分分支包了 `runCatching`，`hasVisibleContent` / `children` 那条链是裸露的反射
     * （`as Int` + `!!`），换 HyperOS 版本或宿主实现变化就会抛。
     * 现在整段兜住：**刷新失败最多是"这次没刷新"，绝不能变成用户看到的崩溃。**
     */
    fun refreshCurrent() {
        runCatching {
            runCatching { refreshers[stack.lastOrNull()?.key]?.invoke() }
            val showInline = if (isHome && inlineListeningGroup?.let {
                runCatching { call(it, "isVisible") as Boolean }.getOrDefault(false) &&
                    hasVisibleContent(it)
            } == true) View.VISIBLE else View.GONE
            inlineListeningView?.let { if (it.visibility != showInline) it.visibility = showInline }
            // Skip scanning all 9 detail screens on every push while directory rows are off-screen.
            if (isHome || restoreWideLayout != null) {
                entries.forEach { (key, rows) ->
                    val page = pages[key] ?: return@forEach
                    val visible = details.hasVisibleRows(key) || runCatching {
                        page.existingScreen?.let { hasVisibleContent(it) } == true
                    }.getOrDefault(false)
                    rows.forEach { runCatching {
                        NativePreferenceAccess.setIfChanged(it, "Visible", visible)
                        NativePreferenceAccess.setIfChanged(it, "Title", page.title)
                    } }
                }
                directoryCategories.forEach {
                    NativePreferenceAccess.setIfChanged(it, "Visible", hasVisibleContent(it))
                }
            }
        }.onFailure {
            Log.w(NAV_TAG, "refreshCurrent 失败（已兜住，不影响宿主）：${it.javaClass.simpleName} ${it.message}")
        }
    }

    private fun hasVisibleContent(group: Any): Boolean = children(group).any { pref ->
        if (runCatching { call(pref, "isVisible") as Boolean }.getOrDefault(true)) {
            if (categoryClass.isInstance(pref)) hasVisibleContent(pref) else true
        } else false
    }

    private fun call(target: Any, name: String, vararg args: Any?): Any? =
        XposedHelpers.callMethod(target, name, *args)

    /** 宿主的 `getPreferenceCount` / `getPreference` 可能返回 null 或类型不符 —— 一律降级为空表。 */
    private fun children(group: Any): List<Any> {
        val count = runCatching { call(group, "getPreferenceCount") as? Int }.getOrNull() ?: return emptyList()
        return (0 until count).mapNotNull { i ->
            runCatching { call(group, "getPreference", i) }.getOrNull()
        }
    }

    fun find(key: CharSequence?): Any? {
        if (key.isNullOrEmpty()) return null
        val name = key.toString()
        findCache[name]?.get()?.let { cached ->
            val ok = runCatching { call(cached, "getKey") as? CharSequence == key }.getOrDefault(false)
            if (ok) return cached
            findCache.remove(name)
        }
        return NativePreferenceLookup.find(
            key, listOfNotNull(inlineListeningScreen) + pages.values.mapNotNull { it.existingScreen }
        ) { screen, target -> runCatching { call(screen, "findPreference", target) }.getOrNull() }
            ?.also { found -> findCache[name] = java.lang.ref.WeakReference(found) }
    }

    /**
     * 装配主页「目录卡」与各二级页。
     *
     * 2026-10-19 layout2（用户口径「收纳进去的功能排布不够优雅美观」）：
     *  · 不再有「更多设置」折叠页 —— 目录里一页一行，通话/连接 **1 层可达**；
     *  · 目录行顺序 = [pageContents] 的键顺序，由 [directoryGroups] 分成核心/维护/扩展卡；
     *  · 一页可以装多个分区（音频与路径 = 聆听 + 播放与路由 + 提示音），**第一个同名分区清标题**，
     *    后面的分区保留标题 → 页内小标题（MIUIX 会把带标题的 PreferenceCategory 画成分组头）。
     *  · 宿主的「铃声查找」「在「查找」中显示」两行并进查找卡：原先它们各自占一张 1 行卡。
     */
    fun configure(groups: Map<String, Any>, titles: Map<String, String?>, order: Int,
                  pageContents: Map<String, List<String>>, navSummary: Map<String, String>,
                  pageTitles: Map<String, String> = emptyMap(),
                  directoryGroups: Map<String, List<String>> = mapOf("core" to pageContents.keys.toList())) {
        val pageKeys = pageContents.keys.toList()
        require(directoryGroups.values.flatten() == pageKeys) { "Every page must occupy one ordered directory card" }
        groups["listen"]?.let { attachInlineListening(it) }
        val directories = directoryGroups.entries.mapIndexed { index, entry ->
            val category = HostUiReflection.newWithContext(categoryClass, context)
            call(category, "setKey", if (index == 0) "hyperpods_navigation" else "hyperpods_navigation_${entry.key}")
            call(category, "setOrder", order + index)
            if (entry.key == "extensions") call(category, "setTitle", ModuleStrings.resolve(context, "section_extensions"))
            call(root, "addPreference", category)
            added.add(category)
            directoryCategories.add(category)
            entry.key to category
        }.toMap()
        pageKeys.forEachIndexed { i, key ->
            val sections = pageContents.getValue(key).filter { it in groups || details.isPending(groupKeyOf(it)) }
            if (sections.isEmpty()) return@forEachIndexed
            val title = pageTitles[key] ?: titles[sections.first()].orEmpty()
            // 标题栏状态**不再由我们强制收起**：真机实测（layout2c）强制 `expand=0` 会让宿主把
            // 滚动视图排到"收起高度"（≈250px），而内容 inset 是 331px —— 那 81px 的缺口正好把
            // 第一张卡的上沿压在标题栏下（用户：还是不在最上面）。
            // 现在保持展开态（宿主会排到 331 ✓），万一它没排够，由 [applyDetailInsets] 的
            // overlap 补齐（见 NativeLayoutPolicy.detailPadding）。
            val page = Page(key, title)
            pages[key] = page
            sections.forEachIndexed section@{ index, section ->
                val group = groups[section] ?: return@section
                move(group, page.screen)
                if (index == 0 && title == titles[section]) {
                    this.titles[group] = call(group, "getTitle") as? CharSequence
                    call(group, "setTitle", null)
                }
            }
            val directoryKey = directoryGroups.entries.single { key in it.value }.key
            addEntry(directories.getValue(directoryKey), key, title, i, navSummary[key]?.takeIf { it.isNotBlank() })
        }
        call(root, "findPreference", HostAnchors.AUTO_CONNECT_HELP)?.let { adoptHostRow(it, groups["connect"], 102) }
        call(root, "findPreference", "switchConfig")?.let { originalControls ->
            // 宿主 XML 里这个滑杆的标题是占位串（"SeekBar preference"）。
            call(originalControls, "findPreference", "audio_share_volume_pre")?.let {
                this.titles[it] = call(it, "getTitle") as? CharSequence
                call(it, "setTitle", ModuleStrings.resolve(context, "inject_host_audio_share_volume"))
            }
            // 「铃声查找」原先单独搬进查找页 → 一张 1 行卡；现在并进查找卡（同一张卡里 200 位）。
            call(originalControls, "findPreference", "RingFind")?.let { adoptHostRow(it, groups["find"], 200) }
            pages["tone"]?.let { page ->
                this.titles[originalControls] = call(originalControls, "getTitle") as? CharSequence
                originalOrders[originalControls] = (call(originalControls, "getOrder") as? Int) ?: 0
                call(originalControls, "setTitle", ModuleStrings.resolve(context, "section_phone_audio"))
                val lastAudioOrder = pageContents.getValue("tone").mapNotNull { groups[it] }
                    .mapNotNull { call(it, "getOrder") as? Int }.maxOrNull() ?: 0
                call(originalControls, "setOrder", lastAudioOrder + 1)
                move(originalControls, page.screen)
            }
        }
        call(root, "findPreference", "findConfig")?.let { findConfig ->
            call(findConfig, "findPreference", "FindShow")?.let { adoptHostRow(it, groups["find"], 201) }
            // 搬空后主页会剩一张 1 行空卡；先隐藏（关闭时还原），不删宿主的节点。
            if (children(findConfig).isEmpty()) {
                hiddenHostGroups.add(findConfig)
                runCatching { call(findConfig, "setVisible", false) }
            }
        }
        configureWideLayout(pageKeys)
        updateBackRegistration()
        // 首次进入没有保存的导航状态，不会走 show()；也必须从第一屏开始监听。
        clearListOverlay()
        optimizeStaticHeaderCards()
        shortPageSpring = hostViewport?.scroll?.let { NativeShortPageSpring.attach(it) { !isHome } }
        Log.i(NAV_TAG, "nav: ${pageKeys.size} 页 ${pageKeys.joinToString(",")}；" +
            "目录副标题 ${navSummary.size} 条")
    }

    /**
     * 把宿主的行搬进我们的分区卡（同页合卡）。
     *
     * 行为约定：**搬不动就放回原处**，只记日志 —— 宿主实现变了最多是"这一行没合卡"，
     * 绝不能让它从页面上消失（那是用户可见的功能丢失）。
     */
    private fun adoptHostRow(row: Any, target: Any?, rowOrder: Int) {
        if (target == null) {
            Log.w(NAV_TAG, "host row merge skipped: 目标卡不存在")
            return
        }
        val parent = runCatching { call(row, "getParent") }.getOrNull()
        if (parent === target) return
        val originalOrder = runCatching { call(row, "getOrder") as? Int }.getOrNull()
        val ok = runCatching {
            parent?.let { call(it, "removePreference", row) }
            call(target, "addPreference", row)
            call(row, "setOrder", rowOrder)
        }
        if (ok.isSuccess) {
            movedHostRows.add(row to (parent ?: root))
            if (originalOrder != null) originalOrders[row] = originalOrder
        } else {
            runCatching { call((parent ?: root), "addPreference", row) }
            Log.w(NAV_TAG, "host row merge failed: ${ok.exceptionOrNull()}")
        }
    }

    private fun attachInlineListening(group: Any) {
        // The mode picker normally lives in the host header. No inline rows means
        // no secondary RecyclerView, extra padding observer or adapter to bind.
        if (children(group).isEmpty()) return
        val viewport = hostViewport ?: return
        val content = viewport.scroll.getChildAt(0) as? ViewGroup ?: return
        val list = call(fragment, "getListView") as View
        var preferenceBranch = list
        while (preferenceBranch.parent !== content) {
            preferenceBranch = preferenceBranch.parent as? View ?: return
        }
        val inlineScreen = call(manager, "createPreferenceScreen", context)!!
        this.titles[group] = call(group, "getTitle") as? CharSequence
        call(group, "setTitle", null)
        move(group, inlineScreen)
        val surface = createSurface(inlineScreen, followHostPadding = true)
        val inlineList = surface.view
        inlineListeningScreen = inlineScreen
        inlineListeningGroup = group
        inlineListeningView = inlineList
        inlineBinding = surface.binding
        inlineList.visibility = View.GONE
        content.addView(inlineList, content.indexOfChild(preferenceBranch),
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        surface.binding.bind()
    }

    private data class Surface(val view: View, val binding: NativePreferenceBinding)

    private fun createSurface(screen: Any, followHostPadding: Boolean): Surface {
        val hostList = call(fragment, "getListView") as View
        val list = HostUiReflection.newWithContext(hostList.javaClass, context) as View
        call(list, "setLayoutManager", call(fragment, "onCreateLayoutManager"))
        val adapter = XposedHelpers.newInstance(call(hostList, "getAdapter")!!.javaClass, screen,
            XposedHelpers.getBooleanField(fragment, "mIsEnableCardStyle"),
            XposedHelpers.getIntField(fragment, "mCardStyle"))
        call(adapter, "setItemSelectable", XposedHelpers.getBooleanField(fragment, "mItemSelectable"))
        // Calling fragment.onCreateAdapter here would replace its main mGroupAdapter.
        runCatching {
            XposedHelpers.getObjectField(fragment, "mFrameDecoration")?.let { frame ->
                val paint = XposedHelpers.getObjectField(frame, "mPaint")
                val insets = listOf("mMaskPaddingTop", "mMaskPaddingBottom", "mMaskPaddingStart", "mMaskPaddingEnd")
                    .map { XposedHelpers.getIntField(frame, it) }
                call(adapter, "setClipPaint", paint, insets[0], insets[1], insets[2], insets[3],
                    XposedHelpers.getIntField(frame, "mCardRadius"))
            }
        }.onFailure { de.robv.android.xposed.XposedBridge.log("HyperPods native clip style: $it") }
        list.setPadding(hostList.paddingLeft, 0, hostList.paddingRight, 0)
        call(list, "setNestedScrollingEnabled", false)
        val binding = NativePreferenceBinding(
            adapter = { bound -> call(list, "setAdapter", if (bound) adapter else null) },
            screen = { bound -> call(screen, if (bound) "onAttached" else "onDetached") },
            paddingObserver = { bound ->
                if (followHostPadding) {
                    call(fragment, if (bound) "addExtraPaddingObserver" else "removeExtraPaddingObserver", adapter)
                } else if (bound) {
                    // The narrow sidebar is below the host's extra-padding breakpoint.
                    call(adapter, "setExtraHorizontalPadding", 0)
                }
            },
            removeView = { (list.parent as? ViewGroup)?.removeView(list) }
        )
        return Surface(list, binding)
    }

    private fun configureWideLayout(keys: List<String>) {
        val scroll = hostViewport?.scroll ?: return
        // Keep the complete SpringBack/NestedScrollView subtree together. The host's
        // mListContainer then measures the real detail width, not the whole window.
        val branch = (scroll.parent as? View)?.takeIf {
            it.javaClass.name == "miuix.springback.view.SpringBackLayout"
        } ?: scroll
        val parent = branch.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(branch)
        val originalParams = branch.layoutParams
        var queued = false
        val update = {
            if (!closed) {
                val width = parent.width - parent.paddingLeft - parent.paddingRight
                val wide = NativeLayoutPolicy.isWide(width, context.resources.displayMetrics.density)
                if (wide != (restoreWideLayout != null)) {
                    savePosition()
                    onLeave()
                    if (!wide) {
                        val restore = restoreWideLayout
                        restoreWideLayout = null
                        runCatching { restore?.invoke() }
                    } else {
                        val sidebarRows = arrayListOf<Pair<String, Any>>()
                        var surface: Surface? = null
                        val split = android.widget.LinearLayout(context).apply {
                            orientation = android.widget.LinearLayout.HORIZONTAL
                        }
                        restoreWideLayout = {
                            runCatching { surface?.binding?.close() }
                            sidebarRows.forEach { (key, row) -> entries[key]?.remove(row) }
                            sidebarView = null
                            (branch.parent as? ViewGroup)?.removeView(branch)
                            parent.removeView(split)
                            parent.addView(branch, index.coerceAtMost(parent.childCount), originalParams)
                        }
                        runCatching {
                            val sidebarScreen = call(manager, "createPreferenceScreen", context)!!
                            (listOf("home") + keys).forEachIndexed { i, key -> pages[key]?.let {
                                sidebarRows += key to addEntry(sidebarScreen, key, it.title.toString(), i, sidebar = true)
                            } }
                            surface = createSurface(sidebarScreen, followHostPadding = false)
                            sidebarView = surface!!.view
                            parent.removeView(branch)
                            split.addView(surface!!.view, android.widget.LinearLayout.LayoutParams(
                                NativeLayoutPolicy.sidebarWidth(context.resources.displayMetrics.density), -1))
                            split.addView(branch, android.widget.LinearLayout.LayoutParams(0, -1, 1f))
                            parent.addView(split, index.coerceAtMost(parent.childCount), originalParams)
                            surface!!.binding.bind()
                        }.onFailure {
                            val restore = restoreWideLayout
                            restoreWideLayout = null
                            runCatching { restore?.invoke() }
                            de.robv.android.xposed.XposedBridge.log("HyperPods native wide navigation: $it")
                        }
                    }
                    refreshCurrent()
                    restorePosition(stack.last(), ++restoreGeneration)
                }
                updateSidebarInsets()
            }
        }
        val request = {
            if (!queued && !closed) {
                queued = true
                parent.post { queued = false; update() }
            }
        }
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> request() }
        parent.addOnLayoutChangeListener(listener)
        removeWidthListener = { parent.removeOnLayoutChangeListener(listener) }
        requestWidthUpdate = request
        request()
    }

    private fun move(group: Any, target: Any) {
        val parent = call(group, "getParent") ?: root
        moved.add(group to parent)
        call(parent, "removePreference", group)
        call(target, "addPreference", group)
    }

    private fun addEntry(parent: Any, key: String, title: String, order: Int, summary: String? = null,
                         sidebar: Boolean = false): Any {
        val pref = HostUiReflection.newWithContext(preferenceClass, context)
        call(pref, "setKey", "hyperpods_page_entry_$key")
        call(pref, "setTitle", title)
        if (summary != null) call(pref, "setSummary", summary)
        call(pref, "setOrder", order)
        call(pref, "setPersistent", false)
        val listener = XposedHelpers.findClass(
            "androidx.preference.Preference\$OnPreferenceClickListener", preferenceClass.classLoader
        )
        call(pref, "setOnPreferenceClickListener", Proxy.newProxyInstance(listener.classLoader, arrayOf(listener)) { self, method, args ->
            HostProxies.objectMethod(self, method, args).let { if (it !== HostProxies.UNHANDLED) return@newProxyInstance it }
            if (method.name == "onPreferenceClick") {
                open(key, replaceTopLevel = sidebar)
                true
            } else null
        })
        call(parent, "addPreference", pref)
        entries.getOrPut(key) { arrayListOf() }.add(pref)
        return pref
    }

    fun open(key: String, replaceTopLevel: Boolean = false) {
        if (closed || transitioning || stack.last().key == key) return
        if (key !in pages) {
            // 动态页是"点目录行才建"的：构建闭包抛异常或这个 key 根本没注册时，原先静默 return，
            // 表现为点了目录行毫无反应、日志一行都没有。失败必须留痕。
            val builder = dynamicPages[key]
            if (builder == null) {
                Log.w(NAV_TAG, "open('$key') 被忽略：既没有静态页也没有注册动态页")
                return
            }
            runCatching { builder() }.onFailure {
                Log.w(NAV_TAG, "open('$key') 的动态页构建失败", it)
            }
            return
        }
        val next = pages[key] ?: return
        // Do not touch the stack until the destination is ready. Restore and sidebar use open too.
        try {
            details.populate(key, next.screen)
        } catch (t: Throwable) {
            Log.w(NAV_TAG, "Cannot prepare page $key", t)
            return
        }
        transition {
            if (key == "home") { stack.clear(); stack.add(home) }
            else {
                if (replaceTopLevel) { stack.clear(); stack.add(home) }
                stack.add(next)
            }
        }
    }

    fun back(): Boolean {
        if (closed || isHome) return false
        if (transitioning) return true
        transition { stack.removeAt(stack.lastIndex) }
        return true
    }

    private fun transition(change: () -> Unit) {
        val previous = ArrayList(stack)
        transitioning = true
        try {
            // 必须在 try 里：在外面抛出时 finally 不执行，transitioning 永远为 true，
            // back() 就恒返回 true —— 子页的返回键从此被吞掉。
            savePosition()
            onLeave()
            change()
            // 方向：栈变深 = 进入下一页（新内容从右滑入），变浅 = 返回（从左滑入）
            pendingForward = stack.size >= previous.size
            show()
        } catch (_: Throwable) {
            stack.clear()
            stack.addAll(previous)
            runCatching { show() }
        } finally {
            // Ignore duplicate taps from the same input frame.
            activity.window.decorView.post { transitioning = false }
        }
    }

    private fun layoutManager(): Any? = runCatching {
        call(call(fragment, "getListView")!!, "getLayoutManager")
    }.getOrNull()

    private data class HostViewport(val scroll: ViewGroup, val homeViews: List<Pair<View, Int>>,
                                    val kind: NativeScrollHost.Kind)

    private fun discoverViewport(): HostViewport? {
        val version = "rom=${Build.VERSION.INCREMENTAL} sdk=${Build.VERSION.SDK_INT} " +
            "build=${FeatureUiInjector.BUILD_MARK}"
        // hostViewport is lazy per navigator: an unsupported structure is reported once,
        // and never falls through to guessing an unrelated ancestor/header.
        fun unsupported(reason: String): HostViewport? {
            Log.w(NAV_TAG, "scroll host unsupported: $reason $version chain=${viewChain()}")
            return null
        }
        val list = runCatching { call(fragment, "getListView") as? View }.getOrNull()
            ?: return unsupported("no list")
        var branch = list
        var parent = branch.parent
        while (parent is ViewGroup) {
            val kind = NativeScrollHost.kindOf(parent.javaClass)
            if (kind != null) {
                val content = branch as? ViewGroup ?: return unsupported("no content group")
                var preferenceBranch = list
                while (preferenceBranch.parent !== content) {
                    preferenceBranch = preferenceBranch.parent as? View
                        ?: return unsupported("list not below content")
                }
                val index = content.indexOfChild(preferenceBranch)
                if (index < 0) return unsupported("list branch missing")
                Log.i(NAV_TAG, "scroll host=$kind class=${parent.javaClass.name} headers=$index $version")
                return HostViewport(parent, (0 until index).map {
                    content.getChildAt(it).let { view -> view to view.visibility }
                }, kind)
            }
            branch = parent
            parent = parent.parent
        }
        return unsupported("no supported scroll ancestor")
    }

    private fun savePosition() {
        cancelPositionRestore?.invoke()
        val page = stack.last()
        // 主页的滚动量就是阅读位置。收纳页只在用户真的滑过之后才覆盖，
        // 否则主页留下的 scrollY 会被记成这页"已经滑过"。
        if (NativeScrollPosition.shouldPersistScroll(isHome, pageScrolled)) {
            page.scroll = runCatching { layoutManager()?.let { call(it, "onSaveInstanceState") as? Parcelable } }.getOrNull()
            page.outerY = hostViewport?.scroll?.scrollY ?: 0
            page.outerTop = hostViewport?.scroll?.top
        }
        if (isHome) runCatching {
            val device = XposedHelpers.getObjectField(fragment, "mDevice")
            (runCatching { call(device, "getAlias") as? CharSequence }.getOrNull()
                ?: call(device, "getName") as? CharSequence)
        }.getOrNull()?.let { home.title = it }
        runCatching { actionBar()?.let { call(it, "getExpandState") as Int } }.getOrNull()
            ?.takeIf { it == 0 || it == 1 }?.let { page.expandState = it }
    }

    private fun show() {
        cancelPositionRestore?.invoke()
        val generation = ++restoreGeneration
        val page = stack.last()
        // 2026-10-20 flicker1：回主页时**先把我们加的顶部 padding 撤掉再换屏幕**。
        // 顺序反了就是"换屏后内容再往上跳一段"——用户看到的就是退出页面时闪一下。
        updateDetailCoordinateView()
        // 换屏这一下不要条目动画：宿主换 adapter 后会逐条重新绑定，动画在人眼里就是"一闪一闪"。
        suppressItemAnimator()
        // 2026-10-20 flicker2：**这才是"闪"的主因** —— 宿主容器上有 LayoutTransition
        // （`android:animateLayoutChanges`），换屏时它把"旧条目移除 + 新条目加入"做成淡入淡出，
        // 逐帧截下来就是 f064 旧内容 + 新标题、f066/f067 两边都只有 ~30% 不透明度的"灰糊"一屏，
        // 用户看到的就是一闪。换屏这 450ms 内把它摘掉，一次性换掉就好。
        suppressLayoutTransitions()
        // 2026-10-20 slide1：换屏做成**原生那种左右滑动**（旧画面淡出后退、新内容从另一侧滑入）。
        // 用户对比原生录屏：「第一个视频是原生的，丝滑优雅，你的这个和啥一样」——
        // 原生 24fps 录屏里换页占 8~10 帧（≈350ms 的位移+压暗），我们原来是**单帧硬切**，
        // 硬切在眼里就是"闪"。这里补上同款过渡；系统关掉动画（animator scale=0）时退回硬切。
        animateSwap(pendingForward) {
            // header（头图/电量）的显隐先于换屏做掉：回主页时滚动范围要先变长，
            // 后面的 scrollTo(保存位置) 才不会被夹到 0（那会"先闪一下最顶上"）。
            hostViewport?.homeViews?.forEach { (view, original) ->
                view.visibility = if (isHome) original else View.GONE
            }
            call(fragment, "setPreferenceScreen", page.screen)
            setTitle(page.title)
        }
        onScreen(page.screen)
        refreshCurrent()
        restorePosition(page, generation)
        shortPageSpring?.refresh()
        updateBackRegistration()
        clearListOverlay()
    }

    /**
     * 蒙层会在进页面之后才盖到列表上，所以不能只在 [show] 里清一次。
     * 绘制前检查，覆盖只 invalidate、不重新布局的迟到蒙层；不依赖宿主 AndroidX 的类型。
     * 健康时不复制卡片 drawable，也不改布局。detach/attach 时重新绑定窗口的观察器。
     */
    private fun watchListWash() {
        val list = runCatching { call(fragment, "getListView") as? ViewGroup }.getOrNull() ?: return
        if (washList !== list) {
            releaseWashWatch()
            washList = list
            washDrawWatch = ViewTreeObserver.OnPreDrawListener {
                checkListWashSafely()
                true
            }
            val attach = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    if (!closed) {
                        bindWashDrawWatch()
                        checkListWashSafely()
                    }
                }
                override fun onViewDetachedFromWindow(view: View) = releaseWashDrawWatch()
            }
            washAttachWatch = attach
            list.addOnAttachStateChangeListener(attach)
            Log.i(NAV_TAG, "list wash watch: ${list.javaClass.name}")
            if (Log.isLoggable(NAV_TAG, Log.DEBUG)) {
                list.postDelayed({ if (!closed && washList === list && nightNow()) dumpCardGroups(list) }, 1000L)
            }
        }
        bindWashDrawWatch()
        checkListWashSafely()
    }

    private fun checkListWashSafely() {
        if (closed) return
        runCatching { correctListWash() }.onFailure {
            if (!washFailureLogged) {
                washFailureLogged = true
                Log.w(NAV_TAG, "list wash check failed", it)
            }
        }
    }

    private fun bindWashDrawWatch() {
        // Skip per-frame pre-draw callbacks entirely in light mode where the wash bug cannot occur.
        if (!nightNow()) {
            releaseWashDrawWatch()
            return
        }
        val observer = washList?.viewTreeObserver ?: return
        val listener = washDrawWatch ?: return
        if (washObserver === observer && observer.isAlive) return
        releaseWashDrawWatch()
        if (observer.isAlive) {
            observer.addOnPreDrawListener(listener)
            washObserver = observer
        }
    }

    private fun releaseWashDrawWatch() {
        val listener = washDrawWatch ?: return
        val original = washObserver
        val current = washList?.viewTreeObserver
        // 未 attach 时的浮动观察器可能已经合并进窗口；两边都检查，防止重复监听或泄漏。
        if (original?.isAlive == true) original.removeOnPreDrawListener(listener)
        if (current !== original && current?.isAlive == true) current.removeOnPreDrawListener(listener)
        washObserver = null
    }

    private fun releaseWashWatch() {
        val list = washList
        releaseWashDrawWatch()
        washAttachWatch?.let { listener -> list?.removeOnAttachStateChangeListener(listener) }
        washList = null
        washDrawWatch = null
        washAttachWatch = null
    }

    private fun correctListWash() {
        if (washPass || closed || !nightNow()) return
        washPass = true
        try {
            val list = washList ?: return
            val protectedViews = protectedSurfaces()
            val notes = washNotes
            var cursor: View? = list
            var depth = 0
            while (cursor != null && depth < 8) {
                if (isProtectedSurface(cursor, protectedViews)) break
                stripWashLayers(cursor)?.let { notes.add(it) }
                if (cursor === list) restoreRows(list, protectedViews)
                val parent = cursor.parent as? View ?: break
                // 父层已经包住聆听模式卡或头图时停住。当前层还没包住它们，必须先查过。
                if (isProtectedSurface(parent, protectedViews) || protectsASibling(parent, cursor, protectedViews)) break
                cursor = parent
                depth++
            }
            if (notes.isNotEmpty() && !washLogged) {
                Log.i(NAV_TAG, "list wash removed: ${notes.joinToString("; ")}")
                washLogged = true
            }
        } finally {
            washNotes.clear()
            washProtected.clear()
            washPass = false
        }
    }

    private fun nightNow(): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (washNightCheckedAt == Long.MIN_VALUE || now - washNightCheckedAt >= 1000L) {
            // 插件 resources 的 uiMode 在系统深色时会误报浅色，使用已有的系统级判定。
            washNight = NightMode.isNight(context)
            washNightCheckedAt = now
        }
        return washNight
    }

    internal fun onHostUiAvailable() {
        if (!closed) {
            watchListWash()
            optimizeStaticHeaderCards()
        }
    }

    /** The viewport owns a fixed set of header roots. Never rescan it on state pushes. */
    private fun optimizeStaticHeaderCards() {
        if (closed || headerCardsChecked) return
        val viewport = hostViewport ?: return
        headerCardsChecked = true
        for ((header, _) in viewport.homeViews) {
            runCatching { visitHeader(header, 0) }.onFailure {
                Log.w(NAV_TAG, "Header optimization skipped: ${it.javaClass.simpleName}")
            }
        }
    }

    private fun visitHeader(view: View, depth: Int) {
        if (depth > 8 || view !is ViewGroup || view is me.hyperpods.bridge.ui.IosSegmented ||
            view.javaClass.name.endsWith(".RecyclerView")) return
        if (isClassOrSuper(view.javaClass, "androidx.cardview.widget.CardView")) {
            // CardView on this host uses View.elevation. Preserve radius, padding, Z animation
            // and child layers; only touch an idle, opaque card, never the artwork itself.
            if (view.isPressed || view.isClickable || view.stateListAnimator != null ||
                view.hasTransientState() || view.animation != null || view.translationZ != 0f ||
                view.alpha != 1f || view.layerType == View.LAYER_TYPE_SOFTWARE) return
            val elevation = view.elevation
            val hardwareLayer = view.layerType == View.LAYER_TYPE_HARDWARE
            if (elevation > 0f) {
                view.elevation = 0f
                headerCardRestores += { if (view.elevation == 0f) view.elevation = elevation }
            }
            if (hardwareLayer) {
                view.setLayerType(View.LAYER_TYPE_NONE, null)
                headerCardRestores += {
                    if (view.layerType == View.LAYER_TYPE_NONE) view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                }
            }
            Log.d(NAV_TAG, "Static header card: elevation=$elevation hardwareLayer=$hardwareLayer")
            return
        }
        for (i in 0 until view.childCount) visitHeader(view.getChildAt(i), depth + 1)
    }

    private fun isClassOrSuper(type: Class<*>, targetName: String): Boolean {
        var cur: Class<*>? = type
        while (cur != null) {
            if (cur.name == targetName) return true
            cur = cur.superclass
        }
        return false
    }

    /** 每个页面实例最多两次（仅深色排查蒙灰用），不读行文本、设备信息或整棵 drawable 树。 */
    private fun dumpCardGroups(list: ViewGroup) {
        if (!nightNow() || cardGroupDiagCount >= 2) return
        cardGroupDiagCount++
        runCatching {
            val count = call(list, "getItemDecorationCount") as? Int ?: return
            for (i in 0 until minOf(count, 4)) {
                val frame = call(list, "getItemDecorationAt", i) ?: continue
                if (frame.javaClass.name != "miuix.preference.PreferenceFragment\$FrameDecoration") continue
                val groups = declaredMember(frame, "mCardGroups") as? List<*> ?: continue
                val rects = groups.take(20).mapNotNull { group -> group?.let {
                    "${declaredMember(it, "rectF")}:${declaredMember(it, "type")}"
                } }
                Log.i(NAV_TAG, "card groups ${stack.last().key}: ${rects.joinToString()}")
            }
        }.onFailure { Log.w(NAV_TAG, "card group diagnostic failed: $it") }
    }

    private fun protectedSurfaces(): List<View> {
        inlineListeningView?.let(washProtected::add)
        val headers = hostViewport?.homeViews
        if (headers != null) for (i in headers.indices) washProtected.add(headers[i].first)
        return washProtected
    }

    private fun isProtectedSurface(view: View, protectedViews: List<View>): Boolean {
        for (i in 0 until protectedViews.size) if (protectedViews[i] === view) return true
        return false
    }

    /** 父视图还包着聆听模式卡或头图时，不再往上改，避免把那张深色卡一起动了。 */
    private fun protectsASibling(parent: View, via: View, protectedViews: List<View>): Boolean {
        for (i in 0 until protectedViews.size) {
            val target = protectedViews[i]
            if (isDescendantOrSelf(target, parent) && !isDescendantOrSelf(target, via)) return true
        }
        return false
    }

    private fun isDescendantOrSelf(target: View, ancestor: View): Boolean {
        var cursor: View? = target
        while (cursor != null) {
            if (cursor === ancestor) return true
            cursor = cursor.parent as? View
        }
        return false
    }

    private fun restoreRows(list: ViewGroup, protectedViews: List<View>) {
        val notes = washNotes
        for (index in 0 until list.childCount) {
            val row = list.getChildAt(index)
            if (isProtectedSurface(row, protectedViews)) continue
            restoreWashedCard(row)?.let { notes.add(it) }
            if (row is ViewGroup) {
                for (child in 0 until row.childCount) {
                    val nested = row.getChildAt(child)
                    if (!isProtectedSurface(nested, protectedViews)) restoreWashedCard(nested)?.let { notes.add(it) }
                }
            }
        }
    }

    private fun stripWashLayers(view: View): String? {
        val foreground = view.foreground
        val foregroundNote = foreground?.let { removeIfWash(it, "fg") }
        if (foregroundNote != null) view.foreground = null
        val background = view.background
        val backgroundNote = background?.let { removeIfWash(it, "bg") }
        if (backgroundNote != null) view.background = null
        val overlayNote = stripWashOverlay(view)
        if (foregroundNote == null && backgroundNote == null && overlayNote == null) return null
        return listOfNotNull(foregroundNote, backgroundNote, overlayNote).joinToString(", ").ifEmpty { null }
    }

    private fun removeIfWash(drawable: Drawable, kind: String): String? {
        val color = solidArgb(drawable) ?: return null
        if (!ListWashPolicy.isWashLayer(color)) return null
        return "$kind ${drawable.javaClass.simpleName} alpha=${ListWashPolicy.alphaNumerator(color)}/255"
    }

    private fun stripWashOverlay(view: View): String? = runCatching {
        // Read mOverlay via cached reflection first so Views without an overlay never lazily allocate one.
        val existingOverlay = if (HostViewQuery.findField(View::class.java, "mOverlay") != null) {
            declaredMember(view, "mOverlay") as? android.view.ViewOverlay ?: return null
        } else {
            view.overlay ?: return null
        }
        // Android 15/compileSdk 35 的实际字段是 mOverlayViewGroup；旧字段名查不到会整条静默跳过。
        val host = declaredMember(existingOverlay, "mOverlayViewGroup")
            ?: declaredMember(existingOverlay, "mOverlayView")
            ?: run {
                if (!washOverlayUnavailableLogged) {
                    washOverlayUnavailableLogged = true
                    Log.w(NAV_TAG, "list wash overlay unavailable: ${existingOverlay.javaClass.name}")
                }
                return null
            }
        val drawables = declaredMember(host, "mDrawables") as? MutableList<*> ?: return null
        if (drawables.isEmpty()) return null
        val doomed = drawables.filterIsInstance<Drawable>().filter { drawable ->
            val color = solidArgb(drawable)
            color != null && ListWashPolicy.isWashLayer(color)
        }
        if (doomed.isEmpty()) return null
        doomed.forEach { drawable -> existingOverlay.remove(drawable) }
        val first = doomed.first()
        val color = solidArgb(first)
        val alpha = if (color == null) "?" else "${ListWashPolicy.alphaNumerator(color)}/255"
        "overlay ${first.javaClass.simpleName} alpha=$alpha"
    }.getOrNull()

    /** 只改已经变成发病色的那一层，并先复制，避免改到宿主共享的 drawable。 */
    private fun restoreWashedCard(view: View): String? {
        val background = view.background ?: return null
        val before = solidArgb(background) ?: return null
        if (ListWashPolicy.restoredCard(night = true, before) == null) return null
        val copy = background.constantState?.newDrawable()?.mutate() ?: return null
        if (!paintWashed(copy)) return null
        view.background = copy
        return "row ${copy.javaClass.simpleName} #${Integer.toHexString(before)} → #242424"
    }

    private fun paintWashed(drawable: Drawable): Boolean {
        var changed = false
        fun walk(node: Drawable) {
            when (node) {
                is ColorDrawable -> {
                    val next = ListWashPolicy.restoredCard(night = true, node.color) ?: return
                    node.color = next
                    changed = true
                }
                is GradientDrawable -> {
                    val current = node.color?.defaultColor ?: return
                    val next = ListWashPolicy.restoredCard(night = true, current) ?: return
                    node.setColor(next)
                    changed = true
                }
                is InsetDrawable -> node.drawable?.let { walk(it) }
                is LayerDrawable -> {
                    for (index in 0 until node.numberOfLayers) walk(node.getDrawable(index))
                }
                is RippleDrawable -> {
                    for (index in 0 until node.numberOfLayers) node.getDrawable(index)?.let { walk(it) }
                }
            }
        }
        walk(drawable)
        return changed
    }

    private fun solidArgb(drawable: Drawable): Int? = unwrapColor(drawable, 0)

    private fun unwrapColor(drawable: Drawable, depth: Int): Int? {
        if (depth > 4) return null
        return when (drawable) {
            is ColorDrawable -> drawable.color
            is GradientDrawable -> drawable.color?.defaultColor
            is InsetDrawable -> drawable.drawable?.let { unwrapColor(it, depth + 1) }
            is LayerDrawable -> (0 until drawable.numberOfLayers).firstNotNullOfOrNull { index ->
                unwrapColor(drawable.getDrawable(index), depth + 1)
            }
            is RippleDrawable -> (0 until drawable.numberOfLayers).firstNotNullOfOrNull { index ->
                drawable.getDrawable(index)?.let { unwrapColor(it, depth + 1) }
            }
            else -> null
        }
    }

    private fun declaredMember(target: Any, name: String): Any? =
        HostViewQuery.getFieldAny(target, name)

    // ── 换屏动画（原生同款：旧画面淡出后退 + 新内容滑入）────────────────────────────

    /** 下一次 `show()` 的方向：true = 进入下一页（新内容从右滑入），false = 返回（从左滑入）。 */
    private var pendingForward = true
    /** 正在做换屏动画时，[restorePosition] 不要再把列表隐藏（会被动画盖住，隐藏反而露空）。 */
    private var animatingSwap = false
    private var runningTransition: android.animation.AnimatorSet? = null
    private var removeSwapStarter: (() -> Unit)? = null
    /** 换屏动画代次：迟到的 preDraw 启动器看到代次变了就自我作废。 */
    private var swapGen = 0
    /**
     * 换屏动画的现场（覆盖层、快照、被我们改过的 clipChildren）。
     *
     * 这些原先是 animateSwap 的局部变量，只能由动画结束回调或 preDraw 启动器回收。
     * 如果那一帧没画出来（换页瞬间页面被销毁 / 窗口不再绘制 / close() 在启动器跑之前到来），
     * 覆盖层会永远留在 android.R.id.content 上（一张 1280×2772 的 ARGB 快照约 14MB），
     * 而 clipChildren 一直留在 true。存成字段后 [retireSwapArtifacts] 才能兜住这条路径。
     */
    private var swapOverlay: android.widget.ImageView? = null
    private var swapParent: android.view.ViewGroup? = null
    private var swapSnapshot: android.graphics.Bitmap? = null
    private var swapPrevClip: Boolean? = null
    /** 本轮"位置还原"期间用户是否已经上手（一上手就停掉所有纠正，见 [installTouchWatcher]）。 */
    private var restoreUserTouched = false
    private var touchWatch: XC_MethodHook.Unhook? = null
    /** 当前页出现过超过 touch slop 的移动。点按不算，宿主自己改的 scrollY 也不算。 */
    private var pageScrolled = false
    private var gestureDownX = 0f
    private var gestureDownY = 0f
    private var gestureSlop = 0

    /** 回收还没走完的换屏现场；没有就什么都不做（幂等）。 */
    private fun retireSwapArtifacts() {
        val overlay = swapOverlay
        val parent = swapParent
        val snapshot = swapSnapshot
        val prevClip = swapPrevClip
        swapOverlay = null
        swapParent = null
        swapSnapshot = null
        swapPrevClip = null
        runCatching { overlay?.let { view -> parent?.removeView(view) } }
        runCatching { snapshot?.recycle() }
        runCatching { if (parent != null && prevClip != null) parent.clipChildren = prevClip }
    }

    /** Stop only this navigator's work; callers decide the current root's presentation. */
    private fun cancelSwapWork() {
        swapGen++
        removeSwapStarter?.invoke()
        removeSwapStarter = null
        runningTransition?.let { animation ->
            animation.removeAllListeners()
            animation.cancel()
        }
        runningTransition = null
        retireSwapArtifacts()
        animatingSwap = false
    }

    private fun systemAnimationsEnabled(): Boolean = runCatching {
        android.provider.Settings.Global.getFloat(
            context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) > 0f
    }.getOrDefault(true)

    private fun clearTransientPressedState(root: View, depth: Int = 0) {
        if (depth > 12) return
        if (root.isPressed) {
            root.isPressed = false
            root.background?.jumpToCurrentState()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) root.foreground?.jumpToCurrentState()
            root.refreshDrawableState()
        } else if (root.background != null || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && root.foreground != null)) {
            root.background?.jumpToCurrentState()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) root.foreground?.jumpToCurrentState()
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) clearTransientPressedState(root.getChildAt(i), depth + 1)
        }
    }

    private fun animateSwap(forward: Boolean, swap: () -> Unit) {
        // 2026-10-20 slide4：**连标题栏一起滑**。原生换页是整个窗口在动（旧页的标题栏也一起退场），
        // 我们之前只滑内容区，标题是瞬切 —— 抖音/系统那种"整屏推走"的顺滑感就差这一块。
        // 窗口内容根 = `android.R.id.content`（ActionBar + 页面都在里面），拿不到再退回只滑内容区。
        val windowRoot = runCatching {
            activity.window.decorView.findViewById<View>(android.R.id.content) as? ViewGroup
        }.getOrNull()
        val scroll = hostViewport?.scroll
        val sliding: View? = windowRoot ?: scroll
        val parent = sliding?.parent as? ViewGroup
        if (sliding == null || parent == null || sliding.width <= 0 || sliding.height <= 0 ||
            !systemAnimationsEnabled()
        ) {
            cancelSwapWork()
            sliding?.translationX = 0f
            swap()
            return
        }
        val hadSwapPresentation = swapOverlay != null || runningTransition != null
        // Clear pressed/ripple states before capturing so MIUIX's rectangular highlight never bleeds
        // past rounded card corners inside the outgoing transition snapshot.
        runCatching { clearTransientPressedState(if (hadSwapPresentation) parent else sliding) }
        val snapshot = runCatching {
            // Half-res RGB_565 cuts transition snapshot RAM by 8x and software draw/upload cost by ~4x.
            val bmpW = (sliding.width * 0.5f).toInt().coerceAtLeast(1)
            val bmpH = (sliding.height * 0.5f).toInt().coerceAtLeast(1)
            val bmp = android.graphics.Bitmap.createBitmap(
                bmpW, bmpH, android.graphics.Bitmap.Config.RGB_565
            )
            val canvas = android.graphics.Canvas(bmp)
            canvas.scale(bmpW.toFloat() / sliding.width, bmpH.toFloat() / sliding.height)
            // 先把背景画满（内容短时下半截不会透明），再按滚动量平移。
            // `View.draw()` 不会替我们应用 scrollY（滚动偏移是父容器画子 view 时加的），
            // 所以只滑内容区的兜底路径必须自己 translate。
            runCatching {
                val ta = context.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground))
                ta.getDrawable(0)?.let { bg ->
                    bg.setBounds(0, 0, sliding.width, sliding.height)
                    bg.draw(canvas)
                }
                ta.recycle()
            }
            if (hadSwapPresentation) {
                // A fast reversal must capture what is currently visible: both the translated
                // new root and the old overlay, not the root's untransformed target image.
                canvas.translate(-sliding.left.toFloat(), -sliding.top.toFloat())
                parent.draw(canvas)
            } else {
                if (scroll != null && sliding === scroll) {
                    canvas.translate(-scroll.scrollX.toFloat(), -scroll.scrollY.toFloat())
                }
                sliding.draw(canvas)
            }
            bmp
        }.getOrNull()
        // Capture first, then cancel without end(): ending would snap the old root to its
        // target, and its callbacks could otherwise reset a newer transition's properties.
        cancelSwapWork()
        sliding.translationX = 0f
        if (snapshot == null) {
            swap()
            return
        }
        animatingSwap = true
        val gen = swapGen
        val overlay = android.widget.ImageView(context)
        overlay.setImageBitmap(snapshot)
        overlay.scaleType = android.widget.ImageView.ScaleType.FIT_XY
        // 滑动期间打开裁切：旧画面要"滑出屏幕"，不裁会盖到别的地方
        val prevClip = parent.clipChildren
        parent.clipChildren = true
        parent.addView(overlay, ViewGroup.LayoutParams(sliding.width, sliding.height))
        swapOverlay = overlay
        swapParent = parent
        swapSnapshot = snapshot
        swapPrevClip = prevClip
        /** 只回收**自己这次**的现场：更新的换屏已经接手时不要动它。 */
        fun retireOwnArtifacts() {
            if (swapOverlay === overlay) retireSwapArtifacts()
        }
        overlay.translationX = sliding.left.toFloat()
        overlay.translationY = sliding.top.toFloat()
        swap()
        // 整屏推走（原生 f109→f113：旧页从 0 一路退到屏幕外）
        val dist = sliding.width.toFloat()
        val dir = if (forward) 1f else -1f
        sliding.translationX = dir * dist
        val dur = 320L
        val interp = android.view.animation.DecelerateInterpolator(1.35f)
        fun anim(target: View, prop: android.util.Property<View, Float>, to: Float) =
            android.animation.ObjectAnimator.ofFloat(target, prop, to).apply {
                duration = dur
                interpolator = interp
            }
        /**
         * 2026-10-20 slide3：**等新页真的布好再开滑**（`setPreferenceScreen` 之后列表要等下一趟
         * measure/layout 才绑定子项，同一帧就开滑会看到"空卡"）。
         */
        val startAnimators = {
            val oldOut = android.animation.AnimatorSet().apply {
                playTogether(
                    anim(overlay, View.TRANSLATION_X, overlay.translationX - dir * dist),
                    anim(overlay, View.ALPHA, 0.85f)
                )
            }
            val newIn = android.animation.AnimatorSet().apply {
                playTogether(anim(sliding, View.TRANSLATION_X, 0f))
            }
            val set = android.animation.AnimatorSet().apply {
                playTogether(oldOut, newIn)
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        retireOwnArtifacts()
                        if (gen != swapGen || closed || runningTransition !== animation) return
                        runCatching { sliding.translationX = 0f }
                        animatingSwap = false
                        runningTransition = null
                    }
                })
            }
            runningTransition = set
            set.start()
        }
        val vto = sliding.viewTreeObserver
        val starter = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                runCatching { if (vto.isAlive) vto.removeOnPreDrawListener(this) }
                if (gen != swapGen || closed) {
                    // A stale starter owns only its old artifacts, never the shared root.
                    retireOwnArtifacts()
                    return true
                }
                removeSwapStarter = null
                runCatching { startAnimators() }.onFailure {
                    if (gen == swapGen && !closed) {
                        sliding.translationX = 0f
                        retireOwnArtifacts()
                        animatingSwap = false
                    }
                }
                return true
            }
        }
        vto.addOnPreDrawListener(starter)
        removeSwapStarter = { runCatching { if (vto.isAlive) vto.removeOnPreDrawListener(starter) }; Unit }
        sliding.postInvalidateOnAnimation()
    }

    /**
     * 2026-10-19 layout2b：真机上偶发「整片列表被蒙一层灰」。
     *
     * 像素：卡片 `#242424` → `#5e5e5e`、黑底 → `#434343`，约 26% 的白只盖列表。
     * 进页面时清一次前景挡不住，蒙层是之后才加上的。真正的检查在 [watchListWash]。
     * 只有主动开启调试日志时才读取内容树和卡片分组，日常首滑不排队做诊断。
     */
    private fun clearListOverlay() {
        watchListWash()
        if (!Log.isLoggable(NAV_TAG, Log.DEBUG)) return
        washList?.postDelayed({ if (!closed && nightNow()) washList?.let { dumpCardGroups(it) } }, 1200L)
        if (isHome && overlayDiagCount < 4) {
            overlayDiagCount++
            dumpContentViews()
        }
    }

    /** 把滚动内容里的每个子 view（类名/尺寸/可见性/背景/alpha）打一行日志 —— 定位「蒙灰」用。 */
    private fun dumpContentViews() {
        runCatching {
            val content = hostViewport?.scroll?.getChildAt(0) as? ViewGroup ?: return
            val body = StringBuilder()
            val n = minOf(content.childCount, 12)
            for (i in 0 until n) {
                val v = content.getChildAt(i)
                body.append("\n  #").append(i).append(' ').append(v.javaClass.simpleName)
                    .append(' ').append(v.width).append('x').append(v.height)
                    .append(" vis=").append(v.visibility).append(" alpha=").append(v.alpha)
                    .append(" bg=").append(v.background?.javaClass?.simpleName ?: "-")
                if (v is ViewGroup) {
                    body.append(" fg=").append(v.foreground?.javaClass?.simpleName ?: "-")
                }
            }
            Log.i(NAV_TAG, "content tree (${content.childCount} children):$body")
        }.onFailure { Log.w(NAV_TAG, "dump content tree failed: $it") }
    }

    private fun actionBar(): Any? = runCatching { call(fragment, "getActionBar") }.getOrNull()
        ?: runCatching { call(activity, "getAppCompatActionBar") }.getOrNull()
        ?: runCatching { call(activity, "getSupportActionBar") }.getOrNull()

    private fun updateDetailCoordinateView() {
        val viewport = hostViewport ?: return
        val scroll = viewport.scroll
        if (isHome) {
            restoreDetailInsets?.invoke()
            restoreDetailInsets = null
            detailCoordinateView = null
            detailOriginalPadding = null
        } else if (detailCoordinateView == null) {
            val left = scroll.paddingLeft
            val top = scroll.paddingTop
            val right = scroll.paddingRight
            val bottom = scroll.paddingBottom
            val clip = scroll.clipToPadding
            detailOriginalPadding = NativeLayoutPolicy.Padding(left, top, right, bottom)
            restoreDetailInsets = {
                // shift1：让位改用 translationY，收尾必须清零，否则回主页会整体偏下一截
                scroll.translationY = 0f
                if (viewport.kind == NativeScrollHost.Kind.ANDROIDX) {
                    scroll.setPadding(left, top, right, bottom)
                    scroll.clipToPadding = clip
                } else {
                    // MIUIX implements NestedContentInsetObserver and owns its padding.
                    // Reapplying the entry-time padding would overwrite later host insets.
                    runCatching { call(activity, "requestDispatchContentInset") }
                }
            }
            detailCoordinateView = scroll
            runCatching { call(activity, "requestDispatchContentInset") }
        }
        // 只测量，不改 padding：进页的头几帧几何还在变，这时动 padding 就是"一闪一闪"的来源
        applyDetailInsets(apply = false)
    }

    /**
     * 顶部内边距的收口。
     *
     * 2026-10-20 flicker1：上一版在**每一帧**都按 `inset.top - scroll.top` 重算 padding，
     * 而进页的头几帧 `scroll.top` 还在宿主手里变（0 ↔ 331）→ padding 跟着 331↔0 来回跳，
     * 用户看到的就是「打开/退出页面一闪一闪」。
     *
     * 现在把"测量"和"落地"拆开：
     *  · 进页头几帧 / 250ms：**只测量**（`apply = false`），绝不动 padding；
     *  · 500ms / 800ms：宿主位置已稳定，**只在确实需要时**动一次 padding（值不变就不 setPadding，
     *    setPadding 本身会触发一次 layout，是可见跳动的来源）。
     */
    /**
     * 顶部让位：**用平移，不再用 padding**。
     *
     * 2026-10-20 shift1：padding 会把**滚动范围**也一起加大 —— 短页面（控制与手势只有 3 行）
     * 因此变成"还能往下滑"（用户：「一共就这些功能，为什么还能下滑」），而且它会把 scrollY 顶到
     * 331 并被 `savePosition` 存下来，下次进页又从 331 开始（第一行被切）。
     * 改成 `translationY = 被标题栏压住的高度`：只是视觉让位，不动滚动范围、不动 scrollY。
     * 命中测试follows translation ✓；宿主排好了（overlap=0）就是 0，padfix3 的"别凭空留白"不回潮。
     */
    private fun applyDetailInsets(apply: Boolean = true) {
        val scroll = detailCoordinateView as? ViewGroup ?: return
        val original = detailOriginalPadding ?: return
        val inset = runCatching { call(activity, "getContentInset") as? Rect }.getOrNull() ?: return
        /**
         * 2026-10-20 barfix1：让位量 = **当前标题栏真实下沿** − 内容顶边，不是 `getContentInset().top`。
         *
         * 真机日志（blank2 装机后，进「音频与路径」「无障碍」「控制与手势」）：
         *   `NestedScrollView:top=0, y=0, ty=331.0`  ← 我们按展开态 331 平移了
         * 而页面此刻是**收起态**标题栏（下沿 ≈176），于是顶上多出 `331-176 ≈ 155` 的空白 ——
         * 录屏逐帧量第一张卡上沿：正常 175，出问题时 329/330，差值正是 155。
         * `getContentInset().top` 是**展开态**的高度常量，用它给收起态让位必然多补。
         *
         * 现在改用宿主实际的标题栏 view 下沿（`ActionBarOverlayLayout` 里那个不含内容的子 view），
         * 收起/展开自动跟手，宿主已经排好（`scroll.top ≥ 栏下沿`）时就是 0。
         */
        val barBottom = hostBarBottom()
        val overlap = (barBottom - scroll.top).coerceAtLeast(0)
        lastOverlap = overlap
        scroll.clipToPadding = false
        // blank1：几何**连续两次测到同一个值**才认为稳定（只影响日志噪声与后续判断）
        val sameAsLast = overlap == measuredOverlap
        measuredOverlapHits = if (sameAsLast) measuredOverlapHits + 1 else 1
        measuredOverlap = overlap
        /**
         * 2026-10-20 nodetail1：**不再自己做任何顶部补偿（padding / translationY 都不做）**。
         *
         * 取舍依据（三轮录屏逐帧 + 真机日志）：
         *  · 空白只在我们补偿之后出现：`ty=331` 的帧里第一张卡在 711px，正常帧在 378px，差值正好 331；
         *    也就是说**宿主自己把内容排在了正确位置**，我们那次平移是纯粹的破坏。
         *  · 而"内容被标题栏压住"的原始诉求（layout2c）已经由别的手段解决：不再强制收起标题（layout2d 回退）、
         *    位置还原窗口（layout2c/2d）、以及换页动画期间的遮蔽。
         *  · 三次尝试（padding → translationY → 取真实栏高）都没能稳定地判断"宿主到底排好了没有"：
         *    `scroll.top` / `getContentInset().top` / ActionBarOverlayLayout 子 view 的 bottom 在收起态的
         *    数值互相对不上（331 vs 224 vs 240），凭它们算，错一次就是一条空白。
         *
         * 所以：**宁可偶尔"内容顶到标题栏下沿"也不凭空留白**。只测量、只记日志，
         * 下次真出现"被压住"时，日志里的 `inset(top=…) barBottom=… scrollTop=… listTop=` 就是判据。
         */
        if (scroll.translationY != 0f) scroll.translationY = 0f
        if (insetDebugCount < 5) {
            insetDebugCount++
            Log.i(
                NAV_TAG,
                "detail inset: original(top=${original.top}) inset(top=${inset.top} " +
                    "bottom=${inset.bottom}) barBottom=$barBottom scrollTop=${scroll.top} " +
                    "listTop=${listTopOnScreen()} overlap=$overlap (补偿已停用) " +
                    "scroll=${scroll.javaClass.simpleName}"
            )
        }
    }

    /** 列表在**屏幕坐标系**里的 y（用于和标题栏位置对照；已扣掉我们自己的位移）。 */
    private fun listTopOnScreen(): Int = runCatching {
        val list = call(fragment, "getListView") as? View ?: return 0
        val loc = IntArray(2)
        list.getLocationOnScreen(loc)
        loc[1] - (hostViewport?.scroll?.translationY?.toInt() ?: 0)
    }.getOrDefault(0)

    /** 最近一次量到的"被标题栏压住的高度"（诊断用）。 */
    private var lastOverlap = 0
    /** blank1：几何稳定性判据 —— 同一个 overlap 连续测到几次。 */
    private var measuredOverlap = -1
    private var measuredOverlapHits = 0

    /**
     * 宿主标题栏的**真实下沿**（与 `scroll.top` 同一坐标系，相对窗口内容区）。
     *
     * 做法：从滚动容器往上找到 `ActionBarOverlayLayout`，取"不包含内容"的那个可见子 view 的 `bottom`
     * （收起态 ≈176、展开态 ≈331）。拿不到就退回 `getContentInset().top`（展开态）——宁可多补一点，
     * 也不把内容塞到标题栏底下。
     */
    private fun hostBarBottom(): Int {
        val insetTop = runCatching { call(activity, "getContentInset") as? Rect }.getOrNull()?.top ?: 0
        return runCatching {
            val scroll = hostViewport?.scroll ?: return insetTop
            var node: View = scroll
            var box: ViewGroup? = null
            var guard = 0
            while (guard++ < 12) {
                val parent = node.parent as? View ?: break
                if (parent.javaClass.simpleName == "ActionBarOverlayLayout") {
                    box = parent as ViewGroup
                    break
                }
                node = parent
            }
            val overlay = box ?: return insetTop
            var best = 0
            for (i in 0 until overlay.childCount) {
                val child = overlay.getChildAt(i)
                if (child.visibility != View.VISIBLE || child.height <= 0) continue
                if (child === node || isAncestor(child, scroll)) continue
                best = maxOf(best, child.bottom)
            }
            if (best > 0) best else insetTop
        }.getOrDefault(insetTop)
    }

    private fun isAncestor(candidate: View, of: View): Boolean {
        var node: View? = of
        var guard = 0
        while (node != null && guard++ < 16) {
            if (node === candidate) return true
            node = node.parent as? View
        }
        return false
    }

    /**
     * 换屏时临时摘掉列表父链上的 `LayoutTransition`（约 450ms 后还原）。
     *
     * 与 [suppressItemAnimator] 是两套机制：ItemAnimator 管单条目的增删动画，
     * LayoutTransition（`android:animateLayoutChanges="true"`）管**容器级**子 view 的进退场。
     * 逐帧证据（用户录屏 24fps f064~f068）：换屏后先是"新标题 + 旧行"，紧接着两帧两边都
     * 半透明（≈30%）的糊屏，最后才落到新内容 —— 正是 LayoutTransition 的交叉淡入淡出。
     */
    private fun suppressLayoutTransitions() {
        runCatching {
            val saved = arrayListOf<Pair<ViewGroup, android.animation.LayoutTransition>>()
            var view = runCatching { call(fragment, "getListView") as? View }.getOrNull()
            var depth = 0
            while (view is ViewGroup && depth < 6) {
                val lt = view.layoutTransition
                if (lt != null) {
                    saved += view to lt
                    view.layoutTransition = null
                }
                view = view.parent as? View
                depth++
            }
            if (saved.isEmpty()) return
            activity.window.decorView.postDelayed({
                saved.forEach { (group, lt) ->
                    runCatching { if (group.layoutTransition == null) group.layoutTransition = lt }
                }
            }, 450L)
            Log.i(NAV_TAG, "layout transitions suppressed on ${saved.size} containers")
        }.onFailure { Log.w(NAV_TAG, "suppress layout transitions failed: $it") }
    }

    /**
     * 换屏时临时关掉列表的条目动画（约 350ms 后还原）。
     *
     * 宿主换 `PreferenceScreen` 会把列表条目整批重新绑定，默认的 `DefaultItemAnimator` 会给
     * "新增/移除/移动"逐条做淡入淡出 —— 一屏十几行同时做，人眼看到的就是「一闪一闪」。
     * 换屏时把动画摘掉，视觉上就是"内容直接换掉"，这也是系统设置二级页本来的观感。
     */
    private fun suppressItemAnimator() {
        runCatching {
            val list = call(fragment, "getListView") as? View ?: return
            val original = call(list, "getItemAnimator") ?: return
            call(list, "setItemAnimator", null)
            activity.window.decorView.postDelayed({
                runCatching { if (!closed && call(list, "getItemAnimator") == null) call(list, "setItemAnimator", original) }
            }, 350L)
        }.onFailure { Log.w(NAV_TAG, "suppress item animator failed: $it") }
    }

    private var insetDebugCount = 0

    private fun updateSidebarInsets() {
        val sidebar = sidebarView ?: return
        val inset = runCatching { call(activity, "getContentInset") as? Rect }.getOrNull() ?: return
        if (sidebar.paddingTop != inset.top || sidebar.paddingBottom != inset.bottom) {
            sidebar.setPadding(sidebar.paddingLeft, inset.top, sidebar.paddingRight, inset.bottom)
        }
    }

    fun onHostGeometryChanged() {
        if (closed) return
        bindWashDrawWatch()
        applyDetailInsets()
        updateSidebarInsets()
        requestWidthUpdate?.invoke()
    }

    /**
     * MIUIX 用 offsetTopAndBottom 给已注册的容器让出标题栏，不是 padding / scrollY。
     * 换 PreferenceScreen 后的 layout 会重写 top，所以必须在布局后的预绘制里恢复，
     * 不能只在换页时调用一次。宿主自己按 inset + 当前标题伸缩量计算位置；未注册的祖先不动。
     */
    private fun restoreHostCoordinates() {
        actionBar()?.let { bar ->
            var view = runCatching { call(fragment, "getListView") as View }.getOrNull()
            while (view != null) {
                runCatching { call(bar, "resetCoordinateScrollView", view) }
                view = view.parent as? View
            }
        }
    }

    private fun restorePosition(page: Page, generation: Long) {
        // Width changes can enter without show(): retire the previous owner before this
        // restore hides the shared list and installs its own cancellation handle.
        cancelPositionRestore?.invoke()
        val decor = activity.window.decorView
        val observer = decor.viewTreeObserver
        val outerY = page.outerY
        val expandState = page.expandState
        val listState = page.scroll
        val userOwned = listState != null || outerY > 0
        // 新页从"没滑过"开始。上一页的手势已经在 savePosition 里用过了。
        pageScrolled = false
        runCatching { call(call(fragment, "getListView")!!, "stopScroll") }
        hostViewport?.scroll?.let { runCatching { call(it, "abortAnimatedScroll") } }
        if (!userOwned) hostViewport?.scroll?.scrollTo(0, 0)
        val target = { hostViewport?.scroll?.let {
            NativeScrollPosition.restore(outerY, page.outerTop, it.top)
        } ?: 0 }
        /**
         * 没滑过的收纳页和主页共用外层滚动。主页留下的大幅 scrollY 要在整个预绘制窗口，
         * 以及监听结束后的 250/500/800ms 里拉回顶部。已有用户位置的页面才受标题栏高度限制。
         */
        var frames = 0
        var settle = 0
        var lastY = Int.MIN_VALUE
        // 2026-10-20 flicker3：回主页时"先闪一下最顶上、再跳回我滑到的位置" ——
        // 保存位置在**内容高度还没变长**的那一帧会被夹到 0（范围不够），等宿主布局完再纠正，
        // 中间那一帧就是用户看到的"顶上"。这里在换位期间把列表**先隐藏**，等位置对上了再亮出来：
        // 用户看到的是"直接到原位置"，而不是"顶上闪一下再跳"。
        val listView = runCatching { call(fragment, "getListView") as? View }.getOrNull()
        // 有换屏动画时不要隐藏列表：滑动本身已经盖住了重排，隐藏反而会露出一片空
        val blankWhileRestoring = !animatingSwap && (listState != null || outerY > 0)
        if (blankWhileRestoring) runCatching { listView?.alpha = 0f }
        lateinit var listener: ViewTreeObserver.OnPreDrawListener
        var restoreAbandoned = false
        // 2026-10-20 bounce1：用类字段而不是局部变量，因为触摸监听是"一次性装好、长期复用"的
        restoreUserTouched = false
        // 逐帧监听结束（稳定两帧或满十帧）不等于放弃迟到纠正。
        // 宿主经常在那之后才把主页的 scrollY 写回来；250/500/800ms 仍要拉回顶部。
        lateinit var abandon: () -> Unit
        val ownsRestore = { cancelPositionRestore === abandon }
        val samePage = {
            !closed && generation == restoreGeneration && stack.lastOrNull() === page &&
                runCatching { call(fragment, "getListView") }.getOrNull() === listView
        }
        val restoreIsCurrent = { samePage() && ownsRestore() && !restoreAbandoned && !restoreUserTouched }
        val stopPreDraw = {
            if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            // ViewTreeObserver may already have taken an old listener for dispatch. It
            // may remove itself, never reveal a replacement owner's hidden host list.
            if (ownsRestore() && blankWhileRestoring) runCatching { listView?.alpha = 1f }
        }
        abandon = {
            restoreAbandoned = true
            stopPreDraw()
            if (ownsRestore()) cancelPositionRestore = null
        }
        val barHeight = { runCatching { actionBar()?.let { call(it, "getHeight") as Int } }.getOrNull() ?: 0 }
        fun correct(force: Boolean) {
            val scroll = hostViewport?.scroll
            // 用户一上手就**绝对不再纠位置**：之前 250/500/800ms 的迟到纠正会无条件
            // scrollTo(保存位置)，用户刚滑两下就被拽回去 —— 就是「退出来再滑一下会自动回弹」。
            if (scroll != null && restoreIsCurrent()) {
                // pagetop2：先恢复本帧被 layout 清掉的宿主坐标，再计算 scrollY 目标。
                // 只把 scrollY 清零不能修复 top=0、首行藏在标题栏后的情况。
                restoreHostCoordinates()
                if (!restoreIsCurrent()) return
                val want = target()
                val drift = scroll.scrollY - want
                val windowForce = force || frames < 2 || blankWhileRestoring
                val correctionAllowed = NativeScrollPosition.correctionAllowed(
                    drift, barHeight(), userOwned, windowForce, restoreUserTouched
                )
                if (!restoreIsCurrent()) return
                if (correctionAllowed) scroll.scrollTo(0, want)
                val nowY = scroll.scrollY
                if (nowY == want && lastY == want) settle++ else settle = 0
                lastY = nowY
            }
        }
        listener = ViewTreeObserver.OnPreDrawListener draw@{
            if (!restoreIsCurrent()) {
                abandon()
            } else {
                if (frames == 0) {
                    listState?.let { state -> runCatching { layoutManager()?.let { call(it, "onRestoreInstanceState", state) } } }
                        ?: runCatching { layoutManager()?.let { call(it, "scrollToPosition", 0) } }
                }
                if (!restoreIsCurrent()) { abandon(); return@draw true }
                // MIUIX coordinates title collapse separately from NestedScrollView.scrollY.
                // 只在第一帧设标题状态：每帧都设会让标题栏反复触发布局（又是一处闪烁来源）。
                if (frames == 0) {
                    runCatching {
                        actionBar()?.let { bar -> HostUiReflection.setExpandState(bar, expandState) }
                    }.onFailure { de.robv.android.xposed.XposedBridge.log("HyperPods native title restore: $it") }
                }
                if (!restoreIsCurrent()) { abandon(); return@draw true }
                // 只测量、不改 padding（见 applyDetailInsets 的注释）
                applyDetailInsets(apply = false)
                if (!restoreIsCurrent()) { abandon(); return@draw true }
                // 没滑过的页面不看这一档：correctionAllowed 会放行任意大的偏差。
                // 已有用户位置时，前两帧、隐藏还原期，以及下面的迟到纠正才放行大位移。
                correct(false)
                if (!restoreIsCurrent()) { abandon(); return@draw true }
                if (blankWhileRestoring && listView != null) {
                    val want = target()
                    val nowY = hostViewport?.scroll?.scrollY ?: want
                    // 位置对上（或兜底 3 帧）就把列表亮出来，避免长时间空白
                    if (nowY == want || frames >= 3) runCatching { listView.alpha = 1f }
                }
                if (frames == 0) {
                    de.robv.android.xposed.XposedBridge.log("HyperPods native position ${page.key} frame=1 " +
                        "outer=${hostViewport?.scroll?.scrollY}/${target()} expand=$expandState " +
                        "barHeight=${barHeight()} " + viewChain())
                }
                frames++
                if (settle >= 2 || frames >= 10) stopPreDraw() else decor.postInvalidateOnAnimation()
            }
            true
        }
        cancelPositionRestore = abandon
        // 用户一碰滚动区就收工：终止 preDraw 纠正、取消迟到纠正、把列表亮回来（不许和手指抢）
        installTouchWatcher()
        observer.addOnPreDrawListener(listener)
        decor.postInvalidateOnAnimation()
        // 迟到的补偿：宿主偶尔在动画/二次布局之后才把内容顶下去（或才排标题栏下的位置）。
        // 2026-10-20 flicker1：250ms 只测量；500ms / 800ms 才允许动一次让位（值没变就不动）。
        // 2026-10-20 blank1：**让位（translationY）必须和"位置纠正"分开两套闸** ——
        // 用户一摸屏幕我们就把 scrollY 纠正停了（bounce1），但让位是纯视觉对齐、不会和手指抢，
        // 所以它要继续跑；否则首帧宿主还没排好（top=0 → overlap=331）时给的 translationY 会一直留着，
        // 顶部就是一条空白，直到下次宿主几何变化才消失
        // —— 用户报的「第一次会有上面的空白，第二次我滑又没有了」正是这个。
        for (delay in longArrayOf(250L, 500L, 800L)) {
            decor.postDelayed({
                if (samePage()) applyDetailInsets(apply = delay >= 500L)
                if (restoreIsCurrent()) {
                    applyDetailInsets(apply = delay >= 500L)
                    correct(true)
                    de.robv.android.xposed.XposedBridge.log(
                        "HyperPods native position ${page.key} +${delay}ms " +
                            "outer=${hostViewport?.scroll?.scrollY}/${target()} " +
                            "top=${hostViewport?.scroll?.top} padTop=${hostViewport?.scroll?.paddingTop} " +
                            "overlap=$lastOverlap"
                    )
                }
            }, delay)
        }
    }

    /**
     * 装一次触摸监听：用户一旦按在滚动区上，立刻把本轮"位置还原"整个停掉
     * （preDraw 纠正 + 250/500/800ms 迟到纠正都不再执行），并把列表亮回来。
     *
     * 为什么需要：bounce1 之前的版本会在 800ms 内无条件 `scrollTo(保存位置)`，
     * 用户退出一级页后马上滑两下，就会被拽回去 —— 「自动回弹」。
     * 在宿主分发给子行之前观察：OnTouchListener 收不到被可点击行消费的 DOWN，
     * 后续即使父容器接管 MOVE，也会漏掉取消还原。只观察当前 scroll 实例，不消费事件、
     * 不替换宿主的触摸监听；页面关闭时解除 hook。
     */
    private fun installTouchWatcher() {
        if (touchWatch != null) return
        val scroll = hostViewport?.scroll ?: return
        gestureSlop = android.view.ViewConfiguration.get(scroll.context).scaledTouchSlop
        runCatching {
            // getMethod includes inherited dispatchers in both AndroidX and MIUIX hosts.
            val dispatch = scroll.javaClass.getMethod("dispatchTouchEvent", android.view.MotionEvent::class.java)
            touchWatch = XposedBridge.hookMethod(dispatch, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (closed || param.thisObject !== scroll) return
                    val event = param.args[0] as? android.view.MotionEvent ?: return
                    when (event.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            restoreUserTouched = true
                            gestureDownX = event.x
                            gestureDownY = event.y
                            runCatching { cancelPositionRestore?.invoke() }
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            if (!pageScrolled) {
                                val dx = event.x - gestureDownX
                                val dy = event.y - gestureDownY
                                val slop = gestureSlop.toFloat()
                                if (dx * dx + dy * dy > slop * slop) pageScrolled = true
                            }
                        }
                    }
                }
            })
            Log.i(NAV_TAG, "scroll touch observer: ${scroll.javaClass.name} via ${dispatch.declaringClass.name}")
        }.onFailure { Log.w(NAV_TAG, "install touch watcher failed: $it") }
    }

    /** 日志用：从列表往上串一遍祖先（类名/top/scrollY/translationY/paddingTop）。 */
    private fun viewChain(): String = runCatching {
        var view = call(fragment, "getListView") as? View
        buildString {
            while (view != null) {
                append("${view!!.javaClass.simpleName}:top=${view!!.top},y=${view!!.scrollY},ty=${view!!.translationY},pad=${view!!.paddingTop};")
                view = view!!.parent as? View
            }
        }
    }.getOrDefault("")

    private fun setTitle(title: CharSequence) {
        activity.title = title
        runCatching { actionBar()?.let { call(it, "setTitle", title) } }
    }

    private fun updateBackRegistration() {
        if (Build.VERSION.SDK_INT < 33) return
        if (!isHome && !closed && !backRegistered) {
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, platformBack
            )
            backRegistered = true
        } else if ((isHome || closed) && backRegistered) {
            activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(platformBack)
            backRegistered = false
        }
    }

    fun save(): Bundle {
        savePosition()
        return Bundle().apply {
            putStringArrayList("path", ArrayList(stack.map { it.key }))
            pages.forEach { (key, page) ->
                putParcelable("scroll:$key", page.scroll)
                putInt("outer:$key", page.outerY)
                page.outerTop?.let { putInt("outerTop:$key", it) }
                putInt("expand:$key", page.expandState)
                if (key == "home") putCharSequence("homeTitle", page.title)
            }
        }
    }

    fun restore(state: Bundle?) {
        if (state == null) return
        val path = state.getStringArrayList("path").orEmpty().drop(1)
        path.forEach { key ->
            transitioning = false
            open(key)
        }
        pages.forEach { (key, page) ->
            page.scroll = state.getParcelable("scroll:$key")
            page.outerY = state.getInt("outer:$key", 0)
            page.outerTop = if (state.containsKey("outerTop:$key")) state.getInt("outerTop:$key") else null
            page.expandState = state.getInt("expand:$key", 1)
        }
        state.getCharSequence("homeTitle")?.let { home.title = it }
        runCatching { show() }
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { touchWatch?.unhook() }.onFailure { Log.w(NAV_TAG, "remove touch watcher failed: $it") }
        touchWatch = null
        shortPageSpring?.close()
        shortPageSpring = null
        restoreGeneration++
        cancelPositionRestore?.invoke()
        removeWidthListener?.invoke()
        removeWidthListener = null
        requestWidthUpdate = null
        restoreDetailInsets?.invoke()
        restoreDetailInsets = null
        detailCoordinateView = null
        detailOriginalPadding = null
        runCatching { restoreWideLayout?.invoke() }
        restoreWideLayout = null
        runCatching { updateBackRegistration() }
        runCatching { inlineBinding?.close() }
        inlineBinding = null
        runCatching { call(fragment, "setPreferenceScreen", root) }
        // flicker3：换位期间可能把列表 alpha 置 0，收尾必须还原，绝不能让它一直是透明的
        runCatching { (call(fragment, "getListView") as? View)?.alpha = 1f }
        releaseWashWatch()
        headerCardRestores.asReversed().forEach { runCatching { it() } }
        headerCardRestores.clear()
        // Cancel without invoking an old end action against a subsequently reopened root.
        cancelSwapWork()
        runCatching { hostViewport?.scroll?.let { it.translationX = 0f; it.alpha = 1f } }
        // slide4：换页滑动的是窗口内容根（含标题栏），收尾也要复位
        runCatching {
            activity.window.decorView.findViewById<View>(android.R.id.content)?.translationX = 0f
        }
        inlineListeningView = null
        inlineListeningGroup = null
        inlineListeningScreen = null
        findCache.clear()
        hostViewport?.homeViews?.forEach { (view, original) -> view.visibility = original }
        // 先把宿主行放回各自原来的 parent（此时我们的分区卡还挂在页面上，摘起来才准），
        // 再把分区卡搬回原处 —— 顺序反了会在宿主分区里留下一行"孤儿"。
        movedHostRows.asReversed().forEach { (row, parent) ->
            runCatching {
                call(row, "getParent")?.let { call(it, "removePreference", row) }
                call(parent, "addPreference", row)
            }
        }
        moved.asReversed().forEach { (group, parent) ->
            runCatching {
                call(group, "getParent")?.let { call(it, "removePreference", group) }
                call(parent, "addPreference", group)
                if (group in titles) call(group, "setTitle", titles[group])
            }
        }
        hiddenHostGroups.forEach { runCatching { call(it, "setVisible", true) } }
        added.forEach { runCatching { call(root, "removePreference", it) } }
        titles.forEach { (pref, title) -> runCatching { call(pref, "setTitle", title) } }
        originalOrders.forEach { (pref, order) -> runCatching { call(pref, "setOrder", order) } }
        setTitle(home.title)
    }
}
