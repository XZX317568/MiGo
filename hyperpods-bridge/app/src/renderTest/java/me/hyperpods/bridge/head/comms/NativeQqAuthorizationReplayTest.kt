package me.hyperpods.bridge.head.comms

import android.app.Application
import android.content.Intent
import android.os.Bundle
import com.tencent.common.app.BaseApplicationImpl
import com.tencent.mobileqq.activity.GesturePWDUnlockActivity
import com.tencent.mobileqq.app.lifecycle.a as ScreenLifecycle
import com.tencent.mobileqq.gesturelock.BaseGesturePWDUtil
import com.tencent.qqnt.kernel.api.impl.KernelServiceImpl
import com.tencent.qqnt.kernel.api.impl.MsgService
import com.tencent.qqnt.kernel.api.impl.WrapperSession
import com.tencent.qqnt.kernel.api.impl.sg
import com.tencent.qqnt.kernel.nativeinterface.IKernelGroupService
import com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import mqq.app.AppRuntime
import mqq.app.MobileQQ
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Replays host entries against the real account binding and original-success observer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    shadows = [HeadSecurityServiceShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeQqAuthorizationReplayTest {
    private lateinit var env: NativeQqReplayEnvironment
    private val hooks = mutableListOf<XC_MethodHook.Unhook>()

    @Before fun setUp() {
        env = NativeQqReplayEnvironment()
        assertTrue(env.binding.valid())
        assertCleanup(group = true, message = true)
    }

    @After fun tearDown() {
        hooks.asReversed().forEach { it.unhook() }
        env.close()
    }

    @Test fun originalSuccessNeverReadsThePatternAndPassiveStatusNeverQueriesSystemPass() {
        requireProof()
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        val activity = beginUnlock()
        val opaquePattern = originalPattern(activity)
        assertEquals(0, opaquePattern.reads)
        assertStatus(HeadCommsProtocol.AUTH_ALLOWED)

        env.systemPass = false
        assertStatus(HeadCommsProtocol.AUTH_ALLOWED)
        assertEquals("QQ status must not consume an action-only system access pass", 0, env.systemPassQueries)
    }

    @Test fun originalFailureRevokesSuccessAndOnlyAnotherOriginalSuccessRestoresProof() {
        requireProof()
        val activity = grant()
        activity.succeeds = false
        val opaquePattern = originalPattern(activity)
        assertEquals(0, opaquePattern.reads)
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        setLocking(false, activity)
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)

        activity.succeeds = true
        originalPattern(activity)
        assertStatus(HeadCommsProtocol.AUTH_ALLOWED)
    }

    @Test fun clearingTheLockOutsideTheOriginalPatternCallCannotCreateProof() {
        requireProof()
        val activity = beginUnlock()
        setLocking(false, activity)
        assertFalse(BaseGesturePWDUtil.locked)
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
    }

    @Test fun originalFailureOutOfRangeRevokesPriorProof() {
        requireProof()
        val activity = grant()
        XposedHelpers.callMethod(activity, "onUnlockFailedOutRange")
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        setLocking(false, activity)
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
    }

    @Test fun returningToTheForegroundCannotReviveTheOldProof() {
        requireProof()
        grant()
        setForeground(false)
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        assertTrue(env.binding.valid())
        setForeground(true)
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        grant()
    }

    @Test fun screenOffRevokesProofAndScreenOnDoesNotRestoreIt() {
        requireProof()
        grant()
        val lifecycle = ScreenLifecycle()
        XposedHelpers.callMethod(lifecycle, "a", env.runtime.context, Intent(Intent.ACTION_SCREEN_ON))
        assertStatus(HeadCommsProtocol.AUTH_ALLOWED)
        XposedHelpers.callMethod(lifecycle, "a", env.runtime.context, Intent(Intent.ACTION_SCREEN_OFF))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        assertTrue(env.binding.valid())
        XposedHelpers.callMethod(lifecycle, "a", env.runtime.context, Intent(Intent.ACTION_SCREEN_ON))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
    }

    @Test fun bothOriginalUnlockUiEntriesRevokePriorProof() {
        requireProof()
        val activity = grant()
        XposedHelpers.callMethod(activity, "startUnlockActivity")
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        originalPattern(activity)
        assertStatus(HeadCommsProtocol.AUTH_ALLOWED)
        XposedHelpers.callMethod(activity, "doOnCreate", Bundle())
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
    }

    @Test fun lockingThenClearingTheFlagDoesNotRestorePriorProof() {
        requireProof()
        val activity = grant()
        setLocking(true, activity)
        assertTrue(BaseGesturePWDUtil.locked)
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
        setLocking(false, activity)
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED)
    }

    @Test fun configurationRevokesBindingAndProofButKeepsOriginalLiveReceiversCallable() {
        requireProof()
        grant()
        env.runtime.configured.toList().forEach { it() }
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertFalse(env.binding.valid())
        assertCleanup(group = true, message = true)

        val fresh = requireNotNull(env.account.capture(env.owner))
        assertTrue(fresh.epoch != env.binding.epoch)
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED, fresh)
        grant(fresh)
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
    }

    @Test fun allOriginalAccountReleaseEntriesInvalidateBeforeTheirBodies() {
        requireProof()
        for (method in listOf("logout", "onDestroy", "switchAccount", "ntTriggerLogout")) {
            env.owner.loggedIn = true
            env.owner.running = true
            val binding = requireNotNull(env.account.capture(env.owner))
            grant(binding)
            val observations = mutableListOf<List<Boolean>>()
            val observer: () -> Unit = {
                observations += listOf(binding.valid(), env.owner.loggedIn, env.owner.running)
            }
            env.account.revoked.add(observer)
            try { XposedHelpers.callMethod(env.owner, method) }
            finally { env.account.revoked.remove(observer) }
            assertEquals(method, listOf(listOf(false, true, true)), observations)
            assertStatus(HeadCommsProtocol.AUTH_EXPIRED, binding)
            assertTrue(binding.groupReceiverCallable())
            assertTrue(binding.msgReceiverCallable())
        }
    }

    @Test fun originalRuntimeCreationRevokesEvenWhenTheCurrentOwnerHasNotChangedYet() {
        requireProof()
        grant()
        XposedHelpers.callMethod(MobileQQ(), "createNewRuntime")
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        val fresh = requireNotNull(env.account.capture(env.owner))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED, fresh)
        assertCleanup(group = true, message = true)
    }

    @Test fun anotherCurrentOwnerCannotReuseProofEvenWithTheSameAccountValues() {
        requireProof()
        grant()
        val replacement = AppRuntime()
        BaseApplicationImpl.owner = replacement
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertNull(env.account.capture(env.owner))
        val fresh = requireNotNull(env.account.capture(replacement))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED, fresh)
        // The old kernel still owns its original live receivers, so its own cleanup is safe.
        assertCleanup(group = true, message = true)
    }

    @Test fun changedUidOrUinInvalidatesTheCapturedAccount() {
        requireProof()
        grant()
        val originalUid = env.owner.uid
        env.owner.uid = "uid-replacement"
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        val fresh = requireNotNull(env.account.capture(env.owner))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED, fresh)
        assertCleanup(group = true, message = true)

        env.owner.uid = originalUid
        assertTrue(env.binding.valid())
        env.owner.uin = "654321"
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertNull("The session content still belongs to the original fixture account", env.account.capture(env.owner))
        assertCleanup(group = true, message = true)
    }

    @Test fun replacementKernelCannotReuseProofWhileOldLiveReceiverCleanupRemainsSafe() {
        requireProof()
        grant()
        env.owner.kernel = KernelServiceImpl(env.owner)
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        val fresh = requireNotNull(env.account.capture(env.owner))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED, fresh)
        assertCleanup(group = true, message = true)
    }

    @Test fun equivalentReplacementContentCannotReuseTheOriginalBindingOrProof() {
        requireProof()
        grant()
        val session = env.kernel.wrapperSession!!
        env.kernel.serviceContent = sg(env.owner, env.owner.uin, session.id)
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        val fresh = requireNotNull(env.account.capture(env.owner))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED, fresh)
        assertCleanup(group = true, message = true)
    }

    @Test fun replacementMessageServiceCannotReuseTheOriginalBindingOrProof() {
        requireProof()
        grant()
        env.kernel.msg = MsgService(env.kernel)
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        val fresh = requireNotNull(env.account.capture(env.owner))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED, fresh)
        assertCleanup(group = true, message = true)
    }

    @Test fun replacementWrapperWithTheSameSessionIdDisallowsOldReceiverCleanup() {
        requireProof()
        grant()
        env.kernel.wrapperSession = WrapperSession(env.kernel.wrapperSession!!.id)
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = false, message = false)
        val fresh = requireNotNull(env.account.capture(env.owner))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED, fresh)
        assertTrue(fresh.groupReceiverCallable())
        assertTrue(fresh.msgReceiverCallable())
    }

    @Test fun changedSessionIdOnTheSameWrapperDisallowsOldReceiverCleanup() {
        hooks += XposedHelpers.findAndHookMethod(WrapperSession::class.java, "getSessionId",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.thisObject === env.binding.session) param.result = "session-replacement"
                }
            })
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = false, message = false)
        assertNull("The original service content has a different session identity", env.account.capture(env.owner))
    }

    @Test fun replacementNativeMessageReceiverCannotReceiveOldMessageCleanup() {
        env.kernel.wrapperSession!!.msg = IKernelMsgService.CppProxy()
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = true, message = false)
        val fresh = requireNotNull(env.account.capture(env.owner))
        assertTrue(fresh.msgReceiverCallable())
    }

    @Test fun replacementNativeGroupReceiverCannotReceiveOldGroupCleanup() {
        env.kernel.wrapperSession!!.group = IKernelGroupService.CppProxy()
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = false, message = true)
        val fresh = requireNotNull(env.account.capture(env.owner))
        assertTrue(fresh.groupReceiverCallable())
    }

    @Test fun messageReceiverNeedsBothANonzeroHandleAndALiveFlag() {
        env.nativeMsg.destroyed.set(true)
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = true, message = false)
        assertNull(env.account.capture(env.owner))

        // Reset only the fake host flag, then independently probe the native-handle precondition.
        env.nativeMsg.destroyed.set(false)
        assertTrue(env.binding.valid())
        env.nativeMsg.nativeRef = 0L
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = true, message = false)
        assertNull(env.account.capture(env.owner))
    }

    @Test fun groupReceiverNeedsBothANonzeroHandleAndALiveFlag() {
        env.group.destroyed.set(true)
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = false, message = true)
        assertNull(env.account.capture(env.owner))

        env.group.destroyed.set(false)
        assertTrue(env.binding.valid())
        env.group.nativeRef = 0L
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = false, message = true)
        assertNull(env.account.capture(env.owner))
    }

    @Test fun incompleteKernelStartDeniesAuthorizationButPermitsLiveReceiverCleanup() {
        env.kernel.isNTStartFinish.set(false)
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertNull(env.account.capture(env.owner))
        assertCleanup(group = true, message = true)
    }

    @Test fun originalSessionStartInvalidatesTheOldEpochBeforeSessionReplacement() {
        requireProof()
        grant()
        XposedHelpers.callMethod(env.kernel, "startSession")
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = true, message = true)
        val fresh = requireNotNull(env.account.capture(env.owner))
        assertStatus(HeadCommsProtocol.AUTH_QQ_UNLOCK_REQUIRED, fresh)
    }

    @Test fun originalKernelDestroyRevokesBeforeItsBodyAndRejectsCleanupAfterDestruction() {
        val observations = mutableListOf<List<Boolean>>()
        env.account.revoked.add {
            observations += listOf(env.binding.valid(), env.binding.groupReceiverCallable(),
                env.binding.msgReceiverCallable(), env.kernel.isDestroy)
        }
        XposedHelpers.callMethod(env.kernel, "destroy")
        assertEquals(listOf(listOf(false, true, true, false)), observations)
        assertStatus(HeadCommsProtocol.AUTH_EXPIRED)
        assertCleanup(group = false, message = false)
        assertNull(env.account.capture(env.owner))
    }

    private fun requireProof() {
        BaseGesturePWDUtil.mode = 21
        BaseGesturePWDUtil.state = 2
    }

    private fun beginUnlock(owner: AppRuntime = env.owner) =
        GesturePWDUnlockActivity(env.runtime.context, owner).also {
            XposedHelpers.callMethod(it, "doOnCreate", Bundle())
        }

    private fun originalPattern(activity: GesturePWDUnlockActivity): OpaquePattern = OpaquePattern().also {
        XposedHelpers.callMethod(activity, "onPatternDetected", it)
        assertEquals("Neither the observer nor the fixture original may read the pattern", 0, it.reads)
    }

    private fun grant(binding: NativeQqAccount.Binding = env.binding): GesturePWDUnlockActivity {
        val activity = beginUnlock(binding.owner as AppRuntime)
        originalPattern(activity)
        assertStatus(HeadCommsProtocol.AUTH_ALLOWED, binding)
        return activity
    }

    private fun setLocking(value: Boolean, activity: GesturePWDUnlockActivity) {
        XposedHelpers.callStaticMethod(BaseGesturePWDUtil::class.java, "setGestureLocking", activity, value)
    }

    private fun setForeground(value: Boolean) {
        XposedHelpers.callStaticMethod(BaseGesturePWDUtil::class.java, "setAppForground", env.runtime.context, value)
    }

    private fun assertStatus(expected: Int, binding: NativeQqAccount.Binding = env.binding) {
        assertEquals(expected, env.authorization.status(binding))
    }

    private fun assertCleanup(group: Boolean, message: Boolean) {
        assertEquals("Original group receiver cleanup", group, env.binding.groupReceiverCallable())
        assertEquals("Original message receiver cleanup", message, env.binding.msgReceiverCallable())
    }

    /** Contains no cells; even asking for its size is an observable fixture failure. */
    private class OpaquePattern : AbstractList<Any?>() {
        var reads = 0
            private set
        private fun forbidden(): Nothing {
            reads++
            throw AssertionError("Pattern contents must remain opaque")
        }
        override val size: Int get() = forbidden()
        override fun get(index: Int): Any? = forbidden()
        override fun iterator(): Iterator<Any?> = forbidden()
    }
}
