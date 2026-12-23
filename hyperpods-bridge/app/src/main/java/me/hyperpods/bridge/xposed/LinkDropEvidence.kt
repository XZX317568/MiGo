package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 蓝牙栈自己的连接事实：最近一次 ACL 为什么断、断了之后它有没有立刻重页。
 *
 * 为什么需要这份记录：ROM 的快连面板在 HFP 跳 DISCONNECTED 时**无条件**画「连接失败」，
 * 它不看此刻 profile 是否已经连上。而 2026-11-11 19:45 的现场里，耳机在 44.482 用 0x14
 * 自己放手、栈 44.484 就重新发起、47.638 连上 —— 面板却停在 44.49 那一刻的失败上。
 * 要判断"这次失败是不是已经被推翻"，只能拿到"断开原因"和"栈有没有重连"这两件可证的事。
 *
 * 只记录、不判断、不发起任何连接；判定在 [FastConnectFalseFailPolicy]。
 *
 * ⚠️ 必须跑在**蓝牙宿主进程**（`com.android.bluetooth` 粘包）里：ROM 的
 * `MiuiAirPodsFastConnectController.modifyView` 就在那个进程，跨进程的内存不共享。
 * 所以入口是 [FastConnectFalseFailGuard.install]，由它在宿主进程内注册；
 * App 进程里那条 `registerLocalProfileState` 的调用对这里**没有作用**，只是保持
 * profile 事实一致，不影响本判据。
 */
internal object LinkDropEvidence {
    private const val TAG = "HyperPods/LinkDrop"
    private const val ACTION_ACL_DISCONNECTED = "android.bluetooth.device.action.ACL_DISCONNECTED"
    private const val ACTION_ACL_CONNECTED = "android.bluetooth.device.action.ACL_CONNECTED"
    private const val EXTRA_DEVICE = "android.bluetooth.device.extra.DEVICE"
    private const val EXTRA_REASON = "android.bluetooth.device.extra.REASON"

    private class Facts(
        var dropReason: Int?,
        var droppedAt: Long,
        var stackRetried: Boolean,
        var connected: Boolean
    )

    private val facts = HashMap<String, Facts>()
    private val installed = AtomicBoolean(false)

    /** 记录一次 ACL 断开。原因未知时存 null——判定端会因此放弃抑制。 */
    @Synchronized fun noteDrop(address: String?, reason: Int?) {
        val key = address?.uppercase()?.takeIf { it.isNotEmpty() } ?: return
        val now = SystemClock.elapsedRealtime()
        val entry = facts.getOrPut(key) { Facts(null, 0L, false, false) }
        entry.dropReason = reason
        entry.droppedAt = now
        // 上一次的"栈重连过"不能借用给这一次断开。
        entry.stackRetried = false
        entry.connected = false
    }

    /** 栈在断开后重新发起了连接（本进程观察到的 ACL_CONNECTED 起始，或 profile 正在 CONNECTING）。 */
    @Synchronized fun noteRetry(address: String?) {
        val key = address?.uppercase()?.takeIf { it.isNotEmpty() } ?: return
        facts[key]?.let { it.stackRetried = true }
    }

    @Synchronized fun noteConnected(address: String?) {
        val key = address?.uppercase()?.takeIf { it.isNotEmpty() } ?: return
        val entry = facts.getOrPut(key) { Facts(null, 0L, false, true) }
        entry.connected = true
        if (entry.droppedAt != 0L) entry.stackRetried = true
    }

    @Synchronized fun noteDisconnected(address: String?) {
        val key = address?.uppercase()?.takeIf { it.isNotEmpty() } ?: return
        facts[key]?.connected = false
    }

    /**
     * 这次失败是否已被后续链路推翻。取不到任何事实时返回 false（照原样画失败）。
     *
     * @param connectedNow 调用方自己确认的当前连接状态；null = 让本类按记录判断
     */
    @Synchronized fun staleFailure(address: String?, connectedNow: Boolean? = null): Boolean {
        val key = address?.uppercase()?.takeIf { it.isNotEmpty() } ?: return false
        val entry = facts[key] ?: return false
        val since = SystemClock.elapsedRealtime() - entry.droppedAt
        val connected = connectedNow ?: entry.connected
        return FastConnectFalseFailPolicy.shouldDeferFailure(
            entry.dropReason, entry.stackRetried, connected, since
        )
    }

    /** 注册 ACL 断开/连上的记录器。重复调用无副作用。 */
    fun install(context: Context, onRetry: (String) -> Unit = {}) {
        if (!installed.compareAndSet(false, true)) return
        val filter = android.content.IntentFilter().apply {
            addAction(ACTION_ACL_DISCONNECTED)
            addAction(ACTION_ACL_CONNECTED)
        }
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: android.content.Intent?) {
                try {
                    @Suppress("DEPRECATION")
                    val device = intent?.getParcelableExtra(EXTRA_DEVICE) as? android.bluetooth.BluetoothDevice
                    val address = device?.address ?: return
                    when (intent.action) {
                        ACTION_ACL_DISCONNECTED ->
                            noteDrop(address, intent.getIntExtra(EXTRA_REASON, -1).takeIf { it >= 0 })
                        ACTION_ACL_CONNECTED -> {
                            // 断开之后又来一条 ACL，说明栈自己重新发起了。
                            val retried = synchronized(this@LinkDropEvidence) {
                                val entry = facts[address.uppercase()]
                                entry != null && entry.droppedAt != 0L && !entry.connected
                            }
                            noteConnected(address)
                            if (retried) runCatching { onRetry(address) }
                        }
                    }
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "acl fact: ${t.javaClass.simpleName}")
                }
            }
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, null, null, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter, null, null)
            }
            android.util.Log.i(TAG, "acl fact recorder ready")
        } catch (t: Throwable) {
            installed.set(false)
            android.util.Log.w(TAG, "acl fact recorder failed: ${t.javaClass.simpleName}")
        }
    }

    /** profile 状态广播也带得动"栈重连/已连上"这两个事实。 */
    fun noteProfileState(address: String?, profile: Int, state: Int) {
        when (state) {
            BluetoothProfile.STATE_CONNECTING -> noteRetry(address)
            BluetoothProfile.STATE_CONNECTED -> noteConnected(address)
            BluetoothProfile.STATE_DISCONNECTED -> {
                // 断开只清"已连"，不当作新一轮失败：ACL 断开才是那一轮的开始。
                noteDisconnected(address)
            }
        }
    }
}
