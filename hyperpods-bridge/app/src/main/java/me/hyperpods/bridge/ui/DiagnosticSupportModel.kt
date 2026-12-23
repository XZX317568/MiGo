package me.hyperpods.bridge.ui

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java.util.concurrent.Executors

internal data class DiagnosticSupportState(
    val snapshot: DiagnosticExportSnapshot? = null,
    val busy: Boolean = false,
    val failed: Boolean = false,
    val saveResult: Boolean? = null
)

/** Finite reads and user-requested writes survive rotation; no Activity is retained. */
internal class DiagnosticSupportModel(application: Application) : AndroidViewModel(application) {
    private val updates = MutableLiveData(DiagnosticSupportState())
    val state: LiveData<DiagnosticSupportState> = updates
    val current: DiagnosticSupportState get() = updates.value ?: DiagnosticSupportState()
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cleared = false
    var pendingSaveText: String? = null

    fun load() {
        if (current.busy || cleared) return
        updates.value = current.copy(busy = true, failed = false, saveResult = null)
        executor.execute {
            val result = runCatching {
                val context = getApplication<Application>()
                val observation = DiagnosticReader.observe()
                DiagnosticSupportReader.read(context, DiagnosticReader.read(context, observation), observation)
            }
            main.post {
                if (!cleared) updates.value = DiagnosticSupportState(result.getOrNull(), failed = result.isFailure)
            }
        }
    }

    fun save(uri: Uri, text: String) {
        if (current.busy || cleared) return
        updates.value = current.copy(busy = true, saveResult = null)
        executor.execute {
            val success = runCatching {
                val output = getApplication<Application>().contentResolver.openOutputStream(uri, "wt")
                    ?: error("No writable document")
                output.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
            }.isSuccess
            main.post {
                if (!cleared) updates.value = current.copy(busy = false, saveResult = success)
            }
        }
    }

    fun acknowledgeSave() { updates.value = current.copy(saveResult = null) }

    override fun onCleared() {
        cleared = true
        pendingSaveText = null
        main.removeCallbacksAndMessages(null)
        executor.shutdown()
    }
}
