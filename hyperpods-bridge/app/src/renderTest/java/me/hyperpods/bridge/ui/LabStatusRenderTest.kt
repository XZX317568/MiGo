package me.hyperpods.bridge.ui

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.time.Duration
import java.util.Locale
import java.util.concurrent.TimeUnit
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.UiSessionRegistry
import me.hyperpods.bridge.service.HostWiringHealth
import me.hyperpods.bridge.service.OfficialWidgetPatcher.Inspection
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/**
 * Opt-in with -PhpUiRender（20261028-labui1）。走真实 MainActivity：更多设置 → 连接与排障，
 * 状态行的文字与状态点都由 LabStatus 在扇出时算出；只替换服务 / 绑定这类外部操作。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi",
    application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class LabStatusRenderTest {
    private val controllers = mutableListOf<ActivityController<LabActivity>>()
    private lateinit var originalClock: () -> Long

    @Before fun setUp() {
        originalClock = HpControlBus.monotonicMs
        HpControlBus.monotonicMs = { SystemClock.elapsedRealtime() }
        HpControlBus.attach(null)
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("hyperpods_settings", 0).edit()
            .putInt(OnboardingProgress.KEY, OnboardingProgress.COMPLETE).commit()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        // 这三个 shadow 的状态是静态的：每个场景都显式设，不依赖默认值或上一条测试。
        shadowOf(app.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(app.packageName, true)
        notifications(enabled = true)
    }

    @After fun tearDown() {
        controllers.asReversed().forEach { it.close() }
        controllers.clear()
        HpControlBus.attach(null)
        HpControlBus.monotonicMs = originalClock
        UiSessionRegistry.resetForTest()
        DailyReadiness.invalidate()
        RuntimeEnvironment.setFontScale(1f)
        notifications(enabled = true)
    }

    private fun notifications(enabled: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(enabled)
    }

    private fun hostWiring(wired: Boolean, detail: String) {
        RuntimeEnvironment.getApplication().getSharedPreferences(HostWiringHealth.PREFS_NAME, 0).edit()
            .putBoolean(HostWiringHealth.KEY_WIRED, wired)
            .putLong(HostWiringHealth.KEY_AT, System.currentTimeMillis() - Duration.ofMinutes(4).toMillis())
            .putString(HostWiringHealth.KEY_DETAIL, detail)
            .putString(HostWiringHealth.KEY_FINGERPRINT, "")
            .commit()
    }

    @Test fun diagnosticsStartsWithoutPretendingItHasScanned() {
        val activity = launch(LabControl().apply { connected = true })
        openDiagnostics(activity)
        val view = livePage(activity).findViewById<DiagnosticsView>(R.id.diagnosticsView)
        assertTrue(descendants(view).filterIsInstance<TextView>().any { it.isShown && it.text.toString() == activity.getString(R.string.diag_title) })
        assertFalse(descendants(view).filterIsInstance<android.widget.Button>().any { it.isShown && it.text.toString() == activity.getString(R.string.diag_repair) })
        val scan = descendants(view).filterIsInstance<android.widget.Button>().single { it.text.toString() == activity.getString(R.string.diag_start) }
        assertTrue(scan.performClick())
        val model = MainActivity::class.java.getDeclaredMethod("getDiagnosticsModel").apply { isAccessible = true }.invoke(activity) as DiagnosticsModel
        repeat(100) {
            if (!model.report.scanned) { Thread.sleep(10); settle() }
        }
        assertEquals(DiagnosticKind.entries.toSet(), model.report.items.map { it.kind }.toSet())
        assertEquals(DiagnosticLevel.UNKNOWN, model.report.items.single { it.kind == DiagnosticKind.WIDGET }.level)
    }

    @Test fun diagnosticsAutoPopsUpMissingItemsAfterOneTapScanAndAutoDismissesWhenFixed() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setState(android.bluetooth.BluetoothAdapter.STATE_ON)
        notifications(enabled = false)
        val activity = launch(LabControl().apply { connected = true })
        openDiagnostics(activity)
        val view = livePage(activity).findViewById<DiagnosticsView>(R.id.diagnosticsView)
        assertEquals("—", view.findViewWithTag<TextView>("diag-score-value").text.toString())
        val scan = view.findViewWithTag<Button>("diag-scan")
        assertTrue(scan.performClick())
        val model = MainActivity::class.java.getDeclaredMethod("getDiagnosticsModel").apply { isAccessible = true }.invoke(activity) as DiagnosticsModel
        repeat(100) {
            if (!model.report.scanned || model.report.busy) { Thread.sleep(10); settle() }
        }
        assertEquals(85, model.report.score)
        assertEquals("85", view.findViewWithTag<TextView>("diag-score-value").text.toString())
        val sheet = org.robolectric.shadows.ShadowDialog.getLatestDialog() as com.google.android.material.bottomsheet.BottomSheetDialog
        assertTrue("Scanning with missing items should automatically open the popup", sheet.isShowing)
        assertNotNull(sheet.window!!.decorView.findViewWithTag<View>("diag-sheet-row-notifications"))
        assertNull(sheet.window!!.decorView.findViewWithTag<View>("diag-sheet-row-bluetooth"))

        // Fix notifications and simulate returning to the page -> score reaches 100 and sheet auto-dismisses.
        notifications(enabled = true)
        @Suppress("UNCHECKED_CAST")
        val updates = DiagnosticsModel::class.java.getDeclaredField("updates")
            .apply { isAccessible = true }.get(model) as androidx.lifecycle.MutableLiveData<DiagnosticReport>
        updates.value = DiagnosticReport(model.report.items.map {
            if (it.kind == DiagnosticKind.NOTIFICATIONS) it.copy(level = DiagnosticLevel.OK, detail = R.string.diag_notifications_ok, action = DiagnosticAction.NONE)
            else it
        })
        settle()
        assertFalse("Fixing all missing items should auto-dismiss the popup", sheet.isShowing)
        assertEquals("100", view.findViewWithTag<TextView>("diag-score-value").text.toString())
    }

    @Test fun diagnosticsLight() = diagnosticScenario("diagnostics-light", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun diagnosticsDark() = diagnosticScenario("diagnostics-dark", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun diagnosticsNarrowLargeText() = diagnosticScenario("diagnostics-narrow-large-text", 320, 1.8f)
    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-night-mdpi")
    fun diagnosticsEnglishDark() = diagnosticScenario("diagnostics-en-dark", 400, 1f)
    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun diagnosticsEnglishNarrowLargeText() = diagnosticScenario("diagnostics-en-narrow-large-text", 320, 1.8f, compactTitle = true)

    @Test @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    fun diagnosticsTitleTracksAvailableWidthAndClearsOnBack() {
        RuntimeEnvironment.setFontScale(1.8f)
        val activity = launch(LabControl())
        openDiagnostics(activity)
        val bar = activity.findViewById<View>(R.id.navBar)
        val nav = activity.findViewById<TextView>(R.id.tvNavTitle)
        val textSize = nav.textSize
        // Resize only the bar so configuration, locale and font scale cannot predict the answer.
        for (barWidth in listOf(400, 320, 400, 320)) {
            bar.layoutParams = bar.layoutParams.apply { width = barWidth }
            layout(activity, 400, 800)
            assertEquals(barWidth, bar.width)
            assertEquals(textSize, nav.textSize, 0f)
            assertDiagnosticTitle(activity, compact = barWidth == 320)
        }
        assertTrue(activity.findViewById<View>(R.id.btnBack).performClick()); settle()
        assertEquals(activity.getString(R.string.help_settings_title), nav.text.toString())
        assertNull("The shared bar must release the diagnostics label", nav.contentDescription)
    }

    private fun assertDiagnosticTitle(activity: MainActivity, compact: Boolean) {
        val nav = activity.findViewById<TextView>(R.id.tvNavTitle)
        val full = activity.getString(R.string.sec_advanced)
        assertEquals(if (compact) activity.getString(R.string.diag_nav_title_compact) else full, nav.text.toString())
        assertEquals(if (compact) full else null, nav.contentDescription)
        assertTrue(nav.isShown && nav.width in 1..nav.maxWidth)
        assertTrue("Keep the title clear of Back", nav.left >= activity.findViewById<View>(R.id.btnBack).right)
        assertEquals(1, nav.lineCount)
        assertTextFits(nav, checkWidth = true)
    }

    private fun diagnosticScenario(name: String, width: Int, fontScale: Float, compactTitle: Boolean = false) {
        RuntimeEnvironment.setFontScale(fontScale)
        val activity = launch(LabControl().apply { connected = false })
        openDiagnostics(activity)
        val view = livePage(activity).findViewById<DiagnosticsView>(R.id.diagnosticsView)
        val items = listOf(
            DiagnosticItem(DiagnosticKind.BLUETOOTH, R.string.diag_bluetooth_title, DiagnosticLevel.OK, R.string.diag_bluetooth_ok),
            DiagnosticItem(DiagnosticKind.CONNECTION, R.string.diag_connection_title, DiagnosticLevel.ISSUE, R.string.diag_disconnected, DiagnosticAction.RECONNECT),
            DiagnosticItem(DiagnosticKind.BACKGROUND, R.string.row_background_unrestricted, DiagnosticLevel.ISSUE, R.string.diag_background_issue, DiagnosticAction.BACKGROUND),
            DiagnosticItem(DiagnosticKind.AUTOSTART, R.string.row_autostart, DiagnosticLevel.UNKNOWN, R.string.diag_autostart_unknown, DiagnosticAction.AUTOSTART),
            DiagnosticItem(DiagnosticKind.NOTIFICATIONS, R.string.row_notifications, DiagnosticLevel.ISSUE, R.string.diag_notifications_issue, DiagnosticAction.NOTIFICATIONS),
            DiagnosticItem(DiagnosticKind.SERVICE, R.string.diag_service_title, DiagnosticLevel.UNKNOWN, R.string.diag_read_unknown, DiagnosticAction.RECONNECT),
            DiagnosticItem(DiagnosticKind.HOST, R.string.row_host_wiring, DiagnosticLevel.OK, R.string.host_wiring_ok_fmt,
                extra = activity.getString(R.string.host_wiring_ok_fmt, activity.getString(R.string.battery_age_now))),
            DiagnosticReader.widget(null)
        )
        val report = DiagnosticReport(items)
        assertEquals(45, report.score)
        assertEquals(listOf(DiagnosticKind.CONNECTION, DiagnosticKind.BACKGROUND, DiagnosticKind.NOTIFICATIONS),
            report.missingItems.map { it.kind })
        view.render(report)
        val height = if (width == 320) 640 else 800
        layout(activity, width, height)
        assertDiagnosticTitle(activity, compactTitle)
        assertEquals("45", view.findViewWithTag<TextView>("diag-score-value").text.toString())
        val badge = view.findViewWithTag<TextView>("diag-status-badge")
        assertTrue(badge.isShown)
        assertEquals(activity.getString(R.string.diag_grade_low), badge.text.toString())
        val openIssues = view.findViewWithTag<Button>("diag-open-issues")
        assertTrue(openIssues.isShown && openIssues.isEnabled)
        assertEquals(activity.getString(R.string.diag_open_issues, 3), openIssues.text.toString())
        val isZh = activity.resources.configuration.locales[0].language == "zh"
        val expectedPreview = activity.getString(
            R.string.diag_score_missing_preview_more,
            listOf(R.string.diag_connection_title, R.string.diag_background_title)
                .joinToString(if (isZh) "、" else ", ") { activity.getString(it) },
            if (isZh) 3 else 1,
        )
        assertTrue("Missing-item preview should surface top items", expectedPreview in view.visibleTexts())
        val page = livePage(activity) as ViewGroup
        var checks = 0
        var repairs = 0
        var opened = 0
        val actions = mutableListOf<DiagnosticAction>()
        view.onCheck = { checks++ }
        view.onRepair = { repairs++ }
        view.onOpenIssues = { opened++ }
        view.onAction = { actions.add(it) }
        val repair = view.action(R.string.diag_repair)
        val scan = view.action(R.string.diag_rescan)
        assertSame("Repair and rescan share a compact action row", scan.parent, repair.parent)
        if (isZh) {
            assertEquals(LinearLayout.HORIZONTAL, (scan.parent as LinearLayout).orientation)
        }
        for (button in listOf(openIssues, scan, repair)) {
            assertTrue(button.isShown && button.isEnabled && button.isFocusable && button.height >= 48)
        }
        val scope = activity.getString(R.string.diag_scope_connection)
        assertEquals(activity.getString(R.string.diag_action_target, repair.text, scope), repair.contentDescription)
        assertTrue(repair.performClick()); assertEquals(1, repairs)
        assertTrue(openIssues.performClick()); assertEquals(1, opened)
        assertTrue(view.findViewWithTag<View>("diag-score-container").performClick())
        assertEquals("Tapping score ring with missing items opens issues sheet", 2, opened)
        assertEquals(0, checks)
        assertTextFits(page, checkWidth = true)
        capture(activity, name, width, height)

        // Verify the missing-items floating sheet shows only the 3 missing items and fits narrow/large text.
        val sheet = showDiagnosticIssuesSheet(activity, report, onAction = { actions.add(it) }, onRepairAll = { repairs++ })
        val sheetRoot = sheet.dialog.window!!.decorView
        sheetRoot.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST),
        )
        sheetRoot.layout(0, 0, sheetRoot.measuredWidth, sheetRoot.measuredHeight)
        assertEquals(activity.getString(R.string.diag_sheet_score_pill, 45),
            sheetRoot.findViewWithTag<TextView>("diag-sheet-score").text.toString())
        assertNotNull(sheetRoot.findViewWithTag<View>("diag-sheet-row-connection"))
        assertNotNull(sheetRoot.findViewWithTag<View>("diag-sheet-row-background"))
        assertNotNull(sheetRoot.findViewWithTag<View>("diag-sheet-row-notifications"))
        assertEquals(activity.getString(R.string.diag_sheet_penalty_fmt, 25),
            sheetRoot.findViewWithTag<TextView>("diag-sheet-penalty-connection").text.toString())
        assertEquals(activity.getString(R.string.diag_sheet_penalty_fmt, 15),
            sheetRoot.findViewWithTag<TextView>("diag-sheet-penalty-background").text.toString())
        assertEquals(activity.getString(R.string.diag_sheet_penalty_fmt, 15),
            sheetRoot.findViewWithTag<TextView>("diag-sheet-penalty-notifications").text.toString())
        assertNull(sheetRoot.findViewWithTag<View>("diag-sheet-row-bluetooth"))
        assertNull(sheetRoot.findViewWithTag<View>("diag-sheet-row-autostart"))
        assertNull(sheetRoot.findViewWithTag<View>("diag-sheet-row-widget"))
        assertTextFits(sheetRoot, checkWidth = true)
        assertTrue(sheetRoot.findViewWithTag<Button>("diag-sheet-action-connection").performClick())
        assertEquals(listOf(DiagnosticAction.RECONNECT), actions)
        sheet.dialog.dismiss()

        val connecting = activity.applicationContext.getString(R.string.connection_connecting_detail)
        val connectingTitle = activity.getString(R.string.connection_connecting_action)
        view.render(report.copy(busy = true, repairing = true, notice = connecting))
        layout(activity, width, height)
        assertDiagnosticTitle(activity, compactTitle)
        assertFalse(repair.isEnabled)
        assertFalse(repair.isShown || scan.isShown || openIssues.isShown)
        assertEquals(1, view.visibleTexts().count { it == connectingTitle })
        assertFalse(connecting in view.visibleTexts() || activity.getString(R.string.diag_repairing) in view.visibleTexts())
        assertTrue(descendants(view).filterIsInstance<Button>().none { it.isEnabled })
        repair.performClick(); openIssues.performClick()
        assertEquals(1, repairs)
        assertEquals(2, opened)
        assertTextFits(page, checkWidth = true)
        if (width == 320) capture(activity, "$name-repairing", width, height)

        val timeout = activity.getString(R.string.diag_connection_timeout)
        view.render(report.copy(busy = true, repairing = true, notice = timeout))
        assertTrue("A connection failure remains visible during separate repair work", timeout in view.visibleTexts())
        assertTrue(activity.getString(R.string.diag_repairing) in view.visibleTexts())
        view.render(report.copy(notice = timeout))
        assertTrue(timeout in view.visibleTexts() && connectingTitle !in view.visibleTexts())
        assertTrue(repair.isEnabled && repair.isShown)
    }

    @Test fun diagnosticsRecomputesScopeFromEvidenceNotFromAvailableRowActions() {
        val activity = launch(LabControl())
        openDiagnostics(activity)
        val view = livePage(activity).findViewById<DiagnosticsView>(R.id.diagnosticsView)
        val repair = view.action(R.string.diag_repair)
        val unknown = DiagnosticReader.connection(DiagnosticReader.Observation())
        val noLinkRead = DiagnosticReader.connection(DiagnosticReader.Observation(connected = false))
        assertEquals(DiagnosticLevel.UNKNOWN, noLinkRead.level)
        assertEquals(R.string.diag_link_unknown, noLinkRead.detail)
        val offline = DiagnosticReader.connection(DiagnosticReader.Observation(started = true, connected = false, linkState = 2))
        assertEquals(DiagnosticLevel.ISSUE, offline.level)
        val online = DiagnosticReader.connection(DiagnosticReader.Observation(connected = true))
        val widget = DiagnosticReader.widget(Inspection(repairable = 1))
        val unread = DiagnosticReader.widget(Inspection(current = 1, unreadable = 1))
        view.render(DiagnosticReport(listOf(unknown, unread)))
        assertEquals("85", view.findViewWithTag<TextView>("diag-score-value").text.toString())
        assertFalse(repair.isShown || repair.isEnabled)
        assertTrue(view.findViewWithTag<Button>("diag-open-issues").isShown)

        fun assertScope(connection: DiagnosticItem, expected: Int) {
            view.render(DiagnosticReport(listOf(connection, widget)))
            val scope = activity.getString(expected)
            assertTrue(repair.isEnabled && repair.isShown)
            assertEquals(activity.getString(R.string.diag_action_target, repair.text, scope), repair.contentDescription)
        }
        assertScope(offline, R.string.diag_scope_both)
        assertScope(offline.copy(detail = R.string.paired_airpods_unsupported), R.string.diag_scope_choose_widget)
        assertScope(unknown, R.string.diag_scope_widget)
        assertScope(noLinkRead, R.string.diag_scope_widget)
        assertScope(online, R.string.diag_scope_widget)
        view.render(DiagnosticReport(listOf(online, unread)))
        assertFalse(repair.isShown || repair.isEnabled)
        assertNull(repair.contentDescription)
        assertEquals("100", view.findViewWithTag<TextView>("diag-score-value").text.toString())
        val checked = DiagnosticReport(listOf(online, DiagnosticReader.widget(Inspection(current = 1))))
        view.render(checked)
        assertEquals("100", view.findViewWithTag<TextView>("diag-score-value").text.toString())
        assertEquals(activity.getString(R.string.diag_grade_good),
            view.findViewWithTag<TextView>("diag-status-badge").text.toString())
        assertTrue(activity.getString(R.string.diag_no_issues) in view.visibleTexts())
        assertFalse(view.findViewWithTag<Button>("diag-open-issues").isShown)
        var ringChecks = 0
        var ringIssues = 0
        view.onCheck = { ringChecks++ }
        view.onOpenIssues = { ringIssues++ }
        assertTrue(view.findViewWithTag<View>("diag-score-container").performClick())
        assertEquals("Tapping score ring at 100 triggers rescan", 1, ringChecks)
        assertEquals(0, ringIssues)
        view.render(checked.copy(notice = activity.getString(R.string.diag_scan_failed)))
        assertTrue(activity.getString(R.string.diag_scan_failed) in view.visibleTexts())
    }

    @Test fun diagnosticsManualActionsUseSettingsPermissionPromptAndSeparateWidgetConsent() {
        val activity = launch(LabControl())
        openDiagnostics(activity)
        val view = livePage(activity).findViewById<DiagnosticsView>(R.id.diagnosticsView)
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        try {
            val permission = DiagnosticReader.read(activity, DiagnosticReader.Observation()).single { it.kind == DiagnosticKind.BLUETOOTH }
            val battery = DiagnosticItem(DiagnosticKind.BACKGROUND, R.string.row_background_unrestricted,
                DiagnosticLevel.ISSUE, R.string.diag_background_issue, DiagnosticAction.BACKGROUND)
            val notifications = DiagnosticItem(DiagnosticKind.NOTIFICATIONS, R.string.row_notifications,
                DiagnosticLevel.ISSUE, R.string.diag_notifications_issue, DiagnosticAction.NOTIFICATIONS)
            val systemEnhancements = DiagnosticItem(DiagnosticKind.HOST, R.string.row_host_wiring,
                DiagnosticLevel.UNKNOWN, R.string.diag_read_unknown, DiagnosticAction.SYSTEM_SETTINGS,
                activity.applicationContext.getString(R.string.host_wiring_never))
            val report = DiagnosticReport(listOf(permission, battery, notifications, systemEnhancements, DiagnosticReader.widget(null)))
            view.render(report)
            assertEquals("40", view.findViewWithTag<TextView>("diag-score-value").text.toString())
            assertFalse(view.action(R.string.diag_repair).isShown)

            val model = MainActivity::class.java.getDeclaredMethod("getDiagnosticsModel")
                .apply { isAccessible = true }.invoke(activity) as DiagnosticsModel
            @Suppress("UNCHECKED_CAST")
            val updates = DiagnosticsModel::class.java.getDeclaredField("updates")
                .apply { isAccessible = true }.get(model) as androidx.lifecycle.MutableLiveData<DiagnosticReport>
            updates.value = report
            settle()

            assertTrue(view.findViewWithTag<Button>("diag-open-issues").performClick())
            val sheet = org.robolectric.shadows.ShadowDialog.getLatestDialog() as com.google.android.material.bottomsheet.BottomSheetDialog
            assertTrue(sheet.isShowing)
            val sheetRoot = sheet.window!!.decorView
            sheetRoot.findViewWithTag<Button>("diag-sheet-action-background").performClick()
            assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, shadowOf(activity).nextStartedActivity.action)
            sheetRoot.findViewWithTag<Button>("diag-sheet-action-notifications").performClick()
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, shadowOf(activity).nextStartedActivity.action)
            assertNull(shadowOf(activity).lastRequestedPermission)
            sheetRoot.findViewWithTag<Button>("diag-sheet-action-bluetooth").performClick()
            assertEquals(setOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
                shadowOf(activity).lastRequestedPermission.requestedPermissions.toSet())
            sheet.dismiss()

            val widgetRow = view.findViewWithTag<Button>("diag-widget-row")
            widgetRow.visibility = View.VISIBLE
            widgetRow.performClick()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as com.google.android.material.bottomsheet.BottomSheetDialog
            assertTrue(dialog.isShowing)
            val decor = dialog.window!!.decorView
            assertEquals(activity.getString(R.string.diag_continue),
                decor.findViewWithTag<Button>("floating-confirm-positive").text.toString())
            decor.findViewWithTag<Button>("floating-confirm-negative").performClick(); settle()
            assertFalse(view.action(R.string.diag_repair).isShown)
        } finally {
            shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    @Test @Config(sdk = [30, 35])
    fun diagnosticsNamesThePermissionForThisAndroidVersion() {
        val app = RuntimeEnvironment.getApplication()
        val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val required = if (modern) Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.ACCESS_FINE_LOCATION
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        if (modern) shadowOf(app).denyPermissions(required)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
        fun bluetooth() = DiagnosticReader.read(app, DiagnosticReader.Observation()).single { it.kind == DiagnosticKind.BLUETOOTH }
        val missing = bluetooth()
        assertEquals(DiagnosticLevel.ISSUE, missing.level)
        shadowOf(app).grantPermissions(required)
        val granted = bluetooth()
        assertEquals(DiagnosticLevel.OK, granted.level)

        for (locale in listOf(Locale.SIMPLIFIED_CHINESE, Locale.US)) {
            val localized = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(locale) })
            val themed = ContextThemeWrapper(localized, R.style.Theme_HyperPodsBridge)
            val copy = if (locale.language == "zh") {
                if (modern) "需要附近设备权限才能连接耳机。" else "请允许位置权限以查找耳机。"
            } else {
                if (modern) "Nearby devices permission is needed to connect." else "Allow Location access to find your earbuds."
            }
            assertEquals(copy, DiagnosticCopy.detailText(themed, missing))
            assertEquals(R.string.diag_fix_grant, DiagnosticCopy.shortActionLabel(missing))
            assertNull(DiagnosticCopy.shortActionLabel(granted))
        }
    }

    @Test fun diagnosticsBatteryReadbackDoesNotConfirmAutostart() {
        val activity = launch(LabControl())
        openDiagnostics(activity)
        val view = livePage(activity).findViewById<DiagnosticsView>(R.id.diagnosticsView)
        val manager = activity.getSystemService(ActivityManager::class.java)
        val power = activity.getSystemService(PowerManager::class.java)
        val restrictedBefore = manager.isBackgroundRestricted
        val exemptBefore = power.isIgnoringBatteryOptimizations(activity.packageName)
        fun verify(restricted: Boolean, exempt: Boolean, expectedDetail: Int) {
            shadowOf(manager).setBackgroundRestricted(restricted)
            shadowOf(power).setIgnoringBatteryOptimizations(activity.packageName, exempt)
            val items = DiagnosticReader.read(activity, DiagnosticReader.Observation())
                .filter { it.kind == DiagnosticKind.BACKGROUND || it.kind == DiagnosticKind.AUTOSTART }
            val report = DiagnosticReport(items)
            view.render(report)
            val battery = items.single { it.kind == DiagnosticKind.BACKGROUND }
            val autostart = items.single { it.kind == DiagnosticKind.AUTOSTART }
            val needsSettings = expectedDetail == R.string.diag_background_issue
            assertEquals(expectedDetail, battery.detail)
            assertEquals(if (needsSettings) DiagnosticLevel.ISSUE else DiagnosticLevel.OK, battery.level)
            assertEquals(DiagnosticLevel.UNKNOWN, autostart.level)
            assertEquals(if (needsSettings) 85 else 100, report.score)
            assertEquals(if (needsSettings) listOf(DiagnosticKind.BACKGROUND) else emptyList(),
                report.missingItems.map { it.kind })
        }
        try {
            verify(restricted = false, exempt = false, expectedDetail = R.string.diag_background_issue)
            verify(restricted = false, exempt = true, expectedDetail = R.string.diag_background_ok)
            verify(restricted = true, exempt = true, expectedDetail = R.string.diag_background_issue)
        } finally {
            shadowOf(manager).setBackgroundRestricted(restrictedBefore)
            shadowOf(power).setIgnoringBatteryOptimizations(activity.packageName, exemptBefore)
        }
    }

    private fun View.action(id: Int) = descendants(this).filterIsInstance<Button>()
        .single { it.text.toString() == context.getString(id) }

    private fun View.visibleTexts() = descendants(this).filterIsInstance<TextView>()
        .filter { it.isShown }.map { it.text.toString() }

    private fun assertFirstIssueFits(page: ViewGroup, row: View, action: Button) {
        val bounds = Rect(0, 0, row.width, row.height)
        page.offsetDescendantRectToMyCoords(row, bounds)
        assertEquals(0, page.scrollY)
        assertTrue("First issue and action must fit without scrolling: $bounds / ${page.height}",
            action.isShown && action.height >= 48 && Rect(0, 0, page.width, page.height).contains(bounds))
    }

    @Test fun reviewPagesLight() = pageScenario("light", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w400dp-h800dp-night-mdpi")
    fun reviewPagesDark() = pageScenario("dark", 400, 1f)
    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun reviewPagesNarrowLargeText() = pageScenario("narrow-large-text", 320, 1.8f)

    private fun pageScenario(name: String, width: Int, font: Float) {
        RuntimeEnvironment.setFontScale(font)
        val activity = launch(LabControl().apply { connected = true })
        val height = if (width == 320) 640 else 800
        for (key in listOf("home", "sounds", "gestures", "calls", "battery", "more")) {
            activity.openPage(key); settle(); layout(activity, width, height)
            val page = livePage(activity)
            if (key == "home") {
                for (label in descendants(page.findViewById(R.id.segNoise)).filterIsInstance<TextView>()) {
                    if (!label.isShown || label.text.isEmpty()) continue
                    val layout = label.layout
                    assertTrue("Mode name clipped: ${label.text}", (0 until layout.lineCount).all { line ->
                        layout.getLineMax(line) <= label.width - label.compoundPaddingLeft - label.compoundPaddingRight + 1
                    })
                }
                for (ids in listOf(listOf(R.id.heroProductImage, R.id.batteryLeft, R.id.tvBatteryLeft),
                    listOf(R.id.heroRightImage, R.id.batteryRight, R.id.tvBatteryRight),
                    listOf(R.id.heroCaseImage, R.id.batteryCase, R.id.tvBatteryCase))) {
                    val image = page.findViewById<View>(ids.first())
                    assertEquals("公开素材版以左右耳/盒标签替代产品图",
                        if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) View.GONE else View.VISIBLE,
                        image.visibility)
                    val views = (if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) ids.drop(1) else ids)
                        .map { page.findViewById<View>(it) }
                    assertTrue(views.all { it.isShown })
                    assertTrue(views.all { it.parent === views.first().parent })
                    val centers = views.map { it.left + it.width / 2f }
                    assertTrue("可见的电量元素中心对齐：$centers", centers.max() - centers.min() <= 1f)
                }
                for ((column, label) in listOf(R.id.heroLeftColumn to R.string.app_battery_left,
                    R.id.heroRightColumn to R.string.app_battery_right, R.id.heroCaseColumn to R.string.app_battery_case)) {
                    val hasVisibleBadge = descendants(page.findViewById(column))
                        .filterIsInstance<TextView>().any { it.isShown && it.text == activity.getString(label) }
                    if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) {
                        assertTrue("公开素材仍需明确标出电量部件", hasVisibleBadge)
                    } else {
                        assertFalse("有产品图时不再显示多余的部件文字标签", hasVisibleBadge)
                    }
                }
            }
            assertTextFits(page)
            capture(activity, "review-$key-$name", width, height)
        }
    }

    @Test fun retiredAccessoriesStayAbsentAndOfflineConnectionToolsRemainReachable() {
        val fixture = LabControl().apply { connected = true }
        val activity = launch(fixture)
        activity.openPage("more"); settle()
        fun visibleRows() = descendants(livePage(activity)).filterIsInstance<IosRow>().filter { it.isShown }
        val originalTitles = visibleRows().map { it.titleText().toString() }
        for (number in listOf("A3157", "A2096", "")) {
            fixture.number = number
            HpControlBus.notifyChanged(); settle()
            assertEquals("Retired and unknown models add no accessory entries", originalTitles,
                visibleRows().map { it.titleText().toString() })
        }
        fixture.connected = false; HpControlBus.notifyChanged(); settle()
        activity.openPage("connect"); settle()
        assertTrue(visibleRows().single {
            it.titleText() == activity.getString(R.string.paired_airpods_title)
        }.isEnabled)
        activity.openPage("more"); settle()
        assertTrue(visibleRows().single { it.titleText() == activity.getString(R.string.sec_advanced) }.performClick())
        settle()
        assertTrue(livePage(activity).findViewById<DiagnosticsView>(R.id.diagnosticsView).isShown)
    }

    private fun openDiagnostics(activity: MainActivity) {
        activity.openPage("more"); settle()
        val entry = descendants(livePage(activity)).filterIsInstance<IosRow>().single { it.titleText() == activity.getString(R.string.sec_advanced) }
        assertTrue(entry.performClick()); settle()
        val nav = activity.findViewById<TextView>(R.id.tvNavTitle)
        assertEquals(activity.getString(R.string.sec_advanced), (nav.contentDescription ?: nav.text).toString())
    }

    private fun launch(control: LabControl): LabActivity {
        LabActivity.pending = control
        val controller = Robolectric.buildActivity(LabActivity::class.java,
            Intent(RuntimeEnvironment.getApplication(), LabActivity::class.java))
        controllers.add(controller)
        return controller.setup().get()
    }

    /** 推入动画 340ms + 扇出合并窗口 60ms。 */
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)

    private fun livePage(activity: MainActivity): View {
        val container = activity.findViewById<ViewGroup>(R.id.pageContainer)
        assertEquals("换页结束后容器里只剩当前页", 1, container.childCount)
        return container.getChildAt(0)
    }

    private fun layout(activity: MainActivity, width: Int, height: Int) {
        val root = activity.findViewById<View>(R.id.appRoot)
        // Global layout sets the title allowance and label. The next pass measures that label.
        repeat(2) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            root.viewTreeObserver.dispatchOnGlobalLayout()
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        }
    }

    private fun capture(activity: MainActivity, name: String, width: Int, height: Int) {
        val out = System.getenv("HP_RENDER_EVIDENCE_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        fun write(view: View, w: Int, h: Int, file: String) {
            val output = File(out, "$file.png")
            assertFalse("evidence must not overwrite an earlier run: $output", output.exists())
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(activity.getColor(R.color.hp_grouped_bg))
                view.draw(canvas)
                output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
        write(activity.findViewById(R.id.appRoot), width, height, name)
        val content = (livePage(activity).findViewById<ViewGroup>(R.id.pageScroll)).getChildAt(0)
        write(content, content.width, content.height, "$name-full")
    }

    private fun assertTextFits(page: View, checkWidth: Boolean = false) {
        for (text in descendants(page).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }) {
            val layout = text.layout
            assertNotNull("文本必须完成布局：${text.text}", layout)
            assertEquals("不得隐藏尾部字符：${text.text}", text.text.length, layout.getLineEnd(layout.lineCount - 1))
            for (line in 0 until layout.lineCount) {
                assertEquals("不得省略：${text.text}", 0, layout.getEllipsisCount(line))
                if (checkWidth) assertTrue("不得横向裁切：${text.text}", layout.getLineMax(line) <=
                    text.width - text.compoundPaddingLeft - text.compoundPaddingRight + 1f)
            }
            assertTrue("不得纵向裁切：${text.text}",
                layout.height <= text.height - text.compoundPaddingTop - text.compoundPaddingBottom)
        }
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(descendants(view.getChildAt(index)))
    }

    /** 逻辑全部继承；只拦外部 Android 操作（服务 / 绑定 / 后台状态请求）。 */
    class LabActivity : MainActivity() {
        private val fixture = pending ?: LabControl()

        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(savedInstanceState)
        }

        override fun previewControl(): IAirPodsControl = fixture
        override fun requestAppState(requestId: String) {
            if (!fixture.isConnected) return
            val service = me.hyperpods.bridge.service.AirPodsControlService
            sendBroadcast(Intent(service.ACTION_STATE_CHANGED).setPackage(packageName)
                .putExtra(service.EXTRA_DEVICE_ADDRESS, fixture.connectedDeviceAddress)
                .putExtra(service.EXTRA_APP_STATE_REQUEST, requestId)
                .putExtra(service.EXTRA_BATTERY_SESSION, 1L)
                .putExtra(service.EXTRA_BATTERY_SEQUENCE, 1L)
                .putExtra(service.EXTRA_BATTERY_LEFT, fixture.batteryLeft)
                .putExtra(service.EXTRA_BATTERY_RIGHT, fixture.batteryRight)
                .putExtra(service.EXTRA_BATTERY_CASE, fixture.batteryCase))
        }
        override fun startService(service: Intent): ComponentName = service.component ?: SERVICE
        override fun startForegroundService(service: Intent): ComponentName = service.component ?: SERVICE
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean = true
        override fun unbindService(conn: ServiceConnection) = Unit

        companion object {
            var pending: LabControl? = null
            private val SERVICE = ComponentName("me.hyperpods.bridge", "me.hyperpods.bridge.service.AirPodsControlService")
        }
    }

    class LabControl : IAirPodsControl.Default() {
        var connected = false
        var number = "A3049"
        var status = ""
        private val localBinder: IBinder by lazy {
            Binder().apply { attachInterface(this@LabControl, "me.hyperpods.bridge.IAirPodsControl") }
        }

        override fun asBinder(): IBinder = localBinder
        override fun isConnected(): Boolean = connected
        override fun isCaseConnected(): Boolean = connected
        override fun isBridgeStarted(): Boolean = true
        override fun getLinkState(): Int = if (connected) 0 else 2
        override fun getDeviceName(): String = "AirPods Pro 2"
        override fun getModelNumber(): String = if (connected) number else ""
        override fun getModelName(): String = if (connected) "AirPods Pro 2" else ""
        override fun getFirmwareVersion(): String = ""
        override fun getSerialNumber(): String = ""
        override fun getConnectedDeviceAddress(): String = if (connected) "00:00:00:00:00:01" else ""
        override fun getStatusMessage(): String = status
        override fun getToggle(id: String): Boolean = id in setOf("allow_off", "volume_swipe", "dynamic_end_of_charge")
        override fun getNoiseMode(): Int = 3
        override fun getBatteryLeft(): Int = 82
        override fun getBatteryRight(): Int = 79
        override fun getBatteryCase(): Int = 100
    }
}
