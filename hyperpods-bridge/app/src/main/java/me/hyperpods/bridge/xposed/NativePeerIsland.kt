package me.hyperpods.bridge.xposed

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.ui.AppleDeviceArt
import me.hyperpods.bridge.service.PeerIslandPublisher
import org.json.JSONArray
import org.json.JSONObject

/** A separate native focus notification, without changing ROM notification 1001 or mAddress. */
internal object NativePeerIsland {
    private const val TAG = "HyperPods/PeerIsland"
    private const val CHANNEL = "hyperpods_peer_occupancy"
    private const val NOTIFICATION_TAG = "hyperpods.peer_occupancy"
    private const val ID = 0x48504F
    private const val PIC = "hyperpods.peer_art"
    private const val COMPACT_PIC = "hyperpods.peer_compact"
    private const val RETURN = "hyperpods.reclaim"
    private var registered = false
    private var currentKey = ""
    private var support: DeviceSupportRegistry.Lease? = null
    private var lastMessage = 0L
    private var pending: Intent? = null
    private var setting: PeerIslandSetting? = null

    fun install(type: Class<*>) {
        type.declaredConstructors.forEach { constructor ->
            HookRegistration.hookMethod(TAG, constructor, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!param.hasThrowable()) {
                        runCatching { attach(param.thisObject) }
                            .onFailure { Log.w(TAG, "attach failed", it) }
                    }
                }
            })
        }
        runCatching { XposedHelpers.getStaticObjectField(type, "mMiuiBluetoothNotification") }
            .getOrNull()?.let(::attach)
    }

    @Synchronized private fun attach(host: Any) {
        if (registered) return
        val context = (XposedHelpers.getObjectField(host, "mContext") as? Context)?.applicationContext ?: return
        if (context.packageName != PeerIslandPublisher.NOTIFICATION_HOST) return
        DeviceSupport.install(context)
        val main = Handler(Looper.getMainLooper())
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val sent = intent.getLongExtra("sent", -1)
                val now = SystemClock.elapsedRealtime()
                if (sent < lastMessage || sent > now || now - sent > 60_000) return
                val key = intent.getStringExtra("key") ?: return
                val parts = key.split('/')
                val address = intent.getStringExtra("address") ?: parts.firstOrNull() ?: return
                if (!address.equals(parts.firstOrNull(), true)) return
                runCatching {
                    if (intent.getBooleanExtra("clear", false)) {
                        if (key != currentKey || !address.equals(support?.address, true)) return
                        val displayed = support ?: return
                        if (intent.getLongExtra("support_publisher", -1) != displayed.publisher ||
                            intent.getLongExtra("support_session", -1) != displayed.session) return
                        lastMessage = sent
                        clear(ctx)
                    } else {
                        val lease = DeviceSupport.lease(address) ?: return
                        if (!DeviceSupport.matches(intent, lease)) return
                        if (parts.getOrNull(1)?.toLongOrNull() != lease.session ||
                            intent.getStringExtra("model") != lease.model) return
                        lastMessage = sent
                        if (currentKey.isNotEmpty() && currentKey != key)
                            ctx.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_TAG, ID)
                        currentKey = key; support = lease
                        pending = Intent(intent)
                        setting?.refresh()
                    }
                }.onFailure { Log.w(TAG, "native notification failed", it) }
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, IntentFilter(PeerIslandPublisher.ACTION),
                ModuleContract.A2DP_CONTROL_PERMISSION, main, Context.RECEIVER_EXPORTED)
        } else {
            // Receiver export flags were added in API 33; signature permission still protects this branch.
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, IntentFilter(PeerIslandPublisher.ACTION),
                ModuleContract.A2DP_CONTROL_PERMISSION, main)
        }
        try {
            // Constructor retries after a failed registration must not accumulate observers.
            setting = PeerIslandSetting(context) { enabled ->
                when (enabled) {
                    null -> context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_TAG, ID)
                    false -> clear(context)
                    true -> pending?.let { intent ->
                        val age = SystemClock.elapsedRealtime() - intent.getLongExtra("sent", -1)
                        if (age !in 0..60_000 ||
                            !DeviceSupport.isCurrent(support)) clear(context)
                        else runCatching { publish(context, intent) }
                            .onFailure { Log.w(TAG, "native notification failed", it) }
                    }
                }
            }.also { it.refresh() }
            DeviceSupport.onChanged {
                if (currentKey.isNotEmpty() && !DeviceSupport.isCurrent(support)) {
                    clear(context)
                }
            }
            registered = true
        } catch (t: Throwable) {
            setting = null
            runCatching { context.unregisterReceiver(receiver) }
            throw t
        }
        Log.i(TAG, "native peer publisher ${FeatureUiInjector.BUILD_MARK} host=${context.packageName}")
    }

    private fun clear(context: Context) {
        pending = null; currentKey = ""; support = null
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_TAG, ID)
    }

    private fun publish(ctx: Context, intent: Intent) {
        val chinese = ctx.resources.configuration.locales[0].language == "zh"
        fun text(zh: String, en: String) = if (chinese) zh else en
        val name = intent.getStringExtra("name").orEmpty()
        val phase = intent.getStringExtra("phase")
        val call = intent.getStringExtra("occupancy") == "remote_call"
        val localCall = intent.getBooleanExtra("local_call", false)
        val unavailable = intent.getBooleanExtra("local_audio_unavailable", false)
        val content = when {
            localCall -> text("本机通话中", "Call on this phone")
            call -> text("${name.ifEmpty { "其他设备" }}正在通话", "Call on ${name.ifEmpty { "another device" }}")
            unavailable -> text("手机音频状态暂不可用", "Phone audio status unavailable")
            phase == "requesting" -> text("正在切回…", "Switching back…")
            phase == "confirmed" -> text("已切回本机", "Switched back to this phone")
            phase == "failed" -> text("未能切回", "Couldn’t switch back")
            name.isNotEmpty() -> text("已移到 $name", "Moved to $name")
            else -> text("其他设备正在使用", "In use on another device")
        }
        // Keep the island short regardless of either device's name; details stay in the card.
        val compact = when {
            call || localCall -> text("通话中", "On call")
            unavailable -> text("暂不可用", "Unavailable")
            phase == "requesting" -> text("切回中", "Switching")
            phase == "confirmed" -> text("已切回", "Returned")
            phase == "failed" -> text("切回失败", "Try again")
            else -> text("占用", "In use")
        }
        val title = intent.getStringExtra("title").orEmpty().take(100)
        @Suppress("DEPRECATION") val action = intent.getParcelableExtra<PendingIntent>("return")
            ?.takeIf { it.creatorPackage == BuildConfig.APPLICATION_ID &&
                (Build.VERSION.SDK_INT < 31 || it.isImmutable) &&
                phase != "requesting" && phase != "confirmed" && !call && !localCall && !unavailable }
        val label = text("切回本机", "Switch back")
        val manager = ctx.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,
            text("耳机设备切换", "Headphone switching"), NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null); enableVibration(false)
        })
        // A live Bluetooth host may still have the previous build's R values after an update.
        val app = runCatching { ctx.createPackageContext(BuildConfig.APPLICATION_ID, 0) }.getOrNull()
        val small = runCatching {
            requireNotNull(app)
            Icon.createWithResource(app, app.drawableId("ic_notification"))
        }.getOrElse { Icon.createWithResource("android", android.R.drawable.stat_sys_headset) }
        val glyph = runCatching { compactIcon(requireNotNull(app)) }.getOrDefault(small)
        val art = runCatching {
            AppleDeviceArt.notificationProduct(requireNotNull(app).resources, intent.getStringExtra("model"), 160)
                ?.let(Icon::createWithBitmap)
        }.getOrNull() ?: glyph
        val extras = Bundle().apply {
            putString("miui.focus.param", schema(title, content, compact, label, action != null))
            putBundle("miui.focus.pics", Bundle().apply {
                putParcelable(PIC, art)
                putParcelable(COMPACT_PIC, glyph)
            })
            if (action != null) putBundle("miui.focus.actions", Bundle().apply {
                putParcelable(RETURN, Notification.Action.Builder(null as Icon?, label, action).build())
            })
        }
        val builder = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(small)
            .setContentTitle(title).setContentText(content).setOnlyAlertOnce(true)
            .setShowWhen(false).setAutoCancel(false).setOngoing(true).setTimeoutAfter(120_000)
            .addExtras(extras)
        if (action != null) builder.addAction(Notification.Action.Builder(null as Icon?, label, action).build())
        manager.notify(NOTIFICATION_TAG, ID, builder.build())
    }

    /** The island needs a legible glyph; the expanded card keeps the model's product art. */
    private fun Context.drawableId(name: String): Int =
        resources.getIdentifier(name, "drawable", BuildConfig.APPLICATION_ID).also { check(it != 0) }

    private fun compactIcon(app: Context): Icon {
        val drawable = requireNotNull(app.getDrawable(app.drawableId("hp_enhancement_multidevice"))).mutate()
        drawable.setTint(Color.WHITE)
        val bitmap = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        // The vector's own viewport supplies symmetric margins. Do not apply product-art fitting.
        drawable.setBounds(0, 0, bitmap.width, bitmap.height)
        drawable.draw(Canvas(bitmap))
        return Icon.createWithBitmap(bitmap)
    }

    internal fun schema(title: String, content: String, compact: String, label: String, actionable: Boolean): String {
        val compactPic = JSONObject().put("type", 1).put("pic", COMPACT_PIC)
        val island = JSONObject().put("islandProperty", 2).put("expandedTime", 5).put("islandTimeout", 120)
            .put("bigIslandArea", JSONObject()
                .put("imageTextInfoLeft", JSONObject().put("type", 1).put("picInfo", compactPic))
                .put("textInfo", JSONObject().put("title", compact)))
            .put("smallIslandArea", JSONObject().put("picInfo", compactPic))
        val v2 = JSONObject().put("protocol", 1).put("business", "btheadsetnotification")
            .put("updatable", true).put("islandFirstFloat", false).put("enableFloat", false)
            .put("timeout", 2).put("ticker", compact).put("tickerPic", COMPACT_PIC).put("param_island", island)
            .put("iconTextInfo", JSONObject().put("type", 1).put("title", title).put("content", content)
                .put("animIconInfo", JSONObject().put("type", 0).put("src", PIC)))
        if (actionable) v2.put("actions", JSONArray().put(JSONObject().put("type", 2).put("action", RETURN)
            .put("actionTitle", label).put("actionTitleColor", "#FFFFFF").put("actionTitleColorDark", "#FFFFFF")
            .put("actionBgColor", "#0D84FF").put("actionBgColorDark", "#0D84FF").put("clickWithCollapse", false)))
        return JSONObject().put("param_v2", v2).toString()
    }
}
