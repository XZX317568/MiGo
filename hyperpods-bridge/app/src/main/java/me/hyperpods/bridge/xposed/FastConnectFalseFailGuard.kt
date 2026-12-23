package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothDevice
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers

/**
 * 拦住"已经被后续链路推翻"的那一次「连接失败」。
 *
 * 现场（2026-11-11 19:45，`dumpsys bluetooth_manager`）：耳机在 ACL 建好 2.1 秒后用
 * `0x14 REMOTE_DEVICE_TERMINATED_CONNECTION_LOW_RESOURCES` 自己放手，蓝牙栈 2ms 后重新发起，
 * 2.4 秒后 A2DP/HFP 就绪。而 ROM 的快连控制器在 HFP 跳 DISCONNECTED 时就排了一条
 * `what=4` 的消息，到点后**不检查此刻是否已连上**，直接
 * `modifyView(view, STATE_FAIL=4, …)` 把 `fast_connect_connection_fail` 画上界面。
 *
 * 这里只做一件事：在 `modifyView` 真的把失败画上去之前，用 [LinkDropEvidence] 里的
 * 可证事实问一句"这次失败还算数吗"。不算数就跳过这一次绘制，其它状态照常交给 ROM。
 * 不伪造连接、不改 ROM 的成功/失败计时器、不动电量通道。
 */
internal object FastConnectFalseFailGuard {
    private const val TAG = "HyperPods/FalseFail"
    private const val OWNER = "HyperPods/FalseFailGuard"

    /** ROM 的 `modifyView` 用这个值表示"连接失败"。 */
    const val STATE_FAIL = 4

    internal const val CONTROLLER =
        "com.android.bluetooth.ble.app.fastconnect.airpods.MiuiAirPodsFastConnectController"

    fun install(type: Class<*>) {
        if (type.name != CONTROLLER) return
        val method = type.declaredMethods.firstOrNull {
            it.name == "modifyView" && it.parameterTypes.size == 4 &&
                it.parameterTypes[0] == android.view.View::class.java &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                it.parameterTypes[2] == Int::class.javaPrimitiveType &&
                it.parameterTypes[3] == String::class.java
        } ?: run {
            Log.w(TAG, "modifyView unavailable on ${type.simpleName}")
            return
        }
        HookRegistration.hookMethod(OWNER, method, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) = NativeFastConnectRepair.safely {
                val state = param.args[1] as? Int ?: return@safely
                if (state != STATE_FAIL) return@safely
                val controller = param.thisObject ?: return@safely
                val address = currentAddress(controller) ?: return@safely
                if (!DeviceSupport.enhancedOwns(address)) return@safely
                val hostContext = hostContext(param.args[0] as? android.view.View)
                // 连接状态以本进程能问到的事实为准：ACL 记录可能还没到这个点
                // （注册晚于那次断开），此时按当前 profile 状态判，取不到就交给 ROM。
                val connectedNow = readProfileState(hostContext)
                if (!LinkDropEvidence.staleFailure(address, connectedNow)) return@safely
                // 这次失败已经被 0x14→重连→就绪 推翻：不让它画到用户眼前。
                param.result = null
                hostContext?.let {
                    NativeLidTrace.record(it, "false_fail_skipped")
                }
                Log.i(TAG, "stale connect-failure skipped for …${address.takeLast(5)}")
            }
        })
        // ACL 事实必须和 ROM 面板同进程（跨进程内存不共享），因此在这里注册。
        runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as? android.content.Context
            if (app != null) LinkDropEvidence.install(app) else Log.w(TAG, "host application unavailable")
        }.onFailure { Log.w(TAG, "acl fact recorder failed: " + it.javaClass.simpleName) }
        Log.i(TAG, "false-fail guard installed build=${FeatureUiInjector.BUILD_MARK}")
    }

    /** 控制器持有当前 AirPodsInfo，地址就在里面。 */
    private fun currentAddress(controller: Any): String? = runCatching {
        val info = XposedHelpers.getObjectField(controller, "mAirPodsInfo") ?: return@runCatching null
        DeviceSupport.target(info)
    }.getOrNull()

    /** 面板此刻显示的设备（用于判断归属）。 */
    internal fun isTarget(device: BluetoothDevice?): Boolean =
        device != null && DeviceSupport.enhancedOwns(device)

    /** Controller 不持有 mFastConnectService（那是 Helper 的字段），优先从 View / Application 取 Context。 */
    private fun hostContext(view: android.view.View?): android.content.Context? =
        view?.context?.applicationContext ?: view?.context ?: runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as? android.content.Context
        }.getOrNull()

    /**
     * Profile 连接状态只在蓝牙宿主里读得到；该进程持有 BLUETOOTH_PRIVILEGED，
     * 权限由宿主保证。lint 看不到这一点，故显式标注；取不到一律返回 null，
     * 交由调用方按"证据不足"处理，绝不臆断。
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun readProfileState(ctx: android.content.Context?): Boolean? = runCatching {
        val adapter = ctx?.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
        if (adapter == null) null else
            adapter.getProfileConnectionState(android.bluetooth.BluetoothProfile.A2DP) ==
                android.bluetooth.BluetoothAdapter.STATE_CONNECTED ||
            adapter.getProfileConnectionState(android.bluetooth.BluetoothProfile.HEADSET) ==
                android.bluetooth.BluetoothAdapter.STATE_CONNECTED
    }.getOrNull()
}
