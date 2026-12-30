package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.backend.AppBatterySnapshot
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import org.junit.Assert.*
import org.junit.Test

/** Real coordination, ordinary state and recorded platform/wire edges; no private field patches. */
class SessionMediaCoordinatorTest {
    internal data class Wear(val address: String, val enabled: Boolean, val worn: Boolean,
        val peer: Boolean, val select: Boolean, val inCase: Boolean, val bothOut: Boolean)
    internal class Fixture : SessionMediaHost, SessionMediaPlayback, SessionMediaWire, SessionMediaRoutes {
        val state = SessionState().also {
            it.running.set(true); it.connected = true; it.controlReady = true; it.controlSessionId = 17L
            it.modelNumber = "A3049"; it.localMac = "00:11:22:33:44:55"; it.multiDeviceEnabled = true
            it.automaticAudioReturn = true // Existing-user policy; fresh-install migration is tested separately.
            it.appBatteryReport = AppBatterySnapshot(17L, 1L, AppBatterySnapshot.Slot(80, false),
                AppBatterySnapshot.Slot(75, false), AppBatterySnapshot.Slot(60, false))
        }
        val prefs = SessionSettingsControllerTest.Preferences()
        val jobs = linkedMapOf<String, () -> Unit>()
        val commands = mutableListOf<Pair<Int, List<Int>>>()
        // HpMediaStreaming can append while the replay thread counts recorded actions.
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val wear = mutableListOf<Wear>()
        val pauses = mutableListOf<Long>()
        var clock = 10_000L
        var onSleep: (Long) -> Unit = {}
        override var socketIdentity: Any? = Any()
        override var deviceAddress: String? = "AA:BB:CC:DD:EE:FF"
        override var multipointAvailable = true
        override var preciseRoutingAvailable = true
        var enhancementAccess = true
        var enhancementPaused = false
        override fun enhancementAccessAvailable() = enhancementAccess && !enhancementPaused
        override fun enhancementAccessResult() = when {
            !enhancementAccess -> AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED
            enhancementPaused -> AirPodsResult.ERR_NOT_READY
            else -> AirPodsResult.OK
        }
        override var owns = false
        override var audioSource: AACPManager.Companion.AudioSource? = null
        override fun forgetDisconnectedSource(expected: AACPManager.Companion.AudioSource) {
            if (audioSource === expected) audioSource = null
        }
        override var connectedDevices = emptyList<AACPManager.Companion.ConnectedDevice>()
        override var oldConnectedDevices = emptyList<AACPManager.Companion.ConnectedDevice>()
        var accepted = true
        var writeError: Throwable? = null
        var music = true
        var call = false
        var epoch = 7L
        var callbacks: SessionMediaCallbacks? = null
        var binds = 0
        var pauseCount = 0
        val resumeOnWear = mutableListOf<Boolean>()
        var playCount = 0
        var cleared = 0
        var yielded = 0
        var yieldedAgain = 0
        var lastYieldPause: Boolean? = null
        var notifications = 0
        var immediateAttempts = 0
        var starts = 0
        var activeRoute = false
        var exactPause = true
        var routeQuery: (((Boolean) -> Unit) -> Unit)? = null
        var pauseQuery: (((Boolean) -> Unit) -> Unit)? = null
        val resumedTokens = mutableListOf<String>()
        val cancelledTokens = mutableListOf<String>()
        val routeAddresses = mutableListOf<String>()
        override fun queryActiveRoute(address: String, reply: (Boolean) -> Unit) {
            routeAddresses += address
            routeQuery?.invoke(reply) ?: reply(activeRoute)
        }
        override fun pauseForPeer(token: String, reply: (Boolean) -> Unit) {
            pauseQuery?.invoke(reply) ?: reply(exactPause && music)
        }
        override fun cancelPeerResume(token: String) { cancelledTokens += token }
        override fun resumePeer(token: String) { resumedTokens += token }
        val coordinator = SessionMediaCoordinator(state, { prefs.api }, this, this, this, this,
            now = { clock }, launch = { name, action -> jobs[name] = action; Thread({}, name) },
            sleep = { clock += it; pauses += it; onSleep(it) })
        override fun notifyState() { notifications++ }
        override fun logState(reason: String) { events += "log:$reason" }
        override fun requestImmediateAttempt() { immediateAttempts++ }
        override fun startIfStopped() { starts++ }
        override fun bind(callbacks: SessionMediaCallbacks) { binds++; this.callbacks = callbacks }
        override fun start() { events += "media:start" }
        override fun isMusicActive() = music
        override fun isCommunicationActive() = call
        override fun isMusicReclaimCurrent(epoch: Long) = epoch == this.epoch
        override fun cancelTakeoverReplay() { epoch++; events += "cancel:playback" }
        override fun clearEarPause() { cleared++ }
        override fun resumeReclaimAfterWear() { events += "wear:resume" }
        override fun pauseIfPlaying(resumeOnWear: Boolean): Boolean {
            this.resumeOnWear += resumeOnWear
            if (music) pauseCount++
            return music
        }
        override fun playIfWePaused() { playCount++ }
        override fun clearMultipointState() { events += "clear:multipoint"; epoch++ }
        override fun beginTakeoverPlayback(): Long { epoch++; return epoch }
        override fun isTakeoverPlaybackCurrent(epoch: Long) = epoch == this.epoch
        override fun sendTakeoverPlay(epoch: Long, replayWhenPaused: Boolean): Boolean {
            check(epoch == this.epoch); playCount++; return true
        }
        override fun onYieldedAgain() { yieldedAgain++ }
        override fun onYieldedToPeer(pause: Boolean) { yielded++; lastYieldPause = pause; epoch++ }
        override fun observeRequestedPause() { events += "pause:observe" }
        override fun cancelPauseObservation() { events += "pause:cancel" }
        override fun sendControlCommand(identifier: Byte, value: Int) = sendControlCommand(identifier, byteArrayOf(value.toByte()))
        override fun sendControlCommand(identifier: Byte, value: ByteArray): Boolean {
            commands += (identifier.toInt() and 255) to value.map { it.toInt() and 255 }
            writeError?.let { throw it }
            return accepted
        }
        override fun sendMediaInformataion(mac: String, streamingState: Boolean) { events += "stream:$streamingState" }
        override fun sendSmartRoutingShowUI(mac: String) { events += "show" }
        override fun sendHijackRequest(mac: String) { events += "hijack" }
        var registrationResult: (String) -> Boolean = { true }
        override fun sendMediaInformationNewDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
            events += "new:$targetMacAddress"
            return registrationResult("new")
        }
        override fun sendAddTiPiDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
            events += "tipi:$targetMacAddress"
            return registrationResult("tipi")
        }
        override fun connectAudio() { events += "route:connect" }
        override fun ensurePhoneSignal() { events += "route:hfp" }
        override fun announcePeerHoldsAudio(address: String?, holds: Boolean, passive: Boolean, sharedIdle: Boolean) {
            events += "peer:$holds:$passive"
            if (sharedIdle) events += "shared:idle"
        }
        override fun publishWear(address: String, enabled: Boolean, worn: Boolean, peer: Boolean,
            select: Boolean, inCase: Boolean, bothOut: Boolean) {
            events += "wear:$worn:$bothOut:$select"
            wear += Wear(address, enabled, worn, peer, select, inCase, bothOut)
        }
        override fun multiDeviceStatus(enabled: Boolean) = "multi:$enabled"
        fun run(name: String) = jobs.getValue("HyperPods-$name")()
        fun ear(left: Int, right: Int) = coordinator.handleEarDetectionPacket(byteArrayOf(left.toByte(), right.toByte()))
        fun wearOne() { ear(2, 2); ear(0, 2); run("ear-dwell"); check(state.leftStablyWorn) }
    }

    @Test fun physicalWearEvidenceIsImmediateAndOnlyRealReportsRenewItsTime() {
        val f = Fixture()
        f.coordinator.onWearBattery(byteArrayOf(4, 0, 4, 0, 4, 0, 2, 4, 1, 68, 2, 1, 2, 1, 90, 2, 1), false)
        f.ear(0, 2)
        assertEquals(10_000L, f.state.wearObservedAtMs)
        assertTrue(f.state.wearReportLeft)
        assertFalse(f.state.wearReportRight)
        assertFalse(f.state.leftStablyWorn)
        f.run("ear-dwell")
        assertTrue(f.state.leftStablyWorn)
        assertEquals(10_000L, f.state.wearObservedAtMs)
        f.clock += 100L
        f.coordinator.onEarChargingChanged()
        assertEquals(10_000L, f.state.wearObservedAtMs)
        f.ear(0, 2)
        assertEquals(f.clock, f.state.wearObservedAtMs)
        f.clock += 100L
        f.ear(2, 0)
        assertEquals(f.clock, f.state.wearObservedAtMs)
        assertFalse(f.state.wearReportLeft)
        assertTrue(f.state.wearReportRight)
    }

    @Test fun invalidUnadmittedAndUnsupportedWearReportsCannotCreateEvidence() {
        val f = Fixture()
        f.coordinator.handleEarDetectionPacket(byteArrayOf(0))
        assertEquals(0L, f.state.wearObservedAtMs)
        f.state.controlReady = false
        f.ear(0, 0)
        assertEquals(0L, f.state.wearObservedAtMs)
        f.state.controlReady = true
        f.state.modelNumber = "unknown"
        f.ear(0, 0)
        assertEquals(0L, f.state.wearObservedAtMs)
    }

    @Test fun resetWithdrawsWearEvidenceAndChargingDoesNotFabricateAReport() {
        val f = Fixture()
        f.ear(0, 0)
        f.coordinator.resetEarSessionWear()
        assertEquals(0L, f.state.wearObservedAtMs)
        assertFalse(f.state.wearReportLeft)
        assertFalse(f.state.wearReportRight)
        f.clock += 100L
        f.coordinator.onEarChargingChanged()
        assertEquals(0L, f.state.wearObservedAtMs)
        f.ear(0, 0)
        f.state.advanceControlSession()
        assertEquals(0L, f.state.wearObservedAtMs)
        assertFalse(f.state.wearReportLeft)
        assertFalse(f.state.wearReportRight)
    }

    @Test fun knownCaseReportsCannotBecomeFindWearEvidence() {
        val f = Fixture()
        f.coordinator.onWearBattery(byteArrayOf(4, 0, 4, 0, 4, 0, 2, 4, 1, 68, 2, 1, 2, 1, 90, 2, 1), false)
        f.state.appBatteryReport = f.state.appBatteryReport.copy(
            left = AppBatterySnapshot.Slot(80, true))
        f.ear(0, 2)
        assertFalse(f.state.wearReportLeft)
        f.state.appBatteryReport = f.state.appBatteryReport.copy(
            left = AppBatterySnapshot.Slot(80, false))
        f.coordinator.onEarChargingChanged()
        f.clock += 100L
        f.ear(0, 2)
        assertFalse(f.state.wearReportLeft)
        f.ear(2, 2)
        f.ear(0, 2)
        assertTrue(f.state.wearReportLeft)
    }

    @Test fun unavailableRuntimePreservesPreferenceAndRejectsTakeoverWithoutConnecting() {
        val f = Fixture()
        f.multipointAvailable = false
        f.preciseRoutingAvailable = false
        f.coordinator.setMultiDeviceEnabled(true)
        assertTrue(f.state.multiDeviceDesired)
        assertFalse(f.state.multiDeviceEnabled)
        assertTrue(f.prefs.api.getBoolean(ProtocolSession.KEY_MULTI_DEVICE, false))
        assertTrue(f.prefs.api.getBoolean(ProtocolSession.KEY_VENDOR_SPOOF, false))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.coordinator.takeOverAudio())
        assertTrue(f.commands.isEmpty())
        assertEquals(0, f.immediateAttempts)
        assertFalse(f.events.any { it.startsWith("route:") })
        f.multipointAvailable = true
        f.preciseRoutingAvailable = true
        f.coordinator.refreshRuntimeCapabilities()
        assertTrue(f.state.multiDeviceEnabled)
        f.coordinator.setMultiDeviceEnabled(false)
        f.coordinator.refreshRuntimeCapabilities()
        assertFalse(f.state.multiDeviceDesired)
        assertFalse(f.state.multiDeviceEnabled)
    }

    @Test fun automaticConnectionOffBlocksPassiveTakeoverReconnectButAllowsExplicitReturn() {
        val f = Fixture()
        f.state.connected = false
        f.state.controlReady = false
        f.state.settings.automaticConnectionEnabled = false
        assertEquals(AirPodsResult.ERR_NOT_READY, f.coordinator.takeOverAudio(userInitiated = false))
        assertEquals(0, f.immediateAttempts)
        assertNull(f.state.pendingAudioTakeover)
        assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio(userInitiated = true))
        assertEquals(1, f.immediateAttempts)
        assertTrue(f.state.pendingAudioTakeover?.userInitiated == true)
    }

    @Test fun runtimeLossRevokesPendingPlaybackWithoutErasingDesiredPreference() {
        val f = Fixture()
        f.coordinator.takeOverAudio()
        assertTrue(f.jobs.containsKey("HyperPods-takeover"))
        val writes = f.commands.size
        f.multipointAvailable = false
        f.coordinator.refreshRuntimeCapabilities()
        f.run("takeover")
        assertEquals(writes, f.commands.size)
        assertTrue(f.state.multiDeviceDesired)
        assertFalse(f.state.multiDeviceEnabled)
        assertEquals(0, f.playCount)
    }

    @Test fun automaticSwitchingOffStillAllowsANewExplicitReturn() {
        val f = Fixture()
        f.coordinator.setMultiDeviceEnabled(false)
        assertEquals(AirPodsResult.ERR_NOT_READY, f.coordinator.takeOverAudio(false))
        assertTrue(f.commands.isEmpty())
        assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio(true))
        f.activeRoute = true
        f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
        f.run("takeover")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertEquals(0, f.playCount)
        assertFalse(f.state.multiDeviceDesired)
        assertFalse(f.state.multiDeviceEnabled)
    }

    @Test fun manualReturnWithAutomaticSwitchingOffStillHonorsRevocation() {
        for (boundary in listOf("runtime", "disable", "call")) {
            val f = Fixture()
            f.coordinator.setMultiDeviceEnabled(false)
            assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio(true))
            when (boundary) {
                "runtime" -> {
                    f.multipointAvailable = false
                    f.coordinator.refreshRuntimeCapabilities()
                    f.multipointAvailable = true
                }
                "disable" -> f.coordinator.setMultiDeviceEnabled(false)
                "call" -> f.call = true
            }
            f.run("takeover")
            assertEquals(boundary, 0, f.playCount)
            assertEquals(boundary, 1, f.commands.size)
        }
        val queued = Fixture()
        queued.coordinator.setMultiDeviceEnabled(false)
        queued.state.connected = false
        assertEquals(AirPodsResult.OK, queued.coordinator.takeOverAudio(true))
        assertNotNull(queued.state.pendingAudioTakeover)
        queued.multipointAvailable = false
        queued.coordinator.refreshRuntimeCapabilities()
        assertNull(queued.state.pendingAudioTakeover)
        assertEquals(AirPodsResult.ERR_NOT_READY, queued.coordinator.takeOverAudio(true))
    }

    @Test fun constructionHasNoPlatformWorkAndBindingIsExplicit() {
        val f = Fixture()
        assertEquals(0, f.binds); assertTrue(f.jobs.isEmpty()); assertTrue(f.events.isEmpty())
        assertTrue(f.commands.isEmpty()); assertEquals(0, f.notifications)
        f.coordinator.bindCallbacks()
        assertEquals(1, f.binds); assertNotNull(f.callbacks); assertTrue(f.jobs.isEmpty())
        val identity = SessionMediaCoordinator::class.java.declaredFields.map { it.name }
        for (name in listOf("connected", "controlReady", "controlSessionId", "airPodsDevice", "pendingControls")) {
            assertFalse("no parallel $name", identity.contains(name))
        }
    }

    @Test fun firstPacketSeedsAndDwellPromotesWithoutAutoplay() {
        val f = Fixture(); f.ear(0, 2)
        assertEquals(0, f.pauseCount); assertEquals(0, f.playCount); assertFalse(f.state.leftStablyWorn)
        f.run("ear-dwell")
        assertTrue(f.state.leftStablyWorn); assertEquals(0, f.pauseCount)
        assertTrue(f.coordinator.wearAllowsReclaim())
    }

    @Test fun putBackBeforeDebounceCancelsTheOldPause() {
        val f = Fixture(); f.wearOne(); f.playCount = 0
        f.ear(2, 2); f.ear(0, 2); f.run("ear-pause")
        assertEquals(0, f.pauseCount)
        val removed = Fixture(); removed.wearOne(); removed.ear(2, 2); removed.run("ear-pause")
        assertEquals(1, removed.pauseCount)
    }

    @Test fun disablingStoppingOrChangingSessionRevokesDelayedEarActions() {
        for (change in listOf("disable", "stop", "replace", "unready", "excluded")) {
            val f = Fixture(); f.wearOne(); f.playCount = 0; f.ear(2, 2)
            when (change) {
                "disable" -> f.coordinator.updateEarDetection(false)
                "stop" -> { f.state.running.set(false); f.state.connected = false; f.coordinator.resetEarSessionWear() }
                "replace" -> f.state.controlSessionId++
                "unready" -> f.state.controlReady = false
                "excluded" -> f.state.modelNumber = "A2096"
            }
            f.run("ear-pause"); assertEquals(change, 0, f.pauseCount)
        }
        val dwell = Fixture(); dwell.ear(2, 2); dwell.ear(0, 2); dwell.state.controlSessionId++
        dwell.run("ear-dwell"); assertFalse(dwell.state.leftStablyWorn)
    }

    @Test fun userContinuationIsNotForcedBackIntoAnOldPause() {
        val f = Fixture(); f.wearOne(); f.ear(2, 2)
        f.coordinator.onUserResumedAfterOurPause(); f.run("ear-pause")
        assertEquals(0, f.pauseCount); assertTrue(f.state.earPauseHeldByUser)
    }

    @Test fun pausedOrReplacedTakeoverCannotDispatchAnyDelayedPlayback() {
        for (change in listOf("pause", "stop", "session", "socket", "target", "playback", "unready", "excluded")) {
            val f = Fixture()
            assertEquals(AirPodsResult.OK, f.coordinator.takeOverAudio())
            assertEquals(listOf(0x01), f.commands.map { it.second.single() })
            f.onSleep = {
                when (change) {
                    "pause" -> f.coordinator.onPlaybackPaused()
                    "stop" -> f.state.running.set(false)
                    "session" -> f.state.controlSessionId++
                    "socket" -> f.socketIdentity = Any()
                    "target" -> f.deviceAddress = "11:22:33:44:55:66"
                    "playback" -> f.epoch++
                    "unready" -> f.state.controlReady = false
                    "excluded" -> f.state.modelNumber = "A2096"
                }
            }
            f.run("takeover")
            assertEquals(change, 0, f.playCount); assertEquals(change, 1, f.commands.size)
        }
    }

    @Test fun acceptedTakeoverKeepsBoundedRetriesAndNeverTurnsSpeakerMusicIntoSuccess() {
        val f = Fixture(); assertEquals(0, f.coordinator.takeOverAudio())
        val startedAt = f.clock
        assertEquals(listOf("route:connect", "route:hfp"), f.events.filter { it.startsWith("route:") })
        assertEquals(AirPodsResult.ERR_BUSY, f.coordinator.takeOverAudio())
        f.run("takeover")
        assertEquals(startedAt + 20_000L, f.clock)
        assertEquals(0, f.playCount); assertEquals(4, f.commands.size)
        assertTrue(f.commands.all { it.second == listOf(1) })
        assertEquals("failed", f.state.peerAudio.phase)
        assertEquals("切回尚未确认，请重试", f.state.statusMessage)
    }

    @Test fun failedClaimDoesNotErasePeerMemoryOrStartCooldown() {
        val f = Fixture(); f.state.peerHoldsAudio = true; f.accepted = false
        assertEquals(AirPodsResult.ERR_PROTOCOL, f.coordinator.takeOverAudio())
        assertTrue(f.state.peerHoldsAudio); assertEquals(0L, f.state.lastTakeOverAtMs)
        assertEquals(0L, f.state.holdOwnershipUntilMs); assertFalse(f.jobs.containsKey("HyperPods-takeover"))
        f.accepted = true; assertEquals(0, f.coordinator.takeOverAudio())
    }

    @Test fun callsProtectAutomaticReclaimAndLocalYield() {
        val f = Fixture(); f.call = true
        assertEquals(AirPodsResult.ERR_BUSY, f.coordinator.takeOverAudio(false))
        f.coordinator.onOwnershipToFalseRequest("peer", false)
        assertTrue(f.commands.isEmpty()); assertEquals(0, f.yielded)
        f.call = false
        f.audioSource = AACPManager.Companion.AudioSource(f.state.localMac, AACPManager.Companion.AudioSourceType.CALL)
        f.coordinator.onOwnershipChangeReceived(false)
        assertTrue(f.commands.isEmpty()); assertEquals(0, f.yielded)
    }

    @Test fun peerYieldKeepsDeduplicationQuietWindowAndNoRouteDisconnect() {
        val f = Fixture()
        val peer = "11:22:33:44:55:66"
        f.audioSource = AACPManager.Companion.AudioSource(peer, AACPManager.Companion.AudioSourceType.MEDIA)
        f.connectedDevices = listOf(AACPManager.Companion.ConnectedDevice(peer, 0, 1, null))
        f.coordinator.onOwnershipChangeReceived(false)
        assertTrue(f.state.peerHoldsAudio); assertEquals(true, f.lastYieldPause)
        assertEquals(1, f.yielded); assertFalse(f.coordinator.autoReclaimAllowed())
        f.clock += 200; f.coordinator.onOwnershipChangeReceived(false)
        assertEquals(1, f.yielded); assertEquals(1, f.yieldedAgain)
        f.clock += 3001; assertTrue(f.coordinator.autoReclaimAllowed())
        assertEquals(listOf(listOf(0)), f.commands.map { it.second })
        assertTrue(f.events.none { it == "route:connect" })
    }

    @Test fun stalePlaybackEpochAndDisabledMultipointCannotClaimANewTarget() {
        val f = Fixture(); f.state.settings.earDetection = false
        val old = f.epoch; f.epoch++; f.state.controlSessionId++; f.deviceAddress = "11:22:33:44:55:66"
        f.coordinator.onMusicReclaimRequested(old); assertTrue(f.commands.isEmpty())
        assertEquals(0, f.coordinator.setMultiDeviceEnabled(false))
        f.coordinator.onMusicReclaimRequested(f.epoch); f.coordinator.onOwnershipChangeReceived(false)
        assertTrue(f.commands.isEmpty()); assertFalse(f.state.peerHoldsAudio)
        assertEquals(false, f.prefs.saved["vendor_id_spoof"])
    }

    @Test fun streamingCallbackReturnsUnderWriteLockAndRechecksThePlaybackEdge() {
        val worker = SessionMediaCoordinator::class.java.getDeclaredField("streamingWorker")
            .apply { isAccessible = true }.get(null) as java.util.concurrent.ExecutorService
        for (change in listOf("replacement", "call", "pause", "normal")) {
            val f = Fixture()
            val callback = java.util.concurrent.FutureTask<Unit> { f.coordinator.onMediaStreamingChanged(true) }
            synchronized(f.state.pendingControls) {
                Thread(callback).start()
                callback.get(2, java.util.concurrent.TimeUnit.SECONDS)
                when (change) {
                    "replacement" -> f.state.advanceControlSession()
                    "call" -> f.call = true
                    "pause" -> f.music = false
                }
            }
            worker.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(change, if (change == "normal") 1 else 0, f.events.count { it == "stream:true" })
        }
    }

    @Test fun preAdmissionMediaAndEarCallbacksHaveNoDeviceEffects() {
        for (model in listOf("", "A2096", "A3140", "A3049")) {
            val f = Fixture(); f.state.modelNumber = model; f.state.controlReady = model != "A3049"
            f.ear(0, 0)
            f.coordinator.onMediaStreamingChanged(true)
            f.coordinator.onOwnershipChangeReceived(false)
            f.coordinator.onOwnershipToFalseRequest("peer", false)
            f.coordinator.onConnectedDevicesReceived(emptyList())
            f.coordinator.onPeerIdentityChanged()
            f.coordinator.syncPeerHoldsAudioToBridge()
            f.coordinator.refreshPeerCallState()
            assertTrue(model, f.commands.isEmpty()); assertTrue(model, f.events.isEmpty())
            assertTrue(model, f.wear.isEmpty()); assertTrue(model, f.jobs.isEmpty())
            assertEquals(0, f.pauseCount); assertFalse(f.state.earStateInitialized)
        }
    }

    @Test fun targetChangeDropsPeerMemoryButSameAddressRetainsIt() {
        val f = Fixture(); val address = f.deviceAddress!!
        f.prefs.saved[ProtocolSession.KEY_DEVICE_MAC] = address
        f.state.peerHoldsAudio = true; f.state.otherDeviceTookOver = true
        f.state.peerHoldsAudioAtMs = 1234L
        f.coordinator.selectTarget(address.lowercase())
        assertTrue(f.state.peerHoldsAudio); assertTrue(f.state.otherDeviceTookOver)
        f.coordinator.selectTarget("11:22:33:44:55:66")
        assertFalse(f.state.peerHoldsAudio); assertFalse(f.state.otherDeviceTookOver)
        assertEquals(0L, f.state.peerHoldsAudioAtMs)
        assertEquals(false, f.prefs.saved[ProtocolSession.KEY_PEER_HOLDS_AUDIO])
    }
}
