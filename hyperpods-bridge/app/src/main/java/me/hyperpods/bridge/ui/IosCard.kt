package me.hyperpods.bridge.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import me.hyperpods.bridge.R

/**
 * App 分组卡片：24dp 圆角，多行分组；独立单行采用 26dp 胶囊。
 *
 * 行之间的分隔线**不在卡片里**，由 [IosRow] 自己画在自己顶部（第 1 行不画）——
 * 这样忘加行、中间插一行都不会出现"多一条 / 少一条"的分隔线。
 * clipToOutline 让行的按下高亮被圆角裁掉，不会溢出成直角。
 */
class IosCard @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private var sectionText: List<View> = emptyList()
    private var contentSuppressed = false
    private val defaultBackground: Boolean

    init {
        orientation = VERTICAL
        defaultBackground = background == null
        if (defaultBackground) setBackgroundResource(R.drawable.hp_ios_card)
        clipToOutline = true
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        if (defaultBackground && childCount == 1 && getChildAt(0) is IosRow) {
            setBackgroundResource(R.drawable.hp_ios_pill_card)
        }
    }

    /**
     * 卡片里所有行都因为"型号不支持"而隐藏时，卡片自己也不显示。
     * 行在 [IosRow.refreshVisibility] 里主动叫这里 —— 卡片不去监听子 View 的可见性，
     * 因为 Android 没有"子 View 可见性变了"的回调，轮询或反射都更脏。
     *
     * ⚠️ 不能只看**直接子级**：布局里常有一层 padding / 横向 `LinearLayout` 包着真正的控件
     * （例：主页「聆听模式」那张卡把 `IosSegmented` 包在这样一层里）。那层容器永远是 VISIBLE，
     * 只看它就会把"容器还在"当成"卡片还有内容"，于是控件藏了卡片还留着 —— 一张空壳卡。
     * 所以递归判断，且**容器本身不算内容**（见 [CardContentPolicy]）。
     */
    fun recomputeEmptiness() {
        val next = if (!contentSuppressed && hasVisibleLeafContent(this)) VISIBLE else GONE
        if (visibility != next) visibility = next
        for (i in 0 until sectionText.size) {
            val view = sectionText[i]
            if (view.visibility != next) view.visibility = next
        }
    }

    /**
     * 由代码**显式**决定整张卡的显隐（例：首页「系统增强未解锁」横幅，授权后必须整体消失）。
     *
     * ⚠️ 真机 2026-10-27 踩到：只把卡设成 GONE 不够 —— 之后任何一次
     * [recomputeEmptiness]（行可见性刷新 / [bindSectionText]）都会因为"卡里还有可见行"
     * 把它重新翻回 VISIBLE，于是横幅在已解锁状态下照样出现。这里加一个显式抑制位，
     * 让自动空壳判定不能覆盖调用方的决定。
     */
    fun setContentSuppressed(suppressed: Boolean) {
        if (contentSuppressed == suppressed) return
        contentSuppressed = suppressed
        recomputeEmptiness()
    }

    internal fun bindSectionText(views: List<View>) {
        sectionText = views.toList()
        recomputeEmptiness()
    }
}

/** A capability-gated control may sit inside padding/layout wrappers. */
internal fun View.recomputeContainingCard() {
    var ancestor = parent
    while (ancestor is View) {
        if (ancestor is IosCard) {
            ancestor.recomputeEmptiness()
            return
        }
        ancestor = ancestor.parent
    }
}

/** Zero-allocation equivalent of CardContentPolicy.hasVisibleContent(nodesOf(group)). */
private fun hasVisibleLeafContent(group: ViewGroup): Boolean {
    for (i in 0 until group.childCount) {
        val child = group.getChildAt(i)
        if (child.visibility != View.VISIBLE) continue
        if (child is ViewGroup) {
            if (hasVisibleLeafContent(child)) return true
        } else {
            return true
        }
    }
    return false
}

/** 把一个 [ViewGroup] 的直接子级适配成 [CardContentPolicy.Node]。 */
private fun nodesOf(group: ViewGroup): List<CardContentPolicy.Node> =
    (0 until group.childCount).map { ViewNode(group.getChildAt(it)) }

private class ViewNode(private val view: View) : CardContentPolicy.Node {
    override val visible: Boolean get() = view.visibility == View.VISIBLE
    override val container: Boolean get() = view is ViewGroup
    override val children: List<CardContentPolicy.Node>
        get() = (view as? ViewGroup)?.let { nodesOf(it) } ?: emptyList()
}

/**
 * 「卡片里还有没有可见的内容」——纯策略，可脱离 Android 单测（用桩节点，见 CardContentPolicyTest）。
 *
 * 口径：
 *   · 不可见（GONE / INVISIBLE）的节点一律不算；
 *   · **叶子**节点（Text / Image / 自绘 View…）可见就算内容；
 *   · **容器**（ViewGroup）本身不算内容，只有它下面**递归**存在可见叶子才算 ——
 *     于是「padding 容器包着一个 GONE 控件」会被正确判成空。
 *
 * 头部产品图**不是 IosCard**（它是页面顶部的独立区块），不经过这里，不受影响。
 */
internal object CardContentPolicy {

    /** 判定所需的视图信息；Android 的 [View] 与测试桩都实现它。 */
    interface Node {
        val visible: Boolean
        val container: Boolean
        val children: List<Node>
    }

    fun hasVisibleContent(nodes: List<Node>): Boolean =
        nodes.any { it.visible && (!it.container || hasVisibleContent(it.children)) }
}
