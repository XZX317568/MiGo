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
import java.util.concurrent.Executors

internal enum class UpdatePhase {
    IDLE, CHECKING, EMPTY, CURRENT, AVAILABLE, DOWNLOADING, VERIFYING, READY, FAILED, CANCELLED,
}

internal data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val release: UpdateRelease? = null,
    val percent: Int = 0,
    val issue: UpdateIssue? = null,
    val downloadedBytes: Long = 0L,
) {
    // A failed check must never double as approval to download an APK.
    val retryDownload get() = phase == UpdatePhase.FAILED && release != null &&
        (issue == UpdateIssue.INTERRUPTED || issue == UpdateIssue.SIZE)
}

/** One application-owned writer. Dismissing the sheet doesn't stop a transfer. Nothing
 * schedules work: even an interrupted transfer needs another explicit tap to go online. */
internal class UpdateSession(
    private val app: Context,
    private val io: Executor = Executors.newSingleThreadExecutor(),
    private val client: () -> UpdateClient = { UpdateClient() },
    private val inspect: (Context, File, UpdateRelease) -> Unit = UpdatePackage::inspect,
) {
    companion object {
        private const val MAX_CACHE_AGE_MS = 7L * 24 * 60 * 60 * 1000
        private var instance: UpdateSession? = null
        fun get(context: Context): UpdateSession = instance ?: UpdateSession(context.applicationContext).also {
            instance = it
            it.restore()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val live = MutableLiveData(UpdateState())
    val state: LiveData<UpdateState> get() = live
    val current get() = checkNotNull(live.value)
    private var active: UpdateClient? = null
    private val record get() = app.getSharedPreferences("migo_update", Context.MODE_PRIVATE)
    private val partial get() = File(app.filesDir, "migo-update-partial.apk")
    private val apk get() = File(app.filesDir, "migo-updates/release.apk")

    private fun run(
        initial: UpdateState,
        work: (UpdateClient) -> UpdateState,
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
                    initial.phase == UpdatePhase.VERIFYING -> UpdateIssue.INVALID
                    else -> UpdateIssue.NETWORK
                }
                UpdateState(UpdatePhase.FAILED, initial.release, issue = issue)
            }
            main.post {
                if (active === task) {
                    active = null
                    live.value = result
                    if (initial.phase == UpdatePhase.DOWNLOADING && result.phase == UpdatePhase.READY) {
                        Toast.makeText(app, R.string.update_complete, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    fun check() {
        if (BuildConfig.APPLICATION_ID.endsWith(".preview")) return
        run(UpdateState(UpdatePhase.CHECKING)) { task ->
            val release = task.latest() ?: return@run UpdateState(UpdatePhase.EMPTY)
            when {
                UpdateReleases.compare(release.tag, BuildConfig.VERSION_NAME) <= 0 -> UpdateState(UpdatePhase.CURRENT, release)
                release.unavailable != null -> UpdateState(UpdatePhase.FAILED, release, issue = release.unavailable)
                else -> UpdateState(UpdatePhase.AVAILABLE, release)
            }
        }
    }

    fun download() {
        if (current.phase !in setOf(UpdatePhase.AVAILABLE, UpdatePhase.CANCELLED) &&
            !current.retryDownload) return
        val release = current.release ?: return
        run(UpdateState(UpdatePhase.DOWNLOADING, release)) { task ->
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
                                live.value = UpdateState(
                                    UpdatePhase.DOWNLOADING,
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
                main.post { if (active === task) live.value = UpdateState(UpdatePhase.VERIFYING, release) }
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
        if (current.phase != UpdatePhase.DOWNLOADING) return
        active?.cancel()
        active = null
        io.execute { discard() }
        live.value = UpdateState(UpdatePhase.CANCELLED, current.release)
    }

    private fun discard(keepTarget: Boolean = false) {
        if (!keepTarget && record.all.isNotEmpty()) record.edit().clear().commit()
        partial.delete()
        apk.delete()
    }

    private fun interrupted(release: UpdateRelease, issue: UpdateIssue = UpdateIssue.INTERRUPTED): UpdateState {
        discard(keepTarget = true)
        return UpdateState(UpdatePhase.FAILED, release, issue = issue)
    }

    private fun isFresh(timestamp: Long): Boolean {
        val now = System.currentTimeMillis()
        return timestamp in (now - MAX_CACHE_AGE_MS)..now
    }

    private fun requireFresh(timestamp: Long) {
        if (!isFresh(timestamp)) throw UpdateFailure(UpdateIssue.EXPIRED)
    }

    private fun finishStaged(task: UpdateClient, release: UpdateRelease): UpdateState {
        verify(partial, release)
        task.ensureActive()
        apk.parentFile?.mkdirs()
        if (!partial.renameTo(apk)) throw UpdateFailure(UpdateIssue.STORAGE)
        return UpdateState(UpdatePhase.READY, release)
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
        run(UpdateState(UpdatePhase.VERIFYING)) { task ->
            try {
                if (!record.contains("tag")) {
                    discard()
                    return@run UpdateState()
                }
                val release = UpdateRelease(record.getString("tag", "").orEmpty(), record.getString("notes", "").orEmpty(),
                    record.getString("asset", "").orEmpty(), record.getLong("bytes", 0L))
                UpdateReleases.validate(release)
                if (UpdateReleases.compare(release.tag, BuildConfig.VERSION_NAME) <= 0) {
                    discard()
                    return@run UpdateState()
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
                    UpdateState(UpdatePhase.READY, release)
                }
            } catch (e: Exception) {
                discard()
                throw e
            }
        }
    }

    /** Only the live view which received this tap may launch system UI. */
    fun prepareInstall(launch: (File) -> Unit) {
        if (current.phase != UpdatePhase.READY) return
        val release = current.release ?: return
        run(UpdateState(UpdatePhase.VERIFYING, release)) { task ->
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
            UpdateState(UpdatePhase.READY, release)
        }
    }
}
