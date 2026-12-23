package me.hyperpods.bridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CardContentPolicy] 的行为：卡片"空不空"只看**可见的实内容**，容器本身不算 ——
 * 这正是"padding 容器包着一个 GONE 控件"仍显示空卡那个 bug 的根。
 */
class CardContentPolicyTest {

    /** 测试桩：visible / container / children（不碰 Android）。 */
    private class N(
        override val visible: Boolean = true,
        override val container: Boolean = false,
        override val children: List<CardContentPolicy.Node> = emptyList()
    ) : CardContentPolicy.Node

    @Test
    fun aVisibleLeafIsContent() {
        assertTrue(CardContentPolicy.hasVisibleContent(listOf(N(visible = true, container = false))))
    }

    @Test
    fun aGoneLeafIsNotContent() {
        assertFalse(CardContentPolicy.hasVisibleContent(listOf(N(visible = false))))
    }

    @Test
    fun aVisibleButEmptyContainerIsNotContent() {
        // padding 容器：VISIBLE 但里面什么都没有 —— 不算内容
        assertFalse(CardContentPolicy.hasVisibleContent(listOf(N(visible = true, container = true))))
    }

    @Test
    fun aContainerWhoseOnlyChildIsGoneIsNotContent() {
        // 容器包着一个 GONE 控件 —— 空壳（线上那个 bug）
        val wrapper = N(visible = true, container = true, children = listOf(N(visible = false)))
        assertFalse(CardContentPolicy.hasVisibleContent(listOf(wrapper)))
    }

    @Test
    fun aContainerWithADeepVisibleLeafIsContent() {
        // 容器 → 容器 → 可见叶子
        val leaf = N(visible = true, container = false)
        val inner = N(visible = true, container = true, children = listOf(leaf))
        val outer = N(visible = true, container = true, children = listOf(inner))
        assertTrue(CardContentPolicy.hasVisibleContent(listOf(outer)))
    }

    @Test
    fun aGoneContainerHidesWhateverIsInside() {
        val leaf = N(visible = true, container = false)
        val wrapper = N(visible = false, container = true, children = listOf(leaf))
        assertFalse(CardContentPolicy.hasVisibleContent(listOf(wrapper)))
    }

    @Test
    fun anyVisibleLeafAnywhereMakesTheCardVisible() {
        val emptyShell = N(visible = true, container = true, children = listOf(N(visible = false)))
        val liveRow = N(visible = true, container = true, children = listOf(N(visible = true)))
        assertTrue(CardContentPolicy.hasVisibleContent(listOf(emptyShell, liveRow)))
    }

    @Test
    fun aCardWithNoChildrenIsEmpty() {
        assertFalse(CardContentPolicy.hasVisibleContent(emptyList()))
    }
}