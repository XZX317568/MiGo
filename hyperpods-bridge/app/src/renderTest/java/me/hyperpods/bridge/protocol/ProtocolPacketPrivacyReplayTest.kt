package me.hyperpods.bridge.protocol

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.time.Duration
import me.hyperpods.bridge.AirPodsResult
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.SystemHostFixture
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.bluetooth.BluetoothConnectionManager
import me.hyperpods.bridge.xposed.SupportLeaseFixture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock

/**
 * Reader-entry replays for INFORMATION (0x1D), proximity keys (0x31) and opening ears (0x04).
 *
 * Everything here is causal: a synthetic device name and serial (never a real pair's values)
 * are pushed through the production reader entry points — [ProtocolSession]'s real
 * `admitIncoming`/`handleIncoming`, the real [AACPManager.receivePacket] and the real
 * [SessionPacketDispatcher] — and then every line Robolectric captured is checked for that
 * identity in plain text *and* in the hexadecimal shapes production logging uses.
 *
 * The positive assertions in each test keep this honest in the other direction: the packet must
 * still be decoded, model/serial/name must still land, the `serialLen=` and `LISTENING_MODE`
 * diagnostics must still be emitted, and the private key must still reach the fast-connect host.
 * Redaction may not turn into "stop decoding".
 *
 * Expected state before the production fix (see audit/round7/packet-privacy.md):
 *  - earlyInformationIsParsedButItsNameAndSerialNeverReachTheLog            FAILS
 *  - rejectedInformationKeepsTheRejectedModelOutOfTheLogs                   FAILS
 *  - informationWithACorruptedHeaderIsRejectedWithoutDumpingItsPayload      FAILS
 *  - aFailingInformationCallbackCannotReintroduceIdentityThroughTheErrorLog FAILS
 *  - admittedProximityKeyIsRedactedWhileTheKeyStillReachesTheHost           passes (anchor)
 *  - aNonSensitiveModeReportKeepsItsDiagnosticHexLine                       passes (anchor)
 *
 * Run on 2026-11-12 (audit/round7/audit5-targeted-results.json) that expectation held exactly:
 * 6 tests, 4 failed, 2 passed. The four failures were the four dumps: `ProtocolSession`
 * `handleIncoming` printed the whole 0x1D packet as hex (and put the packet hex plus the
 * exception message in its catch), and `AACPManager.receivePacket` printed the whole packet on
 * the bad-header and too-short branches. After that run the production fix landed (opcode +
 * length only, exception class name only) and nothing was re-run in this round — the seventh
 * case below is the added bad-header 0x31 regression.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ProtocolPacketPrivacyReplayTest {
    private val fixtures = mutableListOf<Fixture>()

    /** Synthetic, unique identity material: never a user's real name or serial. */
    private val name = "Q7SyntheticBuds-3F9C"
    private val serial = "SN7SYNTH9A4C2"
    private val model = "A3049"
    /** Synthetic IRK-shaped payload for the 0x31 packet; derived from nothing real. */
    private val key = ByteArray(16) { (0x8A + it).toByte() }

    @After fun cleanup() {
        fixtures.forEach { it.close() }
        fixtures.clear()
        BluetoothConnectionManager.aacpSocket = null
    }

    /**
     * Real owner, real transport and real dispatch host; only the socket handle is a Robolectric
     * shadow. Nothing about admission, decoding or logging is faked.
     */
    private inner class Fixture {
        val context: Context = RuntimeEnvironment.getApplication().also {
            SystemHostFixture.install(it, "com.android.bluetooth", "com.xiaomi.bluetooth")
            // A remembered preference from an earlier fixture is not this pairing's observation.
            for (store in listOf("hyperpods_session", "hyperpods_lid_identity",
                "hyperpods_verified_devices_v1")) {
                it.getSharedPreferences(store, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }
        val session = ProtocolSession(context)
        val state = field(session, "state") as SessionState
        val aacp = field(session, "aacp") as AACPManager
        val address = "AA:FC:7E:00:00:%02X".format(++fixtureNumber)
        val device = context.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
        private val outbound = PipedInputStream(16_384)
        val socket = Shadow.newInstanceOf(BluetoothSocket::class.java).also {
            Shadows.shadowOf(it).setOutputStream(PipedOutputStream(outbound))
            it.connect()
        }
        /** The production transport the owner itself builds; only the socket handle is shadowed. */
        @Suppress("UNCHECKED_CAST")
        val transport = (field(session, "transport\$delegate") as Lazy<AacpSessionTransport<BluetoothSocket>>).value
        @Suppress("UNCHECKED_CAST")
        val host = field(transport, "host") as SessionTransportHost<BluetoothSocket>

        init {
            fixtures += this
            state.running.set(true)
            state.connected = true
            state.advanceControlSession()
            state.airPodsDevice = device
            state.selectedAddress = address
            transport.admit(socket)
        }

        /** The single production entry point a real reader thread calls for one frame. */
        fun deliver(packet: ByteArray) = host.onPacket(socket, state.controlSessionId, packet)

        /** Post-handshake generation: only then does admitIncoming forward non-0x1D reports. */
        fun admitControls() { state.controlReady = true }

        /** Same layout as the admission fixture; the payload is the AACP string table. */
        fun informationPacket(
            reportedName: String = name,
            reportedSerial: String = serial,
            reportedModel: String = model,
        ): ByteArray = byteArrayOf(4, 0, 4, 0, 0x1d, 0, 1, 0) +
            (listOf("descriptor", reportedName, reportedModel, "Apple", reportedSerial, "8A123"))
                .joinToString("\u0000", postfix = "\u0000").encodeToByteArray()

        /** 04 00 04 00 | 31 00 | count | type . . length . . | payload (LibrePods layout). */
        fun proximityKeyPacket(payload: ByteArray = key): ByteArray =
            byteArrayOf(4, 0, 4, 0, 0x31, 0, 1, 0x01, 0, payload.size.toByte(), 0) + payload

        /** Non-sensitive control report: 0x0D LISTENING_MODE with the raw AACP mode. */
        fun modePacket(raw: Int) = byteArrayOf(4, 0, 4, 0, 9, 0, 0x0d, raw.toByte(), 0, 0, 0)

        /**
         * Replace only the INFORMATION callback with one that throws a marker message; every
         * other decoded event keeps its production owner. Returns the callback to restore.
         */
        fun failInformationCallback(message: String): AACPManager.PacketCallback {
            val production = field(aacp, "callback")!! as AACPManager.PacketCallback
            callbackField().set(
                aacp,
                object : AACPManager.PacketCallback by production {
                    override fun onDeviceInformationReceived(
                        deviceInformation: AACPManager.Companion.AirPodsInformation
                    ) {
                        throw IllegalStateException(message)
                    }
                })
            return production
        }

        fun restoreInformationCallback(production: AACPManager.PacketCallback) {
            callbackField().set(aacp, production)
        }

        fun close() {
            state.running.set(false)
            runCatching { session.stop() }
            runCatching { socket.close() }
            runCatching { outbound.close() }
        }
    }

    private val earPacket = byteArrayOf(4, 0, 4, 0, 4, 0, 2, 4, 1, 99, 2, 0, 2, 1, 100, 1, 0)

    private fun Fixture.reserveOpening(): DeviceSupportChannel.ConnectionReservationToken {
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        SupportLeaseFixture.resetPublisher(context)
        Shadows.shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        context.getSharedPreferences(DeviceSupportChannel.PREFS, Context.MODE_PRIVATE)
            .edit().putString(address, model).commit()
        val token = checkNotNull(DeviceSupportChannel.reserveConnection(context, address, bonded = true))
        // Mirror the attempt owned by this socket immediately after transport.admit.
        for (property in listOf("connectionReservation", "openingEarAttempt")) {
            ProtocolSession::class.java.getDeclaredField(property).apply { isAccessible = true }
                .set(session, token)
        }
        ShadowLog.clear()
        return token
    }

    private fun openingReports() = Shadows.shadowOf(RuntimeEnvironment.getApplication())
        .broadcastIntents.filter { it.action == OpeningEarReport.ACTION }

    private fun Fixture.drainOpening(frames: Int) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(25))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(frames, state.earlyReadbacks.size)
        assertTrue(state.earlyReadbacks.all { it !== earPacket && it.contentEquals(earPacket) })
        assertFalse(state.controlReady)
        assertTrue(DeviceSupportChannel.token(address) == null)
        val forbidden = identityNeedles(address) + identityNeedles(name) + identityNeedles(serial) + hexNeedles(key)
        assertFalse("开盖回放日志不得包含设备身份或配对密钥", capturedLines().any { line ->
            forbidden.any { line.contains(it, ignoreCase = true) }
        })
    }

    @Test fun openingEarsSendOnceAtReceiptTimeButQueueBothFrames() {
        val f = Fixture()
        val token = f.reserveOpening()
        val receivedAt = SystemClock.elapsedRealtime()
        f.deliver(earPacket)
        assertTrue(openingReports().isEmpty())
        ShadowSystemClock.advanceBy(Duration.ofMillis(10))
        f.deliver(earPacket)
        f.drainOpening(2)

        val intent = openingReports().single()
        assertEquals("com.xiaomi.bluetooth", intent.`package`)
        val reading = checkNotNull(OpeningEarReport.read(intent))
        assertTrue(reading.address == f.address && reading.publisher == token.publisher &&
            reading.attempt == token.attempt)
        assertEquals(99, reading.left)
        assertEquals(100, reading.right)
        assertEquals(receivedAt, reading.at)
    }

    @Test fun openingEarsDropWhenReservationIsReleasedBeforeDelivery() {
        val f = Fixture()
        val token = f.reserveOpening()
        f.deliver(earPacket)
        assertTrue(field(f.session, "openingEarAttempt") == null)
        assertTrue(DeviceSupportChannel.releaseConnection(f.context, token))
        f.drainOpening(1)
        assertTrue(openingReports().isEmpty())
    }

    @Test fun openingEarsRecheckBondBeforeDelivery() {
        val f = Fixture()
        f.reserveOpening()
        f.deliver(earPacket)
        assertTrue(field(f.session, "openingEarAttempt") == null)
        Shadows.shadowOf(f.device).setBondState(BluetoothDevice.BOND_NONE)
        f.drainOpening(1)
        assertTrue(openingReports().isEmpty())
    }

    @Test fun earlyInformationIsParsedButItsNameAndSerialNeverReachTheLog() {
        val f = Fixture()
        assertFalse("0x1D 在准入前就由 admitIncoming 直通 handleIncoming", f.state.controlReady)

        ShadowLog.clear()
        f.deliver(f.informationPacket())

        // The wire report must still be decoded: redaction may not cost the identity itself.
        assertEquals(model, f.session.modelNumber)
        assertEquals(serial, f.session.serialNumber)
        assertEquals(name, f.session.deviceName)
        assertLogged("真实 AACP INFORMATION 分支仍被走到") { it.contains("Parsing Information Packet") }
        assertLogged("序列号只报长度、不报内容") {
            it.contains("INFORMATION fw=8A123// serialLen=${serial.length}") && !it.contains(serial)
        }

        assertNoIdentityInLogs("有效 INFO")
    }

    @Test fun rejectedInformationKeepsTheRejectedModelOutOfTheLogs() {
        val f = Fixture()

        ShadowLog.clear()
        f.deliver(f.informationPacket(reportedModel = "A9999"))

        // Rejection really happened, and nothing from the packet was adopted.
        assertEquals(AirPodsResult.ERR_UNSUPPORTED, f.state.identityResult ?: 0)
        assertTrue("拒绝落在本次会话的目标上",
            f.state.rejectedAddresses.any { it.equals(f.address, ignoreCase = true) })
        assertTrue("拒绝原因发给用户: ${f.state.rejectionMessage}", f.state.rejectionMessage.contains("A9999"))
        assertEquals("", f.session.modelNumber)
        assertEquals("", f.session.serialNumber)
        assertLogged("AACP 已解析该包") { it.contains("Parsing Information Packet") }

        assertNoIdentityInLogs("被拒 INFO")
    }

    @Test fun informationWithACorruptedHeaderIsRejectedWithoutDumpingItsPayload() {
        val f = Fixture()
        val corrupted = f.informationPacket().also { it[3] = 0x01.toByte() }

        ShadowLog.clear()
        f.deliver(corrupted)

        // A damaged frame is not identity: nothing may be adopted from it.
        assertEquals("", f.session.modelNumber)
        assertEquals("", f.session.serialNumber)
        assertLogged("坏帧仍留一条可定位日志") { it.contains("does not start with expected header") }

        assertNoIdentityInLogs("坏帧 INFO")
    }

    @Test fun aFailingInformationCallbackCannotReintroduceIdentityThroughTheErrorLog() {
        val f = Fixture()
        val marker = "recorded failure for $name/$serial"
        val production = f.failInformationCallback(marker)

        ShadowLog.clear()
        f.deliver(f.informationPacket())

        // The catch branch ran: the parse failure stays diagnosable instead of killing the session.
        assertLogged("异常仍可定位") { it.contains("packet handle") }

        assertNoIdentityInLogs("解析异常")

        // With the real callback back, the same session must still accept and apply reports.
        f.restoreInformationCallback(production)
        f.deliver(f.informationPacket())
        assertEquals("异常没有把会话拖成不可用", model, f.session.modelNumber)
        f.admitControls()
        f.deliver(f.modePacket(raw = 2))
        assertEquals("后续模式回读仍被应用", 2,
            f.state.listeningReports.snapshot(f.state.controlSessionId).rawValue)
    }

    @Test fun admittedProximityKeyIsRedactedWhileTheKeyStillReachesTheHost() {
        val f = Fixture()
        f.admitControls()

        ShadowLog.clear()
        f.deliver(f.proximityKeyPacket())

        assertLogged("0x31 走已脱敏标记") { it.contains("RX proximity identity (redacted)") }
        // The key must still be delivered, or "redaction" would have removed the feature itself.
        val stored = f.context.getSharedPreferences("hyperpods_lid_identity", Context.MODE_PRIVATE)
        assertEquals(f.address, stored.getString("address", null).orEmpty().uppercase())
        assertEquals(LidIdentity.hex(key), stored.getString("key", null).orEmpty())

        assertNoSecretInLogs("0x31 私钥", hexNeedles(key))
    }

    @Test fun proximityKeyPacketWithACorruptedHeaderNeverReachesTheLogThroughTheAacpRejection() {
        val f = Fixture()
        f.admitControls()
        // Same 0x31 frame, only byte[3] damaged: `handleIncoming` still recognises opcode 0x31
        // and redacts, but `AACPManager.receivePacket` sees a header that is not 04 00 04 00 and
        // rejects the frame. That rejection used to be the second, *unredacted* dump of the key.
        val corrupted = f.proximityKeyPacket().also { it[3] = 0x01.toByte() }

        ShadowLog.clear()
        f.deliver(corrupted)

        // The rejecting owner is still identifiable, and the session keeps running.
        assertLogged("坏帧 0x31 仍留一条可定位日志") {
            it.contains("does not start with expected header") && it.contains("len=${corrupted.size}")
        }
        assertLogged("0x31 在 RX 侧仍走已脱敏标记") { it.contains("RX proximity identity (redacted)") }
        // A frame the transport refused is not identity: the key must not have been adopted.
        val stored = f.context.getSharedPreferences("hyperpods_lid_identity", Context.MODE_PRIVATE)
        assertFalse("坏帧不得被当成私钥投递",
            stored.getString("key", null).orEmpty() == LidIdentity.hex(key))

        assertNoSecretInLogs("坏帧 0x31 私钥", hexNeedles(key))
    }

    @Test fun aNonSensitiveModeReportKeepsItsDiagnosticHexLine() {
        val f = Fixture()
        f.deliver(f.informationPacket())
        f.admitControls()

        ShadowLog.clear()
        f.deliver(f.modePacket(raw = 2))

        assertEquals(NoiseMode.NOISE_CANCELLATION, f.session.noiseMode)
        assertEquals("回读被真实跟踪器记录", 2,
            f.state.listeningReports.snapshot(f.state.controlSessionId).rawValue)
        assertLogged("普通包的诊断 hex 仍在") { it.contains("RX 04 00 04 00 09 00 0D 02") }
        assertLogged("模式回读仍被应用") { it.contains("LISTENING_MODE") }
    }

    // --- captured-log inspection -------------------------------------------------------

    /** Every captured line, with the throwable's class and message: all of it is log output. */
    private fun capturedLines(): List<String> = ShadowLog.getLogs().map {
        "${it.tag}: ${it.msg}" + (it.throwable?.let { t -> " ${t.javaClass.name}: ${t.message}" } ?: "")
    }

    private fun assertLogged(label: String, predicate: (String) -> Boolean) {
        assertTrue(
            "$label：预期日志缺失，实际捕获=${capturedLines().joinToString("\n")}",
            capturedLines().any(predicate)
        )
    }

    private fun assertNoIdentityInLogs(label: String) =
        assertNoSecretInLogs(label, identityNeedles(name) + identityNeedles(serial))

    private fun assertNoSecretInLogs(label: String, forbidden: List<String>) {
        val needles = forbidden.filter { it.isNotBlank() }
        val lines = capturedLines()
        val offenders = lines.filter { line -> needles.any(line::contains) }
        // One-line statistic so the caller can quantify redaction without dumping the material
        // itself: label + how many lines were scanned + how many still carried a needle.
        println("privacy-stat label=$label capturedCount=${lines.size} offendersCount=${offenders.size}")
        assertTrue(
            "$label：日志里出现合成身份的明文/十六进制 -> ${offenders.joinToString("\n")}",
            offenders.isEmpty()
        )
    }

    /** Plain text plus the hexadecimal shapes production uses for byte payloads. */
    private fun identityNeedles(value: String): List<String> =
        listOf(value) + hexNeedles(value.encodeToByteArray())

    private fun hexNeedles(bytes: ByteArray): List<String> {
        val spaced = bytes.joinToString(" ") { "%02X".format(it) }
        val compact = bytes.joinToString("") { "%02X".format(it) }
        return listOf(spaced, compact, spaced.lowercase(), compact.lowercase())
    }

    companion object {
        private var fixtureNumber = 0
        private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(target)
        private fun callbackField(): java.lang.reflect.Field =
            AACPManager::class.java.getDeclaredField("callback").apply { isAccessible = true }
    }
}
