package me.hyperpods.bridge.service

import android.app.Application
import android.content.Context
import android.os.Process
import me.hyperpods.bridge.protocol.WidgetHosts
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowProcess

/** Real repair entry points and rootIo; only the local shell boundary is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [WidgetRepairUserScopeReplayTest.Shell::class])
class WidgetRepairUserScopeReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private var initialUid = 0

    companion object {
        val commands = mutableListOf<String>()
        val stopped = mutableSetOf<Pair<Int, String>>()
        val started = mutableListOf<Int>()
        var foregroundUser = 10
    }

    @Before fun prepare() {
        initialUid = Process.myUid()
        ShadowProcess.setUid(12_345)
        commands.clear()
        stopped.clear()
        started.clear()
        foregroundUser = 10
        app.getSharedPreferences("entitlement", Context.MODE_PRIVATE).edit()
            .putLong("honor_pledged_at", 1L).commit()
    }

    @After fun reset() {
        ShadowProcess.setUid(initialUid)
    }

    @Implements(value = OfficialWidgetPatcher::class, isInAndroidSdk = false)
    class Shell {
        @Implementation fun loadIcons(context: Context): Map<String, ByteArray> = emptyMap()
        @Implementation fun detectSuPrefix() { commands += "probe" }
        @Implementation fun suBytes(command: String): ByteArray? {
            commands += command
            return null
        }
        @Implementation fun suText(command: String): String {
            commands += command
            return if (command == "id -u") "0" else ""
        }
        @Implementation fun suOk(command: String): Boolean {
            commands += command
            val args = command.split(' ')
            if (args.take(2) == listOf("am", "force-stop")) {
                // AOSP runForceStop defaults to USER_ALL, not the foreground user.
                val users = if (args.getOrNull(2) == "--user") listOf(args[3].toInt()) else listOf(0, 10)
                users.forEach { stopped += it to args.last() }
                return true
            }
            if (args.take(2) == listOf("am", "start")) {
                // AOSP runStartActivity defaults to USER_CURRENT.
                started += if (args.getOrNull(2) == "--user") args[3].toInt() else foregroundUser
                return true
            }
            if (command.startsWith("test -e ")) return false
            error("Unexpected root request: $command")
        }
    }

    private fun io(): WidgetPatchEngine.Io =
        OfficialWidgetPatcher::class.java.getDeclaredMethod("rootIo", Context::class.java)
            .apply { isAccessible = true }.invoke(OfficialWidgetPatcher, app) as WidgetPatchEngine.Io

    @Test fun repairingPrimaryWidgetsDoesNotStopAnotherUsersHosts() {
        val io = io()
        WidgetHosts.ALL.forEach { assertTrue(io.stop(it)) }
        assertEquals(WidgetHosts.ALL.map { 0 to it.packageName }.toSet(), stopped)
    }

    @Test fun homeRecoveryTargetsTheSameUserEvenIfTheForegroundUserChanged() {
        assertTrue(io().start(WidgetHosts.HOME))
        assertEquals(listOf(0), started)
    }

    @Test fun secondaryUserInspectionAndRepairDoNotTouchPrimaryUsersData() {
        ShadowProcess.setUid(10 * 100_000 + 12_345)
        val inspection = OfficialWidgetPatcher.inspect(app)
        val result = OfficialWidgetPatcher.run(app)
        assertTrue("unsupported profile must return before even requesting root", commands.isEmpty())
        assertEquals(0, inspection.repairable)
        assertFalse(result.ok)
        assertTrue(inspection.summary(true).orEmpty().contains("primary user"))
        assertTrue(result.text(true).contains("primary user"))
    }
}
