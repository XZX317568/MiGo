package me.hyperpods.bridge.xposed

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.res.Configuration
import android.provider.Settings
import android.util.TypedValue
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.BaseAdapter
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.ListAdapter
import android.widget.ListView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

import me.hyperpods.bridge.xposed.NativeFeatureLog.log

/** Host dialog/widget construction only; no device or page state. */
internal object NativeDialogFactory {
    /**
     * 澎湃原生观感的滑杆：按「声音与触感」音量条实测规格复刻外观，
     * 底座仍是平台 `SeekBar`（触摸/拖动/进度动画/无障碍都是原生行为）。
     *
     * 为什么不用 `miuix.androidbasewidget.widget.SeekBar`：
     * - 1/2 参构造器不套样式 → 渲染成一个"空灰块"（无滑块无进度）；
     * - 3 参构造器的 int 形参是 `defStyleAttr`，必须传 `android.R.attr.seekBarStyle`；
     * - 即便套上样式，0% 时仍是一条细线，达不到原生音量条的质感。
     * 故改为按实测值复刻（见下方注释），行为与观感都稳。
     */
    /**
     * 弹窗上下文。
     *
     * 实机日志：`JavaActivity` 的 context **已经**能正确上报日夜模式
     * （`systemNight=true ctxUiNight=true`）。这种情况下必须**原样返回**：
     * 澎湃原生弹窗靠页面自己的主题（`miuix.appcompat.R.attr.dialogTheme`）才能取到
     * 原生面板 / 并排胶囊按钮，外面再套一层平台主题反而会把这个属性顶掉。
     * 只有两者不一致时（历史 bug：深色系统下插件上报浅色 → 白面板）才退回显式主题。
     */
    fun uiCtx(ctx: Context): Context {
        val night = systemNight(ctx)
        val uiNight = try {
            (ctx.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        } catch (_: Throwable) {
            false
        }
        if (night == uiNight) {
            log("dialog ctx: 沿用页面主题 night=$night ctxUiNight=$uiNight")
            return ctx
        }
        log("dialog ctx: 日夜模式不一致 systemNight=$night ctxUiNight=$uiNight → 显式弹窗主题")
        val style = if (night) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        }
        return try {
            android.view.ContextThemeWrapper(ctx, style)
        } catch (_: Throwable) {
            ctx
        }
    }

    /**
     * 已建好、可直接 show/dismiss 的弹窗句柄（MIUIX 或平台，统一走反射）。
     *
     * `obj == null` 表示"建不出来"的空句柄：所有操作都是空操作。
     * 反射失败时绝不能把异常抛回点击回调 —— 那会直接崩掉 com.android.settings。
     */
    class HpDialog internal constructor(
        private val obj: Any?,
        private val onDismiss: DialogInterface.OnDismissListener? = null
    ) {
        internal var ownerDismissed: ((HpDialog) -> Unit)? = null

        /**
         * 只调 show()：位置与入场动画全部用澎湃原生（窗口默认在屏幕底部、原生底部滑入）。
         * 曾经这里跟一句 anchorToRow() 把面板搬到点中的那一行下方 —— 已按用户要求删除。
         */
        fun show() {
            call("show")
            // 用户用返回键 / 点外部关掉时，我们的 dismiss() 不会被调用 —— 页面的弹窗句柄
            // 会继续强引用那个已关闭的弹窗（连同 Settings 的 Activity context 与整棵视图树，
            // EQ 弹窗还带 3 个 SeekBar）。挂一个 OnDismissListener，任何关闭路径都清句柄。
            if (ownerDismissed != null || onDismiss != null) attachDismissCleanup()
        }

        private fun attachDismissCleanup() {
            val o = obj ?: return
            try {
                val listenerClass = Class.forName("android.content.DialogInterface\$OnDismissListener")
                val proxy = java.lang.reflect.Proxy.newProxyInstance(
                    listenerClass.classLoader, arrayOf(listenerClass)
                ) { self, method, args ->
                    HostProxies.objectMethod(self, method, args).let { if (it !== HostProxies.UNHANDLED) return@newProxyInstance it }
                    if (method.name == "onDismiss") {
                        ownerDismissed?.invoke(this)
                        // 页面句柄清理不能覆盖调用方的停止播放等清理动作。
                        runCatching {
                            (args?.firstOrNull() as? DialogInterface)?.let { onDismiss?.onDismiss(it) }
                        }
                            .onFailure { log("hp dialog dismiss cleanup: ${it.message}") }
                    }
                    null
                }
                o.javaClass.getMethod("setOnDismissListener", listenerClass).invoke(o, proxy)
            } catch (_: Throwable) {
            }
        }

        fun dismiss() {
            call("dismiss")
            ownerDismissed?.invoke(this)
        }

        /** 原生按钮默认自动关窗；编辑输入只有成功后才能由调用方显式关闭。 */
        fun setPositiveAction(action: () -> Unit): Boolean {
            val o = obj ?: return false
            return runCatching {
                val button = o.javaClass.getMethod("getButton", Int::class.javaPrimitiveType)
                    .invoke(o, DialogInterface.BUTTON_POSITIVE) as? View
                if (button == null) false else {
                    button.setOnClickListener { action() }
                    true
                }
            }.getOrElse {
                log("hp dialog positive button: ${it.message}")
                false
            }
        }

        /** A focused editor navigates within one dialog without dismissing its service session. */
        fun setNegativeAction(title: CharSequence, action: () -> Unit): Boolean {
            val o = obj ?: return false
            return runCatching {
                val button = o.javaClass.getMethod("getButton", Int::class.javaPrimitiveType)
                    .invoke(o, DialogInterface.BUTTON_NEGATIVE) as? TextView ?: return@runCatching false
                button.text = title
                button.setOnClickListener { action() }
                true
            }.getOrElse {
                log("hp dialog negative button: ${it.message}")
                false
            }
        }

        fun setTitle(title: CharSequence) {
            val o = obj ?: return
            runCatching { o.javaClass.getMethod("setTitle", CharSequence::class.java).invoke(o, title) }
                .onFailure { log("hp dialog title: ${it.message}") }
        }

        fun setPositiveEnabled(enabled: Boolean): Boolean {
            val o = obj ?: return false
            return runCatching {
                val button = o.javaClass.getMethod("getButton", Int::class.javaPrimitiveType)
                    .invoke(o, DialogInterface.BUTTON_POSITIVE) as? View ?: return@runCatching false
                button.isEnabled = enabled
                true
            }.getOrElse {
                log("hp dialog positive button state: ${it.message}")
                false
            }
        }

        /** Keep explanatory text in the native list's measured content, without making it selectable. */
        fun addListFooter(footer: View): Boolean {
            val o = obj ?: return false
            return runCatching {
                val list = o.javaClass.getMethod("getListView").invoke(o) as? ListView
                    ?: return@runCatching false
                list.addFooterView(footer, null, false)
                true
            }.getOrElse {
                log("hp dialog list footer: ${it.message}")
                false
            }
        }

        /** Preserve the checked item while opening a short choice list at its beginning. */
        fun showListFromStart(): Boolean {
            val o = obj ?: return false
            return runCatching {
                val list = o.javaClass.getMethod("getListView").invoke(o) as? ListView
                    ?: return@runCatching false
                list.setSelectionFromTop(0, 0)
                true
            }.getOrElse {
                log("hp dialog list start: ${it.message}")
                false
            }
        }

        /** Allow two-line single-choice rows (twoLineLabel) to wrap under large font scales instead of clipping the subtitle. */
        fun expandSingleChoiceLines(): Boolean {
            val o = obj ?: return false
            return runCatching {
                val list = o.javaClass.getMethod("getListView").invoke(o) as? ListView
                    ?: return@runCatching false
                fun relaxTree(view: View) {
                    if (view is TextView) {
                        if (view.maxLines in 1..2) {
                            view.isSingleLine = false
                            view.maxLines = 6
                        }
                    } else if (view is ViewGroup) {
                        for (i in 0 until view.childCount) relaxTree(view.getChildAt(i))
                    }
                }
                relaxTree(list)
                list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> relaxTree(list) }
                val vto = list.viewTreeObserver
                if (vto.isAlive) {
                    val listener = object : ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            if (list.childCount > 0) {
                                relaxTree(list)
                                val currentVto = list.viewTreeObserver
                                if (currentVto.isAlive) currentVto.removeOnPreDrawListener(this)
                            }
                            return true
                        }
                    }
                    vto.addOnPreDrawListener(listener)
                }
                true
            }.getOrElse {
                log("hp dialog expand lines: ${it.message}")
                false
            }
        }

        /**
         * The platform fallback can keep a two-row list at its unwrapped height after
         * measuring its final, narrower width. Size its viewport from the attached
         * native rows, capped by the space its content panel receives from the window.
         */
        fun fitPlatformShortChoiceList(): Boolean {
            val dialog = obj as? AlertDialog ?: return false
            return runCatching {
                val list = dialog.listView ?: return@runCatching false
                if (list.count != 2 || list.headerViewsCount != 0 || list.footerViewsCount != 0)
                    return@runCatching false
                val panel = list.parent as? ViewGroup ?: return@runCatching false
                val originalMinimum = panel.minimumHeight
                var desiredRowsHeight = 0
                fun fitRows(): Boolean {
                    if (list.firstVisiblePosition == 0 && list.childCount == 2) {
                        // Detached adapter copies can measure shorter than the final
                        // attached rows. Retain this height if a small window clips one.
                        desiredRowsHeight = (0 until list.childCount).sumOf {
                            list.getChildAt(it).measuredHeight
                        } + list.paddingTop + list.paddingBottom + list.dividerHeight
                    }
                    if (desiredRowsHeight == 0) return false
                    val panelPadding = panel.paddingTop + panel.paddingBottom
                    val minimum = maxOf(originalMinimum, desiredRowsHeight + panelPadding)
                    val panelChanged = panel.minimumHeight != minimum
                    if (panelChanged) panel.minimumHeight = minimum
                    // FrameLayout does not remeasure a single MATCH_PARENT child when
                    // its own minimum grows. ListView also ignores minimumHeight in its
                    // AT_MOST path. Give it the row height, then the panel's actual cap
                    // on the next traversal so a short screen still scrolls correctly.
                    val target = if (panelChanged) desiredRowsHeight
                        else minOf(desiredRowsHeight, (panel.height - panelPadding).coerceAtLeast(0))
                    val listChanged = list.layoutParams.height != target
                    if (listChanged) list.layoutParams = list.layoutParams.apply { height = target }
                    return panelChanged || listChanged
                }
                // Update after layout has finished; changing a parent from its child's
                // layout callback can lose the new layout request as the parent completes.
                list.viewTreeObserver.addOnPreDrawListener(ViewTreeObserver.OnPreDrawListener {
                    !fitRows()
                })
                true
            }.getOrElse {
                log("hp dialog short list: ${it.message}")
                false
            }
        }

        private fun call(name: String) {
            val o = obj ?: return
            try {
                o.javaClass.getMethod(name).invoke(o)
            } catch (t: Throwable) {
                log("hp dialog $name: ${t.javaClass.simpleName} ${t.message}")
            }
        }
    }

    /**
     * 澎湃原生弹窗构造器。
     *
     * Settings 自己的确认框（例如「要强行停止吗？」）用的是 `miuix.appcompat.app.AlertDialog`，
     * 直接复用它 → 面板底色 `#242424`、大圆角、**底部并排胶囊按钮**（左灰 `#434343`
     * / 右蓝 `#4788FF`）、进出场动效全部由系统实现，不需要我们自绘任何弹窗外壳。
     *
     * 用反射的原因：MIUIX 只存在于 Settings / 系统框架里，不在模块的编译期 classpath。
     * 反射失败（宿主进程没有 MIUIX）时退回平台 `AlertDialog.Builder`，功能不受影响。
     */
    class HpDialogBuilder private constructor(private val b: Any) {
        private var dismissListener: DialogInterface.OnDismissListener? = null

        companion object {
            fun of(ctx: Context): HpDialogBuilder {
                miuixBuilder(ctx)?.let { return HpDialogBuilder(it) }
                // The platform fallback needs a themed context; on a destroyed activity or a theme
                // without alertDialogTheme this constructor throws, and that would reach the caller
                // from inside a dialog-button callback and take the Settings process with it.
                val fallback = try {
                    AlertDialog.Builder(uiCtx(ctx))
                } catch (t: Throwable) {
                    log("dialog: 平台 Builder 也失败(${t.javaClass.simpleName}: ${t.message})")
                    null
                } ?: return EMPTY
                return HpDialogBuilder(fallback)
            }

            /** Nothing to build with — every call on it is a no-op, so the tap simply does nothing. */
            private val EMPTY = HpDialogBuilder(Unit)

            private fun miuixBuilder(ctx: Context): Any? {
                return try {
                    val cl = ctx.javaClass.classLoader ?: HpDialogBuilder::class.java.classLoader
                    val bCls = Class.forName("miuix.appcompat.app.AlertDialog\$Builder", false, cl)
                    bCls.getConstructor(Context::class.java).newInstance(ctx)
                } catch (t: Throwable) {
                    log("dialog: MIUIX 不可用(${t.javaClass.simpleName}: ${t.message}) → 平台弹窗")
                    null
                }
            }
        }

        /** Custom content must use the same theme as the panel hosting it. */
        fun contentContext(fallback: Context): Context = runCatching {
            b.javaClass.getMethod("getContext").invoke(b) as? Context
        }.getOrNull() ?: fallback

        fun setTitle(t: CharSequence) = call("setTitle", t)

        fun setMessage(t: CharSequence) = call("setMessage", t)

        fun setView(v: View) = call("setView", v)

        fun setCancelable(v: Boolean) = call("setCancelable", v)

        fun setPositiveButton(t: CharSequence, l: DialogInterface.OnClickListener?) =
            call("setPositiveButton", t, l)

        fun setNegativeButton(t: CharSequence, l: DialogInterface.OnClickListener?) =
            call("setNegativeButton", t, l)

        fun setNeutralButton(t: CharSequence, l: DialogInterface.OnClickListener?) =
            call("setNeutralButton", t, l)

        fun setItems(items: Array<out CharSequence>, l: DialogInterface.OnClickListener?) =
            call("setItems", items, l)

        fun setSingleChoiceItems(
            items: Array<out CharSequence>,
            checked: Int,
            l: DialogInterface.OnClickListener?
        ) = call("setSingleChoiceItems", items, checked, l)

        fun setMultiChoiceItems(
            items: Array<out CharSequence>,
            checked: BooleanArray,
            l: DialogInterface.OnMultiChoiceClickListener?
        ) = call("setMultiChoiceItems", items, checked, l)

        fun setAdapter(a: ListAdapter, l: DialogInterface.OnClickListener?) =
            call("setAdapter", a, l)

        fun setOnDismissListener(l: DialogInterface.OnDismissListener?) = apply { dismissListener = l }

        fun setOnKeyListener(l: DialogInterface.OnKeyListener) = call("setOnKeyListener", l)

        fun create(): HpDialog = HpDialog(
            try {
                b.javaClass.getMethod("create").invoke(b)
                    ?: throw IllegalStateException("create() returned null")
            } catch (t: Throwable) {
                // 建不出来不能崩设置进程：返回空句柄，点下去最多"没反应"，界面照旧可用
                log("dialog: create 失败(${t.javaClass.simpleName}: ${t.message})")
                null
            }, dismissListener
        )

        fun show(): HpDialog = create().also { it.show() }

        /**
         * 按「方法名 + 形参个数 + 形参类型兼容」挑重载后调用。
         * 用宽松匹配而不是硬编码签名，是因为 MIUIX 与平台在某些重载上写法不同，
         * 匹配不到时只记日志、不抛异常（弹窗最多少一个按钮，不会崩）。
         */
        private fun call(name: String, vararg args: Any?): HpDialogBuilder {
            val m = b.javaClass.methods.firstOrNull {
                it.name == name && it.parameterTypes.size == args.size && fits(it.parameterTypes, args)
            }
            if (m == null) {
                log("dialog: ${b.javaClass.simpleName} 无 $name/${args.size}")
                return this
            }
            try {
                m.invoke(b, *args)
            } catch (t: Throwable) {
                val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                log("dialog: $name 调用失败(${cause.javaClass.simpleName}: ${cause.message})")
            }
            return this
        }

        private fun fits(types: Array<Class<*>>, args: Array<out Any?>): Boolean =
            types.withIndex().all { (i, p) ->
                val a = args.getOrNull(i)
                when {
                    a == null -> !p.isPrimitive
                    p.isPrimitive -> when (p.name) {
                        "int" -> a is Int
                        "boolean" -> a is Boolean
                        else -> false
                    }
                    else -> p.isInstance(a)
                }
            }
    }

    /**
     * 澎湃原生开关。
     *
     * 首选 `miuix.slidingwidget.widget.SlidingSwitch`（Settings 页面上的开关就是它），
     * 并且**必须**把页面主题里解析出的 `slidingSwitchStyle` 当 defStyleAttr 传进去 ——
     * 这正是系统 XML 创建它的方式，少了这一步 MIUIX 控件会渲染成空块（SeekBar 已有前车之鉴）。
     * 解析不到该属性或构造失败就退回平台 `Switch`，并把配色对齐澎湃（白芯 + #277AF7 轨道）。
     */
    fun newNativeSwitch(ctx: Context, checked: Boolean): CompoundButton {
        slidingswitch(ctx)?.let { v ->
            v.isChecked = checked
            return v
        }
        val on = themeColor(ctx, android.R.attr.colorAccent, 0xFF277AF7.toInt())
        val off = if (systemNight(ctx)) 0xFF505050.toInt() else 0xFFB3B3B3.toInt()
        return Switch(ctx).apply {
            isChecked = checked
            thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            trackTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), IntArray(0)),
                intArrayOf(on, off)
            )
        }
    }

    private fun slidingswitch(ctx: Context): CompoundButton? {
        val cl = ctx.javaClass.classLoader ?: javaClass.classLoader
        val cls = try {
            Class.forName("miuix.slidingwidget.widget.SlidingSwitch", false, cl)
        } catch (t: Throwable) {
            log("switch: 没有 MIUIX SlidingSwitch(${t.javaClass.simpleName})")
            return null
        }
        // MIUIX 的资源不在 com.android.settings 包里（实测 getIdentifier 返回 0），
        // 所以按包名逐个试，拿到样式属性才用 3 参构造 —— 系统 XML 就是这么建的。
        val style = miuixStyleAttr(ctx, "slidingSwitchStyle")
        val v = try {
            if (style != 0) {
                cls.getConstructor(
                    Context::class.java,
                    android.util.AttributeSet::class.java,
                    Int::class.javaPrimitiveType
                ).newInstance(ctx, null, style)
            } else {
                log("switch: 未解析到 slidingSwitchStyle，改走 2 参构造")
                cls.getConstructor(Context::class.java, android.util.AttributeSet::class.java)
                    .newInstance(ctx, null)
            }
        } catch (t: Throwable) {
            log("switch: SlidingSwitch 构造失败(${t.javaClass.simpleName}: ${t.message})")
            null
        }
        val sw = v as? CompoundButton
        if (sw != null) log("switch: 使用 MIUIX SlidingSwitch defStyle=$style")
        return sw
    }

    /** 在若干候选包名里找 MIUIX 的样式属性，并解析出主题里实际的样式资源。 */
    private fun miuixStyleAttr(ctx: Context, name: String): Int {
        for (pkg in listOf(
            ctx.packageName,
            "miuix.slidingwidget",
            "miuix.appcompat",
            "miuix.androidbasewidget",
            "miuix.preference",
            "miuix"
        )) {
            val id = try {
                ctx.resources.getIdentifier(name, "attr", pkg)
            } catch (_: Throwable) {
                0
            }
            if (id == 0) continue
            val tv = TypedValue()
            val ok = try {
                ctx.theme.resolveAttribute(id, tv, true)
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                log("switch: $name@$pkg → ${tv.data}")
                return tv.data
            }
            log("switch: $name@$pkg 存在但主题里未解析")
        }
        // daily8(OI-K27)：以前这里静默返回 0，样式退化没有任何线索；现在至少留一行。
        log("switch: 候选包里都没有 attr/$name —— 将退回默认样式")
        return 0
    }

    /**
     * 在若干候选包里找 MIUIX 的资源 id（本机实测：MIUIX 资源属于 `miuix.stub` 共享库，
     * 用 `com.android.settings` 查恒为 0）。找不到返回 0，调用方必须能退化。
     */
    private fun miuixResId(ctx: Context, name: String, type: String): Int {
        for (pkg in listOf("miuix.stub", "miuix", ctx.packageName)) {
            val id = try {
                ctx.resources.getIdentifier(name, type, pkg)
            } catch (_: Throwable) {
                0
            }
            if (id != 0) {
                log("miuix res: $type/$name@$pkg = 0x${Integer.toHexString(id)}")
                return id
            }
        }
        log("miuix res: 找不到 $type/$name")
        return 0
    }

    /** 从当前主题解析颜色属性（解析不到就用 fallback）。 */
    fun themeColor(ctx: Context, attr: Int, fallback: Int): Int {
        return try {
            val tv = TypedValue()
            if (!ctx.theme.resolveAttribute(attr, tv, true)) {
                fallback
            } else if (tv.resourceId != 0) {
                // 属性可能指向 <selector>（ColorStateList），此时 getColor 会抛 —— 先走 defaultColor
                try {
                    ctx.resources.getColorStateList(tv.resourceId, ctx.theme).defaultColor
                } catch (_: Throwable) {
                    ctx.resources.getColor(tv.resourceId, ctx.theme)
                }
            } else if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT &&
                tv.type <= TypedValue.TYPE_LAST_COLOR_INT
            ) {
                tv.data
            } else {
                fallback
            }
        } catch (_: Throwable) {
            fallback
        }
    }

    /**
     * 澎湃原生「标题 + 灰色小字说明」两行标签。
     *
     * 为什么不能直接塞 `"标题\n说明"`：MIUIX 的单选行布局
     * `miuix_appcompat_select_dialog_singlechoice`（本机实测 res/hE.xml）是**一个**
     * `CheckedTextView`（maxLines=2），没有第二个 TextView —— 两行只能是同一字号同一颜色。
     * 所以用 Span 把第二行压成次要样式，视觉上等同于原生两行列表项。
     */
    fun twoLineLabel(ctx: Context, title: String, sub: String): CharSequence {
        val text = "$title\n$sub"
        return try {
            val sp = SpannableString(text)
            val start = title.length + 1
            sp.setSpan(
                RelativeSizeSpan(0.82f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            // 2026-10-10：不再给副标题压固定灰色。原生单选行是**一个** CheckedTextView（本文件上方注释），
            // 副标题本来就随选中态着色；固定灰会出现「标题蓝、副标题灰」的半行变色，反而不像原生。
            sp
        } catch (_: Throwable) {
            text
        }
    }

    /** 深度优先收集 TextView（不硬编码 MIUIX 内部 id）。 */
    private fun collectTextViews(v: View, out: MutableList<TextView>) {
        if (v is TextView) out.add(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectTextViews(v.getChildAt(i), out)
        }
    }

    /**
     * 真正原生的两行列表项：用 MIUIX 自己的 `miuix_appcompat_dialog_list_menu_item_layout`
     * （本机实测 res/Hm.xml = ListMenuItemView：标题 TextView + 下方 textAppearanceSmall 副标题）。
     * 解析不到该布局时退回平台 `simple_list_item_2`，功能不受影响。
     */
    fun nativeTwoLineAdapter(
        ctx: Context,
        rows: List<Pair<String, String>>,
        onClick: (Int) -> Unit
    ): ListAdapter {
        val layoutId = miuixResId(ctx, "miuix_appcompat_dialog_list_menu_item_layout", "layout")
        if (layoutId == 0) {
            log("hub: 退回平台 two-line 适配器")
            val a = android.widget.SimpleAdapter(
                ctx,
                rows.map { mapOf("t" to it.first, "s" to it.second) },
                android.R.layout.simple_list_item_2,
                arrayOf("t", "s"),
                intArrayOf(android.R.id.text1, android.R.id.text2)
            )
            return a
        }
        return object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(position: Int): Any = rows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                // 兜底到 Throwable：这是注入进程里的适配器，渲染失败也不能把「设置」带崩
                return try {
                    val v = convertView
                        ?: LayoutInflater.from(ctx).inflate(layoutId, parent, false)
                    val texts = ArrayList<TextView>(2)
                    collectTextViews(v, texts)
                    if (texts.isNotEmpty()) texts[0].text = rows[position].first
                    if (texts.size > 1) texts[1].text = rows[position].second
                    // 实测：MIUIX 的 ListMenuItemView 本是「菜单项」控件，会自己吃掉触摸，
                    // 导致 ListView 的 OnItemClickListener 永远不触发（表现为点了没反应）。
                    // 因此直接在本条目视图上挂点击监听。
                    v.isClickable = true
                    v.setOnClickListener {
                        // 这一行是用户最高频入口，onClick 会走完整条建弹窗链
                        // （hub → 二级 picker → 单/多选列表），链上任一步抛异常都会
                        // 顺着监听器逃出去、崩掉设置进程，所以必须在这里兜住。
                        try {
                            onClick(position)
                        } catch (t: Throwable) {
                            log("hub click[$position]: ${t.javaClass.simpleName} ${t.message}")
                        }
                    }
                    v
                } catch (t: Throwable) {
                    log("hub row 渲染失败: ${t.javaClass.simpleName} ${t.message}")
                    convertView ?: View(ctx)
                }
            }
        }
    }

    /** 系统级深色状态：不看插件 context 的 uiMode（深色下会误报浅色）。 */
    fun systemNight(ctx: Context): Boolean = NightMode.isNight(ctx)
    /**
     * 原生滑杆（2026-10-19 三改）：**直接用宿主那个控件类**，让宿主自己配色。
     *
     * 演变过程（每一步真机都打脸过一次，别再回退）：
     * - 2026-10-10「平台 SeekBar 默认外观」→ 真机是 Material 的**绿细线**；
     * - silk14「套宿主 style 的两个 drawable」→ 变蓝了，但滑块是纯白圆点、右边整条也被涂蓝；
     * - 用户口径：「按音频共享音量的滑块做」。那根滑杆的滑块**带一圈蓝环**、轨道是深灰药丸，
     *   这些细节来自控件**自己的**配色/绘制逻辑（反编译可见 `mForegroundPrimaryColor` /
     *   `mIconPrimaryColor` / `mProgressColorStateList` 与 `updatePrimaryColor()`），
     *   光套 drawable 是套不出来的。
     *
     * 所以改成按宿主 XML 的写法构造那个类：3 参构造器 + `defStyleAttr = MIUIX 的
     * R.attr.seekBarStyle`（宿主主题里它链到 `@style/Widget.SeekBar.Thumb.DayNight`）。
     * 老注释里"MIUIX 建出来是空灰块"的真因是当时传了**平台**的 `android.R.attr.seekBarStyle`，
     * 属性 id 对不上 → 样式根本没解析上。
     * 只有这个类拿不到（或构造后仍没样式）时才退回平台 SeekBar + 套 drawable。
     */
    fun newSeekBar(ctx: Context): SeekBar {
        val host = hostSeekBar(ctx)
        if (host != null) {
            // 填充层是裸 shape，进度裁剪还得我们补（见 clipSeekBarFill）
            host.progressDrawable = clipSeekBarFill(host.progressDrawable)
            return host
        }
        val bar = SeekBar(ctx)
        styleSeekBarLikeHost(ctx, bar)
        return bar
    }

    /**
     * 宿主那根滑杆的控件实例。
     *
     * 构造方式照宿主 XML：`miuix.androidbasewidget.widget.SeekBar` +
     * `defStyleAttr = ?attr/seekBarStyle`（**MIUIX 自己的 attr id**，不是平台同名属性）。
     * 造型自检：`thumb` / `progressDrawable` 为空说明样式没解析上（会渲染成空块），
     * 这种情况宁可退回平台控件，也不要交一个空滑杆出去。
     */
    private fun hostSeekBar(ctx: Context): SeekBar? {
        val cl = ctx.javaClass.classLoader ?: javaClass.classLoader
        val cls = try {
            Class.forName("miuix.androidbasewidget.widget.SeekBar", false, cl)
        } catch (t: Throwable) {
            log("seekbar: 没有 MIUIX SeekBar(${t.javaClass.simpleName})")
            return null
        }
        val styleAttr = try {
            miuixResId(ctx, "seekBarStyle", "attr")
        } catch (_: Throwable) {
            0
        }
        val v: Any? = try {
            if (styleAttr != 0) {
                try {
                    cls.getConstructor(
                        Context::class.java,
                        android.util.AttributeSet::class.java,
                        Int::class.javaPrimitiveType
                    ).newInstance(ctx, null, styleAttr)
                } catch (m: NoSuchMethodException) {
                    log("seekbar: MIUIX SeekBar 没有 3 参构造器，改 2 参")
                    cls.getConstructor(Context::class.java, android.util.AttributeSet::class.java)
                        .newInstance(ctx, null)
                }
            } else {
                cls.getConstructor(Context::class.java, android.util.AttributeSet::class.java)
                    .newInstance(ctx, null)
            }
        } catch (t: Throwable) {
            log("seekbar: MIUIX SeekBar 构造失败(${t.javaClass.simpleName}: ${t.message})")
            null
        }
        val bar = v as? SeekBar
        if (bar == null) {
            if (v != null) log("seekbar: MIUIX SeekBar 不是 android.widget.SeekBar")
            return null
        }
        if (bar.thumb == null || bar.progressDrawable == null) {
            log("seekbar: MIUIX SeekBar 没套上样式(thumb=${bar.thumb != null} progress=${bar.progressDrawable != null})，退回平台控件")
            return null
        }
        log("seekbar: 使用 MIUIX SeekBar（宿主同款，attr=0x${Integer.toHexString(styleAttr)}）")
        return bar
    }

    /**
     * **平台兜底**：宿主 MIUIX 控件拿不到时，把宿主 style 里的两个 drawable 套到平台 SeekBar 上。
     *
     * 解析不到宿主样式时也不能回到 Material 绿色：最后用蓝色 tint 兜底，
     * 并留一行日志说明退化了。
     */
    // TypedArray 的下标不是 R.styleable 里的资源 id，而是我们自己的 attrs 数组下标；
    // lint 只会看 @StyleableRes 注解，这里只能就地豁免（越界风险由下方显式数组长度兜住）。
    @SuppressLint("ResourceType")
    private fun styleSeekBarLikeHost(ctx: Context, bar: SeekBar) {
        val style = hostSeekBarStyle(ctx)
        if (style == 0) {
            tintSeekBarBlue(bar)
            return
        }
        try {
            val attrs = intArrayOf(
                android.R.attr.progressDrawable,
                android.R.attr.thumb,
                android.R.attr.thumbOffset,
                android.R.attr.minHeight,
                android.R.attr.maxHeight
            )
            val ta = ctx.obtainStyledAttributes(null, attrs, 0, style)
            try {
                // 宿主填充层是**裸 shape**，必须自己补 clip，否则整条都会被涂蓝（见 clipSeekBarFill）
                ta.getDrawable(0)?.let { bar.progressDrawable = clipSeekBarFill(it) }
                ta.getDrawable(1)?.let { bar.thumb = it }
                // thumbOffset: 不套会让滑块在两端各探出半个身位（宿主 XML 里给了 14dp）
                val offset = ta.getDimensionPixelSize(2, Int.MIN_VALUE)
                if (offset != Int.MIN_VALUE && offset >= 0) bar.thumbOffset = offset
                // 宿主样式同时钉了高度；平台 SeekBar 不读 android:minHeight 的自适应高度，
                // 必须显式设，否则轨道与滑块会被压成一条线。
                val minH = ta.getDimensionPixelSize(3, 0)
                val maxH = ta.getDimensionPixelSize(4, 0)
                if (minH > 0) bar.minimumHeight = minH
                if (maxH > 0) bar.maxHeight = maxH
            } finally {
                ta.recycle()
            }
            bar.splitTrack = false
            // 样式里已带颜色，主题 tint 必须清掉，否则又会被 accent 染回绿色
            bar.progressTintList = null
            bar.thumbTintList = null
            log("seekbar: 已套宿主样式 0x${Integer.toHexString(style)}")
        } catch (t: Throwable) {
            log("seekbar: 套宿主样式失败(${t.javaClass.simpleName}: ${t.message})，改蓝色 tint")
            tintSeekBarBlue(bar)
        }
    }

    /**
     * 给宿主的填充层补一层裁剪。
     *
     * 宿主的 `miuix_appcompat_seekbar_progress_custom_*` 是
     * `<item android:id="@android:id/progress"><shape …/></item>` —— **裸 shape**，
     * 不像 AOSP 的进度条那样自带 `<clip>`。平台 ProgressBar 只会给图层 `setLevel()`，
     * 裸 shape 不吃 level，于是**滑块右边也整条涂成蓝色**（真机 silk14 现象，
     * 用户：「右边怎么也是蓝的」）。这里把填充层包一层 `ClipDrawable`，
     * 让它按 level 从左往右裁 —— 观感才和宿主那根一致（左蓝、右灰底）。
     */
    private fun clipSeekBarFill(d: android.graphics.drawable.Drawable): android.graphics.drawable.Drawable {
        val ld = d as? android.graphics.drawable.LayerDrawable ?: return d
        return try {
            // LayerDrawable 的图层状态是共享的（constant state），不 mutate 会污染同一份宿主资源
            ld.mutate()
            var idx = -1
            for (i in 0 until ld.numberOfLayers) {
                if (ld.getId(i) == android.R.id.progress) {
                    idx = i
                    break
                }
            }
            if (idx < 0 && ld.numberOfLayers > 0) idx = ld.numberOfLayers - 1
            if (idx < 0) return d
            val fill = ld.getDrawable(idx)
            if (fill == null || fill is android.graphics.drawable.ClipDrawable) return d
            ld.setDrawable(
                idx,
                android.graphics.drawable.ClipDrawable(
                    fill,
                    Gravity.LEFT,
                    android.graphics.drawable.ClipDrawable.HORIZONTAL
                )
            )
            ld
        } catch (t: Throwable) {
            log("seekbar: 补 clip 失败(${t.javaClass.simpleName}: ${t.message})")
            d
        }
    }

    /** 兜底：至少是蓝色（#3482FF，与澎湃蓝一致），不再是 Material 的绿。 */
    private fun tintSeekBarBlue(bar: SeekBar) {
        val blue = 0xFF3482FF.toInt()
        val track = 0x333482FF
        bar.splitTrack = false
        bar.progressTintList = android.content.res.ColorStateList.valueOf(blue)
        bar.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(track)
        bar.thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        log("seekbar: 蓝色 tint 兜底")
    }

    /**
     * 宿主滑杆样式：XML 里写的是 `style="?attr/seekBarPreferenceInternalTheme"`，
     * 主题解析出来即 `@style/Widget.SeekBar.Thumb.DayNight`（浅/深色各一套）。
     * 拿不到就退而求其次找 MIUIX 的 `seekBarStyle`。
     */
    private fun hostSeekBarStyle(ctx: Context): Int {
        for (attrName in listOf("seekBarPreferenceInternalTheme", "seekBarStyle")) {
            for (pkg in listOf("miuix.stub", "miuix", ctx.packageName)) {
                val attrId = try {
                    ctx.resources.getIdentifier(attrName, "attr", pkg)
                } catch (_: Throwable) {
                    0
                }
                if (attrId == 0) continue
                val tv = TypedValue()
                val ok = try {
                    ctx.theme.resolveAttribute(attrId, tv, true)
                } catch (_: Throwable) {
                    false
                }
                if (!ok) continue
                val style = if (tv.resourceId != 0) tv.resourceId else tv.data
                if (style != 0) {
                    log("seekbar: $attrName@$pkg → style 0x${Integer.toHexString(style)}")
                    return style
                }
            }
        }
        log("seekbar: 主题里没有 seekBarPreferenceInternalTheme / seekBarStyle")
        return 0
    }
    fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            ctx.resources.displayMetrics
        ).toInt()
    /**
     * 滑杆弹窗内容区：原生 SeekBar + 右侧百分比。
     *
     * 2026-10-10 去掉 30sp 居中大数字与自绘药丸/白芯蓝环滑块，改成原生 preference 滑杆的形态；
     * 2026-10-19 再去掉「状态语义行」与「两端标签」两层小字 —— 现在只剩一条滑杆 + 右侧 16sp 数值。
     */
    fun buildSliderBlock(ctx: Context, initial: Int): Pair<LinearLayout, SeekBar> {
        val pad = dp(ctx, 20)
        val isNight = systemNight(ctx)
        val primaryColor = themeColor(ctx, android.R.attr.textColorPrimary, if (isNight) 0xFFFFFFFF.toInt() else 0xFF111111.toInt())

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(ctx, 12), pad, dp(ctx, 8))
        }
        val valueTv = TextView(ctx).apply {
            text = UiCopy.percent(initial)
            textSize = 16f
            setTextColor(primaryColor)
            gravity = Gravity.END
            minWidth = dp(ctx, 56)
        }
        val seek = newSeekBar(ctx).apply {
            max = 100
            progress = initial
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(seek)
        row.addView(valueTv)
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                valueTv.text = UiCopy.percent(progress)
                try {
                    seek.contentDescription = UiCopy.percent(progress)
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        seek.stateDescription = UiCopy.percent(progress)
                    }
                } catch (_: Throwable) {
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        try {
            seek.contentDescription = UiCopy.percent(initial)
            // P0-E：stateDescription（ProgressBar#setStateDescription）是 API 30 才有的；本工程 minSdk=29，
            // 在 API 29 上调它会抛 NoSuchMethodError，以前靠下面这个 catch 兜住（lint 仍报 NewApi Error）。
            // 加版本守卫让 API 29 根本不进异常路径；API >= 30 的行为与改前完全一致。
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                seek.stateDescription = UiCopy.percent(initial)
            }
        } catch (_: Throwable) {
        }
        col.addView(row)
        return col to seek
    }
}
