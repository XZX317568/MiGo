package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 把 AACP 读到的真实电量广播给手机管家和蓝牙进程。
 *
 * 手机管家用来改 Cursor；蓝牙进程用来改 AdapterServiceBinder.getBatteryLevel
 * （官方「设备电量」小组件实际读的是后者）。
 *
 * 发送时不要带 receiverPermission。那个参数要求接收方持有我们的签名权限，
 * 手机管家和蓝牙都不是我们签的，广播会悄悄丢掉，而 sendBroadcast 还不抛异常。
 * 接收器注册时自己要求发送方持有 [BatteryFeedContract.PERMISSION]。
 * 发送端复核当前系统宿主来源，避免相同包名的普通应用收到设备信息。
 *
 * 节流：数值或读数时刻变化立刻发送；完全相同的读数按 [BatteryPushPolicy.KEEPALIVE_MS]（60s）
 * 周期保活（显式 force 请求仍立即补发），避免亮屏兜底每 10 秒重复唤醒四个系统宿主。
 */
object SecurityCenterBatteryFeed {

    private const val TAG = "HyperPods/SecBattFeed"

    /**
     * 电量广播的接收方。
     *
     * 蓝牙宿主**不唯一**（模块 scope 同时声明 AOSP 栈与小米插件）：原来只发
     * `com.android.bluetooth`，而定向广播发错包名时 `sendBroadcast` **不报错** ——
     * 于是「日志像成功、蓝牙进程那个槽永远不动」。与 [FastConnectBattery.HOSTS] 同一口径。
     */
    private val TARGETS = listOf(
        "com.miui.securitycenter",
        "com.android.bluetooth",
        "com.xiaomi.bluetooth",
        "com.google.android.bluetooth"
    )
    private const val KEEPALIVE_MS = BatteryPushPolicy.KEEPALIVE_MS

    @Volatile private var lastAt = 0L
    @Volatile private var lastKey = ""
    /** Every sent report has an owner, even after its control lease has expired. */
    private data class Publication(val publisher: Long, val sequence: Long, val session: Long,
        val token: DeviceSupportChannel.Token?)
    private val publications = mutableMapOf<String, Publication>()

    /** 推一次电量；address 为空表示还不知道地址（不推，避免写错设备）。 */
    @JvmOverloads
    @Synchronized
    fun publish(
        context: Context?, address: String?, left: Int, right: Int, caseB: Int,
        readingAtMs: Long = android.os.SystemClock.elapsedRealtime(),
        support: DeviceSupportChannel.Token? = null,
        model: String = "",
        force: Boolean = false,
        sessionId: Long = -1L
    ) {
        if (context == null) return
        val addr = me.hyperpods.bridge.protocol.utils.FastBleCrypto.normalizeExactMac(address, rejectZero = true) ?: return
        // A queued report from an older physical session must not turn into a new read-only report.
        val observation = DeviceSupportChannel.observeSession(addr)
        val session = sessionId.takeIf { it >= 0L } ?: support?.session ?: observation?.session ?: -1L
        if (sessionId >= 0L && observation?.session != sessionId) return
        if (support != null && (!support.address.equals(addr, true) ||
                observation?.session != support.session || support.session != session)) return
        // 控制租约只用于写入面；桌面展示也接受「读数租约」（见 stampFeed）。
        val token = support?.takeIf { DeviceSupportChannel.token(addr) == it }
        val intent = Intent(BatteryFeedContract.ACTION)
            .putExtra(BatteryFeedContract.EXTRA_ADDRESS, addr)
            .putExtra(BatteryFeedContract.EXTRA_LEFT, left)
            .putExtra(BatteryFeedContract.EXTRA_RIGHT, right)
            .putExtra(BatteryFeedContract.EXTRA_CASE, caseB)
            .putExtra(BatteryFeedContract.EXTRA_READING_AT, readingAtMs)
        token?.attachTo(intent)
        // 带型号 + 读数时刻的「读数租约」：探针让出后 30 秒控制租约就没了，
        // 但桌面仍要显示 10 分钟内的真实读数。没有读数时刻就只能在控制租约下照旧发送。
        val stamped = readingAtMs > 0L && DeviceSupportChannel.stampFeed(intent, addr, model, readingAtMs)
        if (!stamped && token == null) return
        val publisher = intent.getLongExtra(DeviceSupportChannel.EXTRA_FEED_PUBLISHER, token?.publisher ?: -1L)
        if (support != null && support.publisher != publisher) return
        // Session provenance does not grant control: read-only reports carry no support_publisher.
        intent.putExtra("support_session", session)
        // An all-unknown report is still a real update: receivers must drop old readings.
        val now = android.os.SystemClock.elapsedRealtime()
        val key = addr + "|" + publisher + "|" + session + "|" + model + "|" + left + "|" + right + "|" + caseB + "|" + readingAtMs
        if (!force && key == lastKey && now - lastAt in 0 until KEEPALIVE_MS) return
        lastKey = key
        lastAt = now
        // Serialize ownership and all host sends with clear(), including control-to-read-only transitions.
        publications[addr] = Publication(publisher,
            intent.getLongExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -1L), session, token)
        send(context, intent)
        // 只代表"已发出"：接收器没注册时系统同样不报错，别把它写成已送达。
        Log.d(TAG, "sent L=" + left + " R=" + right + " C=" + caseB + " -> " + TARGETS.size + " hosts (no receipt)")
    }

    /** Withdraw exactly the last sent publication, never a replacement session at the same address. */
    @Synchronized
    fun clear(context: Context?, address: String?, support: DeviceSupportChannel.Token? = null,
        sessionId: Long = -1L) {
        if (context == null) return
        val addr = me.hyperpods.bridge.protocol.utils.FastBleCrypto.normalizeExactMac(address, rejectZero = true) ?: return
        if (support != null && !support.address.equals(addr, true)) return
        val requestedSession = sessionId.takeIf { it >= 0L } ?: support?.session
        if (support != null && requestedSession != support.session) return
        val publication = publications[addr]
        if (publication != null && requestedSession != null && publication.session != requestedSession) return
        if (publication != null && support != null && publication.publisher != support.publisher) return
        // No address-only clear: a process without publication ownership cannot delete a newer report.
        if (publication == null && support == null) return
        publications.remove(addr)
        lastKey = ""
        lastAt = 0L
        val intent = Intent(BatteryFeedContract.ACTION)
            .putExtra(BatteryFeedContract.EXTRA_ADDRESS, addr)
            .putExtra(BatteryFeedContract.EXTRA_CLEAR, true)
        (publication?.token ?: support)?.attachTo(intent)
        publication?.let {
            intent.putExtra("support_session", it.session)
            if (it.sequence >= 0L) intent.putExtra(DeviceSupportChannel.EXTRA_FEED_PUBLISHER, it.publisher)
                .putExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, it.sequence)
        }
        send(context, intent)
    }

    private fun send(context: Context, template: Intent) {
        val app = context.applicationContext
        for (pkg in TARGETS) {
            if (me.hyperpods.bridge.SystemHostIdentity.uid(app, pkg) < 0) continue
            try {
                app.sendBroadcast(Intent(template).setPackage(pkg))
            } catch (t: Throwable) {
                Log.d(TAG, "send " + pkg + ": " + t.javaClass.simpleName)
            }
        }
    }
}
