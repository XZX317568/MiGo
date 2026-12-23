package me.hyperpods.bridge.ui

import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.Capability
import me.hyperpods.bridge.protocol.WidgetPatchSpec
import me.hyperpods.bridge.service.OfficialWidgetPatcher
import me.hyperpods.bridge.widget.BatterySnapshotStore
import me.hyperpods.bridge.widget.WidgetPresentation
import org.junit.Assert.*
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** Accepted review-01 behavior, including the boundaries hidden by a static preview. */
class ReviewUiContractsTest {
    private fun source(path: String) = File("src/main/$path").readText()

    @Test fun retiredAccessoriesAreAbsentWhilePro3KeepsHrm() {
        for (number in AirPodsModels.all.flatMap { it.modelNumbers } + listOf("A3157", "A3158", "A2096", "")) {
            for (feature in listOf("heart_rate_sensor", "wired_audio", "crown_rotation")) {
                assertFalse("$number / $feature", AppRowVisibility.visible("ACTION", feature, null,
                    modelKnown = AirPodsModels.isKnown(number), capabilitySupported = false, modelNumber = number))
            }
        }
        assertTrue(AirPodsModels.of("A3063").capabilities.contains(Capability.HRM))
        assertFalse(source("AndroidManifest.xml").contains("AccessoryActivity"))
        assertFalse(source("res/layout/page_more.xml").contains("heart_rate_sensor"))
        assertFalse(source("res/layout/page_more.xml").contains("wired_audio"))
        assertFalse(source("res/layout/page_gestures.xml").contains("crown_rotation"))
        assertTrue(source("res/layout/page_connect.xml").contains("action:choose_paired_airpods"))
        assertTrue(AppRowVisibility.visible("ACTION", "choose_paired_airpods", null, false, false))
    }

    @Test fun unknownDiagnosticsAreNotSuccessOrAutomaticRepair() {
        assertEquals(DiagnosticLevel.UNKNOWN, DiagnosticReader.level(null))
        assertEquals(DiagnosticLevel.ISSUE, DiagnosticReader.level(false))
        assertEquals(DiagnosticLevel.OK, DiagnosticReader.level(true))
        assertFalse(DiagnosticReport().canRepair)
        val unknown = DiagnosticItem(DiagnosticKind.CONNECTION, 0, DiagnosticLevel.UNKNOWN, 0, DiagnosticAction.RECONNECT)
        val report = DiagnosticReport(listOf(unknown, DiagnosticReader.widget(null)))
        assertEquals(0, report.issueCount)
        assertEquals(2, report.unknownCount)
        assertFalse(report.canRepair)
        val disconnected = report.copy(items = listOf(unknown.copy(level = DiagnosticLevel.ISSUE)))
        assertTrue(disconnected.canRepair)
        assertFalse(disconnected.copy(busy = true).canRepair)
        val permissionOnly = DiagnosticReport(listOf(unknown.copy(level = DiagnosticLevel.ISSUE, action = DiagnosticAction.BLUETOOTH)))
        assertFalse("权限需要系统确认，不伪装成自动修好", permissionOnly.canRepair)
    }

    @Test fun widgetInspectionKeepsMissingUnsupportedAndUnreadableDistinct() {
        fun level(result: OfficialWidgetPatcher.Inspection) = DiagnosticReader.widget(result).level
        assertEquals(DiagnosticLevel.OPTIONAL, level(OfficialWidgetPatcher.Inspection()))
        assertEquals(DiagnosticLevel.OPTIONAL, level(OfficialWidgetPatcher.Inspection(unsupported = 1)))
        assertEquals(DiagnosticLevel.OK, level(OfficialWidgetPatcher.Inspection(current = 1)))
        assertEquals(DiagnosticLevel.ISSUE, level(OfficialWidgetPatcher.Inspection(repairable = 1)))
        assertEquals(DiagnosticLevel.UNKNOWN, level(OfficialWidgetPatcher.Inspection(current = 1, unreadable = 1)))
    }

    @Test fun scanIsReadOnlyAndRepairRequiresConsentAndReadback() {
        val model = source("java/me/hyperpods/bridge/ui/DiagnosticsModel.kt")
        val scan = model.substringAfter("fun scan() {").substringBefore("fun resumeRefresh()")
        assertTrue(scan.contains("if (report.busy) fullRefreshPending = true else work(false)"))
        assertFalse(model.contains("lastActionNotice"))
        assertTrue(model.contains("pendingActionResult"))
        val connection = model.substringAfter("fun beginConnectionRepair(").substringBefore("fun updateConnectionRepair")
        assertTrue(connection.contains("pendingActionResult = null"))
        assertTrue(model.contains("componentFailure"))
        val enqueue = model.substringAfter("private fun enqueueRead").substringBefore("override fun onCleared")
        assertTrue(enqueue.contains("if (operation?.updateComponent == true) componentFailure = operation.componentNotice"))
        val commit = model.indexOf("updates.value = DiagnosticReport(committedItems, notice = notice)")
        assertTrue(commit >= 0)
        assertTrue(model.indexOf("pendingActionResult = null", commit) > commit)
        val passive = model.substringAfter("fun resumeRefresh()").substringBefore("fun inspectWidget()")
        assertTrue(passive.contains("enqueueRead()"))
        assertFalse(passive.contains("work("))
        for (call in listOf("inspectFiles(", "repairFiles(", "repairWidget(", "inspectWidget(")) {
            assertFalse(call, scan.contains(call) || passive.contains(call))
        }
        val reader = model.substringAfter("internal object DiagnosticReader").substringBefore("internal class DiagnosticsModel")
        for (mutation in listOf("OfficialWidgetPatcher.run", "OfficialWidgetPatcher.inspect", "setToggle(", "ProcessBuilder(")) {
            assertFalse(mutation, reader.contains(mutation))
        }
        assertTrue(reader.contains("started == true"))
        val started = reader.indexOf("owner.isBridgeStarted")
        assertTrue(started >= 0 && started < reader.indexOf("owner.uiSnapshot"))
        assertTrue(started < reader.indexOf("owner.isConnected"))
        val repair = model.substringAfter("fun repairWidget()").substringBefore("fun refreshConnection()")
        assertTrue(model.contains("OfficialWidgetPatcher.Inspection = OfficialWidgetPatcher::inspect"))
        assertTrue(model.contains("OfficialWidgetPatcher.Result = OfficialWidgetPatcher::run"))
        val before = repair.indexOf("inspectFiles(context)")
        val write = repair.indexOf("repairFiles(context)")
        assertTrue(before >= 0 && before < write && write < repair.lastIndexOf("inspectFiles(context)"))
        assertTrue(repair.contains("before.repairable == 0"))
        assertTrue(model.contains("AndroidViewModel(application)"))
        assertTrue(model.contains("executor.shutdown()"))
        val activity = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        val confirmHelper = activity.substringAfter("private fun confirmDiagnosticAction(", "")
            .substringBefore("private fun handleDiagnosticAction(", "")
        assertTrue(confirmHelper.contains("showFloatingConfirmSheet("))
        assertTrue(confirmHelper.contains("messageRes = messageRes"))
        val readConsent = activity.substringAfter("DiagnosticAction.CHECK_WIDGET -> confirmDiagnosticAction(", "")
            .substringBefore("diagnosticsModel.inspectWidget()", "")
        assertTrue(readConsent.contains("messageRes = R.string.diag_widget_read_consent"))
        val repairConsent = activity.substringAfter("if (report.widgetRepairNeeded) {", "")
            .substringBefore("} else repair()", "")
        assertTrue(repairConsent.contains("confirmDiagnosticAction("))
        assertTrue(repairConsent.contains("messageRes = R.string.diag_widget_repair_consent"))
        assertTrue(activity.contains("if (!report.canRepair) return"))
        assertFalse(source("res/layout/page_about.xml").contains("action:patch_widget"))
    }

    @Test fun nativeCardTargetMustBeFreshAndBelongToAConnectedHeadset() {
        val before = WidgetPresentation.clock
        val now = 10_000_000L
        WidgetPresentation.clock = Clock.fixed(Instant.ofEpochMilli(now), ZoneOffset.UTC)
        try {
            val snapshot = BatterySnapshotStore.Snapshot(true, -1, -1, -1, "", "", now,
                deviceAddress = "ab:cd:ef:01:23:45")
            assertEquals("AB:CD:EF:01:23:45", NativeHubLauncher.targetAddress(snapshot))
            assertEquals("AB:CD:EF:01:23:45", NativeHubLauncher.targetAddress(snapshot.copy(connected = false, systemLinkUp = true)))
            assertNull(NativeHubLauncher.targetAddress(snapshot.copy(connected = false)))
            assertNull(NativeHubLauncher.targetAddress(snapshot.copy(updatedMs = 0)))
            assertNull(NativeHubLauncher.targetAddress(snapshot.copy(updatedMs = now - WidgetPresentation.STALE_AFTER_MS - 1)))
            for (address in listOf("", "AirPods Pro 2", "AA:BB", "AA:BB:CC:DD:EE:FF;id")) {
                assertNull(address, NativeHubLauncher.targetAddress(snapshot.copy(deviceAddress = address)))
            }
        } finally { WidgetPresentation.clock = before }
        assertEquals("com.milink.service", NativeHubLauncher.HOST)
        assertEquals("com.miui.circulate.world.CirculateWorldActivity", NativeHubLauncher.ACTIVITY)
        assertEquals("extra_device_id", NativeHubLauncher.EXTRA_DEVICE_ID)
    }

    @Test fun sharedCaseAlertDoesNotUseTheEarphoneProtocol() {
        val service = source("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        for (name in listOf("getToggle", "setToggle")) {
            val method = service.substringAfter("override fun $name(").substringBefore("return withBackend")
            assertTrue(name, method.contains("CaseBatteryAlertPreferences.FEATURE_ID"))
            assertTrue(name, method.contains("return "))
            assertFalse(name, method.contains("acquireBackend"))
            assertFalse(name, method.contains("backend."))
        }
        assertTrue(service.contains("registerOnSharedPreferenceChangeListener(caseAlertListener)"))
        assertTrue(service.contains("unregisterOnSharedPreferenceChangeListener(caseAlertListener)"))
        val page = source("java/me/hyperpods/bridge/xposed/NativeFeaturePageSession.kt")
        val renderer = source("java/me/hyperpods/bridge/xposed/NativeFeatureStateRenderer.kt")
        assertTrue(renderer.contains("Triple(KEY_CASE_ALERT, LOCAL_CASE_ALERT_ID"))
        assertTrue(renderer.contains("Triple(KEY_LID_POPUP, LOCAL_LID_POPUP_ID"))
        assertTrue(renderer.contains("val c = readControl()"))
        assertTrue(renderer.contains("c.getToggle(id)"))
        assertTrue(page.contains("id == LOCAL_CASE_ALERT_ID || id == LOCAL_LID_POPUP_ID || id == LOCAL_LID_ISLAND_ID"))
        assertTrue(page.contains("else if (local) api.setToggle(id, enabled)"))
        assertFalse(page.contains("CaseBatteryAlertPreferences.setEnabled"))
    }

    @Test fun widgetInspectionCannotWriteAndFailureMustRestoreTheDesktop() {
        val patcher = source("java/me/hyperpods/bridge/service/OfficialWidgetPatcher.kt")
        val inspection = patcher.substringAfter("fun inspect(context:").substringBefore("internal fun candidatePaths")
        for (mutation in listOf("force-stop", "writeBytes(", "suOk(\"cp", "run(context)")) {
            assertFalse(mutation, inspection.contains(mutation))
        }
        val engine = source("java/me/hyperpods/bridge/service/WidgetPatchEngine.kt")
        val engineInspection = engine.substringAfter("fun inspect():").substringBefore("fun run():")
        for (mutation in listOf("io.stop(", "io.write(", "io.copy(")) assertFalse(engineInspection.contains(mutation))
        assertTrue(engine.contains("finally {"))
        assertTrue(engine.contains("if (stopped) restored = runCatching { io.start(host) }"))
        val root = WidgetPatchSpec.FIND_ROOT
        val valid = "$root/maml/widget_123"
        val invalid = listOf("/elsewhere/widget_1", "$root/../widget_1", "$root/maml/widget_1.bak_hyperpods",
            "$root/maml/widget_1.preview", "$root/maml/widget_1;id", "$root/maml/widget_1\$(id)")
        assertEquals(listOf(valid), OfficialWidgetPatcher.candidatePaths((listOf(valid) + invalid).joinToString("\n")))
    }
}
