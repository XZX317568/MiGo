package me.hyperpods.bridge.ui

import android.app.Application
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelStore
import me.hyperpods.bridge.preferences.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PreferenceTransferModelReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @After fun reset() { LocalPreferenceChanges.listener = null }

    private class QueuedWorker : AbstractExecutorService() {
        val jobs = ArrayDeque<Runnable>()
        var stopped = false
        override fun execute(task: Runnable) { check(!stopped); jobs.add(task) }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> { shutdown(); return jobs.toMutableList().also { jobs.clear() } }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped && jobs.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
        fun runNext() { jobs.removeFirst().run() }
    }

    @Test fun acceptedImportRefreshesExactlyOnceAfterTheScreenIsCleared() {
        for (clearAfterPosting in listOf(false, true)) {
            val worker = QueuedWorker()
            val model = PreferenceTransferModel(app, LocalPreferenceStore(app), worker)
            val owner = ViewModelStore().apply { put("transfer", model) }
            var refreshes = 0
            LocalPreferenceChanges.listener = {
                assertEquals(Looper.getMainLooper(), Looper.myLooper())
                assertTrue(it.headChanged)
                assertFalse(app.getSharedPreferences("head_gestures", 0).getBoolean("enabled", true))
                refreshes++
            }
            app.getSharedPreferences("head_gestures", 0).edit().putBoolean("enabled", true).commit()
            (model.state as MutableLiveData).value = PreferenceTransferState(
                LocalPreferenceTransfer("test", head = HeadPreferences(calls = true)), importing = true)
            model.apply()
            model.apply() // Busy double-tap is not a second import.
            assertEquals(1, worker.jobs.size)
            if (clearAfterPosting) worker.runNext()
            owner.clear()
            if (!clearAfterPosting) worker.runNext()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, refreshes)
            assertNull(model.current.result)
            assertNull(shadowOf(app).nextStartedService)
        }
    }

    @Test fun previewSelectionAndCancelDoNotWriteAndAnApplyRequiresAnImport() {
        val worker = QueuedWorker()
        val model = PreferenceTransferModel(app, LocalPreferenceStore(app), worker)
        val owner = ViewModelStore().apply { put("transfer", model) }
        model.previewExport()
        worker.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(model.current.document)
        assertFalse(model.current.importing)
        model.apply()
        assertTrue(worker.jobs.isEmpty())
        assertTrue(app.getSharedPreferences("hyperpods_session", 0).all.isEmpty())
        owner.clear()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun partialPersistenceIsRenderedAsAResultAndRefreshesExistingOwners() {
        val worker = QueuedWorker()
        val model = PreferenceTransferModel(app, LocalPreferenceStore(app) { it.commit(); false }, worker)
        val owner = ViewModelStore().apply { put("transfer", model) }
        var received: PreferenceImportResult? = null
        LocalPreferenceChanges.listener = { received = it }
        (model.state as MutableLiveData).value = PreferenceTransferState(
            LocalPreferenceTransfer("test", phone = PhonePreferences(lidPopup = true)), importing = true)
        model.apply()
        worker.runNext()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PreferenceWrite.NOT_PERSISTED, model.current.result?.sections?.get(PreferenceSection.PHONE))
        assertEquals(model.current.result, received)
        assertFalse(model.current.busy)
        owner.clear()
    }
}
