package me.hyperpods.bridge.xposed

import android.app.Application
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.backend.AirPodsBackend
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import me.hyperpods.bridge.backend.ProtocolAirPodsBackend
import me.hyperpods.bridge.protocol.ProtocolSession
import me.hyperpods.bridge.protocol.SessionState
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.service.AirPodsControlService
import me.hyperpods.bridge.service.BackendLifecycleGate
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ControlUiSnapshotServiceReplayTest {
    @Before fun resetPublisher() {
        me.hyperpods.bridge.SystemHostFixture.install(RuntimeEnvironment.getApplication(),
            "com.android.bluetooth", "com.xiaomi.bluetooth")
        SupportLeaseFixture.resetPublisher(RuntimeEnvironment.getApplication())
        me.hyperpods.bridge.protocol.FastConnectBattery.forget()
    }

    @Test fun customPopupReceiverRejectsDisabledMasterEvenWhenOverlayIsOtherwiseEligible() {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val address = "AA:BB:CC:DD:EE:FF"
        var model = "A3049"
        var connectedAddress = address
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            check(method.name == "uiSnapshot")
            ControlUiSnapshot(17, android.os.SystemClock.elapsedRealtime(), connectedAddress, true, 0,
                mapOf("model_number" to model, "device_name" to "AirPods Pro"))
        } as AirPodsBackend
        val gate = BackendLifecycleGate<AirPodsBackend>({ backend }, {}, {})
        // An opening is passive: the service must already own a started backend.
        gate.acquire().close()
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        me.hyperpods.bridge.protocol.DeviceSupportChannel.publish(service, address, model, 17, true)
        val support = requireNotNull(me.hyperpods.bridge.protocol.DeviceSupportChannel.token(address))
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        org.robolectric.Shadows.shadowOf(service.getSystemService(android.os.PowerManager::class.java)).setIsInteractive(true)
        org.robolectric.Shadows.shadowOf(service.getSystemService(android.app.KeyguardManager::class.java)).setKeyguardLocked(false)
        service.getSharedPreferences("hyperpods_session", 0).edit()
            .putBoolean(me.hyperpods.bridge.protocol.CustomLidPopupContract.PREF_KEY, true).commit()
        val request = android.content.Intent(me.hyperpods.bridge.protocol.CustomLidPopupContract.ACTION)
            .putExtra(me.hyperpods.bridge.protocol.CustomLidPopupContract.EXTRA_ID, "eligible-opening")
            .putExtra(me.hyperpods.bridge.protocol.CustomLidPopupContract.EXTRA_ADDRESS, "AA:BB:CC:DD:EE:FF")
            .putExtra(me.hyperpods.bridge.protocol.CustomLidPopupContract.EXTRA_DEADLINE,
                android.os.SystemClock.elapsedRealtime() + 2_000L)
        support.attachTo(request)
        val receive = service.javaClass.getDeclaredMethod("onLidPopupRequest", android.content.Intent::class.java)
            .apply { isAccessible = true }
        val current = me.hyperpods.bridge.ui.LidPopupWindow::class.java.getDeclaredField("current")
            .apply { isAccessible = true }
        try {
            me.hyperpods.bridge.service.LidPopupPreferences.setEnabled(service, false)
            assertFalse(receive.invoke(service, request) as Boolean)
            assertNull(current.get(null))
            me.hyperpods.bridge.service.LidPopupPreferences.setEnabled(service, true)
            model = "A2096"
            assertFalse("unsupported backend cannot open popup", receive.invoke(service, request) as Boolean)
            model = "A3049"; connectedAddress = "11:22:33:44:55:66"
            assertFalse("another device cannot open target popup", receive.invoke(service, request) as Boolean)
            connectedAddress = address
            val stale = android.content.Intent(request).putExtra("support_session", 16L)
            assertFalse("old same-address request cannot open popup", receive.invoke(service, stale) as Boolean)
            assertTrue("same eligible request attaches after enabling master", receive.invoke(service, request) as Boolean)
            assertNotNull(current.get(null))
        } finally {
            me.hyperpods.bridge.ui.LidPopupWindow.hide()
            me.hyperpods.bridge.service.LidPopupPreferences.setEnabled(service, false)
            gate.close()
        }
    }

    @Test fun switchingToAnUnreadableTargetDoesNotPublishOfflineOverBinderOrSnapshot() {
        val context = RuntimeEnvironment.getApplication()
        val backend = ProtocolAirPodsBackend(context)
        val session = backend.javaClass.getDeclaredField("session").apply { isAccessible = true }
            .get(backend) as ProtocolSession
        val applyDiscovery = session.javaClass.getDeclaredMethod("applyDiscoveredSystemLink",
            android.bluetooth.BluetoothDevice::class.java, Boolean::class.javaObjectType)
            .apply { isAccessible = true }
        val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
        val first = adapter.getRemoteDevice("00:11:22:33:44:55")
        val second = adapter.getRemoteDevice("00:11:22:33:44:66")
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val gate = BackendLifecycleGate<AirPodsBackend>({ backend }, {}, {})
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        val binder = service.javaClass.getDeclaredField("binder").apply { isAccessible = true }
            .get(service) as IAirPodsControl
        try {
            applyDiscovery.invoke(session, first, true)
            assertEquals(1, binder.linkState)
            applyDiscovery.invoke(session, first, null)
            assertEquals("same-target failure retains its last observation", 1, binder.linkState)
            applyDiscovery.invoke(session, second, null)
            assertThrows(IllegalStateException::class.java) { binder.linkState }
            val bundle = binder.uiSnapshot
            assertFalse("unknown is absence, not an extra wire code", bundle.containsKey("linkState"))
            val frame = ControlUiSnapshotCodec.decode(bundle)
            assertEquals(second.address, frame.deviceAddress)
            assertEquals(me.hyperpods.bridge.ui.LinkStateReadPolicy.UNKNOWN, frame.linkState)
            assertEquals(me.hyperpods.bridge.ui.ConnectionRecovery.State.UNKNOWN,
                me.hyperpods.bridge.ui.ConnectionRecovery().state(false, true, true, frame.linkState, false))
            applyDiscovery.invoke(session, second, false)
            assertEquals(2, binder.linkState)
            assertEquals(2, ControlUiSnapshotCodec.decode(binder.uiSnapshot).linkState)
        } finally {
            gate.close()
        }
    }

    @Test fun actualBatteryCallbackCapturesRawCaseBeforeProbeRetirementAndDisplayNormalization() {
        val context = RuntimeEnvironment.getApplication()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1))
        val session = ProtocolSession(context)
        // Observe the real owner's state, rather than constructing another callback/state copy.
        val state = session.javaClass.getDeclaredField("state").let {
            it.isAccessible = true; it.get(session) as SessionState
        }
        val address = "AA:BB:CC:DD:EE:FF"
        state.airPodsDevice = context.getSystemService(android.bluetooth.BluetoothManager::class.java)
            .adapter.getRemoteDevice(address)
        state.modelNumber = "A3049"
        state.controlSessionId = 17
        state.selectedAddress = address
        state.running.set(true)
        state.controlReady = true
        state.identityHandshakeComplete = true
        val socket = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothSocket::class.java)
            .also { it.connect() }
        @Suppress("UNCHECKED_CAST")
        val transport = session.javaClass.getDeclaredField("transport\$delegate").let {
            it.isAccessible = true
            (it.get(session) as Lazy<me.hyperpods.bridge.protocol.AacpSessionTransport<android.bluetooth.BluetoothSocket>>).value
        }
        transport.admit(socket)
        session.connected = true
        me.hyperpods.bridge.protocol.DeviceSupportChannel.publish(context, address, "A3049", 17, true)
        assertTrue(session.confirmedControlReady)
        assertEquals(0, session.observedLinkState())
        val callback = session.javaClass.getDeclaredMethod("createPacketDispatcher").let {
            it.isAccessible = true; it.invoke(session) as AACPManager.PacketCallback
        }
        val now = android.os.SystemClock.elapsedRealtime()
        assertTrue(state.connectionPolicy.requestProbe(now))
        val captured = mutableListOf<me.hyperpods.bridge.backend.CaseBatteryObservation?>()
        val displayed = mutableListOf<Int>()
        var retired = false
        me.hyperpods.bridge.protocol.FastConnectBattery.forget()
        session.onStateChanged = {
            captured += session.caseBatteryObservation
            displayed += session.batteryCase
            val sent = org.robolectric.Shadows.shadowOf(context).broadcastIntents.filter {
                it.action == me.hyperpods.bridge.protocol.FastConnectBattery.ACTION
            }
            assertEquals("publish to both hosts before the probe can close", 2, sent.size)
            sent.forEach {
                assertEquals(address, it.getStringExtra("address"))
                assertEquals(0, it.getIntExtra("left", -9))
                assertEquals(75, it.getIntExtra("right", -9))
                assertEquals(-1, it.getIntExtra("case", -9))
                assertEquals(now, it.getLongExtra("reading_at_elapsed", -1))
            }
            // Consume the callback once; retirement itself emits the cleared state too.
            session.onStateChanged = null
            retired = session.javaClass.getDeclaredMethod("retireFinishedBatteryProbe", java.lang.Long.TYPE)
                .apply { isAccessible = true }.invoke(session, android.os.SystemClock.elapsedRealtime()) as Boolean
        }
        callback.onBatteryInfoReceived(byteArrayOf(4, 0, 4, 0, 4, 0, 3,
            4, 0, 0, 2, 0, 2, 0, 75, 2, 0, 8, 0, -1, 5, 0))
        assertTrue("actual callback satisfied the probe before notification", retired)
        val raw = requireNotNull(captured.single())
        assertEquals(address, raw.deviceAddress)
        assertEquals(17L, raw.sessionId)
        assertEquals(255, raw.level)
        assertEquals(5, raw.status)
        assertEquals("display normalization must not redefine the raw observation", listOf(-1), displayed)
        assertFalse(session.connected)
        assertNull("retiring admission clears the live observation", session.caseBatteryObservation)
        assertTrue(session.uiSnapshot().sessionId > raw.sessionId)
        assertEquals(address, session.uiSnapshot().deviceAddress)
        assertEquals("17", session.uiSnapshot().textValues["retired_case_session"])
        state.running.set(false)
    }

    private fun field(target: Any, name: String): Any? {
        if (target is ProtocolSession && name == "socket") {
            return target.javaClass.getDeclaredMethod("getSocket").let { it.isAccessible = true; it.invoke(target) }
        }
        val owner = if (target is ProtocolSession && name !in setOf("socket", "state")) {
            target.javaClass.getDeclaredField("state").let { it.isAccessible = true; it.get(target) }
        } else target
        return owner.javaClass.getDeclaredField(name).let { it.isAccessible = true; it.get(owner) }
    }

    @Test fun actualServiceTransactionUsesOneLeaseAndKeepsStatusAndLocalOfflinePreference() {
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        lateinit var gate: BackendLifecycleGate<AirPodsBackend>
        var captures = 0
        var starts = 0
        var connected = false
        val backend = Proxy.newProxyInstance(AirPodsBackend::class.java.classLoader,
            arrayOf(AirPodsBackend::class.java)) { _, method, _ ->
            check(method.name == "uiSnapshot") { "snapshot called ${method.name}" }
            assertEquals("transaction + getter must reuse the same lease", 1, field(gate, "activeCalls"))
            captures++
            ControlUiSnapshot(17, 22, "", connected, 1, mapOf("status" to "backend standby"))
        } as AirPodsBackend
        gate = BackendLifecycleGate({ backend }, { starts++ }, {})
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        val local = field(service, "binder") as IAirPodsControl
        val remote = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
                local.asBinder().transact(code, data, reply, flags)
        }
        val api = IAirPodsControl.Stub.asInterface(remote)
        val one = NativeUiSnapshotTransaction.read(api)
        assertEquals(1, starts)
        assertEquals(1, captures)
        assertEquals("backend standby", one.textValues["status"])
        assertEquals(17L, one.sessionId)
        assertTrue(one.toggles.containsKey(ControlUiSnapshot.LOCAL_CASE_ALERT))
        assertEquals(false, one.toggles[ControlUiSnapshot.LOCAL_LID_POPUP])
        assertEquals(true, one.toggles[ControlUiSnapshot.LOCAL_LID_ISLAND])
        assertEquals(true, one.toggles[ControlUiSnapshot.LOCAL_PEER_ISLAND])
        assertTrue(local.getToggle(ControlUiSnapshot.LOCAL_PEER_ISLAND))
        assertEquals(0, local.setToggle(ControlUiSnapshot.LOCAL_PEER_ISLAND, false))
        assertFalse(local.getToggle(ControlUiSnapshot.LOCAL_PEER_ISLAND))
        assertTrue(local.getToggle(ControlUiSnapshot.LOCAL_LID_ISLAND))
        assertEquals(0, local.setToggle(ControlUiSnapshot.LOCAL_LID_ISLAND, false))
        assertFalse(me.hyperpods.bridge.service.LidIslandPreferences.enabled(service))
        assertFalse(local.getToggle(ControlUiSnapshot.LOCAL_LID_POPUP))
        assertEquals(0, local.setToggle(ControlUiSnapshot.LOCAL_LID_POPUP, true))
        assertTrue(local.getToggle(ControlUiSnapshot.LOCAL_LID_POPUP))
        assertTrue(me.hyperpods.bridge.service.LidPopupPreferences.enabled(service))
        assertEquals(1, captures)
        local.setToggle(ControlUiSnapshot.LOCAL_CASE_ALERT, false)
        connected = true
        service.javaClass.getDeclaredField("modeState").apply { isAccessible = true; set(service,
            me.hyperpods.bridge.service.ServiceModeState(
                me.hyperpods.bridge.backend.SharedModeOperation(sessionId = 17), "Changing…")) }
        val two = ControlUiSnapshotCodec.decode(local.uiSnapshot)
        assertEquals("Changing…", two.textValues["status"])
        assertEquals(false, two.toggles[ControlUiSnapshot.LOCAL_CASE_ALERT])
        assertEquals(true, two.toggles[ControlUiSnapshot.LOCAL_LID_POPUP])
        assertEquals(false, two.toggles[ControlUiSnapshot.LOCAL_LID_ISLAND])
        assertEquals(false, two.toggles[ControlUiSnapshot.LOCAL_PEER_ISLAND])
        me.hyperpods.bridge.service.LidIslandPreferences.setEnabled(service, true)
        assertTrue(local.getToggle(ControlUiSnapshot.LOCAL_LID_ISLAND))
        me.hyperpods.bridge.service.LidPopupPreferences.setEnabled(service, false)
        assertFalse(local.getToggle(ControlUiSnapshot.LOCAL_LID_POPUP))
        assertEquals(2, captures)
        connected = false
        assertEquals("backend standby", ControlUiSnapshotCodec.decode(local.uiSnapshot).textValues["status"])
        assertEquals(0, field(gate, "activeCalls"))
        gate.close()
    }

    @Test fun protocolCaptureMatchesLegacyReadsWithoutStartingTransportOrTakingAudio() {
        val context = RuntimeEnvironment.getApplication()
        val backend = ProtocolAirPodsBackend(context)
        val session = field(backend, "session") as ProtocolSession
        val state = field(session, "state") as SessionState
        val service = Robolectric.buildService(AirPodsControlService::class.java).get()
        val gate = BackendLifecycleGate<AirPodsBackend>({ backend }, {}, {})
        service.javaClass.getDeclaredField("backendHolder").apply { isAccessible = true; set(service, gate) }
        val local = field(service, "binder") as IAirPodsControl
        val beforeSession = field(session, "controlSessionId")
        val beforeThreads = Thread.getAllStackTraces().keys.filter { it.name.startsWith("HyperPods-aacp") }.toSet()
        fun compare(expectedLinkState: Int) {
            val s = backend.uiSnapshot()
            assertEquals(beforeSession, s.sessionId)
            assertEquals(backend.isConnected(), s.connected)
            assertEquals(backend.connectedDeviceAddress(), s.deviceAddress)
            assertEquals(backend.noiseMode(), s.intValues["noise_mode"])
            assertEquals(backend.adaptiveAncStrength(), s.intValues["adaptive_strength"])
            assertEquals(backend.micMode(), s.intValues["mic_mode"])
            assertEquals(backend.pressHoldLeft(), s.intValues["press_hold_left"])
            assertEquals(backend.pressHoldRight(), s.intValues["press_hold_right"])
            assertEquals(backend.longPressNoiseModes(), s.intValues["long_press_modes"])
            assertEquals(backend.toneVolume(), s.intValues["chime_volume"])
            assertEquals(backend.inCaseToneVolume(), s.intValues["in_case_tone_volume"])
            assertEquals(listOf(backend.customEqLow(), backend.customEqMid(), backend.customEqHigh()),
                listOf(s.intValues["eq_low"], s.intValues["eq_mid"], s.intValues["eq_high"]))
            assertEquals(listOf(backend.stemPressAction(0), backend.stemPressAction(1), backend.stemPressAction(2)),
                listOf(s.intValues["stem_single"], s.intValues["stem_double"], s.intValues["stem_triple"]))
            val booleans = mapOf("ear_detection" to backend.earDetectionEnabled(),
                "conversation" to backend.conversationalAwarenessEnabled(), "adaptive_volume" to backend.adaptiveVolumeEnabled(),
                "case_connected" to backend.isCaseConnected(), "in_case_tone" to backend.inCaseToneEnabled(),
                "hearing_aid" to backend.hearingAidEnabled(), "multi_device" to backend.multiDeviceEnabled(),
                "auto_connect" to backend.automaticConnectionEnabled(), "eq_enabled" to backend.customEqEnabled(),
                "automatic_audio_return" to backend.boolFeature("automatic_audio_return"))
            assertEquals(booleans, s.booleanValues.filterKeys { it in booleans })
            backend.boolFeatureIds().forEach { assertEquals(it, backend.boolFeature(it), s.toggles[it]) }
            backend.choiceFeatureIds().forEach { assertEquals(it, backend.choiceFeature(it), s.choices[it]) }
            assertEquals(if (s.connected) backend.modelNumber() else "", s.textValues["model_number"])
            assertEquals(if (s.connected) backend.deviceName() else "", s.textValues["device_name"])
            assertEquals(if (s.connected) backend.firmwareVersion() else "", s.textValues["firmware"])
            assertEquals(if (s.connected) backend.serialNumber() else "", s.textValues["serial"])
            val actual = ControlUiSnapshotCodec.decode(local.uiSnapshot)
            val old = NativeLegacyUiSnapshot.read(local)
            assertEquals(old.connected, actual.connected)
            assertEquals(old.deviceAddress, actual.deviceAddress)
            assertEquals(expectedLinkState, old.linkState)
            assertEquals(expectedLinkState, actual.linkState)
            assertEquals(old.textValues, actual.textValues.filterKeys { it in old.textValues })
            assertEquals(old.booleanValues, actual.booleanValues.filterKeys { it in old.booleanValues })
            assertEquals(old.intValues, actual.intValues.filterKeys { it in old.intValues })
            // Old clients read their fixed toggle list; additive service metadata keeps it intact.
            assertEquals(old.toggles, actual.toggles.filterKeys { it in old.toggles })
            assertEquals(me.hyperpods.bridge.service.PeerIslandPreferences.enabled(service),
                actual.toggles[ControlUiSnapshot.LOCAL_PEER_ISLAND])
            assertEquals(old.choices, actual.choices)
        }
        // A fresh session has no link observation. Only compare legacy values after an observation.
        assertThrows(IllegalStateException::class.java) { local.linkState }
        assertFalse(local.uiSnapshot.containsKey("linkState"))
        state.systemLinkObservation = false
        compare(2)
        state.systemLinkObservation = true
        session.connected = true
        compare(1)
        state.automaticAudioReturn = true
        compare(1)
        session.connected = false
        assertFalse(field(session, "desiredRunning") as Boolean)
        assertNull(field(session, "socket"))
        assertNull(field(session, "pendingAudioTakeover"))
        assertEquals(beforeThreads, Thread.getAllStackTraces().keys.filter { it.name.startsWith("HyperPods-aacp") }.toSet())
        gate.close()
    }

    @Test fun legacySnapshotReadsAutomaticReturnOnlyWhenTheServiceAdvertisesIt() {
        val key = me.hyperpods.bridge.protocol.SessionMediaCoordinator.KEY_AUTOMATIC_AUDIO_RETURN
        var advertised = false
        var enabled = false
        var policyReads = 0
        val local = object : IAirPodsControl.Default() {
            override fun listToggleIds(): Array<String> = if (advertised) arrayOf(key) else emptyArray()
            override fun getToggle(id: String): Boolean {
                if (id != key) return false
                policyReads++
                return enabled
            }
        }
        val oldService = NativeLegacyUiSnapshot.read(local)
        assertFalse(oldService.toggles.containsKey(key))
        assertFalse(oldService.booleanValues.containsKey(key))
        assertEquals("An absent policy must remain unknown", 0, policyReads)
        advertised = true
        for (value in listOf(false, true)) {
            enabled = value
            val current = NativeLegacyUiSnapshot.read(local)
            assertEquals(value, current.toggles[key])
            assertEquals(value, current.booleanValues[key])
        }
        assertEquals(2, policyReads)
    }
}
