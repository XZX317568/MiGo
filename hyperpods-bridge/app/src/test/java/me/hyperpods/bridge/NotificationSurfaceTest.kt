package me.hyperpods.bridge

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 前台通知（B1a / D-18）。前台服务被 Android 强制要求有一条通知，但它现在只负责说「我在跑」：
 * 固定标题 + 固定正文，没有电量、模式名、按钮，也没有展开面。
 *
 * 这组断言守两件事，缺一不可：
 *  ① 它有固定的标题/正文，并且保留「常驻、静默、点开回 App」——少了 setOngoing，通知就能被划掉，
 *    M07 的可见证据跟着消失；少了 setContentIntent，用户就没有从通知回 App 的路。
 *  ② 电量、模式名、按钮**不许再回到通知里**。旧断言（必须有重连按钮 / 必须有模式快捷动作）是
 *    D-16 之前的钉，按 pm 裁决作废；作废的同时必须补上新网，否则以后谁把电量塞回来都不会红。
 */
class NotificationSurfaceTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    private val service: String get() = read("src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt")
    /** 状态文案规则仍在这个纯策略里（通知不再用它，App 侧与跨面一致性测试还在用）。 */
    private val presentation: String
        get() = read("src/main/java/me/hyperpods/bridge/service/NotificationPresentation.kt")
    private val renderer: String get() = read("src/main/java/me/hyperpods/bridge/service/NotificationCardRenderer.kt")
    private val card: String get() = read("src/main/java/me/hyperpods/bridge/service/NotificationCardState.kt")
    private val activity: String get() = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
    private val manifest: String get() = read("src/main/AndroidManifest.xml")
    private val strings: String get() = read("src/main/res/values/strings.xml")
    private val stringsEn: String get() = read("src/main/res/values-en/strings.xml")

    /** 通知上真正会上屏的那两句话，中英各取一份（资源被改名时这里取到空串，由断言报出来）。 */
    private fun notificationCopy(): List<String> {
        fun value(xml: String, name: String) = xml.substringAfter("<string name=\"$name\">")
            .substringBefore("</string>").removePrefix("<![CDATA[").removeSuffix("]]>")
        return listOf(
            value(strings, "notification_title"), value(strings, "notification_text"),
            value(stringsEn, "notification_title"), value(stringsEn, "notification_text")
        )
    }

    @Test
    fun theNotificationIsOnlyAFixedRunningNotice() {
        assertTrue("标题必须是固定资源", renderer.contains("setContentTitle(context.getString(R.string.notification_title))"))
        assertTrue("正文必须是固定资源", renderer.contains("setContentText(context.getString(R.string.notification_text))"))
        // 旧实现这两处分别是 title(card)（设备名）与 status(card, true)（左右电量/模式），
        // 正是 R-01 验收② 会红的地方，必须绕开。
        assertFalse("设备名不许再进标题", renderer.contains("title(card)"))
        assertFalse("状态行不许再进正文", renderer.contains("status(card"))
        // 保留项（pm 裁决「第一批必须同批完成」第 1 条），一个都不许少。
        assertTrue("保留小图标", renderer.contains(".setSmallIcon(R.drawable.ic_notification)"))
        assertTrue("保留点开回 App / 原生卡", renderer.contains(".setContentIntent(contentIntent(card))"))
        assertTrue("保留常驻（可被划掉 = 服务在跑的证据消失）", renderer.contains(".setOngoing(true)"))
        assertTrue("保留静默", renderer.contains(".setSilent(true)"))
        assertTrue("保留不重复提醒", renderer.contains(".setOnlyAlertOnce(true)"))
        // 渠道不许动：两条通知各自留在自己的渠道里（低电量那条是 hyperpods_battery）。
        assertTrue("常驻通知仍走 CHANNEL_ID",
            service.contains("NotificationCardRenderer(this).build(notificationCard(), CHANNEL_ID)"))
        assertTrue("重画时仍走 CHANNEL_ID", service.contains("renderer.build(card, CHANNEL_ID)"))
    }

    @Test
    fun theNotificationCarriesNoActionsAndNoExpandableCard() {
        assertFalse("不许有按钮（重连/接管按 D-12/D-16 取消）", renderer.contains(".addAction("))
        assertFalse("不许再有自定义内容", renderer.contains("setCustomContentView"))
        assertFalse("不许再有自定义展开内容", renderer.contains("setCustomBigContentView"))
        assertFalse("不许再挂 style（DecoratedCustomViewStyle 会让它可展开）", renderer.contains(".setStyle("))
        assertFalse(renderer.contains("DecoratedCustomViewStyle"))
        assertFalse("不许再引用卡片布局", renderer.contains("R.layout.notification_"))
    }

    @Test
    fun theNotificationNeverShowsBatteryOrModeState() {
        // 通知不再是控制面：模式/强度命令的意图构造随按钮一起删除。
        assertFalse("不得再构造模式命令", renderer.contains("modeIntent"))
        assertFalse("不得再构造强度命令", renderer.contains("strengthIntent"))
        assertFalse("不得再读电量格", renderer.contains("card.batteries"))
        assertFalse("不得再格式化电量百分比", renderer.contains("battery.level"))
        assertFalse("不得再读当前模式", renderer.contains("card.currentMode"))
        assertFalse("不得再读待切模式", renderer.contains("card.pendingMode"))
        assertFalse("不得再取模式标签表", renderer.contains("shortMode") || renderer.contains("ModeVisuals"))
        assertFalse("不得再引用卡片文案资源", renderer.contains("R.string.notification_card_"))
        // 新版网（pm 要求）：真正会上屏的两句话也不许带电量百分比或模式名，中英都查。
        val copy = notificationCopy()
        assertTrue("找不到通知标题/正文，资源被改名了？", copy.all { it.isNotBlank() })
        for (line in copy) {
            assertFalse("通知文案不许报电量：$line", line.contains("%"))
            for (mode in listOf("降噪", "通透", "自适应", "Noise Cancellation", "Transparency", "Adaptive", "ANC")) {
                assertFalse("通知文案不许报模式名（$mode）：$line", line.contains(mode))
            }
        }
    }

    /**
     * 20261021-bindfix2：服务侧的四处"用户点了但看不出来" / 静默失效。
     *  · 手动「重连」原来被 5 分钟窗口压掉（自动恢复根本不走这个 binder 方法）。
     *  · 噪声请求在排队的几毫秒里链路变了，调用方已拿到 OK，而状态永远停在「Changing…」。
     *  · 服务销毁后残留的 dispatchState 会把前台通知重新 notify 成孤儿常驻通知。
     *  · 融合设备中心 uid 解析失败一次就被永久记住，那三个噪声按钮从此全被拒。
     */
    @Test
    fun theServiceNeverSwallowsAUserActionOrAFailure() {
        assertTrue("手动重连必须还能显示正在连接", service.contains("CONNECT_NOTICE_RETAP_MS"))
        assertFalse(
            "不许再用 5 分钟窗口吞掉手动重连",
            service.contains("CONNECT_NOTICE_MIN_GAP_MS")
        )
        assertTrue("请求被守卫丢掉时要留下可见失败状态", service.contains("noise request dropped before dispatch"))
        assertTrue(
            "销毁后不得再往通知/回调里写",
            service.contains("if (destroyed) return")
        )
        assertTrue("hub uid 解析失败不缓存", service.contains("hubUidRetryAtMs = now + HUB_UID_RETRY_MS"))
        assertTrue("绑定时前台化失败要留日志", service.contains("foreground start failed"))
    }

    @Test
    fun theNotificationIsRepaintedOnlyWhenItsVisibleSignatureChanges() {
        assertTrue(service.contains("notifyServiceState()"))
        assertTrue(service.contains("lastNotificationSignature"))
        assertTrue("重发判据走渲染器产出的固定签名", service.contains("renderer.repaintSignature(card)"))
        // 旧实现把「整张卡片（含电量）+ 语言配置 + 电量相对时间」当签名，于是每包电量都重画一次。
        assertFalse("电量时间戳不许再参与重发判据（B1a/D-18）", service.contains("batteryAgeSignature"))
        assertFalse("整张卡片（含电量）不许再参与重发判据", service.contains("Triple(card,"))
        val signature = renderer.substringAfter("internal fun repaintSignature").substringBefore("fun build(")
        assertFalse("签名里不得出现电量", signature.contains("batteries"))
        assertTrue("落点变化（设备地址）必须触发重画", signature.contains("card.address"))
        assertTrue("落点变化（是否开原生卡）必须触发重画", signature.contains("card.opensNativeCard"))
        assertTrue("文案取自资源，语言切换后要重画", signature.contains("R.string.notification_title"))
    }

    @Test
    fun whatTheAppShowsIsStillDecidedByOnePurePolicy() {
        // 通知文案固定了，但「正在连接 / 正在切到 X / 失败」这些状态话仍然只有一处产出：
        // 它们继续供 App 与跨面一致性测试使用，不许在别处另抄一份。
        assertTrue("状态文案仍是同一个纯策略产出的", presentation.contains("fun present(facts: NotificationFacts)"))
        assertTrue("相位也由纯策略产出", presentation.contains("fun phaseOf(") &&
            service.contains("NotificationPresentation.phaseOf("))
        assertTrue("时间窗由服务判定", service.contains("notificationCard()"))
        for (name in listOf(
            "notification_text_connecting",
            "notification_text_mode_pending",
            "notification_text_mode_failed"
        )) {
            assertTrue("缺文案 $name", strings.contains("name=\"$name\""))
        }
    }

    @Test
    fun lowBatteryIsASeparateQuietNotificationThatCanBeTakenBack() {
        assertTrue("低电量判定是纯函数", service.contains("LowBatteryAlert.next("))
        assertTrue("独立通知 id", service.contains("LOW_BATTERY_NOTIFICATION_ID"))
        assertTrue("独立静默渠道", service.contains("LOW_BATTERY_CHANNEL_ID"))
        assertTrue("恢复/断连之后要收掉", service.contains("nm.cancel(LOW_BATTERY_NOTIFICATION_ID)"))
        val strings = read("src/main/res/values/strings.xml")
        assertTrue("缺低电量渠道名", strings.contains("name=\"notification_channel_battery\""))
        assertTrue("缺低电量文案", strings.contains("name=\"notification_low_battery_text\""))
    }

    @Test
    fun theNotificationPermissionIsExplicitOptionalAndDeclared() {
        assertTrue("manifest 必须声明 POST_NOTIFICATIONS", manifest.contains("android.permission.POST_NOTIFICATIONS"))
        val optionalAction = activity.substringAfter("private fun requestOnboardingNotifications()")
            .substringBefore("private fun serializePath")
        assertTrue("用户主动开启时申请", optionalAction.contains("maybeRequestNotificationPermission()"))
        val startup = activity.substringAfter("private fun startAndBind() {").substringBefore("private fun toast")
        assertFalse("启动服务不连环弹权限", startup.contains("maybeRequestNotificationPermission()"))
        assertTrue("只问一次", activity.contains("KEY_NOTIFICATION_ASKED"))
        assertTrue("用独立 launcher，不阻塞蓝牙权限流程", activity.contains("notificationPermissionLauncher"))
    }
}
