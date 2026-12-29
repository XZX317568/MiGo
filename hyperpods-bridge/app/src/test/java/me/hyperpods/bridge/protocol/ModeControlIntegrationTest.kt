package me.hyperpods.bridge.protocol

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/** Wiring guards complement the behavioural writer/recovery tests at Android-only boundaries. */
class ModeControlIntegrationTest {
    private fun source(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/main/java/me/hyperpods/bridge/$path")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("Android source not found: $path")
    }

    private fun body(text: String, marker: String, next: String): String {
        val start = text.indexOf(marker)
        assertTrue("missing $marker", start >= 0)
        val end = text.indexOf(next, start + marker.length)
        assertTrue("missing next boundary $next", end > start)
        return text.substring(start, end)
    }

    @Test fun modeActionDelegatesOneWriteWithoutChangingOtherSettings() {
        val text = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val action = body(text, "fun setNoiseMode(mode: Int)", "fun settleUiNoiseMode()")
        assertEquals(1, action.split("modeWriter.request(").size - 1)
        for (forbidden in listOf("aacp.send", "OWNS_CONNECTION", "ONE_BUD_ANC_MODE", "ALLOW_OFF_OPTION", "prefs.edit", "takeOverAudio(")) {
            assertFalse("mode selection has an unrelated side effect: $forbidden", action.contains(forbidden))
        }
        val port = body(text, "private val modeWriter =", "private var preferredNoiseMode:")
        assertTrue(port.contains("LISTENING_MODE.value"))
        assertTrue(port.contains("aacp.sendDataPacket"))
        assertFalse("socket sends must not be optimistic acknowledgements", port.contains("sendControlCommand("))
    }

    @Test fun sharedPrerequisitesAreNotReappliedFromStaleHostPreferences() {
        assertTrue(BoolFeature.ALLOW_OFF.readbackOwned)
        assertTrue(BoolFeature.ONE_BUD_ANC.readbackOwned)
        assertTrue(BoolFeature.HEARING_ASSIST.readbackOwned)
        val text = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val f = SessionSettingsControllerTest.Fixture()
        f.prefs.saved["allow_off"] = false
        f.prefs.saved["one_bud_anc"] = true
        f.prefs.saved["hearing_assist"] = true
        f.controller.replaySavedSettings()
        val ids = f.wire.commands.map { it.first }
        for (feature in listOf(BoolFeature.ALLOW_OFF, BoolFeature.ONE_BUD_ANC, BoolFeature.HEARING_ASSIST)) {
            assertFalse(ids.contains(feature.cmd.value.toInt() and 255))
        }
        assertEquals(0, f.prefs.commits)
        for (feature in listOf(BoolFeature.ALLOW_OFF, BoolFeature.ONE_BUD_ANC, BoolFeature.HEARING_ASSIST)) {
            f.report(feature.cmd.value.toInt(), 1)
            assertTrue(f.reportedBooleanFeatures.contains(feature))
            assertEquals(true, f.prefs.saved[feature.prefKey])
        }
        assertEquals(ids, f.wire.commands.map { it.first })
        val handshake = body(text, "private fun startHandshake(", "private fun startReader(")
        assertFalse("control recovery preserves hearing-aid configuration", handshake.contains("ControlCommandIdentifiers.HEARING_AID"))
    }

    @Test fun existingSystemLinkIsObservedBeforeRecoveryDecision() {
        val text = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val loop = body(text, "private fun tryConnectLoop(loopGeneration: Long)", "private fun aclLooksGone()")
        assertTrue(loop.contains("val systemReading = if (device != null) queryDeviceConnected(device)"))
        val observe = loop.indexOf("applyDiscoveredSystemLink(device, systemReading)")
        assertTrue(observe >= 0 && observe < loop.indexOf("connectionPolicy.canOpen("))
        val update = body(text, "private fun updateSystemLink(", "private fun requireCaseConnected(")
        assertTrue(update.indexOf("if (up == null && !targetChanged) return@synchronized") in
            0 until update.indexOf("connectionPolicy.observeSystemLink("))
        val query = body(text, "private fun queryDeviceConnected(", "private fun isAirPodsName(")
        assertTrue(query.contains("null"))
        assertFalse("unknown Bluetooth link cannot authorize reconnect", query.contains("true //"))
    }

    @Test fun recoveryDoesNotEnableTheAudioWatchdog() {
        val text = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val media = SessionMediaCoordinatorTest.Fixture(); media.music = false
        media.coordinator.syncPeerHoldsAudioToBridge()
        assertTrue(media.events.contains("peer:false:true"))
        media.state.connectionPolicy.noteControlRequested(media.clock)
        media.events.clear(); media.coordinator.syncPeerHoldsAudioToBridge()
        assertTrue("control recovery cannot authorize A2DP", media.events.contains("peer:false:true"))
        media.music = true; media.events.clear(); media.coordinator.syncPeerHoldsAudioToBridge()
        assertTrue(media.events.contains("peer:false:false"))
        assertTrue(media.commands.isEmpty()); assertEquals(0, media.starts)
        val f = SessionSettingsControllerTest.Fixture()
        assertTrue(f.controller.applyHoldAndStemToHeadset())
        assertTrue(f.wire.commands.isEmpty())
        assertEquals(listOf(true, true, true, false), f.wire.stem.single())
        assertEquals(0, f.starts)
        val connect = body(text, "private fun connectDevice(", "private fun isCurrentControlSession(")
        assertFalse("physical connect cannot attach audio before identification", connect.contains("connectAudio("))
        assertFalse(connect.contains("ensurePhoneSignal"))
        assertFalse(connect.contains("takeOverAudio("))
        val admission = body(text, "private fun tryControlAdmission(", "private fun startHandshake(")
        assertTrue(admission.contains("!state.identityHandshakeComplete || !AirPodsModels.isKnown(modelNumber)"))
        assertTrue(admission.contains("if (mayAttachCurrentAudio())"))
    }

    @Test fun oldReadersAndHandshakesCannotOperateOnTheReplacementSession() {
        val f = AacpSessionTransportTest.Fixture(); val replacement = AacpSessionTransportTest.Socket()
        f.onPause = { f.active = replacement; f.session++; f.transport.admit(replacement) }
        f.runHandshake()
        assertEquals(0, f.ready); assertTrue(f.failures.isEmpty())
        assertSame(replacement, f.transport.socket); assertEquals(0, replacement.closes)
        assertEquals(3, f.commands.size)
    }

    @Test fun aBlockingConnectRetainsOwnershipAndRechecksTheProbeBudget() {
        val text = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        val probe = body(text, "fun requestBatteryProbe(address: String? = null): Boolean", "val connectedDeviceAddress:")
        assertTrue(probe.contains("!connected && !connectInProgress"))
        assertTrue(probe.contains("automaticFor(preferenceTarget()) && multiDeviceDesired"))
        val loop = body(text, "private fun tryConnectLoop(loopGeneration: Long)", "private fun aclLooksGone()")
        assertTrue(loop.contains("connectInProgress = true"))
        assertTrue(loop.contains("if (connectionPolicy.probeConnectBudgetMs(android.os.SystemClock.elapsedRealtime()) == 0L) break"))
        // Failure settlement now follows cleanup in the same lock; it need not close the block immediately.
        assertTrue(Regex("""finally\s*\{\s*synchronized\(pendingControls\)\s*\{\s*if \(state.connectLoopGeneration != loopGeneration\) return@synchronized\s*connectInProgress = false\b""").containsMatchIn(loop))
        val connect = body(text, "private fun connectDevice(", "private fun isCurrentControlSession(")
        val f = AacpSessionTransportTest.Fixture(); val socket = AacpSessionTransportTest.Socket()
        var budgetReads = 0
        assertTrue(f.transport.connect(socket) { budgetReads++; null })
        assertTrue(budgetReads >= 3)
        assertEquals(1, socket.connects); assertEquals(0, socket.closes)
        val acceptance = connect.substringAfter("discard connected socket from superseded attempt")
        val budgetCheck = acceptance.indexOf("if (probeConnectBudgetMs() == 0L)")
        assertTrue(budgetCheck >= 0 && budgetCheck < acceptance.indexOf("transport.admit(sock)"))
        val helper = body(text, "private fun probeConnectBudgetMs()", "private fun connectDevice(")
        assertTrue(helper.contains("connectionPolicy.observeInUse(isSurfaceInUse(), now)"))
        assertTrue("the current user preference must constrain the probe budget",
            helper.contains("connectionPolicy.probeConnectBudgetMs(now, automaticFor(preferenceTarget()))"))
    }

    @Test fun explicitOffRestoresLegacyPermissionAndBothUisUseTheService() {
        val service = source("service/AirPodsControlService.kt")
        val action = body(service, "private fun requestNoiseMode(", "private fun liveBattery(")
        assertTrue(action.contains("backend.ensureOffModeForSession(scope.session, scope.address)"))
        assertTrue(action.indexOf("ensureOffModeForSession") < action.indexOf("modeScheduler.request"))
        val permission = body(SourceTree.unit(SourceUnit.PROTOCOL_SESSION), "fun ensureOffModeForSession(", "fun setNoiseMode(mode:")
        assertTrue(permission.contains("submitControl(\"setBoolFeature:allow_off\", queueWhileHandshaking = false)"))
        assertTrue(permission.contains("OffModePermission.ensure("))
        assertTrue(action.contains("if (code != AirPodsResult.OK) return rejected(code)"))
        val tick = body(service, "private val modeTick", "private fun requestNoiseMode(")
        assertFalse("saved permission is not current-session evidence", tick.contains("!backend.boolFeature("))
        val session = SourceTree.unit(SourceUnit.PROTOCOL_SESSION)
        assertTrue(session.contains("val allowOff = offModePermittedInSession()"))
        assertTrue(session.contains("SharedSettingPermission.booleanValue("))
        assertTrue(tick.contains("backend.setNoiseModeForSession(it, scope.session, scope.address)"))
        assertFalse(tick.contains("backend.setNoiseMode(it)"))
        val settings = SourceTree.unit(SourceUnit.SETTINGS_INJECTOR)
        val nativeAction = body(settings, "private fun applyNoiseMode(", "private fun modeLabel(")
        assertFalse(nativeAction.contains("!c.getToggle(\"allow_off\")"))
        assertFalse(nativeAction.contains("requestConnect("))
        // 2026-10-21（OI-K82 收口）：不再是写死的 `View.VISIBLE`，而是**三态**——
        // 只有确认 allowOff=false 才隐藏「关闭」格；读不到（null）保持可见，
        // 这样既不会出现"点了必然失败"的假控件，也不会在冷启动那一瞬四格变三格。
        assertTrue(
            nativeAction.contains("val visibility = if (allowOff == false) View.GONE else View.VISIBLE")
        )
        // 2026-10-27（OI-K173）：App 分段按 allow_off 三态决定「关闭」格是否出现；但绘制路径
        // 保留可见性与操作许可的区别；未知设置可见但不可点，绘制路径不直接打 Binder。
        val app = source("ui/IosSegmented.kt")
        assertTrue(app.contains("offAvailable = offSegmentVisible(allowOff)"))
        assertTrue(app.contains("offActionAllowed = offSegmentEnabled(allowOff)"))
        assertTrue(app.contains("val requiresOffPermission = HpControlBus.supportsCapability(Capability.OFF_MODE_PERMISSION.name)"))
        assertFalse(app.contains("it.getToggle(\"allow_off\")"))
        val controlBus = source("ui/HpControlBus.kt")
        val displayPermission = body(controlBus, "fun allowOffOrNull(): Boolean?", "fun attach(")
        assertTrue(displayPermission.contains("presentationSnapshot() ?: return allowOffSnapshot"))
        assertTrue(displayPermission.contains("SharedSettingUi.from(frame, \"allow_off\")"))
        assertFalse("painting permission must not trigger another service read", displayPermission.contains("read("))
        val observation = body(controlBus, "private fun observeNow()", "private fun observeSettings()")
        assertTrue("nested observation must publish the newly accepted state",
            observation.contains("SharedSettingUi.from(settingsSnapshot, \"allow_off\")"))
        assertFalse("a boolean IPC fallback cannot establish current-session permission",
            controlBus.contains("it.getToggle(\"allow_off\")"))
        val appAction = body(app, "private fun select(", "override fun onAttachedToWindow()")
        assertTrue(appAction.contains("HpControlBus.selectNoiseMode(mode)"))
        val bus = source("ui/HpControlBus.kt")
        val request = body(bus, "internal fun selectNoiseMode(", "@Volatile")
        assertTrue(request.indexOf("val code = write") < request.indexOf("pendingMode = if (code == 0) mode else null"))
    }

    @Test fun boolWritesUseTransactionalWriterWithoutChangingReadbackOwnership() {
        val f = SessionSettingsControllerTest.Fixture()
        val feature = BoolFeature.ALLOW_OFF
        assertEquals(me.hyperpods.bridge.AirPodsResult.OK, f.controller.setBoolFeature(feature.id, true))
        assertEquals(listOf((feature.cmd.value.toInt() and 255) to listOf(1)), f.wire.commands)
        assertEquals(mapOf(feature.prefKey to true), f.prefs.saved)
        assertEquals(1, f.prefs.commits)
        assertTrue(f.reportedBooleanFeatures.isEmpty())
        assertEquals(0, f.starts)
        assertTrue(feature.readbackOwned)
    }

    @Test fun synchronousSwitchAndMaskRejectHandshakeRatherThanReportPrematureSuccess() {
        val backend = source("backend/ProtocolAirPodsBackend.kt")
        val bool = body(backend, "override fun setBoolFeature(", "override fun boolFeatureIds()")
        assertTrue(bool.contains("queueWhileHandshaking = false"))
        val mask = body(backend, "override fun setLongPressNoiseModes(", "override fun pressHoldLeft()")
        assertTrue(mask.contains("queueWhileHandshaking = false"))
        assertEquals(ControlSubmitPolicy.SubmitDecision.REJECT_NOT_READY,
            ControlSubmitPolicy.decideSubmit(connected = true, controlReady = false, queueWhileHandshaking = false))
        val f = SessionSettingsControllerTest.Fixture()
        f.connected = false
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_NOT_CONNECTED, f.controller.setLongPressNoiseModes(6))
        assertTrue(f.wire.commands.isEmpty()); assertEquals(0, f.starts)
    }

    @Test fun holdConfigurationOnlySavesAfterBothCommandsAndNeverLaunchesAssistant() {
        val f = SessionSettingsControllerTest.Fixture(); f.prepareCompositeReadbacks()
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_INVALID_ARG, f.controller.setPressHoldLeft(-1))
        assertTrue(f.wire.commands.isEmpty())
        f.wire.stemAccepted = false
        assertEquals(me.hyperpods.bridge.AirPodsResult.ERR_PROTOCOL, f.controller.setPressHoldLeft(1))
        assertEquals(0, f.state.pressHoldLeft)
        assertEquals(0, f.state.pressHoldRight)
        // The failure marker survives service recreation; neither new action is saved.
        assertEquals(mapOf("press_hold_pair_uncertain" to true), f.prefs.saved)
        assertEquals(1, f.prefs.commits)
        assertEquals(listOf(0x16 to listOf(5, 1)), f.wire.commands)
        assertEquals(listOf(listOf(true, true, true, true)), f.wire.stem)
        assertEquals(0, f.starts)
    }
}
