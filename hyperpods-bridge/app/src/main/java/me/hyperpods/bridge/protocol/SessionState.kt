/* State extracted from the LibrePods-derived ProtocolSession (GPL-3.0). */
package me.hyperpods.bridge.protocol

import android.bluetooth.BluetoothDevice
import me.hyperpods.bridge.NoiseMode
import java.util.concurrent.atomic.AtomicBoolean
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.DEFAULT_CASE_VOLUME
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.DEFAULT_TONE_VOLUME
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.STEM_NEXT
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.STEM_PLAY_PAUSE
import me.hyperpods.bridge.protocol.ProtocolSession.Companion.STEM_PREV

/** Single storage owned privately by ProtocolSession. Construction performs no platform work.
 * The pendingControls map remains the original monitor; volatile/atomic fields keep their
 * previous visibility. Resource handles and lifecycle side effects do not belong here.
 */
internal class SessionState {
    val settings = SessionSettingsState()
    val peerAudio = PeerAudioState()
    val running = AtomicBoolean(false)
    @Volatile var desiredRunning = false
    @Volatile var watchdogRestarts = 0
    /** Lifecycle of the connect worker, distinct from sockets opened by that worker. */
    @Volatile var connectLoopGeneration = 0L
    val connectionPolicy = ControlConnectionPolicy()
    val openingProbes = OpeningProbeGate(connectionPolicy)
    val connectionTrace = ConnectionTrace()
    val connectRetryPolicy = ConnectRetryPolicy(
        idleMs = ProtocolSession.CONNECT_IDLE_MS,
        retryMs = ProtocolSession.CONNECT_RETRY_MS
    )
    val deviceNameDeniedOnce = AtomicBoolean(false)
    val reportedBooleanFeatures = java.util.concurrent.ConcurrentHashMap.newKeySet<BoolFeature>()
    @Volatile var pendingAudioTakeover: AudioTakeoverRequest? = null
    @Volatile var takeoverGeneration = 0L
    @Volatile var controlReady = false
    var identityHandshakeComplete = false
    val earlyReadbacks = ArrayDeque<ByteArray>()
    var lastSupportPublishMs = 0L
    var selectedAddress = ""
    val rejectedAddresses = mutableSetOf<String>()
    var rejectionMessage = ""
    var identityResult: Int? = null
    var sessionRename = ""
    @Volatile var controlSessionId: Long = 0L
    @Volatile var controlSessionStartedAtMs: Long = 0L
    @Volatile var pendingAclDisconnectSession: Long = -1L
    @Volatile var pendingAclDisconnectAddress: String = ""
    @Volatile var earlyLidClosedAddress: String = ""
    @Volatile var earlyLidClosedUntilMs: Long = 0L
    @Volatile var caseSleepHidden: Boolean = false
    @Volatile var caseSleepHiddenAtMs: Long = 0L
    /** Called under pendingControls. Service recreation shares the support publisher's sequence. */
    fun advanceControlSession() {
        controlSessionId = controlSessions.updateAndGet { maxOf(it, controlSessionId) + 1L }
        wearObservedAtMs = 0L
        wearReportLeft = false
        wearReportRight = false
    }
    /** Original admitted session retired only after its successful read-only battery probe. */
    var retiredCaseSession = 0L
    val listeningReports = ListeningModeReadbackTracker()
    val strengthReports = AdaptiveStrengthReadbackTracker()
    /** Media cancellation tokens: any new wear edge/disable/close revokes the old pause. */
    val earPauseGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    /** Ear reports need not repeat: one generation settles the next stable-wear deadline. */
    val earDwellGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile var appBatteryReport = me.hyperpods.bridge.backend.AppBatterySnapshot()
    @Volatile var caseBatteryObservation: me.hyperpods.bridge.backend.CaseBatteryObservation? = null
    var caseBatterySequence = 0L
    val pendingControls = linkedMapOf<String, PendingControl>()
    var batteryFeedAddress = ""
    @Volatile var airPodsDevice: BluetoothDevice? = null
    @Volatile var localMac: String = ""
    @Volatile var otherDeviceTookOver: Boolean = false
    @Volatile var peerHoldsAudio: Boolean = false
    /** Wall-clock persistence timestamp interpreted only by PeerHoldPolicy; 0 means unknown. */
    var peerHoldsAudioAtMs: Long = 0L
    @Volatile var lastDropAtMs: Long = 0L
    @Volatile var aclMissStreak = 0
    @Volatile var failedConnectAttempts = 0
    @Volatile var immediateAttempt = false
    var connectInProgress = false
    @Volatile var deviceName: String = ""
    @Volatile var connected: Boolean = false
    @Volatile var systemLinkObservation: Boolean? = null
    @Volatile var externalUiVisible = false
    @Volatile var noiseMode: Int = NoiseMode.OFF
    @Volatile var batteryLeft: Int = -1
    @Volatile var lastBatteryReadingAtMs: Long = 0L
    /** Admission-scoped refresh pacing; see [BatteryRefreshPolicy]. */
    @Volatile var lastBatteryRefreshRequestAtMs: Long = 0L
    @Volatile var batteryRefreshMisses: Int = 0
    @Volatile var batteryRight: Int = -1
    @Volatile var batteryCase: Int = -1
    @Volatile var batteryLeftCharging: Boolean = false
    @Volatile var batteryRightCharging: Boolean = false
    @Volatile var batteryCaseCharging: Boolean = false
    @Volatile var isCaseConnected: Boolean = false
    /** Desired preference survives temporary runtime unavailability. */
    @Volatile var multiDeviceDesired: Boolean = true
    /** Automatic reclaim is a separate opt-in policy; manual return stays available. */
    @Volatile var automaticAudioReturn: Boolean = false
    /** Effective environment gate; protocol commands separately require session admission. */
    @Volatile var multiDeviceEnabled: Boolean = false
    @Volatile var modelNumber: String = ""
    @Volatile var firmwareVersion: String = ""
    @Volatile var serialNumber: String = ""
    @Volatile var statusMessage: String = "Idle"
    /** Instant raw 0x00 and not charging: cancels pending pause, not stable-wear truth. */
    @Volatile var leftInEar: Boolean = false
    @Volatile var rightInEar: Boolean = false
    /** Latest physical ear packet only; battery/dwell/UI updates never renew this evidence. */
    @Volatile var wearObservedAtMs: Long = 0L
    @Volatile var wearReportLeft: Boolean = false
    @Volatile var wearReportRight: Boolean = false
    @Volatile var leftStablyWorn: Boolean = false
    @Volatile var rightStablyWorn: Boolean = false
    @Volatile var earStateInitialized: Boolean = false
    /** Media coordinator owns wear transitions on pendingControls; first report only seeds. */
    var leftBud = EarWearPolicy.Bud()
    var rightBud = EarWearPolicy.Bud()
    var earDwellDeadlineMs: Long? = null
    /** User continuation suppresses another automatic pause until stable wear returns. */
    var earPauseHeldByUser = false
    @Volatile var lastWearAddress = ""
    @Volatile var lastWearWasOut = false
    val modeState = NoiseModeStateMachine()
    @Volatile var preferredNoiseMode: Int = NoiseMode.NOISE_CANCELLATION
    @Volatile var conversationSpeaking: Boolean = false
    @Volatile var modeBeforeLastTransparency: Int = NoiseMode.NOISE_CANCELLATION
    @Volatile var lastYieldAtMs: Long = 0
    @Volatile var lastTakeOverAtMs: Long = 0
    @Volatile var holdOwnershipUntilMs: Long = 0
    var modelReplaySessionId = -1L

    companion object {
        private val controlSessions = java.util.concurrent.atomic.AtomicLong(0L)
    }
}

/** Mutable settings only: cannot change a physical session, target or command queue. */
internal class SessionSettingsState {
    @Volatile var earDetection: Boolean = true
    @Volatile var conversational: Boolean = false
    @Volatile var adaptiveVolume: Boolean = false
    @Volatile var longPressNoiseModes: Int = 0x0F
    @Volatile var pressHoldLeft: Int = 0
    @Volatile var pressHoldRight: Int = 0
    val stemPressActions = intArrayOf(STEM_PLAY_PAUSE, STEM_NEXT, STEM_PREV)
    @Volatile var automaticConnectionEnabled: Boolean = true
    @Volatile var micMode: Int = 0
    @Volatile var inCaseToneEnabled: Boolean = true
    @Volatile var hearingAidEnabled: Boolean = false
    @Volatile var inCaseToneVolume: Int = DEFAULT_CASE_VOLUME
    @Volatile var toneVolume: Int = DEFAULT_TONE_VOLUME
    @Volatile var adaptiveAncStrength: Int = 50
    @Volatile var customEqEnabled: Boolean = false
    @Volatile var customEqLow: Int = 50
    @Volatile var customEqMid: Int = 50
    @Volatile var customEqHigh: Int = 50
}

internal class PendingControl(val sessionId: Long, val target: String?, val action: () -> Int)

/** Captured before discovery/connection can block; never recaptured by a stale worker. */
internal data class ConnectionAttempt(val sessionId: Long, val address: String) {
    fun matches(currentSession: Long, selectedAddress: String, rejected: Set<String>): Boolean =
        sessionId == currentSession && address !in rejected &&
            (selectedAddress.isEmpty() || selectedAddress.equals(address, true))
}

/** A completed bond wakes discovery; only unpairing or a new start resets identity denial. */
internal object PairingChange {
    fun resetsRejection(previous: Int, current: Int): Boolean =
        (current == android.bluetooth.BluetoothDevice.BOND_NONE &&
            previous in setOf(android.bluetooth.BluetoothDevice.BOND_BONDED, android.bluetooth.BluetoothDevice.BOND_BONDING)) ||
        (previous == android.bluetooth.BluetoothDevice.BOND_NONE && current == android.bluetooth.BluetoothDevice.BOND_BONDING)

    fun isRelevant(previous: Int, current: Int): Boolean =
        resetsRejection(previous, current) ||
        (previous == android.bluetooth.BluetoothDevice.BOND_BONDING && current == android.bluetooth.BluetoothDevice.BOND_BONDED)
}
