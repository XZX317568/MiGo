package me.hyperpods.bridge.ui

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** One user action; bounded metadata bodies. No account, telemetry or scheduled work. */
internal class UpdateClient(
    private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
) {
    private fun metadata(suffix: String): String? {
        val connection = connect(URI(UpdateReleases.links.releasesApi + suffix))
        try {
            connection.apply {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", "MiGo-Android")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            val code = connection.responseCode
            if (code == 403 || code == 429) throw UpdateFailure(UpdateIssue.LIMITED)
            if (code == 404 && suffix == "/latest") return null
            if (code != 200) throw UpdateFailure(UpdateIssue.NETWORK)
            if (connection.contentLengthLong > UpdateReleases.MAX_JSON) throw UpdateFailure(UpdateIssue.SIZE)
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > UpdateReleases.MAX_JSON) throw UpdateFailure(UpdateIssue.SIZE)
                    output.write(buffer, 0, count)
                }
            }
            return output.toString("UTF-8")
        } finally {
            connection.disconnect()
        }
    }

    private fun latestStableAfterPreview(): UpdateRelease? {
        var page = 1
        while (true) {
            val suffix = "?per_page=10" + if (page == 1) "" else "&page=$page"
            val entries = JSONArray(checkNotNull(metadata(suffix)))
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                if (!entry.getBoolean("draft") && !entry.getBoolean("prerelease") &&
                    !UpdateReleases.isPreviewTag(entry.getString("tag_name"))) {
                    return UpdateReleases.parse(entry.toString())
                }
            }
            if (entries.length() < 10) return null
            page++
        }
    }

    fun latest(): UpdateRelease? = try {
        val latest = metadata("/latest")
        if (latest != null) {
            if (UpdateReleases.isPreviewTag(JSONObject(latest).getString("tag_name"))) latestStableAfterPreview()
            else UpdateReleases.parse(latest)
        }
        else if (UpdateReleases.noStableRelease(checkNotNull(metadata("?per_page=10")))) null
        else throw UpdateFailure(UpdateIssue.METADATA)
    } catch (_: JSONException) {
        throw UpdateFailure(UpdateIssue.METADATA)
    }
}
