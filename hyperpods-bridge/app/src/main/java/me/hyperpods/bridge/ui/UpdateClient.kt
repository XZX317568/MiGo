package me.hyperpods.bridge.ui

import org.json.JSONException
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.util.concurrent.CancellationException
import javax.net.ssl.HttpsURLConnection

/** One user action, one bounded request chain. No account, telemetry or scheduled work. */
internal class UpdateClient(
    private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection },
) {
    @Volatile private var cancelled = false
    @Volatile private var current: HttpsURLConnection? = null

    fun cancel() {
        cancelled = true
        val pending = current ?: return
        Thread({ runCatching { pending.disconnect() } }, "MiGo-cancel").start()
    }

    fun ensureActive() {
        if (cancelled) throw CancellationException()
    }

    private inline fun <T> get(uri: URI, json: Boolean, read: (HttpsURLConnection, Int) -> T): T {
        ensureActive()
        val connection = connect(uri)
        current = connection
        try {
            ensureActive()
            connection.apply {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", "MiGo-Android")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Accept", if (json) "application/vnd.github+json" else "application/octet-stream")
            }
            val code = connection.responseCode
            if (code == 403 || code == 429) throw UpdateFailure(UpdateIssue.LIMITED)
            return read(connection, code)
        } finally {
            current = null
            connection.disconnect()
        }
    }

    private fun metadata(suffix: String): String? = get(URI(UpdateReleases.links.releasesApi + suffix), true) { c, code ->
        if (code == 404 && suffix == "/latest") return@get null
        if (code != 200) throw UpdateFailure(UpdateIssue.NETWORK)
        if (c.contentLengthLong > UpdateReleases.MAX_JSON) throw UpdateFailure(UpdateIssue.SIZE)
        val output = ByteArrayOutputStream()
        c.inputStream.use { copy(it, output, UpdateReleases.MAX_JSON) {} }
        output.toString("UTF-8")
    }

    fun latest(): UpdateRelease? = try {
        val latest = metadata("/latest")
        if (latest != null) UpdateReleases.parse(latest)
        else if (UpdateReleases.noStableRelease(checkNotNull(metadata("?per_page=10")))) null
        else throw UpdateFailure(UpdateIssue.METADATA)
    } catch (_: JSONException) {
        throw UpdateFailure(UpdateIssue.METADATA)
    }

    fun download(release: UpdateRelease, output: OutputStream, progress: (Int) -> Unit) {
        UpdateReleases.validate(release)
        var uri = URI(release.url)
        repeat(4) {
            get(uri, false) { c, code ->
                when (code) {
                    301, 302, 303, 307, 308 -> uri = UpdateReleases.redirect(c.getHeaderField("Location").orEmpty())
                    404, 410 -> throw UpdateFailure(UpdateIssue.EXPIRED)
                    200 -> {
                        if (c.contentLengthLong >= 0 && c.contentLengthLong != release.bytes) throw UpdateFailure(UpdateIssue.SIZE)
                        val size = c.inputStream.use { copy(it, output, release.bytes, progress) }
                        if (size != release.bytes) throw UpdateFailure(UpdateIssue.SIZE)
                        return
                    }
                    else -> throw UpdateFailure(UpdateIssue.NETWORK)
                }
            }
        }
        throw UpdateFailure(UpdateIssue.SOURCE)
    }

    private fun copy(input: InputStream, output: OutputStream, limit: Long, progress: (Int) -> Unit): Long {
        var total = 0L
        var reported = 0
        val buffer = ByteArray(32 * 1024)
        while (true) {
            ensureActive()
            val count = input.read(buffer)
            if (count < 0) return total
            ensureActive()
            total += count
            if (total > limit) throw UpdateFailure(UpdateIssue.SIZE)
            output.write(buffer, 0, count)
            val percent = (100 * total / limit).toInt()
            if (percent > reported) {
                reported = percent
                progress(percent)
            }
        }
    }
}
