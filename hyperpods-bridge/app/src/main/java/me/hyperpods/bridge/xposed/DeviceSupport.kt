package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.DeviceSupportChannel

/** Host-side gate. A native model guess or the last paired device never grants ownership. */
internal object DeviceSupport {
    private val registry = DeviceSupportRegistry(AirPodsModels::isKnown)
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private var installed = false
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var lastActive: DeviceSupportRegistry.Lease? = null
    private var lastIdentities: Map<String, String> = emptyMap()
    private val expiry = Runnable { notifyChanged() }
    fun isSupported(address: String?): Boolean = registry.model(address) != null
    fun model(address: String?): String? = registry.model(address)
    /** Used only with a cryptographically verified opening and a fresh bond check to reconnect. */
    fun rememberedIdentity(address: String?): DeviceSupportRegistry.RememberedIdentity? = registry.remembered(address)
    fun isCurrentRemembered(identity: DeviceSupportRegistry.RememberedIdentity?): Boolean =
        identity != null && identity == registry.remembered(identity.address)
    fun matchesOpeningReport(reading: me.hyperpods.bridge.protocol.OpeningEarReport.Reading,
        opening: DeviceSupportRegistry.RememberedIdentity, openedAt: Long): Boolean =
        registry.matchesOpeningReport(reading, opening, openedAt, SystemClock.elapsedRealtime())

    /** Current headset identity only, also usable by free local presentation while paused. */
    fun identityAddress(): String? = registry.activeAddress(SystemClock.elapsedRealtime())
    fun identityLease(address: String? = identityAddress()): DeviceSupportRegistry.Lease? =
        registry.lease(SystemClock.elapsedRealtime())?.takeIf { it.address == DeviceSupportRegistry.address(address) }
    fun isCurrentIdentity(token: DeviceSupportRegistry.Lease?): Boolean =
        token != null && token == identityLease(token.address)
    fun isIdentityActive(address: String?): Boolean = identityLease(address) != null
    fun isActive(address: String?): Boolean = SystemEnhancementGate.enabled() && registry.isActive(address, SystemClock.elapsedRealtime())
    /** The only consumer is the competing vendor AACP socket guard, never control or UI admission. */
    fun ownsAacpChannel(address: String?): Boolean {
        if (!SystemEnhancementGate.enabled()) return false
        val now = SystemClock.elapsedRealtime()
        return registry.ownsAacpChannel(address, now)
    }
    fun activeAddress(): String? = if (SystemEnhancementGate.enabled()) registry.activeAddress(SystemClock.elapsedRealtime()) else null
    fun lease(address: String? = activeAddress()): DeviceSupportRegistry.Lease? =
        registry.lease(SystemClock.elapsedRealtime())?.takeIf { SystemEnhancementGate.enabled() && it.address == DeviceSupportRegistry.address(address) }
    fun isCurrent(token: DeviceSupportRegistry.Lease?): Boolean = token != null && token == lease(token.address)
    /** Enhanced host surfaces share identity admission but add independent local access. */
    fun enhancedLease(address: String? = activeAddress()): DeviceSupportRegistry.Lease? =
        lease(address)
    fun isCurrentEnhanced(token: DeviceSupportRegistry.Lease?): Boolean =
        isCurrent(token)
    fun remainingMs(): Long = registry.remaining(SystemClock.elapsedRealtime())

    /**
     * 只读展示面（官方「设备电量」小组件）的租约：控制租约优先，其次「读数租约」。
     * 读数租约由签名广播携带型号 + 读数时刻，10 分钟内有效，但不授予任何写入/注入/路由权限 ——
     * 那些面仍只认 [isCurrentEnhanced]。
     */
    fun feedLease(address: String? = null): DeviceSupportRegistry.Lease? =
        if (SystemEnhancementGate.enabled())
            registry.feedLease(address, SystemClock.elapsedRealtime()) else null
    fun isCurrentFeed(token: DeviceSupportRegistry.Lease?): Boolean =
        token != null && token == feedLease(token.address)
    fun displayLease(address: String? = null): DeviceSupportRegistry.Lease? =
        enhancedLease(address) ?: feedLease(address)
    fun isCurrentDisplay(token: DeviceSupportRegistry.Lease?): Boolean =
        isCurrentEnhanced(token) || isCurrentFeed(token)

    fun hasFeedStamp(intent: Intent): Boolean =
        intent.hasExtra(DeviceSupportChannel.EXTRA_FEED_PUBLISHER) ||
            intent.hasExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE)

    fun feedPublication(intent: Intent): DeviceSupportRegistry.FeedPublication? {
        val publisher = intent.getLongExtra(DeviceSupportChannel.EXTRA_FEED_PUBLISHER, -1L)
        val sequence = intent.getLongExtra(DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -1L)
        val session = intent.getLongExtra("support_session", -1L)
        return if (publisher >= 0L && sequence >= 0L && session >= -1L)
            DeviceSupportRegistry.FeedPublication(publisher, sequence, session) else null
    }

    /** Stamped reports always register their fence, even while an enhanced control lease exists. */
    fun acceptDisplayFeed(intent: Intent, address: String?): DeviceSupportRegistry.Lease? {
        if (hasFeedStamp(intent)) {
            if (feedPublication(intent) == null || !acceptFeed(intent)) return null
            // Cache the read-only lease even while control is live; its 30 s expiry must not
            // discard a stamped reading whose independent ten-minute display TTL is still valid.
            return feedLease(address)
        }
        // Legacy packets can neither replace nor revoke a sequenced publication.
        if (registry.hasFeedPublication(address)) return null
        return enhancedLease(address)?.takeIf { matches(intent, it) }
    }

    /** Shared local-cache rule: control identity never bypasses a feed sequence/session fence. */
    fun matchesFeedClear(intent: Intent, address: String?, support: DeviceSupportRegistry.Lease?,
        publication: DeviceSupportRegistry.FeedPublication?): Boolean {
        if (hasFeedStamp(intent)) {
            val requested = feedPublication(intent) ?: return false
            val cleared = clearFeedIfCurrent(address, requested.publisher, requested.sequence, requested.session)
            return cleared && publication == requested
        }
        return publication == null && !registry.hasFeedPublication(address) &&
            support != null && matches(intent, support)
    }

    /** 接收一枚读数租约（只来自签名广播）；返回它是否被接受。 */
    fun acceptFeed(intent: Intent?): Boolean {
        if (intent == null) return false
        val now = SystemClock.elapsedRealtime()
        return registry.acceptFeed(
            intent.getStringExtra(me.hyperpods.bridge.protocol.BatteryFeedContract.EXTRA_ADDRESS),
            intent.getStringExtra(me.hyperpods.bridge.protocol.DeviceSupportChannel.EXTRA_FEED_MODEL),
            intent.getLongExtra(me.hyperpods.bridge.protocol.DeviceSupportChannel.EXTRA_FEED_READING_AT, 0L),
            intent.getLongExtra(me.hyperpods.bridge.protocol.DeviceSupportChannel.EXTRA_FEED_PUBLISHER, -1L),
            intent.getLongExtra(me.hyperpods.bridge.protocol.DeviceSupportChannel.EXTRA_FEED_SEQUENCE, -1L),
            intent.getLongExtra(me.hyperpods.bridge.protocol.DeviceSupportChannel.EXTRA_FEED_SENT, -1L),
            now,
            intent.getLongExtra("support_session", -1L),
        ).also { if (it) notifyChanged() }
    }
    fun clearFeed(address: String?) {
        registry.clearFeed(address)
        notifyChanged()
    }

    fun clearFeedIfCurrent(address: String?, publisher: Long = -1L,
        sequence: Long = -1L, session: Long = -1L): Boolean {
        val cleared = registry.clearFeedIfCurrent(address, publisher, sequence, session)
        if (cleared) notifyChanged()
        return cleared
    }

    /** Validate identity and values from one backend capture, including same-address reconnects. */
    fun snapshot(api: me.hyperpods.bridge.IAirPodsControl?, token: DeviceSupportRegistry.Lease?):
        me.hyperpods.bridge.backend.ControlUiSnapshot? {
        if (api == null || token == null || !isCurrent(token)) return null
        val state = runCatching { NativeUiSnapshotTransaction.read(api) }.getOrNull() ?: return null
        return state.takeIf { isCurrent(token) && it.connected && it.sessionId == token.session &&
            it.deviceAddress.equals(token.address, true) && it.textValues["model_number"] == token.model }
    }
    fun matches(intent: Intent, token: DeviceSupportRegistry.Lease): Boolean =
        isCurrent(token) && intent.getLongExtra("support_publisher", -1) == token.publisher &&
            intent.getLongExtra("support_session", -1) == token.session
    fun onChanged(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }
    fun target(owner: Any?): String? {
        if (owner == null) return null
        if (owner is BluetoothDevice) return runCatching { owner.address }.getOrNull()
        if (owner is Intent) return address(owner)
        if (owner is android.app.Activity) return address(owner.intent)
        val values = mutableSetOf<String>()
        for (name in listOf("mDevice", "mBluetoothDevice", "mDeviceMacAddress", "mAddress", "address")) {
            // Cache field discovery (including absent alternatives), never a target or its value.
            val value = HostViewQuery.getFieldAny(owner, name)
            val found = when (value) { is BluetoothDevice -> runCatching { value.address }.getOrNull(); is String -> value; else -> null }
            DeviceSupportRegistry.address(found)?.let(values::add)
        }
        return values.singleOrNull()
    }
    fun owns(owner: Any?): Boolean = isActive(target(owner))
    fun enhancedOwns(owner: Any?): Boolean = enhancedLease(target(owner)) != null

    @Synchronized fun install(context: Context) {
        if (installed) return
        val app = context.applicationContext ?: context
        SystemEnhancementGate.install(app)
        val prefs = app.getSharedPreferences("hyperpods_support_channel_v1", Context.MODE_PRIVATE)
        prefs.all.forEach { (key, value) -> if (value is String) registry.restore(key, value) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != DeviceSupportChannel.ACTION) return
                if (intent.getBooleanExtra("connection_reservation", false)) {
                    val now = SystemClock.elapsedRealtime()
                    val previousLease = registry.lease(now)
                    val accepted = registry.receiveConnection(
                        intent.getStringExtra("address"), intent.getStringExtra("model"),
                        intent.getLongExtra("attempt", -1), intent.getBooleanExtra("active", false),
                        intent.getLongExtra("publisher", -1), intent.getLongExtra("sequence", -1),
                        intent.getLongExtra("sent", -1), now,
                        intent.getLongExtra("lease_at", -1))
                    // Only replacement of the publisher can revoke support here. Ordinary
                    // reservation traffic does not wake presentation or audio listeners.
                    if (accepted && previousLease != registry.lease(now)) {
                        main.removeCallbacks(expiry)
                        notifyChanged()
                    }
                    return
                }
                val previousIdentities = registry.identities()
                val accepted = registry.receive(intent.getStringExtra("address"), intent.getStringExtra("model"),
                    intent.getLongExtra("session", -1), intent.getBooleanExtra("active", false),
                    intent.getBooleanExtra("invalidate", false), intent.getLongExtra("publisher", -1),
                    intent.getLongExtra("sequence", -1), intent.getLongExtra("sent", -1), SystemClock.elapsedRealtime(),
                    intent.getLongExtra("lease_at", -1))
                if (!accepted) return
                val currentIdentities = registry.identities()
                if (currentIdentities != previousIdentities) {
                    prefs.edit().clear().also { edit -> currentIdentities.forEach { (a, m) -> edit.putString(a, m) } }.apply()
                }
                main.removeCallbacks(expiry)
                val remaining = registry.remaining(SystemClock.elapsedRealtime())
                if (remaining > 0) main.postDelayed(expiry, remaining)
                notifyChanged()
            }
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, IntentFilter(DeviceSupportChannel.ACTION),
            DeviceSupportChannel.PERMISSION, main, Context.RECEIVER_EXPORTED)
        else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, IntentFilter(DeviceSupportChannel.ACTION), DeviceSupportChannel.PERMISSION, main)
        }
        // A failed receiver install is retried by later host entry points. Subscribe only
        // after it succeeds so those retries cannot retain duplicate process listeners.
        SystemEnhancementGate.onChanged { notifyChanged() }
        installed = true
        // The existing service endpoint authenticates Bluetooth/Settings callers; reply is signature protected.
        app.sendBroadcast(Intent("me.hyperpods.bridge.REQUEST_STATE").setPackage(ModuleContract.APPLICATION_ID),
            ModuleContract.A2DP_CONTROL_PERMISSION)
    }
    private fun notifyChanged(force: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { notifyChanged(force) }; return }
        val next = lease()
        val identities = registry.identities()
        val changed = lastActive != next || lastIdentities != identities
        lastActive = next
        lastIdentities = identities
        // Revocation and model invalidation both require clearing presentation immediately.
        if (force || changed || next == null) listeners.forEach { runCatching(it) }
    }
    /** Intent target must be explicit. Ambiguous or absent targets leave native behavior untouched. */
    @Suppress("DEPRECATION") fun address(intent: Intent?): String? {
        if (intent == null) return null
        val values = mutableSetOf<String>()
        runCatching { intent.extras?.keySet()?.forEach { key ->
            val value = intent.extras?.get(key)
            val address = when (value) { is BluetoothDevice -> value.address; is String -> value; else -> null }
            DeviceSupportRegistry.address(address)?.let(values::add)
        } }
        return values.singleOrNull()
    }
}
