package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.backend.FindRouteLease.Action

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.protocol.WearRouteState
import me.hyperpods.bridge.protocol.EarWearPolicy
import me.hyperpods.bridge.protocol.routing.WearRoutePolicy
import me.hyperpods.bridge.protocol.AudioReturnRouteCommand

/** Only automatic A2DP selection is gated. HFP, connection policies and manual pickers are untouched. */
internal object WearAudioRouting {
    private const val TAG = "HyperPods/WearRoute"
    private const val FIND_ROUTE_TTL_MS = 35_000L
    private val policy = WearRoutePolicy { android.os.SystemClock.elapsedRealtime() }
    private var installed = false
    @Volatile private var manager: Any? = null
    private var app = java.lang.ref.WeakReference<Context>(null)
    private var connection: ServiceConnection? = null
    private var bound = false
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val selectingOwnOutput = ThreadLocal<Boolean>()

    fun install(context: Context) {
        if (installed || context.packageName !in setOf("com.android.bluetooth", "com.google.android.bluetooth") ||
            android.app.Application.getProcessName().contains(":")) return
        installed = true
        DeviceSupport.install(context)
        DeviceSupport.onChanged {
            val target = policy.target
            val next = DeviceSupport.activeAddress()
            val retain = target.isNotEmpty() && (next == null || next == target) &&
                SystemEnhancementGate.enabled() &&
                DeviceSupport.isSupported(target) && targetStillConnected(target)
            policy.controlChanged(retain)
            trace("control_changed", "retain=$retain sameTarget=${next == target} epoch=${policy.selectionEpoch}")
        }
        app = java.lang.ref.WeakReference(context.applicationContext)
        val stored = context.getSharedPreferences("hyperpods_wear_route", Context.MODE_PRIVATE)
        // After a Bluetooth restart an old 'worn' observation must not authorize selection.
        policy.update(stored.getString("target", "").orEmpty(), stored.getBoolean("enabled", true), false, false)
        try {
            val cls = XposedHelpers.findClass("com.android.bluetooth.btservice.ActiveDeviceManager", context.classLoader)
            XposedBridge.hookAllConstructors(cls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    manager = param.thisObject
                }
            })
            val methods = cls.declaredMethods.filter {
                it.name == "setA2dpActiveDevice" && it.returnType == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes.firstOrNull() == BluetoothDevice::class.java
            }
            check(methods.isNotEmpty()) { "automatic A2DP selector missing" }
            for (method in methods) XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        manager = param.thisObject
                        val device = param.args[0] as? BluetoothDevice ?: return
                        if (!DeviceSupport.isActive(device.address) || !policy.blockAutomatic(device.address.uppercase())) return
                        trace("automatic_deferred", "epoch=${policy.selectionEpoch}")
                        Log.i(TAG, "automatic media selection deferred: not stably worn build=${FeatureUiInjector.BUILD_MARK}")
                        param.result = false // Do not tell the framework it selected a device when it did not.
                    }.onFailure { Log.w(TAG, "setA2dpActiveDevice hook failed", it) }
                }
            })
            // This ROM's explicit output selector calls A2dpService directly, unlike automatic
            // setA2dpActiveDevice. Record the user's choice without suppressing or replaying it.
            XposedBridge.hookAllMethods(cls, "setActiveDevice", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        manager = param.thisObject
                        selectedManually((param.args.firstOrNull() as? BluetoothDevice)?.address?.uppercase())
                    }.onFailure { Log.w(TAG, "setActiveDevice hook failed", it) }
                }
            })
            val binderClass = XposedHelpers.findClassIfExists("com.android.bluetooth.a2dp.A2dpServiceBinder", context.classLoader)
                ?: XposedHelpers.findClassIfExists("com.android.bluetooth.a2dp.A2dpService\$BluetoothA2dpBinder", context.classLoader)
            if (binderClass != null) XposedBridge.hookAllMethods(binderClass, "setActiveDevice", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!param.hasThrowable() && param.result == true) selectedManually(
                            (param.args.firstOrNull() as? BluetoothDevice)?.address?.uppercase())
                    }.onFailure { Log.w(TAG, "binder setActiveDevice hook failed", it) }
                }
            })
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent?) {
                    if (intent?.action != WearRouteState.ACTION) return
                    val target = intent.getStringExtra("address")?.uppercase() ?: return
                    val support = DeviceSupport.lease(target) ?: return
                    if (!DeviceSupport.matches(intent, support)) return
                    if (intent.hasExtra(WearRouteState.FIND_ROUTE)) {
                        val id = intent.getStringExtra(WearRouteState.FIND_ID) ?: return
                        val deadline = android.os.SystemClock.elapsedRealtime() + FIND_ROUTE_TTL_MS
                        when (intent.getStringExtra(WearRouteState.FIND_ROUTE)) {
                            Action.ACQUIRE.name -> {
                                if (!policy.beginFindRoute(target, id, deadline)) return
                                trace("find_route_begin", "session=${support.session} epoch=${policy.selectionEpoch}")
                                selectDeferred(target, explicit = true, findId = id)
                            }
                            Action.RENEW.name -> if (!policy.renewFindRoute(target, id, deadline)) return
                            Action.RELEASE.name -> {
                                if (policy.endFindRoute(target, id)) releaseUnwornOutput(target)
                                return
                            }
                            else -> return
                        }
                        main.postDelayed({
                            if (DeviceSupport.isCurrent(support) && policy.endFindRoute(target, id, expiredOnly = true)) {
                                releaseUnwornOutput(target)
                            }
                        }, FIND_ROUTE_TTL_MS + 100L)
                        return
                    }
                    val enabled = intent.getBooleanExtra("enabled", true)
                    val ready = policy.update(target, enabled, intent.getBooleanExtra("worn", false),
                        intent.getBooleanExtra("peer", false), intent.getBooleanExtra("inCase", false),
                        intent.getBooleanExtra("bothOut", false), intent.getBooleanExtra(WearRouteState.HEADSET_CALL, false))
                    if (stored.getString("target", null) != target ||
                        !stored.contains("enabled") || stored.getBoolean("enabled", !enabled) != enabled) {
                        stored.edit().putString("target", target).putBoolean("enabled", enabled).apply()
                    }
                    val select = intent.getBooleanExtra(WearRouteState.SELECT, false)
                    if (select) selectedManually(target)
                    trace("wear_received", "session=${support.session} enabled=$enabled " +
                        "worn=${intent.getBooleanExtra("worn", false)} peer=${intent.getBooleanExtra("peer", false)} " +
                        "bothOut=${intent.getBooleanExtra("bothOut", false)} ready=$ready select=$select epoch=${policy.selectionEpoch}")
                    if (policy.shouldReleaseToPhone(target)) {
                        releaseUnwornOutput(target)
                    } else if (ready || select) selectDeferred(target, explicit = select)
                }
            }
            ContextCompat.registerReceiver(context, receiver, IntentFilter(WearRouteState.ACTION),
                ModuleContract.A2DP_CONTROL_PERMISSION, null, ContextCompat.RECEIVER_EXPORTED)
            context.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent?) {
                    @Suppress("DEPRECATION")
                    val device = intent?.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                    if (intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED ||
                        (intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED &&
                            intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_DISCONNECTED)) {
                        policy.disconnected(device.address.uppercase())
                        trace("physical_disconnected", "target=${policy.target.equals(device.address, true)} epoch=${policy.selectionEpoch}")
                    } else if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED) bindControl()
                }
            }, IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            })
            Log.i(TAG, "automatic A2DP guard installed (${methods.size} selectors) build=${FeatureUiInjector.BUILD_MARK}")
            trace("installed", "ready=true selectors=${methods.size}")
            bindControl()
        } catch (failure: Throwable) {
            Log.e(TAG, "wear route installation failed", failure)
        }
    }

    private fun trace(stage: String, detail: String) {
        app.get()?.let { me.hyperpods.bridge.diagnostics.WearRouteTrace.record(it, stage, detail) }
    }

    /** Read the manager's actual profile list; a remembered identity is not a live link. */
    private fun targetStillConnected(address: String): Boolean = runCatching {
        val owner = manager ?: return false
        val devices = XposedHelpers.getObjectField(owner, "mA2dpConnectedDevices") as? Collection<*>
            ?: return false
        val lock = runCatching { XposedHelpers.getObjectField(owner, "mLock") }.getOrNull() ?: owner
        val snapshot = synchronized(lock) {
            repeat(2) {
                try {
                    return@synchronized devices.toList()
                } catch (_: java.util.ConcurrentModificationException) {
                }
            }
            devices.toList()
        }
        snapshot.any { (it as? BluetoothDevice)?.address.equals(address, true) }
    }.getOrDefault(false)

    private fun callIdle(context: Context): Boolean =
        me.hyperpods.bridge.utils.CommunicationAudio.active(
            context.getSystemService(android.media.AudioManager::class.java)) == false

    private fun releaseUnwornOutput(address: String) {
        val support = DeviceSupport.lease(address) ?: return
        val owner = manager ?: return
        val handler = runCatching { XposedHelpers.getObjectField(owner, "mHandler") as Handler }.getOrNull() ?: return
        val epoch = policy.selectionEpoch
        trace("release_queued", "session=${support.session} epoch=$epoch")
        // Keep a margin after the shared ear-pause window before exposing phone output.
        handler.postDelayed({
            if (!DeviceSupport.isCurrent(support) || policy.selectionEpoch != epoch || !policy.shouldReleaseToPhone(address)) {
                trace("release_cancelled", "session=${support.session} epoch=$epoch reason=state_changed")
                return@postDelayed
            }
            if (app.get()?.let(::callIdle) != true) {
                trace("release_cancelled", "session=${support.session} epoch=$epoch reason=call")
                return@postDelayed
            }
            try {
                // Clear media output only if it is still our headset; never clear another device.
                val active = XposedHelpers.getObjectField(owner, "mA2dpActiveDevice") as? BluetoothDevice
                if (active?.address?.uppercase() != address) {
                    trace("release_cancelled", "session=${support.session} epoch=$epoch reason=other_output")
                    return@postDelayed
                }
                val method = owner.javaClass.declaredMethods.filter { it.name == "setA2dpActiveDevice" }
                    .minByOrNull { it.parameterCount } ?: return@postDelayed
                method.isAccessible = true
                val args = arrayOfNulls<Any>(method.parameterCount)
                for (i in 1 until args.size) args[i] = false
                if (method.invoke(owner, *args) == true) {
                    trace("release_executed", "session=${support.session} epoch=$epoch")
                    Log.i(TAG, "media output released: both buds confirmed out build=${FeatureUiInjector.BUILD_MARK}")
                } else Log.w(TAG, "unworn media release refused by stack")
            } catch (failure: Throwable) { Log.w(TAG, "unworn media release failed", failure) }
        }, EarWearPolicy.OUTPUT_RELEASE_DELAY_MS)
    }

    /** Return selection shares the profile request's cancellation and deadline, including its queued handler. */
    fun selectForReturn(context: Context, command: AudioReturnRouteCommand) {
        // Admission, temporary override and queueing share cancellation's lock.
        AudioReturnRouteGate.execute(context, command) {
            val address = command.request.address
            if (policy.beginReturn(returnKey(command), address, command.enabled, command.worn,
                    command.inCase, command.bothOut, command.request.deadline))
                selectDeferred(address, explicit = true, returnRoute = command)
        }
    }

    private fun returnKey(command: AudioReturnRouteCommand) = command.publisher to command.request
    fun returnIntentCurrent(command: AudioReturnRouteCommand) = policy.permitsReturn(returnKey(command))
    fun cancelReturn(command: AudioReturnRouteCommand? = null) =
        policy.cancelReturn(command?.let(::returnKey))

    private fun selectedManually(address: String?) {
        if (selectingOwnOutput.get() == true) return
        // This can run on a Binder thread; recording the boundary never waits for the route gate.
        AudioReturnRouteGate.noteUserSelection()
        PeerMediaSessionBridge.noteOutputSelection()
        policy.selectedManually(address)
        trace("manual_output", "target=${address == policy.target} phone=${address == null} epoch=${policy.selectionEpoch}")
    }

    private fun selectDeferred(address: String, explicit: Boolean, returnRoute: AudioReturnRouteCommand? = null,
        findId: String? = null) {
        val support = DeviceSupport.lease(address) ?: return
        val owner = manager ?: return
        val handler = runCatching { XposedHelpers.getObjectField(owner, "mHandler") as Handler }.getOrNull() ?: return
        val epoch = policy.selectionEpoch
        trace("select_queued", "session=${support.session} epoch=$epoch explicit=$explicit")
        handler.post {
            // Recheck after queueing: a late removal, handoff or picker decision wins.
            if (!DeviceSupport.isCurrent(support) || policy.target != address || policy.selectionEpoch != epoch ||
                (!explicit && !policy.canSelectDeferred(address))) {
                trace("select_cancelled", "session=${support.session} epoch=$epoch reason=state_changed")
                return@post
            }
            val context = app.get() ?: return@post
            if (!callIdle(context)) {
                trace("select_cancelled", "session=${support.session} epoch=$epoch reason=call")
                return@post
            }
            if (returnRoute?.let { !AudioReturnRouteGate.current(context, it) } == true) return@post
            try {
                val device = context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
                    ?.getRemoteDevice(address) ?: return@post
                // The observed ROM has (device, stopAudio); older AOSP uses (device).
                val method = owner.javaClass.declaredMethods.filter { it.name == "setA2dpActiveDevice" }
                    .minByOrNull { it.parameterCount } ?: return@post
                method.isAccessible = true
                val args = arrayOfNulls<Any>(method.parameterCount)
                args[0] = device
                for (i in 1 until args.size) args[i] = false
                var selected = false
                val select = {
                    val previous = selectingOwnOutput.get()
                    selectingOwnOutput.set(true)
                    try { selected = method.invoke(owner, *args) == true }
                    finally {
                        if (previous == null) selectingOwnOutput.remove() else selectingOwnOutput.set(previous)
                    }
                }
                if (findId != null && !policy.findSelectionCurrent(address, findId)) return@post
                if (returnRoute == null) select()
                else if (!AudioReturnRouteGate.execute(context, returnRoute, select)) return@post
                if (selected) {
                    policy.activated(epoch, explicit)
                    trace("select_executed", "session=${support.session} epoch=$epoch explicit=$explicit")
                    Log.i(TAG, "media output selected (${if (explicit) "explicit" else "stable wear"})")
                } else Log.w(TAG, "media output selection refused by stack")
            } catch (failure: Throwable) { Log.w(TAG, "deferred media selection failed", failure) }
        }
    }

    /** Existing trusted Binder contract: Bluetooth UID 1002 activates the lazy backend. */
    private fun bindControl() {
        val context = app.get() ?: return
        if (bound) return
        val listener = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                Thread({
                    runCatching { IAirPodsControl.Stub.asInterface(binder)?.isServiceReady }
                        .onFailure { Log.w(TAG, "control activation failed", it) }
                }, "HyperPods-wear-activate").start()
            }
            override fun onServiceDisconnected(name: ComponentName?) { /* OS retains and reconnects binding. */ }
            override fun onBindingDied(name: ComponentName?) {
                runCatching { context.unbindService(this) }
                bound = false
                main.postDelayed({ bindControl() }, 1500L)
            }
            override fun onNullBinding(name: ComponentName?) {
                runCatching { context.unbindService(this) }
                bound = false
            }
        }
        connection = listener
        bound = runCatching { context.bindService(Intent().setComponent(ComponentName(
            ModuleContract.APPLICATION_ID, "me.hyperpods.bridge.service.AirPodsControlService")),
            listener, Context.BIND_AUTO_CREATE) }.getOrElse {
            Log.w(TAG, "control binding refused", it); false
        }
    }
}
