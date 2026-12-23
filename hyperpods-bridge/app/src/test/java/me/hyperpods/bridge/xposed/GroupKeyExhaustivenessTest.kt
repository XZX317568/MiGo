package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `groupKeyOf(section)` 的**穷尽性**校验。
 *
 * 为什么值得测（2026-10-05 加）：`groupKeyOf` 的 `else` 兜底是 `KEY_GRP_ADV`，
 * 于是"往 `GROUP_TITLES` 里加了一个分区、却忘了在 `groupKeyOf` 里登记"这种错
 * **编译不报错、`FeatureLayoutTest` 的 9 个用例也全绿**，真机上却表现为
 * 这一段的卡被静默并进「高级」卡（或干脆不出现）。
 *
 * 两个方向都验：
 *  - `GROUP_TITLES` 是"会渲染的分区"的权威清单 → 每个 key 都必须有自己的 groupKey；
 *  - `ROW_LAYOUT` 是"会落位的行"的权威表 → 每行所属分区也必须有自己的 groupKey。
 *
 * 说明：这些布局表是**文件级声明**（刻意放在 `object FeatureUiInjector` 外面，
 * 否则 JVM 单测一读对象成员就会 `ExceptionInInitializerError`），所以这里直接按顶层名字引用。
 * 另外 `KEY_GRP_ADV` 本身是 `private`，测试里用字面量比较。
 */
class GroupKeyExhaustivenessTest {

    /** `groupKeyOf` 的 else 兜底目标；除 `adv` 自己以外，任何分区都不该落到它头上。 */
    private val advGroupKey = "hyperpods_grp_adv"

    @Test
    fun everyRenderedSectionHasItsOwnGroupKey() {
        val sections = GROUP_TITLES.keys.filter { it != "adv" }
        assertTrue("GROUP_TITLES 至少该有 10 个分区，现在只有 ${sections.size} 个", sections.size >= 10)

        val unregistered = sections.filter { groupKeyOf(it) == advGroupKey }
        assertEquals(
            "这些分区没在 groupKeyOf 里登记，会被静默并进「高级」卡：$unregistered",
            emptyList<String>(),
            unregistered
        )
    }

    @Test
    fun everySectionUsedByRowLayoutHasItsOwnGroupKey() {
        val sections = (
            ROW_LAYOUT.values.map { it.first } +
                FIXED_ROW_KEYS.mapNotNull { ROW_LAYOUT[it]?.first }
            ).distinct().filter { it != "adv" }

        val unregistered = sections.filter { groupKeyOf(it) == advGroupKey }
        assertEquals(
            "ROW_LAYOUT 里出现了未登记的分区，这些行会被塞进「高级」卡：$unregistered",
            emptyList<String>(),
            unregistered
        )
    }

    @Test
    fun distinctSectionsGetDistinctGroupKeys() {
        val keys = GROUP_TITLES.keys.filter { it != "adv" }.map { groupKeyOf(it) }
        assertEquals("两个分区映射到了同一个 groupKey，会合并成一张卡", keys.size, keys.distinct().size)
    }
}

/**
 * 「按官方的来」得能逐条说出出处：每个分区要么指得到官方材料，要么明确标成我们自有。
 * 这条测试让"加了分区却忘了登记来源"必然失败 —— 与上面的 groupKey 穷举同理。
 *
 * 缘起（2026-10-10）：目标里 ①是"按官方的来"，但此前从没有人逐段核对过；
 * 于是把出处写成表，并让表与 GROUP_TITLES 逐键同序。
 */
class SectionAppleSourceTest {

    @Test
    fun everySectionDeclaresItsAppleSource() {
        assertEquals(
            "SECTION_APPLE_SOURCE 必须与 GROUP_TITLES 逐键同序 —— 加了分区就要说出它凭什么存在",
            GROUP_TITLES.keys.toList(),
            SECTION_APPLE_SOURCE.keys.toList()
        )
        for ((section, source) in SECTION_APPLE_SOURCE) {
            assertTrue("分区 $section 没写来源", source.isNotBlank())
            assertTrue(
                "分区 $section 的来源必须二选一：'Apple：…' 或 '自有：…'（现在是「$source」）",
                source.startsWith("Apple：") || source.startsWith("自有：")
            )
        }
        // 官方来源要占多数，否则"按官方的来"就是空话
        val appleCount = SECTION_APPLE_SOURCE.values.count { it.startsWith("Apple：") }
        assertTrue(
            "Apple 来源的分区只占 $appleCount / ${SECTION_APPLE_SOURCE.size}，太少",
            appleCount * 2 >= SECTION_APPLE_SOURCE.size
        )
    }
}
