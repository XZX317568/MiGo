package me.hyperpods.bridge.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.R
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executor
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.util.concurrent.CancellationException
import javax.net.ssl.HttpsURLConnection

/** Historical UPDATE-01 recovery scenarios only. Never packaged; requires an injected transport. */
internal enum class TransferPhase {
    IDLE, CHECKING, EMPTY, CURRENT, AVAILABLE, DOWNLOADING, VERIFYING, READY, FAILED, CANCELLED,
}

internal data class TransferState(
    val phase: TransferPhase = TransferPhase.IDLE,
    val release: UpdateRelease? = null,
    val percent: Int = 0,
    val issue: UpdateIssue? = null,
    val downloadedBytes: Long = 0L,
) {
    // A failed check must never double as approval to download an APK.
    val retryDownload get() = phase == TransferPhase.FAILED && release != null &&
        (issue == UpdateIssue.INTERRUPTED || issue == UpdateIssue.SIZE)
}

internal class TransferSession(
    private val app: Context,
    private val io: Executor,
    private val client: () -> TransferClient,
    private val inspect: (Context, File, UpdateRelease) -> Unit = UpdatePackage::inspect,
) {
    companion object {
        private const val MAX_CACHE_AGE_MS = 7L * 24 * 60 * 60 * 1000
    }

    private val main = Handler(Looper.getMainLooper())
    private val live = MutableLiveData(TransferState())
    val state: LiveData<TransferState> get() = live
    val current get() = checkNotNull(live.value)
    private var active: TransferClient? = null
    private val record get() = app.getSharedPreferences("migo_update", Context.MODE_PRIVATE)
    private val partial get() = File(app.filesDir, "migo-update-partial.apk")
    private val apk get() = File(app.filesDir, "migo-updates/release.apk")

    private fun run(
        initial: TransferState,
        work: (TransferClient) -> TransferState,
    ) {
        if (active != null) return
        val task = client()
        active = task
        live.value = initial
        io.execute {
            val result = try {
                work(task)
            } catch (e: Exception) {
                val issue = when {
                    e is UpdateFailure -> e.issue
                    e is FileNotFoundException -> UpdateIssue.STORAGE
                    initial.phase == TransferPhase.VERIFYING -> UpdateIssue.INVALID
                    else -> UpdateIssue.NETWORK
                }
                TransferState(TransferPhase.FAILED, initial.release, issue = issue)
            }
            main.post {
                if (active === task) {
                    active = null
                    live.value = result
                    if (initial.phase == TransferPhase.DOWNLOADING && result.phase == TransferPhase.READY) {
                        Toast.makeText(app, R.string.update_complete, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    fun check() {
        run(TransferState(TransferPhase.CHECKING)) { task ->
            val result = task.metadata().checkRelease()
            TransferState(TransferPhase.valueOf(result.phase.name), result.release, issue = result.issue)
        }
    }

    fun download() {
        if (current.phase !in setOf(TransferPhase.AVAILABLE, TransferPhase.CANCELLED) &&
            !current.retryDownload) return
        val release = current.release ?: return
        run(TransferState(TransferPhase.DOWNLOADING, release)) { task ->
            task.ensureActive()
            UpdateReleases.validate(release)
            // A retry uses the validated release, never a cached redirect or byte range.
            val now = System.currentTimeMillis()
            val sameTarget = record.getString("tag", null) == release.tag &&
                record.getString("asset", null) == release.asset
            val started = if (sameTarget && record.contains("started")) {
                record.getLong("started", now)
            } else {
                now
            }
            // Retain an interrupted record until the new target is committed in full.
            // Do not refresh the age of a stale request with each tap.
            if (!isFresh(started)) {
                discard()
                throw UpdateFailure(UpdateIssue.EXPIRED)
            }
            discard(keepTarget = true)
            if (!record.edit().clear().putString("tag", release.tag).putString("asset", release.asset)
                    .putLong("started", started)
                    .putString("notes", release.notes).putLong("bytes", release.bytes).commit()) {
                throw UpdateFailure(UpdateIssue.STORAGE)
            }
            try {
                partial.outputStream().use { out ->
                    var downloaded = 0L
                    val counted = object : java.io.OutputStream() {
                        override fun write(b: Int) {
                            out.write(b)
                            downloaded++
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            out.write(b, off, len)
                            downloaded += len
                        }

                        override fun flush() = out.flush()
                    }
                    task.download(release, counted) { percent ->
                        val bytes = downloaded
                        main.post {
                            if (active === task) {
                                live.value = TransferState(
                                    TransferPhase.DOWNLOADING,
                                    release,
                                    percent,
                                    downloadedBytes = bytes,
                                )
                            }
                        }
                    }
                    out.fd.sync()
                }
                task.ensureActive()
                main.post { if (active === task) live.value = TransferState(TransferPhase.VERIFYING, release) }
                finishStaged(task, release)
            } catch (e: Exception) {
                // Preserve only the approved retry target on transport interruption.
                // Never append to bytes without a validator for the original asset.
                val issue = (e as? UpdateFailure)?.issue
                if (issue == UpdateIssue.SIZE) return@run interrupted(release, issue)
                if (issue == UpdateIssue.NETWORK || (issue == null && e is IOException && e !is FileNotFoundException)) {
                    return@run interrupted(release)
                }
                discard()
                throw e
            }
        }
    }

    fun cancel() {
        if (current.phase != TransferPhase.DOWNLOADING) return
        active?.cancel()
        active = null
        io.execute { discard() }
        live.value = TransferState(TransferPhase.CANCELLED, current.release)
    }

    private fun discard(keepTarget: Boolean = false) {
        if (!keepTarget && record.all.isNotEmpty()) record.edit().clear().commit()
        partial.delete()
        apk.delete()
    }

    private fun interrupted(release: UpdateRelease, issue: UpdateIssue = UpdateIssue.INTERRUPTED): TransferState {
        discard(keepTarget = true)
        return TransferState(TransferPhase.FAILED, release, issue = issue)
    }

    private fun isFresh(timestamp: Long): Boolean {
        val now = System.currentTimeMillis()
        return timestamp in (now - MAX_CACHE_AGE_MS)..now
    }

    private fun requireFresh(timestamp: Long) {
        if (!isFresh(timestamp)) throw UpdateFailure(UpdateIssue.EXPIRED)
    }

    private fun finishStaged(task: TransferClient, release: UpdateRelease): TransferState {
        verify(partial, release)
        task.ensureActive()
        apk.parentFile?.mkdirs()
        if (!partial.renameTo(apk)) throw UpdateFailure(UpdateIssue.STORAGE)
        return TransferState(TransferPhase.READY, release)
    }

    private fun verify(file: File, release: UpdateRelease) {
        if (!file.isFile) throw UpdateFailure(UpdateIssue.SIZE)
        requireFresh(file.lastModified())
        if (record.contains("started")) requireFresh(record.getLong("started", 0L))
        if (file.length() != release.bytes) throw UpdateFailure(UpdateIssue.SIZE)
        try {
            inspect(app, file, release)
        } catch (e: RuntimeException) {
            throw UpdateFailure(UpdateIssue.INVALID)
        }
    }

    internal fun restore() {
        run(TransferState(TransferPhase.VERIFYING)) { task ->
            try {
                if (!record.contains("tag")) {
                    discard()
                    return@run TransferState()
                }
                val release = UpdateRelease(record.getString("tag", "").orEmpty(), record.getString("notes", "").orEmpty(),
                    record.getString("asset", "").orEmpty(), record.getLong("bytes", 0L))
                UpdateReleases.validate(release)
                if (UpdateReleases.compare(release.tag, BuildConfig.VERSION_NAME) <= 0) {
                    discard()
                    return@run TransferState()
                }
                if (record.contains("started")) requireFresh(record.getLong("started", 0L))
                val source = if (apk.isFile) apk else partial
                if (!source.isFile) return@run interrupted(release)
                requireFresh(source.lastModified())
                if (source.length() != release.bytes) return@run interrupted(release, UpdateIssue.SIZE)
                if (source == partial) {
                    // The process can die after fsync but before validation/atomic rename.
                    finishStaged(task, release)
                } else {
                    partial.delete()
                    verify(apk, release)
                    TransferState(TransferPhase.READY, release)
                }
            } catch (e: Exception) {
                discard()
                throw e
            }
        }
    }

    /** Only the live view which received this tap may launch system UI. */
    fun prepareInstall(launch: (File) -> Unit) {
        if (current.phase != TransferPhase.READY) return
        val release = current.release ?: return
        run(TransferState(TransferPhase.VERIFYING, release)) { task ->
            try {
                verify(apk, release)
            } catch (e: Exception) {
                if (e is UpdateFailure && e.issue == UpdateIssue.SIZE) return@run interrupted(release, e.issue)
                discard()
                throw e
            }
            main.post {
                if (active === task) launch(apk)
            }
            TransferState(TransferPhase.READY, release)
        }
    }
}

internal class TransferClient(private val connect: (URI) -> HttpsURLConnection) {
    fun metadata() = UpdateClient(connect)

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

    private inline fun <T> get(uri: URI, read: (HttpsURLConnection, Int) -> T): T {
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
                setRequestProperty("Accept", "application/octet-stream")
            }
            val code = connection.responseCode
            if (code == 403 || code == 429) throw UpdateFailure(UpdateIssue.LIMITED)
            return read(connection, code)
        } finally {
            current = null
            connection.disconnect()
        }
    }

    fun download(release: UpdateRelease, output: OutputStream, progress: (Int) -> Unit) {
        UpdateReleases.validate(release)
        var uri = URI(release.url)
        repeat(4) {
            get(uri) { c, code ->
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
