package me.hyperpods.bridge.ui

/**
 * 对外链接的唯一来源。
 *
 * ⚠️ 改这里就是改源码，必须同换 `BUILD_MARK` 并重跑门禁。
 */
internal object ProjectLinks {

    // 仅在人工核实公开仓后填写 owner/repo；不从 git remote、用户输入或历史地址推断。
    private const val VERIFIED_PUBLIC_REPO = "XZX317568/MiGo"
    val official = forRepository(VERIFIED_PUBLIC_REPO)

    class Links(slug: String) {
        val home = "https://github.com/$slug"
        val releasesApi = "https://api.github.com/repos/$slug/releases"
        // 列表可在首发前访问；网页内容不代表安装包已检查过更新。
        val releases = "$home/releases"
        val issues = "$home/issues"
    }

    fun forRepository(slug: String): Links? {
        if (!Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_-][A-Za-z0-9_.-]{0,99}").matches(slug)) return null
        return Links(slug)
    }
}
