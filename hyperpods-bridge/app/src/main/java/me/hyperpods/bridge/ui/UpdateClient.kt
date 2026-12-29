package me.hyperpods.bridge.ui

import org.json.JSONException
import java.io.ByteArrayOutputStream
import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** One user action, one bounded request chain. No account, telemetry or scheduled work. */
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

    fun latest(): UpdateRelease? = try {
        val latest = metadata("/latest")
        if (latest != null) UpdateReleases.parse(latest)
        else if (UpdateReleases.noStableRelease(checkNotNull(metadata("?per_page=10")))) null
        else throw UpdateFailure(UpdateIssue.METADATA)
    } catch (_: JSONException) {
        throw UpdateFailure(UpdateIssue.METADATA)
    }
}
