package me.hyperpods.bridge

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Structural guards complement the host replay tests: signed transport, native funnel and scoped restoration. */
class FastConnectBatteryChannelTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    private val publisher: String get() = read("src/main/java/me/hyperpods/bridge/protocol/FastConnectBattery.kt")
    private val feed: String get() = read("src/main/java/me/hyperpods/bridge/xposed/FastConnectBatteryFeed.kt")
    private val repair: String get() = read("src/main/java/me/hyperpods/bridge/xposed/NativeFastConnectRepair.kt")
    private val service: String get() = read("src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt")

    /** 宿主是蓝牙进程里的动态接收器：必须要求发送方持有本 App 的签名级权限。 */
    @Test
    fun theHostReceiverRequiresTheSenderPermission() {
        assertTrue(
            "FastConnectBatteryFeed 必须在两个分支都用 " +
                "registerReceiver(receiver, filter, FastConnectBattery.SENDER_PERMISSION, ...) 注册 —— " +
                "只用 RECEIVER_EXPORTED 等于让任意 0 权限 App 伪造电量",
            Regex("""registerReceiver\(\s*receiver,\s*filter,\s*FastConnectBattery\.SENDER_PERMISSION""")
                .containsMatchIn(feed),
        )
    }

    /** 原生漏斗负责展示；撤销时只恢复本模块仍持有的值。 */
    @Test
    fun theHostFeedsTheRomFunnelInsteadOfItsOwnBookkeeping() {
        assertTrue(
            "宿主必须调用 ROM 自己的 notifyAndSaveBattery（它负责写 -state、更新 headsetdata provider、" +
                "并在弹窗可见且已连接时回调弹窗客户端）",
            feed.contains("""FUNNEL = "notifyAndSaveBattery""""),
        )
        assertTrue("撤销时只恢复仍等于本模块最后写入的值",
            feed.contains("prefs.getString(key, null) == written"))
        assertTrue("恢复原生缓存后通知原生 provider", feed.contains("\"updateAirpodsState\""))
        assertTrue("接收必须核对原始会话授权", feed.contains("DeviceSupport.matches(intent, support)"))
    }

    /**
     * 回归守卫：`mDevice` 是 **BLEBatteryHelper** 的字段，`DeviceInfoRecord` 上没有它。
     *
     * 20261017-lidpopup6 真机上就是踩了这一脚：App 已经发出 `left=100 right=100 case=88`，
     * 宿主却在取地址时抛 `NoSuchFieldError: DeviceInfoRecord#mDevice`，整条注入在 `safely` 里被吞掉，
     * 弹窗依旧空白。记录里唯一该取的是 `mBLEBatteryHelper`。
     */
    @Test
    fun theDeviceIsReadFromTheBatteryHelperNotFromTheRecord() {
        assertTrue(
            "DeviceInfoRecord 上必须先取 mBLEBatteryHelper（唯一存在的字段）",
            feed.contains("""getObjectField(record, "mBLEBatteryHelper")"""),
        )
        assertTrue(
            "不得从 DeviceInfoRecord 上取 mDevice —— 这个字段在 BLEBatteryHelper 上",
            !feed.contains("""getObjectField(record, "mDevice")"""),
        )
        assertTrue(
            "地址必须解析自 battery helper 的 mDevice",
            feed.contains("""getObjectField(battery, "mDevice")"""),
        )
    }

    /**
     * 直推弹窗客户端时，必须由 ROM 自己的连接态把关（否则会把"正在连接"的弹窗画上电量行）。
     * 判据取**与弹窗状态复读同一组来源**：活的 HFP/A2DP 剖面，其次 ROM 的 `-connectState` 缓存。
     */
    @Test
    fun theSheetFeedOnlyRunsWhenTheRomItselfSaysConnected() {
        val anchor = feed.indexOf("private fun sheet(")
        assertTrue("找不到 sheet 直推", anchor > 0)
        val body = feed.substring(anchor, minOf(feed.length, anchor + 1600))
        assertTrue(
            "直推必须以 mIsShowFastConnectDialog 为条件（弹窗没显示就不该有电量行）",
            body.contains("""getBooleanField(helper, "mIsShowFastConnectDialog")"""),
        )
        assertTrue(
            "直推必须走 connected(...) 这个判据，而不是无条件推给弹窗",
            body.contains("if (!connected(helper, context, device, address)) return@safely"),
        )
        assertTrue(
            "连接判据必须先看活的 HFP/A2DP 剖面（与弹窗状态复读同一来源），再退回 -connectState",
            feed.contains("getHFPConnectState") && feed.contains("isA2dpAlreadyConnected") &&
                feed.contains("FastConnectStateSync.connectionState") &&
                feed.contains("connectState(context, address) == CONNECTED"),
        )
        assertTrue("连接态常量必须是 ROM 的 2", feed.contains("CONNECTED = 2"))
        assertTrue(
            "取 -connectState 时必须点名 ROM 那个 prefs 文件名",
            feed.contains("""PREFS = "AirpodsModel""""),
        )
    }

    /** 宿主重启（蓝牙开关）后通道必须还在：注册在 init、注销在 onDestroy。 */
    @Test
    fun theChannelFollowsTheFastConnectHostLifecycle() {
        assertTrue(
            "NativeFastConnectRepair 必须在 fast-connect init 之后注册电量接收器",
            repair.contains("registerBatteryReceiver(param.thisObject)"),
        )
        assertTrue(
            "NativeFastConnectRepair 必须在 onDestroy 注销电量接收器（否则宿主重启后泄漏/重复注册）",
            // 2026-10-21：注销不再依赖 service 弱引用（onDestroy 时可能已取不到）——
            // 注册时的 Context 存在附加字段里，所以 uninstall 只收 helper。
            repair.contains("FastConnectBatteryFeed.uninstall(helper)"),
        )
        assertTrue(
            "三个接收器必须各自注销：身份接收器不存在时不能跳过另外两个（早退会把后两个留在宿主里）",
            repair.contains("unregister(helper, RECEIVER, service)") &&
                repair.contains("unregister(helper, SCREEN_RECEIVER, service)"),
        )
    }

    /** 发送端：状态一变就发，且断连后重置去重，让新会话用同样的数字也能重发。 */
    @Test
    fun theAppPublishesOnEveryStateChangeAndForgetsOnDisconnect() {
        val dispatch = service.substringAfter("private fun dispatchState(")
            .substringBefore("private fun publishFastConnectBattery(")
        assertTrue("状态发布必须把同一份采样送到快连通道",
            dispatch.contains("publishFastConnectBattery(snapshot, force = false)"))
        val tick = service.substringAfter("private val chargingTick =")
            .substringBefore("private fun armChargingTick(")
        assertTrue("补推仍受已连接与亮屏门控",
            tick.contains("BatteryPushPolicy.shouldTick(backend.isConnected(), screenInteractive())"))
        assertTrue("宿主晚注册后仍能在补推 tick 收到同一份电量", tick.contains("publishFastConnectBattery(snapshot, force = false)"))
        assertTrue(
            "断连时必须 FastConnectBattery.forget()，否则新会话数值相同会被去重吃掉",
            service.contains("FastConnectBattery.forget()"),
        )
        assertTrue(
            // 2026-10-21：快连宿主不唯一（scope 里同时有 com.android.bluetooth 与
            // com.xiaomi.bluetooth）。定向广播发错包名时 sendBroadcast 不报错、publish 仍返回
            // SENT —— 电量永不显示而两侧日志都像成功。保留两个候选，只向当前系统宿主发送。
            "发送端必须保留两个 fast-connect 候选并核实当前系统身份",
            publisher.contains("""HOSTS = listOf(HOST, "com.android.bluetooth")""") &&
                publisher.contains("HOSTS.filter { me.hyperpods.bridge.SystemHostIdentity.uid(context, it) >= 0 }") &&
                publisher.contains("for (host in hosts) context.sendBroadcast("),
        )
        assertTrue(
            "没有可信接收方不能消耗去重状态",
            publisher.contains("if (hosts.isEmpty()) return BatteryPublishDecision.FAILED"),
        )
        assertTrue(
            "日志要带上发给了几个宿主，否则排障时看不出漏发",
            publisher.contains("hosts=\${hosts.size}"),
        )
    }

    @Test fun aNewSheetRequestsTheCurrentSessionWithoutStartingABackend() {
        assertTrue(repair.contains("FastConnectBatteryFeed.requestSnapshot(helper)"))
        assertTrue(feed.contains("FastConnectBattery.ACTION_REQUEST"))
        assertTrue(feed.contains("FastConnectBattery.SENDER_PERMISSION"))
        assertTrue(service.contains("filter.addAction(FastConnectBattery.ACTION_REQUEST)"))
        assertTrue(service.contains("publishFastConnectBattery(force = true)"))
        assertTrue(service.contains("supportFor(snapshot)"))
        assertTrue(publisher.contains("if (force || support != lastSupport || modelNumber != lastModelNumber || readingAtMs > lastReadingAtMs) null else lastSignature"))
    }
}
