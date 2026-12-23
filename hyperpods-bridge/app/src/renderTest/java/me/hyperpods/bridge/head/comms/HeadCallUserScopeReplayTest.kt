package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.Context
import android.os.Looper
import android.os.Process
import me.hyperpods.bridge.head.comms.HeadCallTestState.Target
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Real permission/recovery code against separate package/user AppOp state. No shell is executed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadCallTestRoot::class, HeadCallTestTelecom::class])
class HeadCallUserScopeReplayTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("head_calls_permission_private", Context.MODE_PRIVATE)
    private val pkg get() = app.packageName
    private var initialUid = 0

    @Before fun setup() {
        initialUid = Process.myUid()
        HeadCallTestState.resetUserScope()
        HeadCallTestState.mode = "default"
        HeadCallTestState.exposePermission = true
        HeadCallTestState.commands.clear()
        HeadCallTestState.grantEntered = null
        HeadCallTestState.releaseGrant = null
        HeadCallTestState.failNextRead = false
        prefs.edit().clear().commit()
        app.getSharedPreferences("head_gestures", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", false).putBoolean("calls", true).commit()
    }

    @After fun cleanup() {
        awaitWorker()
        ShadowProcess.setUid(initialUid)
        HeadCallTestState.resetUserScope()
        prefs.edit().clear().commit()
    }

    @Test fun prepareGrantsOnlyTheCallingProfileAndLeavesOtherAppsUntouched() {
        scope(ownUser = 10, foreground = 0, own = "default", other = "deny")
        val result = prepare()
        assertEquals("a profile's setup must not grant the owner's separate app instance",
            "deny", mode(0))
        assertTrue("actual Telecom permission must be observed in the calling profile", result.permissionGranted)
        assertEquals("allow", mode(10))
        assertEquals("default", prefs.getString("original_mode", null))
        assertOtherAppsUntouched()
    }

    @Test fun restoreTargetsItsOwnProfileEvenWhenAnotherUserIsForeground() {
        scope(ownUser = 10, foreground = 0, own = "allow", other = "allow")
        prefs.edit().putString("original_mode", "default").commit()
        assertTrue(restore())
        assertEquals("recovery must actually restore the profile owning its record", "default", mode(10))
        assertEquals("the owner's separate permission is not this recovery's target", "allow", mode(0))
        assertFalse(prefs.contains("original_mode"))
        assertOtherAppsUntouched()
    }

    @Test fun foregroundChangeBetweenReadAndGrantCannotRedirectTheWrite() {
        scope(ownUser = 0, foreground = 0, own = "default", other = "deny")
        HeadCallTestState.foregroundAfterRead = 10
        val result = prepare()
        assertEquals("switching foreground users must not retarget queued permission work", "deny", mode(10))
        assertTrue(result.permissionGranted)
        assertEquals("allow", mode(0))
        assertEquals("default", prefs.getString("original_mode", null))
        assertTrue(restore())
        assertEquals("default", mode(0))
        assertEquals("deny", mode(10))
        assertOtherAppsUntouched()
    }

    @Test fun laterExternalPolicyInTheCallingProfileDoesNotResetAnotherUsersPermission() {
        scope(ownUser = 10, foreground = 10, own = "default", other = "allow")
        assertTrue(prepare().permissionGranted)
        HeadCallTestState.targetModes!![Target(10, pkg)] = "ignore"
        HeadCallTestState.foregroundUser = 0
        HeadCallTestState.commands.clear()
        assertTrue(restore())
        assertEquals("ignore", mode(10))
        assertEquals("the foreground user's grant is independent of the profile's record", "allow", mode(0))
        assertTrue("a later external choice retires the record without a permission write",
            HeadCallTestState.commands.none { " appops set " in it })
        assertFalse(prefs.contains("original_mode"))
        assertOtherAppsUntouched()
    }

    private fun scope(ownUser: Int, foreground: Int, own: String, other: String) {
        ShadowProcess.setUid(ownUser * 100_000 + 12_345)
        HeadCallTestState.foregroundUser = foreground
        HeadCallTestState.targetModes = mutableMapOf(
            Target(ownUser, pkg) to own,
            Target(if (ownUser == 0) 10 else 0, pkg) to other,
            Target(0, "example.other.app") to "ignore",
            Target(10, "example.other.app") to "foreground",
        )
    }

    private fun mode(user: Int) = HeadCallTestState.targetModes!!.getValue(Target(user, pkg))

    private fun assertOtherAppsUntouched() {
        assertEquals("ignore", HeadCallTestState.targetModes!!.getValue(Target(0, "example.other.app")))
        assertEquals("foreground", HeadCallTestState.targetModes!!.getValue(Target(10, "example.other.app")))
    }

    private fun prepare(): HeadCallPermission.Status {
        var result: HeadCallPermission.Status? = null
        HeadCallPermission.prepare(app) { result = it }
        awaitWorker()
        return requireNotNull(result)
    }

    private fun restore(): Boolean {
        var result: Boolean? = null
        HeadCallPermission.restore(app) { result = it }
        awaitWorker()
        return requireNotNull(result)
    }

    private fun awaitWorker() {
        val worker = HeadCallPermission::class.java.getDeclaredField("worker")
            .apply { isAccessible = true }.get(null) as ExecutorService
        val done = CountDownLatch(1)
        worker.execute { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }
}
