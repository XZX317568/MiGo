package me.hyperpods.bridge.ui

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import me.hyperpods.bridge.preferences.*
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService

internal data class PreferenceTransferState(
    val document: LocalPreferenceTransfer? = null,
    val importing: Boolean = false,
    val device: PreferenceDevice? = null,
    val busy: Boolean = false,
    val message: Int? = null,
    val result: PreferenceImportResult? = null
)

internal class PreferenceTransferModel(
    application: Application,
    private val store: LocalPreferenceStore,
    private val worker: ExecutorService
) : AndroidViewModel(application) {
    constructor(application: Application) : this(
        application, LocalPreferenceStore(application), Executors.newSingleThreadExecutor())
    private val updates = MutableLiveData(PreferenceTransferState())
    val state: LiveData<PreferenceTransferState> = updates
    val current get() = updates.value ?: PreferenceTransferState()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cleared = false
    var pendingSaveText: String? = null

    fun previewExport(device: PreferenceDevice? = null) {
        if (current.busy) return
        updates.value = PreferenceTransferState(device = device, busy = true)
        worker.execute {
            val snapshot = runCatching { store.snapshot(device?.address) }
            post { updates.value = current.copy(document = snapshot.getOrNull(), busy = false,
                message = if (snapshot.isFailure) me.hyperpods.bridge.R.string.transfer_read_failed else null) }
        }
    }

    fun selectTarget(device: PreferenceDevice?) {
        if (current.busy || current.result != null) return
        if (current.importing) updates.value = current.copy(device = device, message = null)
        else previewExport(device)
    }

    fun load(uri: Uri) {
        if (current.busy) return
        updates.value = PreferenceTransferState(importing = true, busy = true)
        worker.execute {
            val parsed = runCatching {
                val stream = getApplication<Application>().contentResolver.openInputStream(uri) ?: error("No document")
                stream.use(LocalPreferenceCodec::read)
            }
            post { updates.value = PreferenceTransferState(document = parsed.getOrNull(), importing = true,
                message = if (parsed.isFailure) me.hyperpods.bridge.R.string.transfer_invalid else null) }
        }
    }

    fun apply() {
        val preview = current
        val document = preview.document ?: return
        if (!preview.importing || preview.busy || preview.result != null) return
        updates.value = preview.copy(busy = true, message = null)
        worker.execute {
            val result = runCatching { store.apply(document, preview.device?.address) }
            main.post {
                // An accepted write outlives this screen. Always refresh existing owners, even when
                // Back cleared the ViewModel during persistence; only rendering is lifecycle-bound.
                val refreshed = result.getOrNull()?.let { runCatching { LocalPreferenceChanges.dispatch(it) }.isSuccess } ?: true
                if (cleared) return@post
                updates.value = preview.copy(result = result.getOrNull(), message = when {
                    result.isFailure -> me.hyperpods.bridge.R.string.transfer_target_expired
                    !refreshed -> me.hyperpods.bridge.R.string.transfer_refresh_failed
                    else -> null
                })
            }
        }
    }

    fun save(uri: Uri, text: String) {
        if (current.busy) return
        updates.value = current.copy(busy = true, message = null)
        worker.execute {
            val result = runCatching {
                val stream = getApplication<Application>().contentResolver.openOutputStream(uri, "wt") ?: error("No document")
                stream.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
            }
            post { updates.value = current.copy(busy = false,
                message = if (result.isSuccess) me.hyperpods.bridge.R.string.transfer_saved else me.hyperpods.bridge.R.string.transfer_save_failed) }
        }
    }

    private fun post(block: () -> Unit) { main.post { if (!cleared) block() } }
    override fun onCleared() {
        cleared = true
        pendingSaveText = null
        worker.shutdown()
    }
}
