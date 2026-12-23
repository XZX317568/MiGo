package me.hyperpods.bridge.preferences

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import me.hyperpods.bridge.head.HeadSettings
import me.hyperpods.bridge.protocol.ProtocolSession
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LocalPreferenceConcurrentWritersReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val address = "AA:BB:CC:DD:EE:10"
    private val profileName get() = "hyperpods_session_device_${address.replace(':', '_')}"

    @Before fun paired() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val device = adapter.getRemoteDevice(address)
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(setOf(device))
    }

    @Test fun firstProfileMigrationCannotOverwriteAnAcceptedDeviceImport() {
        val phone = app.getSharedPreferences("hyperpods_session", 0)
        assertTrue(phone.edit().putString("device_mac", address)
            .putBoolean("automatic_connection", true).putInt("stem_single", 1)
            .putInt("mic_mode", 2).commit())
        val actual = app.getSharedPreferences(profileName, 0)
        val prepared = CountDownLatch(1)
        val release = CountDownLatch(1)
        val context = contextFor(profileName, pauseApply(actual, "profile_initialized", prepared, release))
        val older = Work("profile-migration") { ProtocolSession(context) }
        var imported: Work<PreferenceImportResult>? = null
        try {
            older.thread.start()
            assertTrue("actual constructor reaches the staged migration", prepared.await(5, TimeUnit.SECONDS))
            val writer = Work("profile-import") {
                LocalPreferenceStore(context).apply(LocalPreferenceTransfer("test",
                    device = DevicePreferences(automaticConnection = false, single = 4)), address)
            }.also { imported = it; it.thread.start() }
            completeOrWaitBehind(writer, older)
            release.countDown()
            val result = writer.value()
            val session = older.value()
            println("DEBUG profile final=${actual.all} imported=${result.sections} oldError=${older.error.get()}")
            assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.DEVICE])
            assertFalse("migration cannot restore the old auto-connect setting",
                actual.getBoolean("automatic_connection", true))
            assertEquals(4, actual.getInt("stem_single", -1))
            assertEquals("unmentioned legacy fields still migrate", 2, actual.getInt("mic_mode", -1))
            assertTrue(actual.getBoolean("profile_initialized", false))
            assertTrue(actual.getBoolean(LocalPreferenceStore.CONNECTION_PENDING, false))
            assertTrue(app.getSharedPreferences("hyperpods_session_device_AA_BB_CC_DD_EE_11", 0).all.isEmpty())
            session.refreshImportedLocalPreferences(address)
            assertEquals(4, session.stemPressAction(0))
            assertFalse(session.automaticConnectionEnabled)
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            release.countDown()
            imported?.thread?.join(5_000)
            older.thread.join(5_000)
            older.result.get()?.stop()
        }
    }

    @Test fun firstAutomaticReturnMigrationCannotOverwriteAnExplicitManualImport() {
        val name = "hyperpods_session"
        val actual = app.getSharedPreferences(name, 0)
        assertTrue(actual.edit().putBoolean("multi_device", true).commit())
        val prepared = CountDownLatch(1)
        val release = CountDownLatch(1)
        val context = contextFor(name, pauseApply(actual, "automatic_audio_return", prepared, release))
        val older = Work("automatic-return-migration") { ProtocolSession(context) }
        var imported: Work<PreferenceImportResult>? = null
        try {
            older.thread.start()
            assertTrue("real initialization prepares the legacy automatic choice",
                prepared.await(5, TimeUnit.SECONDS))
            val writer = Work("manual-return-import") {
                LocalPreferenceStore(context).apply(LocalPreferenceTransfer("test",
                    phone = PhonePreferences(automaticAudioReturn = false)), null)
            }.also { imported = it; it.thread.start() }
            completeOrWaitBehind(writer, older)
            release.countDown()
            val result = writer.value()
            older.value()
            println("DEBUG automatic final=${actual.all} imported=${result.sections} oldError=${older.error.get()}")
            assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.PHONE])
            assertFalse("explicit manual policy survives the older migration",
                actual.getBoolean("automatic_audio_return", true))
            assertFalse(LocalPreferenceStore(context).snapshot().phone!!.automaticAudioReturn!!)
            assertTrue(app.getSharedPreferences("entitlement", 0).all.isEmpty())
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            release.countDown()
            imported?.thread?.join(5_000)
            older.thread.join(5_000)
            older.result.get()?.stop()
        }
    }

    @Test fun aFailedHeadSaveCannotRollbackAnAlreadyAcceptedImport() {
        val disk = DiskFixture(app)
        assertTrue(disk.prefs.edit().putBoolean("enabled", true).putBoolean("calls", true).commit())
        val failed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val shared = object : SharedPreferences by disk.prefs {
            override fun edit(): SharedPreferences.Editor {
                val editor = disk.prefs.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        val saved = editor.commit()
                        if (!saved) {
                            failed.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                        return saved
                    }
                }
            }
        }
        val context = contextFor("head_gestures", shared)
        val older = Work("failed-head-save") {
            HeadSettings(context).update(Bundle().apply {
                putBoolean("enabled", false); putBoolean("calls", false)
            })
        }
        var imported: Work<PreferenceImportResult>? = null
        try {
            disk.failWrites()
            older.thread.start()
            assertTrue("Android's actual disk write failed before rollback", failed.await(5, TimeUnit.SECONDS))
            disk.recoverWrites()
            val writer = Work("head-import") {
                LocalPreferenceStore(context).apply(LocalPreferenceTransfer("test",
                    head = HeadPreferences(calls = false)), null)
            }.also { imported = it; it.thread.start() }
            completeOrWaitBehind(writer, older)
            release.countDown()
            val result = writer.value()
            println("DEBUG head final=${disk.prefs.all} imported=${result.sections} oldError=${older.error.get()}")
            assertFalse("the original save still reports failure", older.value())
            assertEquals(PreferenceWrite.SAVED, result.sections[PreferenceSection.HEAD])
            assertFalse("successful import keeps the master switch disabled", HeadSettings(context).enabled)
            assertFalse(HeadSettings(context).calls)
            val reopened = disk.reopened()
            assertFalse(reopened.getBoolean("enabled", true))
            assertFalse(reopened.getBoolean("calls", true))
            assertEquals("keep", reopened.getString("unrelated", null))
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            disk.recoverWrites()
            release.countDown()
            imported?.thread?.join(5_000)
            older.thread.join(5_000)
        }
    }

    private fun contextFor(name: String, selected: SharedPreferences) = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(candidate: String, mode: Int): SharedPreferences =
            if (candidate == name) selected else super.getSharedPreferences(candidate, mode)
    }

    private fun pauseApply(
        actual: SharedPreferences, marker: String, reached: CountDownLatch, release: CountDownLatch
    ): SharedPreferences = object : SharedPreferences by actual {
        override fun edit(): SharedPreferences.Editor {
            val editor = actual.edit()
            return object : SharedPreferences.Editor by editor {
                private var migration = false
                override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                    editor.putBoolean(key, value)
                    if (key == marker) migration = true
                    return this
                }
                override fun apply() {
                    if (migration) {
                        reached.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    editor.apply()
                }
            }
        }
    }

    private class Work<T : Any>(name: String, block: () -> T) {
        val result = AtomicReference<T?>()
        val error = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val thread = Thread({
            try { result.set(block()) } catch (failure: Throwable) { error.set(failure) }
            finally { done.countDown() }
        }, name).apply { isDaemon = true }
        fun value(): T {
            assertTrue("worker completes: ${thread.name}", done.await(5, TimeUnit.SECONDS))
            error.get()?.let { throw AssertionError("worker failed: ${thread.name}", it) }
            return checkNotNull(result.get())
        }
    }

    private fun completeOrWaitBehind(writer: Work<*>, older: Work<*>) {
        // Android's compile stubs omit java.management; the replay runs on a full JVM.
        val threads = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val threadInfo = Class.forName("java.lang.management.ThreadMXBean")
            .getMethod("getThreadInfo", Long::class.javaPrimitiveType)
        val infoType = Class.forName("java.lang.management.ThreadInfo")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (writer.done.count == 0L) return
            val info = threadInfo.invoke(threads, writer.thread.id)
            if (info != null &&
                infoType.getMethod("getThreadState").invoke(info) == Thread.State.BLOCKED &&
                infoType.getMethod("getLockOwnerId").invoke(info) == older.thread.id) return
            Thread.sleep(1)
        }
        fail("import neither completed nor waited behind the actual older writer")
    }

    // Same real SharedPreferencesImpl failure boundary as HeadConfigurationResultReplayTest.
    private class DiskFixture(context: Context) {
        private val folder = Files.createTempDirectory(context.cacheDir.toPath(), "import-head-race-").toFile()
        private val file = File(folder, "head_gestures.xml")
        val prefs = open()
        private val badParent = File(folder, "not-a-directory").apply { writeText("blocked backup") }
        private val backupField = prefs.javaClass.getDeclaredField("mBackupFile").apply { isAccessible = true }
        private val originalBackup = backupField.get(prefs)
        init { check(prefs.edit().putString("unrelated", "keep").commit()) }
        fun failWrites() { backupField.set(prefs, File(badParent, "blocked.xml.bak")) }
        fun recoverWrites() { backupField.set(prefs, originalBackup) }
        fun reopened() = open()
        private fun open(): SharedPreferences = Class.forName("android.app.SharedPreferencesImpl")
            .getDeclaredConstructor(File::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
            .newInstance(file, Context.MODE_PRIVATE) as SharedPreferences
    }
}
