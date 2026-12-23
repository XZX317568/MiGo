package me.hyperpods.bridge.ui

/**
 * 解析 + 比对逻辑**抽成纯函数**，好让守卫本身也能被测试。
 *
 * 为什么（2026-10-10）：写预览台守卫时，正则漏了"key 带引号"这一层，导致**一个标题都解析不出来**、
 * 测试永远通过 —— 守卫失效比没有守卫更危险。所以解析与比对在这里是纯函数，另有一条自测喂"已知会被抓到的样本"。
 */
internal object PreviewSpec {

    /** 预览台 ROWS 表里的行标题。行形如：  ['a11y', { t:'提示音音量', s:'当前 80%' }], */
    // 注意 key 里可能有数字（a11y / hha / hpp…）—— 只写 [a-z]+ 会静默跳过那些行（自测当场抓到过）
    private val TITLE = Regex("""\[\s*'[a-z0-9]+'\s*,\s*\{[^}]*?t:'([^']+)'""")

    fun titles(previewHtml: String): List<String> =
        TITLE.findAll(previewHtml).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()

    /** 预览台里有、真实源里找不到的标题（= 脱节）。 */
    fun staleTitles(previewHtml: String, sources: String, allowed: Set<String> = emptySet()): List<String> =
        titles(previewHtml).filter { it !in allowed && !sources.contains(it) }
}
