package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSource
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.AudioSourceType
import me.hyperpods.bridge.protocol.bluetooth.AACPManager.Companion.ConnectedDevice
import org.junit.Assert.*
import org.junit.Test

/** Execute every public entry against the same real coordination and report/route boundary. */
class UnifiedAudioReturnTest {
    private val peer = "11:22:33:44:55:66"

    private fun remote(f: SessionMediaCoordinatorTest.Fixture, address: String = peer) {
        f.audioSource = AudioSource(address, AudioSourceType.MEDIA)
        f.connectedDevices = listOf(ConnectedDevice(address, 0, 1, null))
        f.coordinator.onAudioSourceReceived(byteArrayOf())
    }

    private fun request(f: SessionMediaCoordinatorTest.Fixture, entry: String): Int = when (entry) {
        "scoped" -> f.coordinator.returnAudio(f.deviceAddress!!, f.state.controlSessionId, f.state.peerAudio.generation)
        "automatic" -> f.coordinator.takeOverAudio(false)
        else -> f.coordinator.takeOverAudio(true)
    }

    private fun run(f: SessionMediaCoordinatorTest.Fixture, entry: String) =
        f.run(if (entry == "scoped") "peer-return" else "takeover")

    @Test fun speakerAndOtherHeadsetPlaybackNeverSatisfyAnyEntry() {
        for (entry in listOf("scoped", "legacy", "automatic")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            remote(f)
            f.music = true
            f.activeRoute = false // The phone is playing, but not to the selected AirPods.
            assertEquals(entry, AirPodsResult.OK, request(f, entry))
            f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
            run(f, entry)
            assertEquals(entry, if (entry == "automatic") "idle" else "failed", f.state.peerAudio.phase)
            assertNotEquals(entry, "已切回手机", f.state.statusMessage)
            assertTrue(entry, f.routeAddresses.isNotEmpty())
            assertTrue(entry, f.routeAddresses.all { it == f.deviceAddress })
            assertEquals(entry, 0, f.playCount)
        }
    }

    @Test fun freshLocalEvidenceRetriesOnlyRoutingWhileBluetoothCatchesUp() {
        for (entry in listOf("scoped", "legacy", "automatic")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            remote(f)
            val start = f.clock
            assertEquals(entry, AirPodsResult.OK, request(f, entry))
            f.onSleep = {
                if (f.clock == start + 500) f.coordinator.onOwnershipChangeReceived(true)
                if (f.clock >= start + 3_500) f.activeRoute = true
            }
            run(f, entry)
            assertEquals(entry, "confirmed", f.state.peerAudio.phase)
            assertEquals(entry, 3, f.events.count { it == "route:connect" })
            assertEquals(entry, 1, f.commands.count { it.second == listOf(1) })
            assertEquals(entry, 1, f.events.count { it == "hijack" })
            assertEquals(entry, 1, f.events.count { it == "show" })
            assertEquals(entry, 0, f.playCount)
        }
    }

    @Test fun aContradictorySourceRestoresTheRemainingBoundedClaimAttempts() {
        val f = SessionMediaCoordinatorTest.Fixture()
        remote(f)
        val start = f.clock
        assertEquals(AirPodsResult.OK, request(f, "scoped"))
        f.onSleep = {
            when (f.clock - start) {
                500L -> f.coordinator.onOwnershipChangeReceived(true)
                2_000L -> remote(f)
            }
        }
        run(f, "scoped")
        assertEquals("failed", f.state.peerAudio.phase)
        assertEquals(4, f.events.count { it == "route:connect" })
        assertEquals(3, f.events.count { it == "hijack" })
        assertEquals(start + 20_000, f.clock)
    }

    @Test fun freshHeadsetReportAndMatchingRouteConfirmAllEntries() {
        for (entry in listOf("scoped", "legacy", "automatic")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            remote(f)
            f.activeRoute = true
            assertEquals(entry, AirPodsResult.OK, request(f, entry))
            assertEquals(entry, "requesting", f.state.peerAudio.phase)
            assertNotEquals(entry, "已切回手机", f.state.statusMessage)
            f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
            run(f, entry)
            assertEquals(entry, "confirmed", f.state.peerAudio.phase)
            assertEquals(entry, "已切回手机", f.state.statusMessage)
            assertEquals(entry, 0, f.playCount)
        }
    }

    @Test fun cachedOwnershipAndCurrentTargetRouteStillNeedANewHeadsetReport() {
        for (entry in listOf("scoped", "legacy", "automatic")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            remote(f)
            f.coordinator.onOwnershipChangeReceived(true)
            f.owns = true
            f.activeRoute = true
            assertEquals(entry, AirPodsResult.OK, request(f, entry))
            run(f, entry)
            assertEquals(entry, if (entry == "automatic") "idle" else "failed", f.state.peerAudio.phase)
        }
    }

    @Test fun lateRouteRepliesCannotSurviveRevocationOrATargetGenerationChange() {
        for (entry in listOf("scoped", "legacy", "automatic"))
            for (change in listOf("call", "session", "socket", "target", "peer", "access", "pause")) {
                val f = SessionMediaCoordinatorTest.Fixture()
                remote(f)
                assertEquals(AirPodsResult.OK, request(f, entry))
                f.routeQuery = { reply ->
                    when (change) {
                        "call" -> f.call = true
                        "session" -> f.state.controlSessionId++
                        "socket" -> f.socketIdentity = Any()
                        "target" -> f.deviceAddress = "AA:BB:CC:DD:EE:11"
                        "peer" -> remote(f, "11:22:33:44:55:77")
                        "access" -> f.enhancementAccess = false
                        "pause" -> f.coordinator.onPlaybackPaused()
                    }
                    reply(true)
                }
                f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
                run(f, entry)
                assertNotEquals("$entry/$change", "confirmed", f.state.peerAudio.phase)
                assertTrue("$entry/$change", f.resumedTokens.isEmpty())
                assertEquals("$entry/$change", 0, f.playCount)
            }
    }

    @Test fun localActivationIsRequiredBeforeAnyReturnOrPolicyWrite() {
        val f = SessionMediaCoordinatorTest.Fixture()
        remote(f)
        f.prefs.saved.clear()
        f.enhancementAccess = false
        for (entry in listOf("scoped", "legacy", "automatic"))
            assertEquals(entry, AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED, request(f, entry))
        assertEquals(AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED, f.coordinator.setMultiDeviceEnabled(true))
        assertEquals(AirPodsResult.ERR_ENHANCEMENT_NOT_ENABLED, f.coordinator.setAutomaticAudioReturnEnabled(true))
        assertTrue(f.commands.isEmpty())
        assertTrue(f.jobs.isEmpty())
        assertTrue(f.prefs.saved.isEmpty())
    }

    @Test fun pausedEnhancementReportsPauseBeforeAnyReturnOrPolicyWrite() {
        val f = SessionMediaCoordinatorTest.Fixture()
        remote(f)
        f.prefs.saved.clear()
        f.enhancementPaused = true
        for (entry in listOf("scoped", "legacy", "automatic"))
            assertEquals(entry, AirPodsResult.ERR_NOT_READY, request(f, entry))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.coordinator.setMultiDeviceEnabled(true))
        assertEquals(AirPodsResult.ERR_NOT_READY, f.coordinator.setAutomaticAudioReturnEnabled(true))
        assertTrue(f.commands.isEmpty())
        assertTrue(f.jobs.isEmpty())
        assertTrue(f.prefs.saved.isEmpty())
    }

    @Test fun disablingMultipointAfterAccessLossRevokesPendingReturnAndItsExactResume() {
        for (paused in listOf(false, true)) {
            val f = SessionMediaCoordinatorTest.Fixture()
            f.wearOne()
            remote(f)
            f.coordinator.onOwnershipChangeReceived(false)
            val token = f.state.peerAudio.interruption
            assertNotNull(token)
            assertEquals(AirPodsResult.OK, request(f, "scoped"))
            val commands = f.commands.toList()
            val routeActions = f.events.filter { it.startsWith("route:") }
            val playCount = f.playCount
            val epoch = f.epoch
            f.enhancementAccess = paused
            f.enhancementPaused = paused
            assertEquals(AirPodsResult.OK, f.coordinator.setMultiDeviceEnabled(false))
            run(f, "scoped")
            assertFalse(f.state.multiDeviceDesired)
            assertFalse(f.state.multiDeviceEnabled)
            assertEquals(false, f.prefs.saved[ProtocolSession.KEY_MULTI_DEVICE])
            assertEquals(false, f.prefs.saved[ProtocolSession.KEY_VENDOR_SPOOF])
            assertNull(f.state.pendingAudioTakeover)
            assertNull(f.state.peerAudio.interruption)
            assertTrue(token in f.cancelledTokens)
            assertTrue(f.epoch > epoch)
            assertEquals(commands, f.commands)
            assertEquals(routeActions, f.events.filter { it.startsWith("route:") })
            assertEquals(playCount, f.playCount)
            assertTrue(f.resumedTokens.isEmpty())
            assertTrue("ordinary control remains connected", f.state.connected)
        }
    }

    @Test fun disablingEitherPolicyAfterAccessLossRemovesQueuedAutomaticReturn() {
        for (paused in listOf(false, true)) for (policy in listOf("multipoint", "automatic")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            f.state.connected = false
            f.state.controlReady = false
            assertEquals(AirPodsResult.OK, request(f, "automatic"))
            assertNotNull(f.state.pendingAudioTakeover)
            val attempts = f.immediateAttempts
            val epoch = f.epoch
            f.enhancementAccess = paused
            f.enhancementPaused = paused
            val result = if (policy == "multipoint") f.coordinator.setMultiDeviceEnabled(false)
                else f.coordinator.setAutomaticAudioReturnEnabled(false)
            assertEquals("$policy/paused=$paused", AirPodsResult.OK, result)
            assertNull(f.state.pendingAudioTakeover)
            assertTrue(f.epoch > epoch)
            assertEquals(attempts, f.immediateAttempts)
            assertTrue(f.commands.isEmpty())
            assertTrue(f.jobs.isEmpty())
            assertFalse(f.events.any { it.startsWith("route:") })
            assertEquals(0, f.playCount)
        }
    }

    @Test fun disablingAutomaticPolicyAfterAccessLossCancelsActiveAutomaticReturn() {
        for (paused in listOf(false, true)) {
            val f = SessionMediaCoordinatorTest.Fixture()
            f.wearOne()
            remote(f)
            f.coordinator.onOwnershipChangeReceived(false)
            val token = f.state.peerAudio.interruption
            assertNotNull(token)
            assertEquals(AirPodsResult.OK, request(f, "automatic"))
            val commands = f.commands.toList()
            val routeActions = f.events.filter { it.startsWith("route:") }
            val playCount = f.playCount
            f.enhancementAccess = paused
            f.enhancementPaused = paused
            assertEquals(AirPodsResult.OK, f.coordinator.setAutomaticAudioReturnEnabled(false))
            run(f, "automatic")
            assertFalse(f.state.automaticAudioReturn)
            assertEquals(false, f.prefs.saved[SessionMediaCoordinator.KEY_AUTOMATIC_AUDIO_RETURN])
            assertEquals("idle", f.state.peerAudio.phase)
            assertNull(f.state.peerAudio.interruption)
            assertTrue(token in f.cancelledTokens)
            assertEquals(commands, f.commands)
            assertEquals(routeActions, f.events.filter { it.startsWith("route:") })
            assertTrue(f.resumedTokens.isEmpty())
            assertEquals(playCount, f.playCount)
        }
    }

    @Test fun disablingAutomaticPolicyInvalidatesDeferredPlaybackEvenIfEnabledAgain() {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.wearOne()
        remote(f)
        val oldPlaybackEpoch = f.epoch
        assertEquals(AirPodsResult.OK, f.coordinator.setAutomaticAudioReturnEnabled(false))
        assertFalse(f.isMusicReclaimCurrent(oldPlaybackEpoch))
        assertEquals(AirPodsResult.OK, f.coordinator.setAutomaticAudioReturnEnabled(true))
        f.coordinator.onMusicReclaimRequested(oldPlaybackEpoch)
        assertEquals("idle", f.state.peerAudio.phase)
        assertTrue(f.commands.isEmpty())
        assertFalse(f.jobs.containsKey("HyperPods-takeover"))
    }

    @Test fun manualPolicyCancelsAutomaticWorkAndKeepsManualReturnAvailable() {
        val f = SessionMediaCoordinatorTest.Fixture()
        remote(f)
        assertEquals(AirPodsResult.OK, request(f, "automatic"))
        val writes = f.commands.size
        assertEquals(AirPodsResult.OK, f.coordinator.setAutomaticAudioReturnEnabled(false))
        run(f, "automatic")
        assertEquals(writes, f.commands.size)
        assertEquals("idle", f.state.peerAudio.phase)
        assertEquals(AirPodsResult.ERR_NOT_READY, request(f, "automatic"))
        f.clock += 800L
        f.activeRoute = true
        assertEquals(AirPodsResult.OK, request(f, "scoped"))
        f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
        run(f, "scoped")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertFalse(f.state.automaticAudioReturn)
    }

    @Test fun selectingManualPolicyDoesNotCancelAnExplicitReturnAlreadyInProgress() {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.wearOne()
        remote(f)
        f.coordinator.onOwnershipChangeReceived(false)
        val token = f.state.peerAudio.interruption
        assertNotNull(token)
        assertEquals(AirPodsResult.OK, request(f, "scoped"))
        f.coordinator.setAutomaticAudioReturnEnabled(false)
        assertEquals(token, f.state.peerAudio.interruption)
        assertFalse(token in f.cancelledTokens)
        f.activeRoute = true
        f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
        run(f, "scoped")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertEquals(listOf(token), f.resumedTokens)
    }

    @Test fun selectingManualPolicyPreservesAnExplicitQueuedReturn() {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.state.connected = false
        f.state.controlReady = false
        assertEquals(AirPodsResult.OK, request(f, "legacy"))
        val pending = f.state.pendingAudioTakeover
        val epoch = f.epoch
        assertNotNull(pending)
        assertEquals(AirPodsResult.OK, f.coordinator.setAutomaticAudioReturnEnabled(false))
        assertSame(pending, f.state.pendingAudioTakeover)
        assertEquals(epoch, f.epoch)
    }

    @Test fun oldDisabledAutomaticPreferenceStillAllowsScopedManualReturnFromObservedPeer() {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.coordinator.setMultiDeviceEnabled(false)
        f.coordinator.setAutomaticAudioReturnEnabled(false)
        remote(f)
        assertTrue(f.state.peerAudio.canReturn)
        assertEquals("remote_media", f.state.peerAudio.occupancy)
        assertEquals(AirPodsResult.OK, request(f, "scoped"))
        f.activeRoute = true
        f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
        run(f, "scoped")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertFalse(f.state.multiDeviceDesired)
        assertEquals(0, f.playCount)
    }

    @Test fun newInstallsAreManualAndExistingChoiceMigratesOnlyOnce() {
        assertFalse(SessionState().automaticAudioReturn)
        val fresh = SessionMediaCoordinatorTest.Fixture()
        fresh.coordinator.restoreMultipointPreferences()
        assertFalse(fresh.state.automaticAudioReturn)
        fresh.prefs.saved[ProtocolSession.KEY_MULTI_DEVICE] = true
        fresh.coordinator.restoreMultipointPreferences()
        assertFalse("default persisted before later writes", fresh.state.automaticAudioReturn)
        for (oldChoice in listOf(false, true)) {
            val existing = SessionMediaCoordinatorTest.Fixture()
            existing.prefs.saved[ProtocolSession.KEY_MULTI_DEVICE] = oldChoice
            existing.coordinator.restoreMultipointPreferences()
            assertEquals(oldChoice, existing.state.automaticAudioReturn)
            existing.prefs.saved[ProtocolSession.KEY_MULTI_DEVICE] = !oldChoice
            existing.coordinator.restoreMultipointPreferences()
            assertEquals(oldChoice, existing.state.automaticAudioReturn)
        }
        val oldDefault = SessionMediaCoordinatorTest.Fixture()
        oldDefault.prefs.saved[ProtocolSession.KEY_DEVICE_MAC] = oldDefault.deviceAddress!!
        oldDefault.coordinator.restoreMultipointPreferences()
        assertTrue(oldDefault.state.automaticAudioReturn)
    }

    @Test fun legacyReturnResumesOnlyTheRecordedInterruptionAndNeverGenericPlayback() {
        for (pausedAgain in listOf(false, true)) {
            val f = SessionMediaCoordinatorTest.Fixture()
            f.wearOne()
            remote(f)
            f.coordinator.onOwnershipChangeReceived(false)
            val token = f.state.peerAudio.interruption
            assertNotNull(token)
            val before = f.playCount
            assertEquals(AirPodsResult.OK, request(f, "legacy"))
            f.activeRoute = true
            f.onSleep = {
                f.onSleep = {}
                if (pausedAgain) f.coordinator.onPlaybackPaused()
                f.coordinator.onOwnershipChangeReceived(true)
            }
            run(f, "legacy")
            assertEquals(before, f.playCount)
            assertEquals(if (pausedAgain) emptyList<String>() else listOf(token), f.resumedTokens)
        }
    }

    @Test fun ourLatePauseAcknowledgementDoesNotCancelTheExactRecordedInterruption() {
        val f = SessionMediaCoordinatorTest.Fixture()
        f.wearOne()
        remote(f)
        f.coordinator.onOwnershipChangeReceived(false)
        val token = f.state.peerAudio.interruption
        assertNotNull(token)
        assertEquals(AirPodsResult.OK, request(f, "scoped"))
        f.activeRoute = true
        f.onSleep = {
            f.onSleep = {}
            f.music = false
            f.epoch++ // Generic playback changes; the exact host interruption remains valid.
            f.coordinator.onOwnershipChangeReceived(true)
        }
        run(f, "scoped")
        assertEquals("confirmed", f.state.peerAudio.phase)
        assertEquals(listOf(token), f.resumedTokens)
    }

    private fun localSource(f: SessionMediaCoordinatorTest.Fixture, type: AudioSourceType = AudioSourceType.MEDIA) {
        f.audioSource = AudioSource(f.state.localMac, type)
        f.coordinator.onAudioSourceReceived(byteArrayOf())
    }

    @Test fun consistentLocalReportsKeepTheFirstActiveRouteReplyValid() {
        for (entry in listOf("scoped", "legacy", "automatic")) for (report in listOf("owns", "media")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            remote(f)
            val start = f.clock
            assertEquals(entry, AirPodsResult.OK, request(f, entry))
            f.onSleep = { f.onSleep = {}; f.coordinator.onOwnershipChangeReceived(true) }
            f.routeQuery = { reply ->
                // Repeat on every active query, excluding the final passive read after timeout.
                if (f.state.peerAudio.phase == "requesting") {
                    if (report == "media") localSource(f) else f.coordinator.onOwnershipChangeReceived(true)
                }
                reply(true)
            }
            run(f, entry)
            val case = "$entry/$report after ${f.clock - start}ms"
            assertEquals(case, "confirmed", f.state.peerAudio.phase)
            assertEquals(case, listOf(f.deviceAddress), f.routeAddresses)
            assertEquals(case, 1, f.commands.count { it.second == listOf(1) })
            assertEquals(case, 1, f.events.count { it == "hijack" })
            assertEquals(case, 0, f.playCount)
        }
    }

    @Test fun revokedThenRestoredLocalEvidenceRequiresANewActiveRouteQuery() {
        for (entry in listOf("scoped", "legacy", "automatic")) for (gap in listOf("remote", "none")) {
            val f = SessionMediaCoordinatorTest.Fixture()
            remote(f)
            assertEquals(entry, AirPodsResult.OK, request(f, entry))
            fun reportLocal() = if (gap == "none") localSource(f) else f.coordinator.onOwnershipChangeReceived(true)
            f.onSleep = { f.onSleep = {}; reportLocal() }
            f.routeQuery = { reply ->
                if (f.routeAddresses.size == 1) {
                    if (gap == "none") localSource(f, AudioSourceType.NONE) else remote(f)
                    reportLocal()
                    reply(true)
                    assertEquals("$entry/$gap", "requesting", f.state.peerAudio.phase)
                } else reply(true)
            }
            run(f, entry)
            assertEquals("$entry/$gap", 2, f.routeAddresses.size)
            assertEquals("$entry/$gap", "confirmed", f.state.peerAudio.phase)
        }
    }

    @Test fun repeatedPassiveOwnershipReportsShareOnePendingRouteQuery() {
        val f = SessionMediaCoordinatorTest.Fixture()
        remote(f)
        val replies = mutableListOf<(Boolean) -> Unit>()
        f.routeQuery = { replies += it }
        repeat(3) { f.coordinator.onOwnershipChangeReceived(true) }
        assertEquals("remote_media", f.state.peerAudio.occupancy)
        assertEquals(1, replies.size)
        replies.single()(true)
        assertEquals("local", f.state.peerAudio.occupancy)
        assertEquals("idle", f.state.peerAudio.phase)
        assertEquals(0, f.playCount)
        assertTrue(f.resumedTokens.isEmpty())
        assertTrue(f.commands.isEmpty())
        assertFalse("hijack" in f.events)
    }

    @Test fun passiveRouteReplyCannotCrossOwnershipLossAndRecovery() {
        val f = SessionMediaCoordinatorTest.Fixture()
        remote(f)
        val replies = mutableListOf<(Boolean) -> Unit>()
        f.routeQuery = { replies += it }
        for (owns in listOf(true, false, true)) f.coordinator.onOwnershipChangeReceived(owns)
        replies.first()(true)
        assertEquals("remote_media", f.state.peerAudio.occupancy)
        assertEquals(2, replies.size)
        replies.last()(true)
        assertEquals("local", f.state.peerAudio.occupancy)
    }
}
