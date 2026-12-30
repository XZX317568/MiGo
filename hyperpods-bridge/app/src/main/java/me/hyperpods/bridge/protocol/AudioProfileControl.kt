package me.hyperpods.bridge.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.util.Log
import me.hyperpods.bridge.xposed.BluetoothA2dpBridge
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Multipoint A2DP handoff.
 *
 * **Never forbid HFP** — policy 0 on HEADSET causes HyperOS 「无手机信号」.
 * Yield only drops A2DP (media path); HFP stays ALLOWED + connected.
 */
object AudioProfileControl {

    private const val TAG = "HyperPods/AudioProfile"
    private const val POLICY_ALLOWED = 100
    private const val POLICY_FORBIDDEN = 0

    /** Collapse repeated HFP "keep alive" bursts triggered by state callbacks. */
    private const val PHONE_SIGNAL_DEDUPE_MS = 2000L
    private data class PhoneSignal(val support: DeviceSupportChannel.Token, val at: Long)
    private val lastPhoneSignalAt = java.util.concurrent.ConcurrentHashMap<String, PhoneSignal>()
    /** 每个 profile 只报一次"本地策略能不能设"，避免每拍刷屏（OI-K38）。 */
    /** 每个 profile 上一次的策略结果（只在结果变化时记日志，见 [logPolicyResult]）。 */
    private val lastPolicyResult = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
    /** 每个 profile 的请求代次：回调只认最后一次请求（后到的旧回调不许把策略改回去）。 */
    private val localPolicyGeneration = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    /** 在飞请求计数：栈迟迟不回调时不让监听器无界累积。 */
    private val localPolicyInFlight = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private const val MAX_LOCAL_POLICY_IN_FLIGHT = 4

    /**
     * OI-C12：对端（iPad 等）是否持有音频。随每条策略广播带给蓝牙侧的 watchdog，
     * 让它在对端持有音频时**只重连 HFP、不重连 A2DP**（否则"最后发声的设备赢"会把音频抢过来）。
     */
    @Volatile
    private var peerHoldSupport: DeviceSupportChannel.Token? = null
    val peerHoldsAudio: Boolean
        get() = peerHoldSupport?.let { DeviceSupportChannel.token(it.address) == it } == true

    /**
     * 把"对端持有音频"的最新状态**立刻**推给蓝牙侧（不只搭政策广播的便车），
     * 因为状态变化（iPad 开始/停止播放）与下一次政策广播之间可能隔很久。
     */
    @JvmOverloads
    fun announcePeerHoldsAudio(context: Context, address: String?, holds: Boolean, passive: Boolean = false,
                                sharedIdle: Boolean = false) {
        val support = DeviceSupportChannel.token(address) ?: run {
            // Disabling still clears local memory when the session no longer has an address.
            if (!holds) peerHoldSupport = null
            return
        }
        peerHoldSupport = support.takeIf { holds }
        val addr = support.address
        for (pkg in btPackages) {
            if (DeviceSupportChannel.token(addr) != support) return
            try {
                val i = Intent(BluetoothA2dpBridge.ACTION).apply {
                    setPackage(pkg)
                    putExtra(BluetoothA2dpBridge.EXTRA_ADDRESS, addr)
                    putExtra(BluetoothA2dpBridge.EXTRA_POLICY, POLICY_ALLOWED)
                    putExtra(BluetoothA2dpBridge.EXTRA_DISCONNECT, false)
                    putExtra(BluetoothA2dpBridge.EXTRA_CONNECT, false)
                    putExtra(BluetoothA2dpBridge.EXTRA_PEER_HOLDS_AUDIO, holds)
                    putExtra(BluetoothA2dpBridge.EXTRA_PASSIVE_CONTROL, passive)
                    putExtra(BluetoothA2dpBridge.EXTRA_SHARED_IDLE, sharedIdle)
                    support.attachTo(this)
                }
                // Receiver authenticates our signature permission; Bluetooth itself need not hold it.
                context.applicationContext.sendBroadcast(i)
            } catch (t: Throwable) {
                Log.w(TAG, "announcePeerHoldsAudio broadcast to $pkg failed: ${t.javaClass.simpleName}", t)
            }
        }
        Log.i(TAG, "announcePeerHoldsAudio=$holds $addr")
    }

    private val btPackages = arrayOf(
        "com.android.bluetooth",
        "com.google.android.bluetooth",
        "com.xiaomi.bluetooth"
    )

    /**
     * Yield media to peer: disconnect A2DP only.
     * HFP is re-asserted ALLOWED so call UI keeps 「手机信号」.
     */
    @SuppressLint("MissingPermission")
    fun disconnectAudio(context: Context, device: BluetoothDevice?) {
        if (device == null) return
        val support = DeviceSupportChannel.token(device.address) ?: return
        Log.i(TAG, "disconnect A2DP only ${device.address}")
        requestA2dp(context, support, POLICY_FORBIDDEN, disconnect = true, connect = false)
        localSetPolicy(context, device, support, BluetoothProfile.A2DP, POLICY_FORBIDDEN, alsoConnect = false)
        // Keep phone signal (privileged path + best-effort local)
        ensurePhoneSignal(context, support)
    }

    /** Reclaim media: allow + connect A2DP, keep HFP up. */
    @SuppressLint("MissingPermission")
    fun connectAudio(context: Context, device: BluetoothDevice?) {
        if (device == null) return
        val support = DeviceSupportChannel.token(device.address) ?: return
        Log.i(TAG, "connect A2DP+HFP ${device.address}")
        requestA2dp(context, support, POLICY_ALLOWED, disconnect = false, connect = true)
        localSetPolicy(context, device, support, BluetoothProfile.A2DP, POLICY_ALLOWED, alsoConnect = true)
        ensurePhoneSignal(context, support)
    }

    /** New return requests use one revocable host command, never the legacy local proxy fallback. */
    internal fun connectAudioReturn(context: Context, support: DeviceSupportChannel.Token,
        request: AudioReturnRouteRequest, select: Boolean, enabled: Boolean, worn: Boolean, inCase: Boolean, bothOut: Boolean) {
        if (DeviceSupportChannel.token(request.address) != support || support.session != request.session) return
        sendAudioReturn(context, AudioReturnRouteCommand(request, support.publisher, select, enabled, worn, inCase, bothOut),
            AudioReturnRouteChannel.CONNECT)
    }

    internal fun cancelAudioReturn(context: Context, support: DeviceSupportChannel.Token,
        request: AudioReturnRouteRequest) {
        // Cancellation remains deliverable after the session or enhancement permission is withdrawn.
        sendAudioReturn(context, AudioReturnRouteCommand(request, support.publisher), AudioReturnRouteChannel.CANCEL)
    }

    private fun sendAudioReturn(context: Context, command: AudioReturnRouteCommand, operation: String) {
        for (pkg in btPackages) try {
            context.applicationContext.sendBroadcast(AudioReturnRouteChannel.intent(command, operation).setPackage(pkg))
        } catch (failure: Exception) {
            Log.w(TAG, "audio return $operation not delivered to $pkg", failure)
        }
    }

    /**
     * Always keep HFP allowed + connected (fixes 无手机信号).
     *
     * App process usually cannot setConnectionPolicy on HEADSET — must go through
     * [BluetoothA2dpBridge.ACTION_HFP] inside the bluetooth process.
     */
    @SuppressLint("MissingPermission")
    fun ensurePhoneSignal(context: Context, device: BluetoothDevice?) {
        if (device == null) return
        val support = DeviceSupportChannel.token(device.address) ?: return
        ensurePhoneSignal(context, support)
    }

    private fun ensurePhoneSignal(context: Context, support: DeviceSupportChannel.Token) {
        val addr = support.address
        if (DeviceSupportChannel.token(addr) != support) return
        // Repeated state callbacks used to fire this burst again and again (each burst =
        // 4 HFP broadcasts + 2 delayed retries). Collapse anything inside the window.
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = lastPhoneSignalAt[addr]
        if (prev != null && prev.support == support && now - prev.at in 0 until PHONE_SIGNAL_DEDUPE_MS) {
            Log.d(TAG, "ensurePhoneSignal skip (dedupe ${now - prev.at}ms) $addr")
            return
        }
        lastPhoneSignalAt[addr] = PhoneSignal(support, now)
        Log.i(TAG, "ensurePhoneSignal (HFP) $addr")
        requestHfp(context, support)
        // The privileged bridge owns retries and checks this device before every request.
        // No second local connect or blind +800/+2500ms bursts.
    }

    private fun requestHfp(context: Context, support: DeviceSupportChannel.Token) {
        for (pkg in btPackages) {
            if (DeviceSupportChannel.token(support.address) != support) return
            try {
                val i = Intent(BluetoothA2dpBridge.ACTION_HFP).apply {
                    setPackage(pkg)
                    putExtra(BluetoothA2dpBridge.EXTRA_ADDRESS, support.address)
                    putExtra(BluetoothA2dpBridge.EXTRA_POLICY, POLICY_ALLOWED)
                    putExtra(BluetoothA2dpBridge.EXTRA_CONNECT, true)
                    putExtra(BluetoothA2dpBridge.EXTRA_PEER_HOLDS_AUDIO, peerHoldSupport == support)
                    putExtra(BluetoothA2dpBridge.EXTRA_DISCONNECT, false)
                    support.attachTo(this)
                }
                context.applicationContext.sendBroadcast(i)
            } catch (t: Throwable) {
                Log.w(TAG, "requestHfp broadcast to $pkg failed: ${t.javaClass.simpleName}", t)
            }
        }
        // 挑刺第 11 轮：删掉了这里原先的**第二条无 setPackage 的广播**。
        // 它把蓝牙地址（耳机 MAC）以隐式广播形式发给设备上**任意**注册了该 action 的 App，
        // 与 docs/sdk-compat.md 的自述「主动发送的广播都 setPackage」直接矛盾。
        // 上面那个 for(btPackages) 循环已经覆盖了全部合法接收方（com.android.bluetooth /
        // com.google.android.bluetooth / com.xiaomi.bluetooth），这一条是纯泄漏面。
    }

    @SuppressLint("MissingPermission")
    fun getA2dpState(context: Context, device: BluetoothDevice?): Int {
        if (device == null) return BluetoothProfile.STATE_DISCONNECTED
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return -1
        val latch = CountDownLatch(1)
        val state = AtomicInteger(-1)
        try {
            adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                    if (p != BluetoothProfile.A2DP) return
                    try {
                        state.set((proxy as BluetoothA2dp).getConnectionState(device))
                    } catch (_: Throwable) {
                    } finally {
                        try {
                            adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                        } catch (_: Throwable) {
                        }
                        latch.countDown()
                    }
                }

                override fun onServiceDisconnected(p: Int) {}
            }, BluetoothProfile.A2DP)
            latch.await(600, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
        return state.get()
    }

    private fun requestA2dp(
        context: Context,
        support: DeviceSupportChannel.Token,
        policy: Int,
        disconnect: Boolean,
        connect: Boolean
    ) {
        for (pkg in btPackages) {
            if (DeviceSupportChannel.token(support.address) != support) return
            try {
                val i = Intent(BluetoothA2dpBridge.ACTION).apply {
                    setPackage(pkg)
                    putExtra(BluetoothA2dpBridge.EXTRA_ADDRESS, support.address)
                    putExtra(BluetoothA2dpBridge.EXTRA_POLICY, policy)
                    putExtra(BluetoothA2dpBridge.EXTRA_DISCONNECT, disconnect)
                    putExtra(BluetoothA2dpBridge.EXTRA_CONNECT, connect)
                    putExtra(BluetoothA2dpBridge.EXTRA_PEER_HOLDS_AUDIO, peerHoldSupport == support)
                    support.attachTo(this)
                }
                context.applicationContext.sendBroadcast(i)
            } catch (t: Throwable) {
                // 空 catch = 命令根本没到蓝牙进程却零线索（本来就只有"以广播为准"这一条路）。
                Log.w(TAG, "requestA2dp broadcast to $pkg failed: ${t.javaClass.simpleName}", t)
            }
        }
        // 挑刺第 11 轮：同 requestHfp —— 删掉了原先第二条无 setPackage 的广播（MAC 泄漏面，
        // 且与 docs/sdk-compat.md「主动发送的广播都 setPackage」的自述矛盾）。上面已覆盖全部合法接收方。
    }

    @SuppressLint("MissingPermission")
    private fun localSetPolicy(
        context: Context,
        device: BluetoothDevice,
        support: DeviceSupportChannel.Token,
        profile: Int,
        policy: Int,
        alsoConnect: Boolean
    ) {
        if (DeviceSupportChannel.token(device.address) != support) return
        // The App normally lacks this signature permission. Do not probe hidden mutations
        // merely because a Bluetooth-host bridge is present; its authority is separate.
        if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_PRIVILEGED) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        // ⚠ 每次调用都新建一个 ServiceListener，而回调里按「调用时的 policy」执行：
        // 短时间内的 connect/disconnect 会让落后的回调把策略改回去（last-wins 才是我们要的）。
        // 这里给每个 profile 记一个代次，回调只认最后一次请求；同时限制"在飞"请求数量。
        val generation = localPolicyGeneration.merge(profile, 1L, Long::plus) ?: 1L
        if (localPolicyInFlight.merge(profile, 1, Int::plus) ?: 1 > MAX_LOCAL_POLICY_IN_FLIGHT) {
            localPolicyInFlight.merge(profile, -1, Int::plus)
            Log.w(TAG, "localSetPolicy profile=$profile: too many requests in flight, dropping this one")
            return
        }
        try {
        val requested = adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            private fun done() {
                localPolicyInFlight.merge(profile, -1, Int::plus)
            }

            private fun stale(): Boolean =
                (localPolicyGeneration[profile] ?: 0L) != generation ||
                    DeviceSupportChannel.token(support.address) != support ||
                    context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_PRIVILEGED) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED

                override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                    if (p != profile) {
                        done()
                        return
                    }
                    try {
                        if (stale()) {
                            // 后面还有更新的请求：这一代的策略已经过时，别把它改回去。
                            Log.i(TAG, "localSetPolicy profile=$profile superseded, skipped")
                            return
                        }
                        val m = proxy.javaClass.getMethod(
                            "setConnectionPolicy",
                            BluetoothDevice::class.java,
                            Int::class.java
                        )
                        // OI-K38：App 进程通常没有 BLUETOOTH_PRIVILEGED，这条会失败；真正生效的是
                        // 蓝牙进程侧的广播。**返回 false 就是被栈拒绝**（不抛异常那种失败），
                        // 以前这里无条件打 ok —— 日志层面的假成功，排障会被反向误导。
                        val applied = m.invoke(proxy, device, policy) as? Boolean == true
                        logPolicyResult(profile, applied, device.address)
                        if (!applied) return
                        if (stale()) return
                        if (alsoConnect && policy == POLICY_ALLOWED) {
                            try {
                                proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                                    .invoke(proxy, device)
                            } catch (_: Throwable) {
                            }
                        }
                    } catch (t: Throwable) {
                        Log.w(
                            TAG,
                            "localSetPolicy profile=$profile 不可用（${t.javaClass.simpleName}）—— 以蓝牙进程侧广播为准",
                            t
                        )
                    } finally {
                        done()
                        try {
                            adapter.closeProfileProxy(profile, proxy)
                        } catch (t: Throwable) {
                            Log.d(TAG, "closeProfileProxy $profile: ${t.message}")
                        }
                    }
                }

                override fun onServiceDisconnected(p: Int) {
                    done()
                }
            }, profile)
        if (!requested) {
            // 栈拒绝建代理（蓝牙关着 / 服务不可用）：这次策略根本没执行，别再当成功。
            localPolicyInFlight.merge(profile, -1, Int::plus)
            Log.w(TAG, "localSetPolicy profile=$profile: getProfileProxy rejected")
        }
        } catch (t: Throwable) {
            localPolicyInFlight.merge(profile, -1, Int::plus)
            Log.w(TAG, "getProfileProxy $profile: ${t.message}")
        }
    }

    /** 每个 profile 只记"结果变化"：以前 `putIfAbsent` 让每个 profile 一辈子只记一条，
     *  后续相反结果（包括真正的失败）全被吞掉，现场"有时不生效"就没有日志。 */
    private fun logPolicyResult(profile: Int, applied: Boolean, address: String) {
        val previous = lastPolicyResult.put(profile, applied)
        if (previous == applied) return
        if (applied) {
            Log.i(TAG, "localSetPolicy profile=$profile ok (device=$address)")
        } else {
            Log.w(TAG, "localSetPolicy profile=$profile rejected by the stack (device=$address)")
        }
    }
}
