package me.hyperpods.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 20261022-secbatt1/2：把「设备电量」链接进手机管家（用户要求接原生小组件）。
 *
 * 这条链 2026 年因「手机管家卡顿」被整体回退过（OI-K70），现在**只接 Cursor 改写**：
 * 查询时才跑、无高频写盘；Metadata 反射写仍不接入。
 *
 * secbatt1 的教训（本测试的存在理由）：那次"接好了"其实没接上 ——
 * 发送方 action 与接收侧 action 不是同一个字符串，而且接收器从来没在手机管家进程
 * 注册过。广播进真空，小组件永远没有 AirPods，发送侧日志却写着 published。
 * 所以这里不只断言"代码里有这些名字"，还钉住**两侧共用同一份契约**。
 */
class SecurityCenterWiringTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String = File(module(), "src/main/" + rel).readText()

    /** 手机管家必须在作用域里，否则 hook 永远不会装。 */
    @Test
    fun securityCenterIsInScope() {
        val scope = src("resources/META-INF/xposed/scope.list")
        assertTrue("scope.list 里要有手机管家", scope.contains("com.miui.securitycenter"))
        val arrays = src("res/values/arrays.xml")
        assertTrue("arrays.xml 的 xposed_scope 也要有手机管家", arrays.contains("com.miui.securitycenter"))
        assertTrue(
            "arrays.xml 不能再写「已移除 securitycenter」—— 那是 secbatt1 之前的状态",
            !arrays.contains("已移除 securitycenter")
        )
    }

    /** 两份作用域清单必须一致：只改一份 = 用户按文档勾选时行为不一致。 */
    @Test
    fun scopeListAndResourceArrayAgree() {
        val fromList = src("resources/META-INF/xposed/scope.list")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toSet()
        val fromArray = Regex("<item>([^<]+)</item>")
            .findAll(src("res/values/arrays.xml"))
            .map { it.groupValues[1].trim() }
            .toSet()
        assertEquals("scope.list 与 arrays.xml 的作用域集合必须相同", fromList, fromArray)
    }

    /** 入口要真的装 hook（且包 try，别带崩手机管家）。 */
    @Test
    fun theEntryInstallsTheHook() {
        val entry = src("java/me/hyperpods/bridge/xposed/HyperPodsModule.kt")
        assertTrue(entry.contains("com.miui.securitycenter"))
        assertTrue(entry.contains("SecurityCenterBatteryHook.installWithClassLoader("))
        assertTrue("装 hook 必须兜异常", entry.contains("security center battery hook failed"))
    }

    /** 电量要能跨进程送过去：publish 与 clear 都要被调用。 */
    @Test
    fun theBatteryIsPublishedAcrossProcesses() {
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        assertTrue("电量更新时要推", session.contains("SecurityCenterBatteryFeed.publish("))
        assertTrue("断连时要清", session.contains("SecurityCenterBatteryFeed.clear("))
        // 2026-10-22 审查 H1（真缺陷，且此前从未发出过）：clear 的地址曾经取自
        // connectedDeviceAddress，而那个 getter 在 connected=false 时恒返回空串 ——
        // 调用点恰好在 connected=false 之后，于是 clear() 每次都在第一行 return，
        // 「断连清槽位」从代码层面永远发不出去（小组件要等 10 分钟 TTL 才消失）。
        assertFalse("clear 不许再读 connectedDeviceAddress（那时它恒为空）",
            session.contains("SecurityCenterBatteryFeed.clear(appContext, connectedDeviceAddress)"))
        assertTrue("必须保留最后发布的地址，控制待命后也能在真实断连时清理", session.contains("batteryFeedAddress"))
        val close = session.substringAfter("private fun closeSocket(").substringBefore("private fun notifyState()")
        assertFalse("控制通道待命不等于系统断连", close.contains("SecurityCenterBatteryFeed.clear("))
        val service = src("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        assertTrue(
            "亮屏补推也要再发给手机管家，否则接收器晚注册时那包广播会丢",
            service.contains("SecurityCenterBatteryFeed.publish(")
        )
        val feed = src("java/me/hyperpods/bridge/protocol/SecurityCenterBatteryFeed.kt")
        assertTrue("要发到手机管家", feed.contains("com.miui.securitycenter"))
        // 2026-10-22 审查 H4：蓝牙宿主**不唯一**（AOSP 栈 + 小米插件）。原来只发 com.android.bluetooth，
        // 定向广播发错包名时 sendBroadcast 不报错 —— 表现是「日志像成功、那个槽永远不动」。
        for (host in listOf("com.android.bluetooth", "com.xiaomi.bluetooth", "com.google.android.bluetooth")) {
            assertTrue("也要发给蓝牙进程（小组件真正读 getBatteryLevel 的地方）：$host", feed.contains(host))
        }
        assertTrue("action 必须来自契约", feed.contains("Intent(BatteryFeedContract.ACTION)"))
        assertFalse(
            "不要要求接收方持有签名权限：手机管家不是我们的签名，广播会被丢掉",
            feed.contains("sendBroadcast(intent, BatteryFeedContract.PERMISSION)")
        )
    }

    /**
     * 宿主侧自愈（`20261116-widgetfeed2`）：丢包/冷启动/开闸晚到，都不能让桌面一直空着。
     */
    @Test
    fun theHostRepairsItsOwnStaleFeed() {
        val hook = src("java/me/hyperpods/bridge/xposed/SecurityCenterBatteryHook.kt")
        assertTrue("快路径没有新鲜读数要请 App 补发", hook.contains("requestFreshStateIfStale(providerCtx)"))
        assertTrue("慢路径同样要补", hook.contains("requestFreshStateIfStale(ctx)"))
        assertTrue("补发必须限流", hook.contains("FRESH_REQUEST_THROTTLE_MS"))
        assertTrue("增强闸门开闸要重绘", hook.contains("SystemEnhancementGate.onChanged { onGateChanged() }"))
        assertTrue("开闸后有读数就直接重发槽位",
            hook.contains("publishLayout(ctx, displayedSlots(report), force = true)"))
        assertTrue("只读展示要认读数租约（接收与当前展示双重校验）",
            hook.contains("DeviceSupport.acceptDisplayFeed(") &&
                hook.contains("DeviceSupport.isCurrentDisplay("))
    }

    /**
     * 两侧必须共用同一份契约：本批的 action 字面量全仓只许出现一次（在 BatteryFeedContract 里）。
     * 上一版一边 …BATTERY_METADATA、一边 …BT_BATTERY_META，广播永远到不了 —— 这条是那次的洞。
     */
    @Test
    fun senderAndReceiverShareOneContract() {
        val contract = src("java/me/hyperpods/bridge/protocol/BatteryFeedContract.kt")
        val literal = "\"me.hyperpods.bridge.action.SECURITY_CENTER_BATTERY\""
        assertTrue("契约里要有本批的 action 字面量", contract.contains(literal))

        val root = File(module(), "src/main/java/me/hyperpods/bridge")
        val occurrences = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            if (f.readText().contains(literal)) occurrences += f.name
        }
        assertEquals("action 字面量只许在 BatteryFeedContract 里出现，别处必须引用常量：$occurrences",
            listOf("BatteryFeedContract.kt"), occurrences)

        val feed = src("java/me/hyperpods/bridge/protocol/SecurityCenterBatteryFeed.kt")
        val hook = src("java/me/hyperpods/bridge/xposed/SecurityCenterBatteryHook.kt")
        assertTrue("发送侧要引用契约", feed.contains("BatteryFeedContract."))
        assertTrue("发送侧不许自己拼 action 字符串", !feed.contains("me.hyperpods.bridge.action."))
        assertTrue("接收侧要引用契约", hook.contains("BatteryFeedContract."))
        assertTrue("接收侧不许自己拼 action 字符串", !hook.contains("me.hyperpods.bridge.action."))
    }

    /** 手机管家进程里必须真的有接收器（不止"有代码"）：注册 + 缓存 + 触发重查。 */
    @Test
    fun theHookRegistersAReceiverInSecurityCenterProcess() {
        val hook = src("java/me/hyperpods/bridge/xposed/SecurityCenterBatteryHook.kt")
        assertTrue("要注册接收器", hook.contains("registerReceiver("))
        assertTrue("必须是导出接收器（发送方是 App 进程）", hook.contains("Context.RECEIVER_EXPORTED"))
        assertTrue("用签名级权限做闸门", hook.contains("BatteryFeedContract.PERMISSION"))
        assertTrue("只注册一次/失败可重试", hook.contains("receiverInstalled"))
        assertTrue("缓存要有有效期，别把十分钟前的电量当当前值", hook.contains("FEED_TTL_MS"))
        assertTrue("收到更新要触发 MAML 重查", hook.contains("notifyChange"))
        assertTrue("重查用的 URI 来自契约", hook.contains("BatteryFeedContract.WIDGET_URI"))
    }

    /**
     * 补丁重建桌面后，App 可以要求手机管家**立刻**重发「槽位归属」。
     *
     * 2026-10-22 真机：补丁完成 ~25 秒后槽位广播才到，期间第 2 格画成官方手柄图标。
     * 这条通路必须有，否则只能靠 5 秒节流 + 下一次查询，用户会看到一段错图标。
     */
    @Test
    fun theAppCanAskForAnImmediateLayoutResend() {
        val hook = src("java/me/hyperpods/bridge/xposed/SecurityCenterBatteryHook.kt")
        val patcher = src("java/me/hyperpods/bridge/service/OfficialWidgetPatcher.kt")
        assertTrue("接收器要听请求", hook.contains("WidgetLayoutContract.ACTION_REQUEST"))
        assertTrue("请求要能绕过节流", hook.contains("force = true"))
        assertTrue("用最近一次算出的槽位回发", hook.contains("lastSlots"))
        assertTrue("过期归属不许重发（会让桌面画已经摘下的耳机）", hook.contains("layout resend skipped"))
        assertTrue("App 侧要发这条请求", patcher.contains("WidgetLayoutContract.ACTION_REQUEST"))
        assertTrue("目标包来自契约", patcher.contains("WidgetLayoutContract.REQUEST_TARGET"))
        assertTrue("一次不够：桌面重启时机不确定", patcher.contains("nudgeLayout"))
    }

    /**
     * 官方 MAML 的槽位规则（20261022-splitlr1 起：左右耳分开）。
     *
     * 仅借用空手柄/穿戴槽；判据与实际 Cursor 共用 `OfficialHeadsetSlotLayout`。
     */
    @Test
    fun theOfficialWidgetUsesTheSplitSlotLayout() {
        val hook = src("java/me/hyperpods/bridge/xposed/SecurityCenterBatteryHook.kt")
        assertTrue("分槽规则走纯函数", hook.contains("OfficialHeadsetSlotLayout.resolve("))
        // 2026-10-22 审查 H3/H13：原来这条断言查的是 `OfficialHeadsetLevel` 出现 —— 它命中的是
        // import 行与一个死函数，而 Cursor 实际写的是 slots.headset（左耳优先）。
        // 刷新判据（notifyChange）与显示值必须同源，否则右耳更低时左耳的变化永远不刷新。
        // R34：电量未变但另一副原生耳机接手/离开时，也必须重新查询归属。
        assertTrue("刷新判据要覆盖整组输出与原生耳机归属",
            hook.contains("if (prevSlots != nextSlots || prevNativeSlotYielded != nativeSlotYielded) notifyWidget(ctx)"))
        assertTrue("刷新解析要使用真实周边数据", hook.contains("cached?.wearable, cached?.wearableType ?: -1, cached?.gamepad ?: -1"))
        assertFalse("不许再拿「两耳较低那只」当刷新判据",
            hook.contains("OfficialHeadsetLevel.percent(left, right)"))
        val bt = src("java/me/hyperpods/bridge/xposed/HyperPodsModule.kt")
        assertTrue("蓝牙进程要装官方电量钩子", bt.contains("OfficialWidgetBattery.installWithClassLoader("))
        val widget = src("java/me/hyperpods/bridge/xposed/OfficialWidgetBattery.kt")
        assertTrue(widget.contains("AdapterServiceBinder"))
        assertTrue(widget.contains("getBatteryLevel"))
        assertTrue("有缓存时跳过会 connectGatt 的原查询", hook.contains("PERIPHERAL_TTL_MS"))
        // 2026-10-22 审查 H2：App 补丁桌面后催的重发用的就是 lastSlots，它必须带有效期，
        // 否则耳机摘下之后桌面还会被要求继续画「右耳 / 充电盒」。
        assertTrue("重发的槽位归属必须有有效期", hook.contains("lastSlotsAtMs"))
        assertTrue("清槽位时要把归属一起作废", hook.contains("lastSlots = null"))
        assertFalse(
            "不许再把右耳写进手柄槽",
            hook.contains("setCol(cols, row, COL_GAMEPAD")
        )
        assertFalse(
            "不许再把充电仓类型写成穿戴类型",
            hook.contains("TYPE_CASE")
        )
    }

    /**
     * 20261022-entryfix1 的后续：唯一入口（`java_init.list` → HyperPodsModule）必须
     * 两个电量钩子都接上，否则等于没接。经典入口 XposedEntry 已于 2026-11-22 移除。
     *
     * 历史教训不变：上一版曾把这两个钩子只挂在一条不跑的入口上，
     * 真机日志留下 `process ready hook=not-run`，小组件当然一直是空的。
     */
    @Test
    fun theModuleEntryWiresTheBatteryHooks() {
        val modern = src("java/me/hyperpods/bridge/xposed/HyperPodsModule.kt")

        assertTrue("入口要装手机管家钩子", modern.contains("SecurityCenterBatteryHook.installWithClassLoader("))
        assertTrue("入口要装蓝牙电量钩子", modern.contains("OfficialWidgetBattery.installWithClassLoader("))
        assertTrue(
            "蓝牙电量钩子要支持 classLoader 入口",
            src("java/me/hyperpods/bridge/xposed/OfficialWidgetBattery.kt")
                .contains("fun installWithClassLoader(")
        )
        assertTrue("入口装钩子必须兜异常", modern.contains("official widget battery failed"))
    }

    /** 仍然不许把 Metadata 反射写接回运行路径（那是当年卡顿的嫌疑源）。 */
    @Test
    fun theMetadataWritePathStaysOut() {
        val entry = src("java/me/hyperpods/bridge/xposed/HyperPodsModule.kt")
        assertTrue("不许接 BatteryMetadataBridge.install", !entry.contains("BatteryMetadataBridge.install("))
        val hook = src("java/me/hyperpods/bridge/xposed/SecurityCenterBatteryHook.kt")
        assertTrue("hook 里不许写 system metadata", !hook.contains("setMetadata("))
        assertTrue("hook 里不许碰 AdapterService", !hook.contains("AdapterService"))
        assertTrue("hook 里不许调 applyAll（那条写路径在 BatteryMetadataBridge）", !hook.contains("applyAll("))
    }
}
