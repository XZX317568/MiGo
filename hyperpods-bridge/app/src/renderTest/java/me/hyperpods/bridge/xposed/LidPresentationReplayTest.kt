package me.hyperpods.bridge.xposed

import android.app.Activity
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import com.android.bluetooth.ble.app.fastconnect.MiuiFastConnectActivity
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Method
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

/** Invokes the actually registered production hooks at every launch/arrival layer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class)
class LidPresentationReplayTest {
    companion object { private const val ADDRESS = "00:11:22:33:44:55" }
    private val application get() = RuntimeEnvironment.getApplication()
    private val audio get() = application.getSystemService(AudioManager::class.java)

    @Before fun install() {
        LidSettingFixture.reset()
        SystemEnhancementGateFixture.enable(application)
        SupportLeaseFixture.grant(ADDRESS)
        val provider = me.hyperpods.bridge.service.VendorPrefProvider()
        provider.attachInfo(application, android.content.pm.ProviderInfo().apply { authority = me.hyperpods.bridge.ModuleContract.VENDOR_AUTHORITY })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(me.hyperpods.bridge.ModuleContract.VENDOR_AUTHORITY, provider)
        me.hyperpods.bridge.service.LidPopupPreferences.setEnabled(application, true)
        LidSettingFixture.warm(application)
        XposedBridge.hooks.clear()
        val installed = FastConnectSheetGuard::class.java.getDeclaredField("installed").apply { isAccessible = true }
        (installed.get(null) as AtomicBoolean).set(false)
        FastConnectSheetGuard.install(Activity::class.java.classLoader)
        shadowOf(audio).setIsMusicActive(false)
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun intent() = Intent(application, MiuiFastConnectActivity::class.java).putExtra("address", ADDRESS)
    private fun grant(verified: Boolean, intent: Intent = intent()): Intent = intent.also {
        LidSheetPresentation.withOpening(verified) { LidSheetPresentation.authorizeLaunch(it) }
    }
    private fun activity(intent: Intent) = Robolectric.buildActivity(MiuiFastConnectActivity::class.java, intent).setup().get()
    private fun callback(method: Method, receiver: Any, before: Boolean, vararg args: Any?): XC_MethodHook.MethodHookParam {
        val hook = XposedBridge.hooks[method] ?: error("Production hook missing: $method")
        val param = XC_MethodHook.MethodHookParam().apply { this.method = method; this.thisObject = receiver; this.args = args }
        XC_MethodHook::class.java.getDeclaredMethod(if (before) "beforeHookedMethod" else "afterHookedMethod", param.javaClass)
            .apply { isAccessible = true }.invoke(hook, param)
        return param
    }
    private fun cancelled(param: XC_MethodHook.MethodHookParam): Boolean =
        param.javaClass.getDeclaredField("returnEarly").apply { isAccessible = true }.getBoolean(param)
    private fun arrive(activity: Activity, resume: Boolean = false) {
        val method = if (resume) Activity::class.java.getDeclaredMethod("onResume")
            else Activity::class.java.getDeclaredMethod("onCreate", Bundle::class.java)
        callback(method, activity, false, *if (resume) emptyArray() else arrayOf(null))
    }

    @Test fun disabledMasterBlocksEveryLaunchAndAlreadyGrantedActivityArrival() {
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        val arriving = activity(grant(true))
        val resumed = activity(grant(true))
        arrive(resumed)
        me.hyperpods.bridge.service.LidPopupPreferences.setEnabled(application, false)
        LidSettingFixture.drain()
        for (method in XposedBridge.hooks.keys.filterIsInstance<Method>().filter {
            it.name.startsWith("startActivity") && it.parameterTypes.firstOrNull() == Intent::class.java
        }) {
            val receiver = if (method.declaringClass == Activity::class.java) host else application.baseContext
            val args = method.parameterTypes.map { when (it) { Intent::class.java -> intent(); Int::class.javaPrimitiveType -> 0; else -> null } }.toTypedArray()
            assertTrue(method.toString(), cancelled(LidSheetPresentation.withOpening(true) { callback(method, receiver, true, *args) }))
        }
        arrive(arriving); arrive(resumed, true)
        assertTrue(arriving.isFinishing); assertTrue(resumed.isFinishing)
        me.hyperpods.bridge.service.LidPopupPreferences.setEnabled(application, true)
        LidSettingFixture.drain()
        assertFalse(FastConnectSheetGuard.suppressNow(application))
    }

    @Test fun allContextAndActivityLaunchOverloadsCarryVerifiedGrantAndKeepOrdinaryMediaBlocked() {
        val hostActivity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val methods = XposedBridge.hooks.keys.filterIsInstance<Method>().filter {
            // Activity also has a hidden String-first wrapper. The production guard handles
            // Intent-first entry points and the ContextImpl launch that wrapper eventually uses.
            it.name.startsWith("startActivity") && it.parameterTypes.firstOrNull() == Intent::class.java &&
                (it.declaringClass.name == "android.app.ContextImpl" || it.declaringClass == Activity::class.java)
        }
        assertEquals(4, methods.count { it.declaringClass.name == "android.app.ContextImpl" })
        assertTrue(methods.any { it.declaringClass == Activity::class.java && it.name == "startActivityForResult" })
        shadowOf(audio).setIsMusicActive(true)
        for (method in methods) {
            val receiver = if (method.declaringClass == Activity::class.java) hostActivity else application.baseContext
            val launch = intent()
            val args = method.parameterTypes.map { when (it) {
                Intent::class.java -> launch
                Int::class.javaPrimitiveType -> 0
                else -> null
            } }.toTypedArray()
            val allowed = LidSheetPresentation.withOpening(true) { callback(method, receiver, true, *args) }
            assertFalse(method.toString(), cancelled(allowed))
            assertEquals(method.toString(), LidSheetPresentation.Grant(true), LidSheetPresentation.consume(Intent(launch)))
            assertNull(LidSheetPresentation.consume(launch))
            assertTrue("ordinary: $method", cancelled(callback(method, receiver, true, *args)))
            assertTrue("provisional: $method", cancelled(LidSheetPresentation.withOpening(false) { callback(method, receiver, true, *args) }))
        }
    }

    @Test fun mediaStartingAfterLaunchDoesNotFinishVerifiedActivityOnCreateOrResume() {
        val launch = grant(true)
        shadowOf(audio).setIsMusicActive(true)
        val shown = activity(Intent(launch))
        arrive(shown); arrive(shown, true)
        assertFalse(shown.isFinishing)
        val otherWindow = activity(Intent(launch))
        arrive(otherWindow)
        assertTrue("one-shot grant cannot authorize another window", otherWindow.isFinishing)
    }

    @Test fun provisionalGrantCannotBecomeVerifiedWhenPlaybackStarts() {
        val shown = activity(grant(false))
        shadowOf(audio).setIsMusicActive(true)
        arrive(shown)
        assertTrue(shown.isFinishing)
    }

    @Test fun callStartingBeforeArrivalOrResumeClosesEvenWithoutMusicOrProfiles() {
        for (mode in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            audio.mode = AudioManager.MODE_NORMAL
            val beforeArrival = activity(grant(true))
            audio.mode = mode
            arrive(beforeArrival)
            assertTrue("arrival mode=$mode", beforeArrival.isFinishing)
            audio.mode = AudioManager.MODE_NORMAL
            val beforeResume = activity(grant(true))
            arrive(beforeResume)
            assertFalse(beforeResume.isFinishing)
            audio.mode = mode
            arrive(beforeResume, true)
            assertTrue("resume mode=$mode", beforeResume.isFinishing)
        }
    }

    @Test fun ordinaryCallsAreBlockedAtEveryContextAndActivityLaunch() {
        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        val methods = XposedBridge.hooks.keys.filterIsInstance<Method>().filter {
            it.name.startsWith("startActivity") && it.parameterTypes.firstOrNull() == Intent::class.java &&
                (it.declaringClass.name == "android.app.ContextImpl" || it.declaringClass == Activity::class.java)
        }
        assertEquals(4, methods.count { it.declaringClass.name == "android.app.ContextImpl" })
        assertTrue(methods.any { it.declaringClass == Activity::class.java })
        assertFalse(audio.isMusicActive)
        assertFalse(BluetoothA2dpBridge.localProfilesUp())
        assertFalse(BluetoothA2dpBridge.peerHoldsAudioRecently())
        for (mode in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            audio.mode = mode
            assertEquals(mode, audio.mode)
            for (method in methods) {
                val receiver = if (method.declaringClass == Activity::class.java) host else application.baseContext
                val args = method.parameterTypes.map { when (it) {
                    Intent::class.java -> intent()
                    Int::class.javaPrimitiveType -> 0
                    else -> null
                } }.toTypedArray()
                assertTrue("ordinary mode=$mode: $method", cancelled(callback(method, receiver, true, *args)))
            }
        }
        audio.mode = AudioManager.MODE_NORMAL
        assertFalse(FastConnectSheetGuard.suppressNow(application))
    }

    @Test fun ordinaryActivityClosesWhenCallStartsBeforeArrivalOrResume() {
        for (mode in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            audio.mode = AudioManager.MODE_NORMAL
            val beforeArrival = activity(intent())
            audio.mode = mode
            arrive(beforeArrival)
            assertTrue("ordinary arrival mode=$mode", beforeArrival.isFinishing)
            audio.mode = AudioManager.MODE_NORMAL
            val beforeResume = activity(intent())
            arrive(beforeResume)
            assertFalse(beforeResume.isFinishing)
            audio.mode = mode
            arrive(beforeResume, true)
            assertTrue("ordinary resume mode=$mode", beforeResume.isFinishing)
        }
    }

    @Test fun callProtectionSurvivesAnExpiredOpeningGrant() {
        for (mode in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            audio.mode = AudioManager.MODE_NORMAL
            val launch = grant(true)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(5001))
            assertNull(LidSheetPresentation.consume(Intent(launch)))
            assertTrue("support remains current", DeviceSupport.isActive(ADDRESS))
            audio.mode = mode
            val arriving = activity(launch)
            arrive(arriving)
            assertTrue("expired opening grant mode=$mode", arriving.isFinishing)
        }
    }

    @Test fun expiredReplacedAndUnrelatedLaunchesCannotBorrowPlaybackAuthorization() {
        val stale = grant(true)
        val current = grant(true)
        assertNull(LidSheetPresentation.consume(stale))
        assertNull(LidSheetPresentation.consume(intent()))
        assertEquals(LidSheetPresentation.Grant(true), LidSheetPresentation.consume(current))
        val expired = grant(true)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(5001))
        shadowOf(audio).setIsMusicActive(true)
        val shown = activity(expired)
        arrive(shown)
        assertTrue(shown.isFinishing)
    }

    @Test fun nestedAndFailedScopesNeverLeakVerifiedPlaybackPermission() {
        assertFalse(LidSheetPresentation.active())
        LidSheetPresentation.withOpening(true) {
            assertTrue(LidSheetPresentation.verified())
            runCatching { LidSheetPresentation.withOpening(false) { assertFalse(LidSheetPresentation.verified()); error("fixture") } }
            assertTrue(LidSheetPresentation.verified())
        }
        assertFalse(LidSheetPresentation.active())
        assertFalse(LidSheetPresentation.verified())
    }
}
