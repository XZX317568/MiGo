package me.hyperpods.bridge.ui

import me.hyperpods.bridge.BuildConfig
import org.json.JSONObject
import java.io.IOException
import java.net.URI

internal enum class UpdateIssue {
    NETWORK, LIMITED, METADATA, NO_ASSET, WRONG_CHANNEL, SOURCE, SIZE, INTERRUPTED,
    INVALID, PACKAGE, SIGNATURE, VERSION, INSTALLER, STORAGE, EXPIRED,
}

internal class UpdateFailure(val issue: UpdateIssue) : IOException(issue.name)

internal data class UpdateRelease(
    val tag: String,
    val notes: String,
    val asset: String = "",
    val bytes: Long = 0,
    val unavailable: UpdateIssue? = null,
) {
    val url get() = "${UpdateReleases.links.releases}/download/$tag/$asset"
    val version get() = tag.removePrefix("v").removePrefix("V")
}

/** GitHub tags guide presentation only. Installation always depends on the signed APK. */
internal object UpdateReleases {
    val links get() = checkNotNull(ProjectLinks.official)
    const val MAX_APK = 96L * 1024 * 1024
    const val MAX_JSON = 1024L * 1024
    private val tagPattern = Regex("[vV]?(?:0|[1-9][0-9]{0,8})(?:[.](?:0|[1-9][0-9]{0,8})){2}")
    private val assetPattern = Regex("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,160}[.]apk", RegexOption.IGNORE_CASE)
    private val debugName = Regex("(?:^|[._+-])debug[._+-]", RegexOption.IGNORE_CASE)
    private val otherBuild = Regex("(?:^|[._+-])(preview|unsigned|test|private)[._+-]", RegexOption.IGNORE_CASE)
    private val releaseAssetsPath = Regex("/github-production-release-asset/[0-9]+/[a-zA-Z0-9-]+")
    private val objectsAssetsPath = Regex("/github-production-release-asset(?:-[0-9a-fA-F]+)?/[0-9]+/[a-zA-Z0-9-]+")

    // Repository previews can be marked as GitHub's latest non-prerelease entry.
    fun isPreviewTag(tag: String): Boolean =
        tag.endsWith("-preview") && tagPattern.matches(tag.removeSuffix("-preview"))

    fun compare(tag: String, installed: String): Int {
        fun components(raw: String): List<Int> {
            if (!tagPattern.matches(raw)) throw UpdateFailure(UpdateIssue.METADATA)
            return raw.trimStart('v', 'V').split('.').map { it.toInt() }
        }
        val remote = components(tag)
        val local = components(installed.substringBefore('+'))
        for (i in remote.indices) {
            if (remote[i] != local[i]) return remote[i].compareTo(local[i])
        }
        return 0
    }

    /** A 404 alone can also mean inaccessible repository. Confirm with the public list. */
    fun noStableRelease(list: String): Boolean {
        val entries = org.json.JSONArray(list)
        return (0 until entries.length()).all {
            val item = entries.getJSONObject(it)
            item.getBoolean("prerelease") || item.getBoolean("draft")
        }
    }

    fun parse(json: String, debug: Boolean = BuildConfig.DEBUG): UpdateRelease {
        val meta = JSONObject(json)
        if (meta.getBoolean("draft") || meta.getBoolean("prerelease")) throw UpdateFailure(UpdateIssue.METADATA)
        val tag = meta.getString("tag_name")
        if (!tagPattern.matches(tag)) throw UpdateFailure(UpdateIssue.METADATA)
        val notes = if (meta.isNull("body")) "" else meta.getString("body").trim().let {
            if (it.length > 6000) it.take(6000) + "…" else it
        }
        val info = UpdateRelease(tag, notes)
        val assets = meta.getJSONArray("assets")
        val candidates = (0 until assets.length()).map { assets.getJSONObject(it) }.filter {
            val name = it.getString("name")
            it.optString("state") == "uploaded" && assetPattern.matches(name) && !otherBuild.containsMatchIn(name)
        }
        val match = candidates.filter { debugName.containsMatchIn(it.getString("name")) == debug }
        if (match.size != 1) return info.copy(unavailable =
            if (match.isEmpty() && candidates.isNotEmpty()) UpdateIssue.WRONG_CHANNEL else UpdateIssue.NO_ASSET)
        val file = match.single()
        val release = info.copy(asset = file.getString("name"), bytes = file.getLong("size"))
        if (file.getString("browser_download_url") != release.url) throw UpdateFailure(UpdateIssue.SOURCE)
        validate(release, debug)
        return release
    }

    fun validate(release: UpdateRelease, debug: Boolean = BuildConfig.DEBUG) {
        if (!tagPattern.matches(release.tag) || !assetPattern.matches(release.asset) ||
            otherBuild.containsMatchIn(release.asset)) throw UpdateFailure(UpdateIssue.SOURCE)
        if (debugName.containsMatchIn(release.asset) != debug) throw UpdateFailure(UpdateIssue.WRONG_CHANNEL)
        if (release.bytes !in 1..MAX_APK) throw UpdateFailure(UpdateIssue.SIZE)
    }

    // Only the exact repository URL may initiate a download. No wildcards, credentials,
    // ports, encoded paths or redirects back into GitHub's arbitrary web routes.
    fun redirect(location: String): URI {
        val target = runCatching { URI(location) }.getOrNull() ?: throw UpdateFailure(UpdateIssue.SOURCE)
        val allowedPath = when (target.rawAuthority) {
            "release-assets.githubusercontent.com" -> releaseAssetsPath
            "objects.githubusercontent.com" -> objectsAssetsPath
            else -> null
        }
        if (target.scheme != "https" || allowedPath == null ||
            target.rawFragment != null || !allowedPath.matches(target.rawPath.orEmpty())) {
            throw UpdateFailure(UpdateIssue.SOURCE)
        }
        return target
    }
}
