package me.hyperpods.bridge.head.comms

import android.app.Application
import android.os.SystemClock
import com.tencent.qqnt.inner.impl.TroopInfoInnerServiceImpl
import com.tencent.qqnt.kernel.nativeinterface.GroupDetailInfo
import com.tencent.qqnt.kernel.nativeinterface.GroupListUpdateType
import com.tencent.qqnt.kernel.nativeinterface.GroupSimpleInfo
import com.tencent.qqnt.kernel.nativeinterface.GroupStatus
import com.tencent.qqnt.kernel.nativeinterface.IKernelGroupListener
import com.tencent.qqnt.kernel.nativeinterface.IKernelGroupService
import com.tencent.qqnt.kernelpublic.nativeinterface.MemberRole
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Exercises the actual candidate wrapper, its proxies and the original bound native receiver. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeQqGroupReplayTest {
    private lateinit var env: NativeQqReplayEnvironment
    private val probes = mutableListOf<Probe>()
    private val hooks = mutableListOf<XC_MethodHook.Unhook>()
    private var serverSeconds = 1_003L

    @Before fun setUp() {
        env = NativeQqReplayEnvironment()
        // The production wrapper must read the host's server clock, independently of elapsed time.
        hooks += XposedHelpers.findAndHookMethod(
            "com.tencent.mobileqq.msf.core.NetConnInfoCenter", env.runtime.loader, "getServerTime",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) { param.result = serverSeconds }
            },
        )
        assertTrue("Fixture must expose a real, initially valid candidate Binding", env.binding.valid())
    }

    @After fun tearDown() {
        probes.forEach { it.policy.cancel() }
        hooks.asReversed().forEach { it.unhook() }
        env.close()
    }

    @Test fun detailsThenMembershipAuthorizeOnlyAfterBothArrive() {
        val probe = start()
        assertEquals(listOf(GROUP), env.group.queries.single().first.groupCodes)
        assertEquals(listOf(false), env.group.listForceFetch)
        result(detail())
        env.idle()
        assertTrue(probe.outcomes.isEmpty())
        assertFalse(probe.policy.valid())

        listener().onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        env.idle()
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), probe.outcomes)
        assertTrue(probe.policy.valid())
        assertEquals(1, env.group.queries.size)
        assertEquals(1, env.group.listeners.size)
    }

    @Test fun membershipThenDetailsAuthorizeAndDuplicateCallbackCannotCompleteTwice() {
        val probe = start()
        listener().onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        env.group.listCallbacks.single().onResult(0, "unused diagnostic")
        env.idle()
        assertTrue(probe.outcomes.isEmpty())

        val callback = env.group.queries.single().second
        callback.onResult(arrayListOf(detail()))
        env.idle()
        callback.onResult(arrayListOf(detail()))
        env.idle()
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), probe.outcomes)
        assertTrue(probe.policy.valid())
        assertEquals(1, env.group.queries.size)
    }

    @Test fun noMembershipProofFromNothingChangedInitializedNonemptyOrSuccessfulListRequest() {
        val probe = start()
        val observer = listener()
        observer.onGroupListUpdate(GroupListUpdateType.NOTHINGCHANGE, arrayListOf(simple()))
        observer.onGroupListInited(false)
        env.group.listCallbacks.single().onResult(0, "unused diagnostic")
        result(detail())
        env.idle()
        assertTrue(probe.outcomes.isEmpty())
        assertFalse(probe.policy.valid())
        assertEquals(1, env.group.queries.size)

        env.advance(6_500L)
        assertEquals(listOf(HeadCommsProtocol.AUTH_TIMEOUT), probe.outcomes)
    }

    @Test fun missingDetailResultTimesOutAt6500MillisecondsAndRetiresListener() {
        val probe = start()
        val handle = env.group.listeners.keys.single()
        listener().onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        env.advance(6_499L)
        assertTrue(probe.outcomes.isEmpty())
        assertEquals(1, env.group.listeners.size)

        env.advance(1L)
        assertEquals(listOf(HeadCommsProtocol.AUTH_TIMEOUT), probe.outcomes)
        assertEquals(listOf(handle), env.group.removed)
        assertTrue(env.group.listeners.isEmpty())
        assertFalse(probe.policy.valid())
    }

    @Test fun emptyDetailsDoNotAuthorizeOrStartAnUnboundedRefresh() {
        val probe = start()
        listener().onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        env.group.queries.single().second.onResult(arrayListOf())
        env.idle()
        assertTrue(probe.outcomes.isEmpty())
        assertEquals(1, env.group.queries.size)
        env.advance(6_500L)
        assertEquals(listOf(HeadCommsProtocol.AUTH_TIMEOUT), probe.outcomes)
    }

    @Test fun conflictingInFlightDetailsUseOnePostedRefreshBeforeGranting() {
        val probe = start()
        val observer = listener()
        observer.onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        observer.onGroupDetailInfoChange(detail().apply { cmdUinPrivilege = MemberRole.ADMIN })
        result(detail())
        assertEquals("Refresh is posted, never recursive inside the native callback", 1, env.group.queries.size)
        env.idle()
        assertTrue(probe.outcomes.isEmpty())
        assertEquals(2, env.group.queries.size)
        assertEquals(listOf(GROUP), env.group.queries.last().first.groupCodes)

        env.group.queries.last().second.onResult(arrayListOf(detail()))
        env.idle()
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), probe.outcomes)
        assertTrue(probe.policy.valid())
        assertEquals(2, env.group.queries.size)
    }

    @Test fun cancelRetiresExactQueryConsumerAndLateCallbacksCannotAuthorize() {
        val probe = start()
        val observer = listener()
        val callback = env.group.queries.single().second
        val handle = env.group.listeners.keys.single()
        probe.policy.cancel()
        assertEquals(listOf(handle), env.group.removed)
        assertTrue(env.group.listeners.isEmpty())

        observer.onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        callback.onResult(arrayListOf(detail()))
        env.advance(7_000L)
        assertTrue(probe.outcomes.isEmpty())
        assertFalse(probe.policy.valid())
        assertEquals(0, probe.revocations)
        assertEquals(listOf(handle), env.group.removed)
    }

    @Test fun synchronousCancellationWhileAddingListenerRemovesTheLateReturnedHandle() {
        val probe = Probe()
        var observedHandle: Long? = null
        env.group.onAdd = {
            observedHandle = env.group.listeners.keys.single()
            probe.policy.cancel()
        }
        probe.prepare()
        assertNotNull(observedHandle)
        assertEquals(listOf(observedHandle), env.group.removed)
        assertTrue(env.group.listeners.isEmpty())
        assertTrue(env.group.queries.isEmpty())
        assertEquals(0, env.group.listRequests)
        env.advance(7_000L)
        assertTrue(probe.outcomes.isEmpty())
    }

    @Test fun cancellingOneConsumerKeepsAnotherConsumersListenerAndQuery() {
        val first = start()
        val firstHandle = env.group.listeners.keys.single()
        val firstCallback = env.group.queries.single().second
        val second = start()
        val secondHandle = env.group.listeners.keys.single { it != firstHandle }
        val secondObserver = env.group.listeners.getValue(secondHandle)
        val secondCallback = env.group.queries.last().second
        first.policy.cancel()
        assertEquals(listOf(firstHandle), env.group.removed)
        assertEquals(setOf(secondHandle), env.group.listeners.keys)

        firstCallback.onResult(arrayListOf(detail()))
        secondObserver.onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        secondCallback.onResult(arrayListOf(detail()))
        env.idle()
        assertTrue(first.outcomes.isEmpty())
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), second.outcomes)
        assertTrue(second.policy.valid())
        assertEquals(listOf(firstHandle), env.group.removed)
    }

    @Test fun changedPolicyRevokesSynchronouslyAndOldCallbacksCannotReviveGrant() {
        val probe = start()
        val observer = listener()
        val callback = env.group.queries.single().second
        authorize(probe, observer)
        val handle = env.group.listeners.keys.single()

        observer.onGroupDetailInfoChange(detail(allStamp = 1))
        assertEquals("Revocation must precede a posted evaluation", 1, probe.revocations)
        assertFalse(probe.policy.valid())
        assertEquals(listOf(handle), env.group.removed)
        observer.onGroupDetailInfoChange(detail())
        observer.onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        callback.onResult(arrayListOf(detail()))
        env.idle()
        assertEquals(1, probe.revocations)
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), probe.outcomes)
        assertFalse(probe.policy.valid())
    }

    @Test fun anotherGroupNeverSuppliesTheRequestedGroupsEvidence() {
        val probe = start()
        listener().onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple(OTHER)))
        result(detail(OTHER))
        env.idle()
        assertTrue(probe.outcomes.isEmpty())
        assertFalse(probe.policy.valid())
        assertEquals(listOf(GROUP), env.group.queries.single().first.groupCodes)
        env.advance(6_500L)
        assertEquals(listOf(HeadCommsProtocol.AUTH_TIMEOUT), probe.outcomes)
    }

    @Test fun unrelatedUpdatesDoNotRevokeButMatchingOriginalJceExitDoes() {
        val probe = start()
        val observer = listener()
        authorize(probe, observer)
        observer.onGroupDetailInfoChange(detail(OTHER, allStamp = 1))
        observer.onGroupListUpdate(GroupListUpdateType.REMOVE, arrayListOf(simple(OTHER)))
        val original = TroopInfoInnerServiceImpl()
        XposedHelpers.callMethod(original, "onJceExitTroop", OTHER.toString())
        assertTrue(probe.policy.valid())
        assertEquals(0, probe.revocations)

        XposedHelpers.callMethod(original, "onJceExitTroop", GROUP.toString())
        assertEquals(1, probe.revocations)
        assertFalse(probe.policy.valid())
        assertTrue(env.group.listeners.isEmpty())
    }

    @Test fun memberPersonalGagUsesServerSecondsAndTheThreeSecondMargin() {
        serverSeconds = 1_002L
        val probe = start()
        listener().onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        result(detail(meStamp = 1_000))
        env.idle()
        assertEquals(listOf(HeadCommsProtocol.AUTH_POLICY_DENIED), probe.outcomes)
        assertFalse(probe.policy.valid())
    }

    @Test fun memberPersonalGagExpiresExactlyAtTheServerGraceBoundary() {
        serverSeconds = 1_003L
        val probe = start()
        listener().onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        result(detail(meStamp = 1_000))
        env.idle()
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), probe.outcomes)
        assertTrue(probe.policy.valid())
    }

    @Test fun destroyedOriginalReceiverIsNotCalledForCleanupOrRevivedByLateResults() {
        val probe = start()
        val observer = listener()
        val callback = env.group.queries.single().second
        env.group.destroyed.set(true)
        probe.policy.cancel()
        assertTrue("Cannot call remove on a destroyed receiver", env.group.removed.isEmpty())
        observer.onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        callback.onResult(arrayListOf(detail()))
        env.idle()
        assertFalse(probe.policy.valid())
        assertTrue(probe.outcomes.isEmpty())
    }

    @Test fun replacedSessionReceiverCannotReceiveTheOldListenersCleanupHandle() {
        val probe = start()
        val observer = listener()
        val callback = env.group.queries.single().second
        val replacement = IKernelGroupService.CppProxy()
        val getter = env.binding.session.javaClass.methods.single {
            it.name == "getGroupService" && it.parameterTypes.isEmpty()
        }
        hooks += XposedBridge.hookMethod(getter, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (param.thisObject === env.binding.session) param.result = replacement
            }
        })
        assertFalse(env.binding.valid())
        probe.policy.cancel()
        assertTrue(env.group.removed.isEmpty())
        assertTrue(replacement.removed.isEmpty())
        observer.onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        callback.onResult(arrayListOf(detail()))
        env.idle()
        assertFalse(probe.policy.valid())
        assertTrue(probe.outcomes.isEmpty())
    }

    private inner class Probe {
        val outcomes = mutableListOf<Int>()
        var revocations = 0
        val policy = NativeQqGroupPolicy(env.runtime, env.binding, GROUP,
            SystemClock.elapsedRealtime() + 120_000L) { revocations++ }

        init { probes += this }
        fun prepare() { policy.prepare { outcomes += it }; env.idle() }
    }

    private fun start() = Probe().also { it.prepare() }
    private fun listener() = env.group.listeners.values.single()
    private fun result(vararg details: GroupDetailInfo) {
        env.group.queries.single().second.onResult(arrayListOf(*details))
    }

    private fun authorize(probe: Probe, observer: IKernelGroupListener) {
        observer.onGroupListUpdate(GroupListUpdateType.GETALL, arrayListOf(simple()))
        result(detail())
        env.idle()
        assertEquals(listOf(HeadCommsProtocol.AUTH_ALLOWED), probe.outcomes)
        assertTrue(probe.policy.valid())
    }

    private fun detail(code: Long = GROUP, allStamp: Int = 0, meStamp: Int = 0) = GroupDetailInfo().apply {
        groupCode = code
        cmdUinPrivilege = MemberRole.MEMBER
        shutUpAllTimestamp = allStamp
        shutUpMeTimestamp = meStamp
    }

    private fun simple(code: Long = GROUP) = GroupSimpleInfo().apply {
        groupCode = code
        groupStatus = GroupStatus.KENABLE
        memberRole = MemberRole.MEMBER
    }

    private companion object {
        const val GROUP = 12_345L
        const val OTHER = 67_890L
    }
}
