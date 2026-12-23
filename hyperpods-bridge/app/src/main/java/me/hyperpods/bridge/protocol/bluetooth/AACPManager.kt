/*
 * Vendored into HyperPods Bridge from LibrePods (GPL-3.0).
 * Upstream: https://github.com/librepods-org/librepods
 * Package renamed for the HyperPods standalone module.
 */

/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

@file:OptIn(ExperimentalEncodingApi::class)

package me.hyperpods.bridge.protocol.bluetooth

import android.util.Log
import me.hyperpods.bridge.protocol.data.Capability
import me.hyperpods.bridge.protocol.data.CustomEq
import me.hyperpods.bridge.protocol.data.hasPrefix
import me.hyperpods.bridge.protocol.data.toDiagnosticHex
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Manager class for Apple Accessory Communication Protocol (AACP)
 * This class is responsible for handling the L2CAP socket management,
 * constructing and parsing packets for communication with AirPods.
 */
class AACPManager {
    private val TAG = "AACPManager[${System.identityHashCode(this)}]"

    init {
        // 2026-11-17 wiretap1：调试包把唯一的发件通道登记给线路记录器，便于 adb 探测。
        WireTap.sender = { packet -> sendDataPacket(packet) }
        WireTap.rawSender = { frame -> sendPacket(frame) }
    }
    companion object {
        @Suppress("unused")
        object Opcodes {
            const val SET_FEATURE_FLAGS: Byte = 0x4D
            const val REQUEST_NOTIFICATIONS: Byte = 0x0F
            const val BATTERY_INFO: Byte = 0x04
            const val CONTROL_COMMAND: Byte = 0x09
            const val EAR_DETECTION: Byte = 0x06
            const val CONVERSATION_AWARENESS: Byte = 0x4B
            const val INFORMATION: Byte = 0x1D
            const val RENAME: Byte = 0x1A
            const val HEADTRACKING: Byte = 0x17
            const val PROXIMITY_KEYS_REQ: Byte = 0x30
            const val PROXIMITY_KEYS_RSP: Byte = 0x31
            const val STEM_PRESS: Byte = 0x19
            const val HEADPHONE_ACCOMMODATION: Byte = 0x53
            const val CONNECTED_DEVICES: Byte = 0x2E // TiPi 1
            const val AUDIO_SOURCE: Byte = 0x0E // TiPi 2
            const val SMART_ROUTING: Byte = 0x10
            const val TIPI_3: Byte = 0x0C // Don't know this one
            const val SMART_ROUTING_RESP: Byte = 0x11
            const val SEND_CONNECTED_MAC: Byte = 0x14
            const val AUDIO_SOURCE_2: Byte = 0x0C // seems redundant?
            const val CUSTOM_EQ: Byte = 0x63
        }

        private val HEADER_BYTES = byteArrayOf(0x04, 0x00, 0x04, 0x00)

        data class ControlCommandStatus(
            val identifier: ControlCommandIdentifiers, val value: ByteArray
        ) {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (javaClass != other?.javaClass) return false

                other as ControlCommandStatus

                if (identifier != other.identifier) return false
                if (!value.contentEquals(other.value)) return false

                return true
            }

            override fun hashCode(): Int {
                var result: Int = identifier.hashCode()
                result = 31 * result + value.contentHashCode()
                return result
            }
        }

        //        @Suppress("unused")
        enum class ControlCommandIdentifiers(val value: Byte) {
            MIC_MODE(0x01), BUTTON_SEND_MODE(0x05), VOICE_TRIGGER(0x12), SINGLE_CLICK_MODE(0x14), DOUBLE_CLICK_MODE(
                0x15
            ),
            CLICK_HOLD_MODE(0x16), DOUBLE_CLICK_INTERVAL(0x17), CLICK_HOLD_INTERVAL(0x18), LISTENING_MODE_CONFIGS(
                0x1A
            ),
            ONE_BUD_ANC_MODE(0x1B), CROWN_ROTATION_DIRECTION(0x1C), LISTENING_MODE(0x0D), AUTO_ANSWER_MODE(
                0x1E
            ),
            CHIME_VOLUME(0x1F), VOLUME_SWIPE_INTERVAL(0x23), CALL_MANAGEMENT_CONFIG(0x24), VOLUME_SWIPE_MODE(
                0x25
            ),
            ADAPTIVE_VOLUME_CONFIG(0x26), SOFTWARE_MUTE_CONFIG(0x27), CONVERSATION_DETECT_CONFIG(
                0x28
            ),
            SSL(0x29), HEARING_AID(0x2C), AUTO_ANC_STRENGTH(0x2E), HPS_GAIN_SWIPE(0x2F), HRM_STATE(
                0x30
            ),
            IN_CASE_TONE_CONFIG(0x31), SIRI_MULTITONE_CONFIG(0x32), HEARING_ASSIST_CONFIG(0x33), ALLOW_OFF_OPTION(
                0x34
            ),
            STEM_CONFIG(0x39), SLEEP_DETECTION_CONFIG(0x35), ALLOW_AUTO_CONNECT(0x36), // not sure what this does, AUTOMATIC_CONNECTION is the only one used, but this is newer... so ¯\_(ツ)_/¯
            EAR_DETECTION_CONFIG(0x0A), AUTOMATIC_CONNECTION_CONFIG(0x20), OWNS_CONNECTION(0x06), PPE_TOGGLE_CONFIG(
                0x37
            ),
            PPE_CAP_LEVEL_CONFIG(0x38),
            DYNAMIC_END_OF_CHARGE(0x3B),
            IN_CASE_TONE_VOLUME(0x40),

            // Not wired to any UI yet — listed so the diagnostic probe can address them by name.
            // Their value ranges are undocumented (LibrePods says "feel free to experiment").
            TEMPORARY_PAIRING_CONFIG(0x3A),
            SYSTEM_SIRI_MESSAGE_CONFIG(0x3C),
            HEARING_AID_GENERIC_CONFIG(0x3D),
            UPLINK_EQ_BUD_CONFIG(0x3E),
            UPLINK_EQ_SOURCE_CONFIG(0x3F),
            DISABLE_BUTTON_INPUT_CONFIG(0x41);

            companion object {
                private val byByte = arrayOfNulls<ControlCommandIdentifiers>(256).apply {
                    for (entry in entries) this[entry.value.toInt() and 0xff] = entry
                }

                fun fromByte(byte: Byte): ControlCommandIdentifiers? =
                    byByte[byte.toInt() and 0xff]
            }
        }

        enum class ProximityKeyType(val value: Byte) {
            IRK(0x01), ENC_KEY(0x04);

            companion object {
                fun fromByte(byte: Byte): ProximityKeyType = entries.find { it.value == byte }
                    ?: throw IllegalArgumentException("Unknown ProximityKeyType: $byte")
            }
        }

        enum class StemPressType(val value: Byte) {
            SINGLE_PRESS(0x05), DOUBLE_PRESS(0x06), TRIPLE_PRESS(0x07), LONG_PRESS(0x08);

            companion object {
                fun fromByte(byte: Byte): StemPressType? = entries.find { it.value == byte }
            }
        }

        enum class StemPressBudType(val value: Byte) {
            LEFT(0x01), RIGHT(0x02);

            companion object {
                fun fromByte(byte: Byte): StemPressBudType? = entries.find { it.value == byte }
            }
        }

        enum class AudioSourceType(val value: Byte) {
            NONE(0x00), CALL(0x01), MEDIA(0x02);

            companion object {
                fun fromByte(byte: Byte): AudioSourceType? = entries.find { it.value == byte }
            }
        }

        data class AudioSource(
            val mac: String, val type: AudioSourceType
        )

        data class ConnectedDevice(
            val mac: String, val info1: Byte, val info2: Byte, var type: String?,
            var reliableDisplayName: String? = null
        )

        data class AirPodsInformation(
            val name: String,
            val modelNumber: String,
            val manufacturer: String,
            val serialNumber: String,
            val version1: String,
            val version2: String,
            val hardwareRevision: String,
            val updaterIdentifier: String,
            val leftSerialNumber: String,
            val rightSerialNumber: String,
            val version3: String
        )
    }

    // CopyOnWriteArrayList：写方是 AACP 读线程（`removeAll`+`add` 两步），读方是主线程/Binder 线程
    // （`getControlCommandStatus` / `ControlCommandRepository.getMap` 的 associate 迭代）。
    // 普通 MutableList 下这两步非原子：读可能"有值当没有"，迭代时还会抛 ConcurrentModificationException。
    var controlCommandStatusList: MutableList<ControlCommandStatus> =
        java.util.concurrent.CopyOnWriteArrayList<ControlCommandStatus>()
    var controlCommandListeners: MutableMap<ControlCommandIdentifiers, MutableList<ControlCommandListener>> =
        java.util.concurrent.ConcurrentHashMap()

    /** 所有权由 AACP 读线程写、由主线程的媒体回调读（peerOwnsAudio）—— 无锁跨越，必须 volatile。 */
    @Volatile var owns: Boolean = false
        private set

    var oldConnectedDevices: List<ConnectedDevice> = listOf()
        private set

    var connectedDevices: List<ConnectedDevice> = listOf()
        private set

    /** 同上：主线程读它判断「是不是别的设备在放」，读线程写。 */
    @Volatile var audioSource: AudioSource? = null
        private set

    var eqData = FloatArray(8)
        private set

    var eqOnPhone: Boolean = false
        private set

    var eqOnMedia: Boolean = false
        private set

    var customEq: CustomEq = CustomEq(state = 1, low = 50, mid = 50, high = 50)
        private set

    var customEqCallback: ((CustomEq) -> Unit)? = null

    fun getControlCommandStatus(identifier: ControlCommandIdentifiers): ControlCommandStatus? {
        // Always the latest value — older LISTENING_MODE etc. must not stick
        return controlCommandStatusList.findLast { it.identifier == identifier }
    }

    /**
     * Quietly rewrite the latest status for [identifier] without notifying listeners.
     * Used after Conversation Awareness ends: firmware restores preferred ANC but often
     * does not re-send LISTENING_MODE, leaving the table stuck on Transparency.
     */
    fun updateControlCommandStatusQuiet(
        identifier: ControlCommandIdentifiers,
        value: ByteArray
    ) {
        controlCommandStatusList.removeAll { it.identifier == identifier }
        controlCommandStatusList.add(ControlCommandStatus(identifier, value))
        if (identifier == ControlCommandIdentifiers.OWNS_CONNECTION) {
            owns = value.isNotEmpty() && value[0] == 0x01.toByte()
        }
    }

    private fun setControlCommandStatusValue(
        identifier: ControlCommandIdentifiers, value: ByteArray
    ) {
        // Cache the device-reported state FIRST (and mirror ownership) so any listener invoked
        // below observes the *current* value via getControlCommandStatus()/owns instead of the
        // previous one. Notification still happens exactly once, after the cache is authoritative.
        // Drop all previous entries for this identifier (avoid find() returning stale mode)
        controlCommandStatusList.removeAll { it.identifier == identifier }
        controlCommandStatusList.add(ControlCommandStatus(identifier, value))

        if (identifier == ControlCommandIdentifiers.OWNS_CONNECTION) {
            owns = value.isNotEmpty() && value[0] == 0x01.toByte()
        }

        controlCommandListeners[identifier]?.forEach { listener ->
            listener.onControlCommandReceived(ControlCommand(identifier.value, value))
        }
    }

    interface PacketCallback {
        fun onBatteryInfoReceived(batteryInfo: ByteArray)
        fun onEarDetectionReceived(earDetection: ByteArray)
        fun onConversationAwarenessReceived(conversationAwareness: ByteArray)
        fun onControlCommandReceived(controlCommand: ByteArray)
        fun onDeviceInformationReceived(deviceInformation: AirPodsInformation)
        fun onHeadTrackingReceived(headTracking: ByteArray)
        fun onUnknownPacketReceived(packet: ByteArray)
        fun onProximityKeysReceived(proximityKeys: ByteArray)
        fun onStemPressReceived(stemPress: ByteArray)
        fun onAudioSourceReceived(audioSource: ByteArray)
        fun onOwnershipChangeReceived(owns: Boolean)
        fun onConnectedDevicesReceived(connectedDevices: List<ConnectedDevice>)
        fun onPeerIdentityChanged() {}
        fun onOwnershipToFalseRequest(sender: String, reasonReverseTapped: Boolean)
        fun onShowNearbyUI(sender: String)
        fun onHeadphoneAccommodationReceived(eqData: FloatArray)
        fun onCustomEqReceived(customEq: CustomEq)
        fun onCapabilitiesReceived(capabilities: List<Capability>)
    }

    fun parseStemPressResponse(data: ByteArray): Pair<StemPressType, StemPressBudType> {
        Log.i(TAG, "Stem press raw: ${data.toDiagnosticHex()}")
        // Layout: 04 00 04 00 | 19 00 | type | bud  — may be longer than 8 on some firmwares
        if (data.size < 8) {
            throw IllegalArgumentException("Stem press packet too short: ${data.size}")
        }
        var op = -1
        for (i in 0 until data.size - 3) {
            if (data[i] == Opcodes.STEM_PRESS) {
                op = i
                break
            }
        }
        if (op < 0) {
            throw IllegalArgumentException("No STEM_PRESS opcode in packet")
        }
        // After opcode: often 0x00 then type, bud — LibrePods uses indices 6,7 for header@0
        val typeByte = if (op + 2 < data.size) data[op + 2] else data[op + 1]
        val budByte = if (op + 3 < data.size) data[op + 3] else data[op + 2]
        val type = StemPressType.fromByte(typeByte)
            ?: StemPressType.fromByte(data.getOrNull(op + 1) ?: typeByte)
            ?: throw IllegalArgumentException("Unknown Stem Press Type: ${"%02X".format(typeByte)}")
        val bud = StemPressBudType.fromByte(budByte)
            ?: StemPressBudType.fromByte(data.getOrNull(op + 2) ?: budByte)
            ?: throw IllegalArgumentException("Unknown Stem Press Bud: ${"%02X".format(budByte)}")
        return Pair(type, bud)
    }

    interface ControlCommandListener {
        fun onControlCommandReceived(controlCommand: ControlCommand)
    }

    fun registerControlCommandListener(
        identifier: ControlCommandIdentifiers, callback: ControlCommandListener
    ) {
        controlCommandListeners.getOrPut(identifier) { mutableListOf() }.add(callback)
    }

    fun unregisterControlCommandListener(
        identifier: ControlCommandIdentifiers, callback: ControlCommandListener
    ) {
        controlCommandListeners[identifier]?.remove(callback)
    }

    private var callback: PacketCallback? = null

    fun setPacketCallback(callback: PacketCallback) {
        this.callback = callback
    }

    fun createDataPacket(data: ByteArray): ByteArray {
        return HEADER_BYTES + data
    }

    fun createControlCommandPacket(identifier: Byte, data: ByteArray): ByteArray {
        val opcode = byteArrayOf(Opcodes.CONTROL_COMMAND, 0x00)
        val payload = ByteArray(7)

        System.arraycopy(opcode, 0, payload, 0, 2)
        payload[2] = identifier

        val dataLength = minOf(data.size, 4)
        System.arraycopy(data, 0, payload, 3, dataLength)

        return payload
    }

    fun sendDataPacket(data: ByteArray): Boolean {
        return sendPacket(createDataPacket(data))
    }

    // NOTE (outbound vs readback): sendControlCommand* are *requests*, not device reports. They
    // must never write controlCommandStatusList nor fire controlCommandListeners — a failed send
    // would otherwise be cached as if the headset had reported it, poisoning every later readback.
    // Only receivePacket() (a genuine device report) updates status and notifies listeners.
    fun sendControlCommand(identifier: Byte, value: ByteArray): Boolean {
        if (ControlCommandIdentifiers.fromByte(identifier) == null) return false
        return sendDataPacket(createControlCommandPacket(identifier, value))
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun sendControlCommand(identifier: Byte, value: Byte): Boolean {
        if (ControlCommandIdentifiers.fromByte(identifier) == null) return false
        return sendDataPacket(createControlCommandPacket(identifier, byteArrayOf(value)))
    }

    fun sendControlCommand(identifier: Byte, value: Boolean): Boolean {
        val bytes = if (value) byteArrayOf(0x01) else byteArrayOf(0x02)
        if (ControlCommandIdentifiers.fromByte(identifier) == null) return false
        return sendDataPacket(createControlCommandPacket(identifier, bytes))
    }

    fun sendControlCommand(identifier: Byte, value: Int): Boolean {
        if (ControlCommandIdentifiers.fromByte(identifier) == null) return false
        return sendDataPacket(createControlCommandPacket(identifier, byteArrayOf(value.toByte())))
    }

    fun parseProximityKeysResponse(data: ByteArray): Map<ProximityKeyType, ByteArray> {
        // 2026-10-20 审查 S2-14：原来这里把**整个响应包**以 hex 打出来 ——
        // 包里就是 IRK / ENC_KEY 本身，等于把密钥原样写进 logcat。只留包长。
        Log.d(TAG, "Parsing Proximity Keys Response: ${data.size} bytes (payload redacted)")
        return AacpParsers.parseProximityKeys(
            data = data,
            onUnknownKeyType = { keyType ->
                Log.e(TAG, "incorrect key type received: $keyType (key redacted)")
            },
            onKeyParsed = { keyType, keyLength ->
                // 2026-10-20 审查 S2-14：**不要把这个 key 打进日志**。
                // 只留类型与长度，口径与 ProtocolSession.handleIncoming 一致。
                Log.d(TAG, "Parsed Proximity Key: Type=$keyType, Length=$keyLength (value redacted)")
            }
        )
    }

    fun sendRequestProximityKeys(type: Byte): Boolean {
        Log.d(TAG, "Requesting proximity keys of type: ${type.toString(16)}")
        return sendDataPacket(createRequestProximityKeysPacket(type))
    }

    fun createRequestProximityKeysPacket(type: Byte): ByteArray {
        val opcode = byteArrayOf(Opcodes.PROXIMITY_KEYS_REQ, 0x00)
        val data = byteArrayOf(type, 0x00)
        return opcode + data
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun receivePacket(packet: ByteArray) {
        WireTap.recv(packet)
        if (!packet.hasPrefix(HEADER_BYTES)) {
            // 2026-11-12 审查：帧头不对就说明这个包的 opcode 不可分类，因此**不能**再把整包
            // hex 打出来 —— 被拒的很可能正是载荷里带设备名/序列号（0x1D）或私钥（0x31）的帧，
            // 那等于在「拒绝」这条路上把同一份身份原样写进 logcat。只留长度与错误类别。
            Log.w(
                TAG, "Received packet does not start with expected header: len=${packet.size} " +
                    "(header mismatch, payload not logged)"
            )
            return
        }
        if (packet.size < 6) {
            Log.w(TAG, "Received packet too short: len=${packet.size} (payload not logged)")
            return
        }

        when (val opcode = packet[4]) {
            Opcodes.BATTERY_INFO -> {
                callback?.onBatteryInfoReceived(packet)
            }

            Opcodes.CONTROL_COMMAND -> {
                val controlCommand = try {
                    ControlCommand.fromByteArray(packet)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse control command: ${e.message}")
                    callback?.onUnknownPacketReceived(packet)
                    return
                }
                val controlCommandIdentifier =
                    ControlCommandIdentifiers.fromByte(controlCommand.identifier) ?: return
                setControlCommandStatusValue(
                    controlCommandIdentifier,
                    controlCommand.value
                )
                Log.d(
                    TAG,
                    "Control command received: ${controlCommand.identifier.toHexString()} - ${
                        controlCommand.value.toDiagnosticHex()
                    }")

                if (controlCommandIdentifier == ControlCommandIdentifiers.OWNS_CONNECTION) {
                    callback?.onOwnershipChangeReceived(owns)
                }

                callback?.onControlCommandReceived(packet)
            }

            Opcodes.EAR_DETECTION -> {
                callback?.onEarDetectionReceived(packet)
            }

            Opcodes.CONVERSATION_AWARENESS -> {
                callback?.onConversationAwarenessReceived(packet)
            }

            Opcodes.HEADTRACKING -> {
                if (packet.size < 70) {
                    Log.w(
                        TAG, "Received HEADTRACKING packet too short: ${
                        packet.toDiagnosticHex()
                    }")
                    return
                }
                callback?.onHeadTrackingReceived(packet)
            }

            Opcodes.PROXIMITY_KEYS_RSP -> {
                callback?.onProximityKeysReceived(packet)
            }

            Opcodes.STEM_PRESS -> {
                callback?.onStemPressReceived(packet)
            }

            Opcodes.AUDIO_SOURCE -> {
                try {
                    cacheAudioSourceResponse(packet)
                    callback?.onAudioSourceReceived(packet)
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing audio source response: ${e.javaClass.simpleName}")
                }
            }

            Opcodes.CONNECTED_DEVICES -> {
                // 坏包以前会把 AIOOBE 抛到 receivePacket 之外（由 handleIncoming 兜住、整包丢弃）：
                // 现在就地记一行、状态保持不变，与 AUDIO_SOURCE 分支（:542-550）对齐。
                val parsed = try {
                    parseConnectedDevicesResponse(packet, connectedDevices)
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing connected devices response: ${e.javaClass.simpleName}")
                    null
                }
                if (parsed != null) {
                    oldConnectedDevices = connectedDevices
                    connectedDevices = parsed
                    callback?.onConnectedDevicesReceived(connectedDevices)
                }
            }

            Opcodes.SMART_ROUTING_RESP -> {
                val routing = SmartRoutingPacketParser.parse(packet, allowReferences = true) ?: return
                val sender = routing.sender

                PeerDisplayIdentityParser.parse(packet)?.let { identity ->
                    connectedDevices.firstOrNull { it.mac.equals(identity.address, true) }?.let { device ->
                        if (device.reliableDisplayName != identity.name) {
                            device.reliableDisplayName = identity.name
                            callback?.onPeerIdentityChanged()
                        }
                    }
                }
                Log.d(
                    TAG,
                    "Smart Routing Response len=${packet.size} yield=${routing.yieldRequested} nearby=${routing.nearbyRequested} (identity redacted)"
                )
                if (routing.yieldRequested) {
                    callback?.onOwnershipToFalseRequest(
                        sender,
                        routing.reverseTapped
                    )
                }
                if (routing.nearbyRequested) {
                    callback?.onShowNearbyUI(sender)
                }
            }

            Opcodes.HEADPHONE_ACCOMMODATION -> {
                if (packet.size != 140) {
                    Log.w(
                        TAG,
                        "Received HEADPHONE_ACCOMMODATION packet of unexpected size: ${packet.size}, expected 140"
                    )
                    return
                }
                if (packet[6] != 0x84.toByte()) {
                    Log.w(
                        TAG,
                        "Received HEADPHONE_ACCOMMODATION packet with unexpected identifier: ${packet[6].toHexString()}, expected 0x84"
                    )
                    return
                }

                eqOnMedia = (packet[10] == 0x01.toByte())
                eqOnPhone = (packet[11] == 0x01.toByte())
                // there are 4 eqs. i am not sure what those are for, maybe all 4 listening modes, or maybe phone+media left+right, but then there shouldn't be another flag for phone/media visible. just directly the EQ... weird.
                // the EQs are little endian floats
                val eq1 =
                    ByteBuffer.wrap(packet, 12, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 44, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 76, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 108, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()

                // for now, taking just the first EQ
                eqData = FloatArray(8) { i -> eq1.get(i) }

                Log.d(
                    TAG,
                    "EQ Data set to: ${eqData.toList()}, eqOnPhone: $eqOnPhone, eqOnMedia: $eqOnMedia"
                )

                callback?.onHeadphoneAccommodationReceived(eqData)
            }

            Opcodes.INFORMATION -> {
                Log.d(TAG, "Parsing Information Packet")
                val information = parseInformationPacket(packet)
                callback?.onDeviceInformationReceived(information)
            }

            Opcodes.CUSTOM_EQ -> {
                Log.d(TAG, "Parsing CUSTOM_EQ: ${packet.toHexString()}")
                val reported = tryParseCustomEqPacket(packet) ?: return
                customEq = reported
                customEqCallback?.invoke(customEq)
                callback?.onCustomEqReceived(customEq)
            }

            else -> {
                Log.d(TAG, "Unhandled opcode received: ${opcode.toHexString()}")
                callback?.onUnknownPacketReceived(packet)
            }
        }
    }

    fun sendNotificationRequest(): Boolean {
        return sendDataPacket(createRequestNotificationPacket())
    }

    fun createRequestNotificationPacket(): ByteArray {
        val opcode = byteArrayOf(Opcodes.REQUEST_NOTIFICATIONS, 0x00)
        val data = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        // note to self #1: third byte is 0xfd when ear detection is disabled
        // note to self #2: this can be sent any time, not just at the start of the aacp connection
        return opcode + data
    }

    fun sendSetFeatureFlagsPacket(): Boolean {
        return sendDataPacket(createSetFeatureFlagsPacket())
    }

    fun createSetFeatureFlagsPacket(): ByteArray {
        val opcode = byteArrayOf(Opcodes.SET_FEATURE_FLAGS, 0x00)
        // 2026-11-17 readbackff1: iOS 抓包为 4D 00 FF …（AAP Definitions.md §Setting specific
        // features for AirPods Pro 2）；旧值 D7 少了 0x08/0x20 两个功能位，耳机在本次会话只回报
        // 17 项设置。改回苹果同款参数以验证是否能拿到其余设置的真实回读。
        val data = byteArrayOf(0xFF.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        return opcode + data
    }

    fun createHandshakePacket(): ByteArray {
        return byteArrayOf(
            0x00,
            0x00,
            0x04,
            0x00,
            0x01,
            0x00,
            0x02,
            0x00,
            0x00,
            0x00,
            0x00,
            0x00,
            0x00,
            0x00,
            0x00,
            0x00
        )
    }

    fun sendStartHeadTracking(): Boolean {
        return sendDataPacket(createStartHeadTrackingPacket())
    }

    fun createStartHeadTrackingPacket(): ByteArray {
        val opcode = byteArrayOf(Opcodes.HEADTRACKING, 0x00)
        val data = byteArrayOf(
            0x00,
            0x00,
            0x10,
            0x00,
            0x10,
            0x00,
            0x08,
            0xA1.toByte(),
            0x02,
            0x42,
            0x0B,
            0x08,
            0x0E,
            0x10,
            0x02,
            0x1A,
            0x05,
            0x01,
            0x40,
            0x9C.toByte(),
            0x00,
            0x00,
        )
        return opcode + data
    }

    fun createAlternateStartHeadTrackingPacket(): ByteArray {
        val opcode = byteArrayOf(Opcodes.HEADTRACKING, 0x00)
        val data = byteArrayOf(
            0x00,
            0x00,
            0x10,
            0x00,
            0x0F,
            0x00,
            0x08,
            0x73,
            0x42,
            0x0B,
            0x08,
            0x10,
            0x10,
            0x02,
            0x1A,
            0x05,
            0x01,
            0x40,
            0x9C.toByte(),
            0x00,
            0x00
        )
        return opcode + data
    }

    fun sendStopHeadTracking(): Boolean {
        return sendDataPacket(createStopHeadTrackingPacket())
    }

    fun createStopHeadTrackingPacket(): ByteArray {
        val opcode = byteArrayOf(Opcodes.HEADTRACKING, 0x00)
        val data = byteArrayOf(
            0x00,
            0x00,
            0x10,
            0x00,
            0x11,
            0x00,
            0x08,
            0x7E,
            0x10,
            0x02,
            0x42,
            0x0B,
            0x08,
            0x4E,
            0x10,
            0x02,
            0x1A,
            0x05,
            0x01,
            0x00,
            0x00,
            0x00,
            0x00
        )
        return opcode + data
    }

    fun createAlternateStopHeadTrackingPacket(): ByteArray {
        val opcode = byteArrayOf(Opcodes.HEADTRACKING, 0x00)
        val data = byteArrayOf(
            0x00,
            0x00,
            0x10,
            0x00,
            0x0F,
            0x00,
            0x08,
            0x75,
            0x42,
            0x0B,
            0x08,
            0x10,
            0x10,
            0x02,
            0x1A,
            0x05,
            0x01,
            0x00,
            0x00,
            0x00,
            0x00
        )
        return opcode + data
    }

    fun sendRename(name: String): Boolean {
        return sendDataPacket(createRenamePacket(name))
    }

    fun createRenamePacket(name: String): ByteArray {
        val nameBytes = name.toByteArray()
        val size = nameBytes.size
        val packet = ByteArray(5 + size)
        packet[0] = Opcodes.RENAME
        packet[1] = 0x00
        packet[2] = 0x01
        packet[3] = size.toByte()
        packet[4] = 0x00
        System.arraycopy(nameBytes, 0, packet, 5, size)

        return packet
    }

    fun sendMediaInformationNewDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (!me.hyperpods.bridge.protocol.utils.FastBleCrypto.isMacAddress(selfMacAddress) ||
            !me.hyperpods.bridge.protocol.utils.FastBleCrypto.isMacAddress(targetMacAddress)
        ) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(
                TAG,
                "Invalid MAC address format (addresses redacted)"
            )
            return false
        }
        Log.d(TAG, "Media routing addresses validated")
        Log.d(TAG, "Sending Media Information packet to verified peer")
        return sendDataPacket(
            createMediaInformationNewDevicePacket(
                selfMacAddress,
                targetMacAddress
            )
        )
    }

    fun createMediaInformationNewDevicePacket(
        selfMacAddress: String,
        targetMacAddress: String
    ): ByteArray {
        val opcode = byteArrayOf(Opcodes.SMART_ROUTING, 0x00)
        val buffer = ByteBuffer.allocate(116)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x6C, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A))
        buffer.put("playingApp".toByteArray())
        buffer.put(0x42)
        buffer.put("NA".toByteArray())
        buffer.put(0x52)
        buffer.put("hostStreamingState".toByteArray())
        buffer.put(0x42)
        buffer.put("NO".toByteArray())
        buffer.put(0x49)
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x58)
        buffer.put("otherDevice".toByteArray())
        buffer.put("AudioCategory".toByteArray())
        buffer.put(byteArrayOf(0x30, 0x64))

        return opcode + buffer.array()
    }

    fun sendHijackRequest(selfMacAddress: String): Boolean {
        if (!me.hyperpods.bridge.protocol.utils.FastBleCrypto.isMacAddress(selfMacAddress)) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(TAG, "Invalid MAC address format (address redacted)")
            return false
        }
        var success = false
        for (connectedDevice in connectedDevices) {
            if (connectedDevice.mac != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Request packet to verified peer")
                success = sendDataPacket(createHijackRequestPacket(connectedDevice.mac)) || success
            }
        }
        return success
    }

    fun createHijackRequestPacket(targetMacAddress: String): ByteArray {
        val opcode = byteArrayOf(Opcodes.SMART_ROUTING, 0x00)
        val buffer = ByteBuffer.allocate(106)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x62, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte()))
        buffer.put(0x4A)
        buffer.put("localscore".toByteArray())
        buffer.put(byteArrayOf(0x30, 0x64))
        buffer.put(0x46)
        buffer.put("reason".toByteArray())
        buffer.put(0x48)
        buffer.put("Hijackv2".toByteArray())
        buffer.put(0x51)
        buffer.put("audioRoutingScore".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D, 0x01, 0x5F))
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x4B)
        buffer.put("remotescore".toByteArray())
        buffer.put(0xA5.toByte())

        return opcode + buffer.array()
    }

    fun sendMediaInformataion(selfMacAddress: String, streamingState: Boolean = false): Boolean {
        if (!me.hyperpods.bridge.protocol.utils.FastBleCrypto.isMacAddress(selfMacAddress)) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.d(TAG, "Invalid MAC address format (address redacted)")
            return false
        }
        Log.d(TAG, "Media routing address validated")
        val targetMac = connectedDevices.find { it.mac != selfMacAddress }?.mac
        if (targetMac == null) {
            Log.w(TAG, "Cannot send Media Information packet: No connected device found")
            return false
        }
        Log.d(TAG, "Sending Media Information packet to verified peer")
        return sendDataPacket(
            createMediaInformationPacket(
                selfMacAddress, targetMac, streamingState
            )
        )
    }

    fun createMediaInformationPacket(
        selfMacAddress: String, targetMacAddress: String, streamingState: Boolean = true
    ): ByteArray {
        val opcode = byteArrayOf(Opcodes.SMART_ROUTING, 0x00)
        val streaming = if (streamingState) "YES" else "NO"
        val buffer = ByteBuffer.allocate(if (streamingState) 118 else 117)
            .order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.putShort((buffer.capacity() - 8).toShort())
        buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A))
        buffer.put("playingApp".toByteArray())
        buffer.put(0x42)
        // Report only the observed streaming boolean; no active application identity is collected.
        buffer.put("NA".toByteArray())
        buffer.put(0x52)
        buffer.put("hostStreamingState".toByteArray())
        buffer.put((0x40 + streaming.length).toByte())
        buffer.put(streaming.toByteArray())
        buffer.put(0x49)
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x58)
        buffer.put("otherDeviceAudioCategory".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D, 0x01))

        return opcode + buffer.array()
    }

    fun sendSmartRoutingShowUI(selfMacAddress: String): Boolean {
        if (!me.hyperpods.bridge.protocol.utils.FastBleCrypto.isMacAddress(selfMacAddress)) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(TAG, "Invalid MAC address format (address redacted)")
            return false
        }

        val targetMac = connectedDevices.find { it.mac != selfMacAddress }?.mac
        if (targetMac == null) {
            Log.w(TAG, "Cannot send Smart Routing Show UI packet: No connected device found")
            return false
        }
        Log.d(TAG, "Sending Smart Routing Show UI packet to verified peer")
        return sendDataPacket(createSmartRoutingShowUIPacket(targetMac))
    }

    fun createSmartRoutingShowUIPacket(targetMacAddress: String): ByteArray {
        val opcode = byteArrayOf(Opcodes.SMART_ROUTING, 0x00)
        val buffer = ByteBuffer.allocate(134)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x7E, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE6.toByte(), 0x5B))
        buffer.put("SmartRoutingKeyShowNearbyUI".toByteArray())
        buffer.put(0x01) // separator?
        buffer.put(0x4A)
        buffer.put("localscore".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D))
        buffer.put(0x01)
        buffer.put(0x46)
        buffer.put("reasonHhijackv2".toByteArray())
        buffer.put(0x51.toByte())
        buffer.put("audioRoutingScore".toByteArray())
        buffer.put(0xA2.toByte())
        buffer.put(0x5F)
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x4B)
        buffer.put("remotescore".toByteArray())
        buffer.put(0xA2.toByte())
        return opcode + buffer.array()
    }

    fun sendHijackReversed(selfMacAddress: String): Boolean {
        var success = false
        for (connectedDevice in connectedDevices) {
            if (connectedDevice.mac != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Reversed packet to verified peer")
                success = sendDataPacket(createHijackReversedPacket(connectedDevice.mac)) || success
            }
        }
        return success
    }

    fun createHijackReversedPacket(targetMacAddress: String): ByteArray {
        val opcode = byteArrayOf(Opcodes.SMART_ROUTING, 0x00)
        val buffer = ByteBuffer.allocate(97)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x59, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE3.toByte()))
        buffer.put(0x5F)
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x59)
        buffer.put("audioRoutingShowReverseUI".toByteArray())
        buffer.put(0x01)
        buffer.put(0x46)
        buffer.put("reason".toByteArray())
        buffer.put(0x53)
        buffer.put("ReverseBannerTapped".toByteArray())

        return opcode + buffer.array()
    }


    fun sendAddTiPiDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (!me.hyperpods.bridge.protocol.utils.FastBleCrypto.isMacAddress(selfMacAddress) ||
            !me.hyperpods.bridge.protocol.utils.FastBleCrypto.isMacAddress(targetMacAddress)
        ) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(
                TAG,
                "Invalid MAC address format (addresses redacted)"
            )
            return false
        }
        Log.d(TAG, "Sending Add TiPi Device packet to verified peer")
        return sendDataPacket(createAddTiPiDevicePacket(selfMacAddress, targetMacAddress))
    }

    fun createAddTiPiDevicePacket(selfMacAddress: String, targetMacAddress: String): ByteArray {
        val opcode = byteArrayOf(Opcodes.SMART_ROUTING, 0x00)
        val buffer = ByteBuffer.allocate(90)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x52, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte()))
        buffer.put(0x48) // 'H'
        buffer.put("idleTime".toByteArray())
        buffer.put(byteArrayOf(0x08, 0x47))
        buffer.put("newTipi".toByteArray())
        buffer.put(byteArrayOf(0x01, 0x49))
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x50)
        buffer.put("nearbyAudioScore".toByteArray())
        buffer.put(byteArrayOf(0x0E))
        return opcode + buffer.array()
    }

    data class ControlCommand(
        val identifier: Byte, val value: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as ControlCommand

            if (identifier != other.identifier) return false
            if (!value.contentEquals(other.value)) return false

            return true
        }

        override fun hashCode(): Int {
            var result: Int = identifier.toInt()
            result = 31 * result + value.contentHashCode()
            return result
        }

        companion object {
            fun fromByteArray(data: ByteArray): ControlCommand {
                var offset = 0
                while (data.size - offset >= 4 &&
                    data[offset] == 0x04.toByte() &&
                    data[offset + 1] == 0x00.toByte() &&
                    data[offset + 2] == 0x04.toByte() &&
                    data[offset + 3] == 0x00.toByte()
                ) {
                    offset += 4
                }
                if (data.size - offset < 7) {
                    throw IllegalArgumentException("Too short for ControlCommand")
                }
                if (data[offset] != Opcodes.CONTROL_COMMAND) {
                    throw IllegalArgumentException("Invalid opcode")
                }
                val identifier = data[offset + 2]
                var end = offset + 7
                while (end > offset + 3 && data[end - 1] == 0x00.toByte()) end--
                val value = if (end == offset + 3) byteArrayOf(0x00) else data.copyOfRange(offset + 3, end)
                return ControlCommand(identifier, value)
            }
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun sendStemConfigPacket(
        singlePressCustomized: Boolean = false,
        doublePressCustomized: Boolean = false,
        triplePressCustomized: Boolean = false,
        longPressCustomized: Boolean = false
    ): Boolean {
        val value =
            ((if (singlePressCustomized) 0x01 else 0) or (if (doublePressCustomized) 0x02 else 0) or (if (triplePressCustomized) 0x04 else 0) or (if (longPressCustomized) 0x08 else 0)).toByte()
        Log.d(TAG, "Sending Stem Config Packet with value: ${value.toHexString()}")
        return sendControlCommand(
            ControlCommandIdentifiers.STEM_CONFIG.value, value
        )
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun sendPacket(packet: ByteArray): Boolean {
        val captured = BluetoothConnectionManager.aacpSocket ?: return false
        return sendPacket(packet, captured) { BluetoothConnectionManager.aacpSocket === captured }
    }

    /** Admission captures its physical socket and owner generation, never a later global link. */
    @OptIn(ExperimentalStdlibApi::class)
    internal fun sendPacket(packet: ByteArray, socket: android.bluetooth.BluetoothSocket,
        isCurrent: () -> Boolean): Boolean {
        try {
            WireTap.send(packet)
            Log.d(TAG, "Sending packet: ${me.hyperpods.bridge.protocol.PacketPrivacy.diagnostic(packet)}")

            // Short/empty packets used to blow up on packet[4]; fail cleanly instead.
            if (packet.size < 5) {
                Log.w(TAG, "Can't send packet: too short (${packet.size} bytes)")
                return false
            }

            if (packet[4] == Opcodes.CONTROL_COMMAND) {
                val controlCommand = try {
                    ControlCommand.fromByteArray(packet)
                } catch (e: Exception) {
                    Log.w(TAG, "Invalid control command: ${e.message}")
                    callback?.onUnknownPacketReceived(packet)
                    return false
                }
                Log.d(
                    TAG, "Control command: ${controlCommand.identifier.toHexString()} - ${
                    controlCommand.value.toDiagnosticHex()
                }")
                // Keep the legal-identifier check, but do NOT record the outbound write as device
                // status: that polluted the readback cache and fired listeners for a request that
                // may never reach the headset. Only receivePacket() updates status.
                if (ControlCommandIdentifiers.fromByte(controlCommand.identifier) == null) {
                    Log.w(
                        TAG,
                        "Unknown control command identifier: ${controlCommand.identifier.toHexString()}"
                    )
                    return false
                }
            }

            if (!isCurrent()) return false
            if (!socket.isConnected) {
                Log.d(TAG, "Can't send packet: Socket not initialized or connected")
                return false
            }
            // Delegated: a null stream, an IOException on write, or a failed flush now all
            // report false instead of a silent (and previously *successful*) no-op.
            return PacketWriter.writeBounded(packet, socket.outputStream,
                isCurrent = { isCurrent() && BluetoothConnectionManager.aacpSocket === socket },
                abort = { socket.close() })
        } catch (e: Exception) {
            Log.e(TAG, "Error sending packet: ${e.javaClass.simpleName}")
            return false
        }
    }

    /** @return true = 报文真的写出去了；false 时不改本地缓存（见函数体注释）。 */
    fun sendPhoneMediaEQ(eq: FloatArray, phone: Byte = 0x02.toByte(), media: Byte = 0x02.toByte()): Boolean {
        if (eq.size != 8) throw IllegalArgumentException("EQ must be 8 floats")
        val header = byteArrayOf(
            0x04.toByte(),
            0x00.toByte(),
            0x04.toByte(),
            0x00.toByte(),
            0x53.toByte(),
            0x00.toByte(),
            0x84.toByte(),
            0x00.toByte(),
            0x02.toByte(),
            0x02.toByte(),
            phone,
            media
        )
        val buffer = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        for (block in 0..3) {
            for (i in 0..7) {
                buffer.putFloat(eq[i])
            }
        }
        val payload = buffer.array()
        val packet = header + payload
        // 发送成功才落本地状态：原来 sendPacket 的返回值被丢掉，写失败也把 eqData/eqOnPhone/
        // eqOnMedia 记成"已生效"—— 本项目明确的假成功族。
        val sent = sendPacket(packet)
        if (!sent) return false
        this.eqData = eq.copyOf()
        this.eqOnPhone = phone == 0x01.toByte()
        this.eqOnMedia = media == 0x01.toByte()
        return true
    }

    /** Cache a validated report without callbacks so admission can check peer audio before OWNS. */
    internal fun cacheAudioSourceResponse(data: ByteArray) {
        val (mac, type) = parseAudioSourceResponse(data)
        audioSource = AudioSource(mac, type)
    }

    /** Called from the device-list callback on the same reader as cacheAudioSourceResponse. */
    internal fun forgetDisconnectedSource(expected: AudioSource) {
        if (audioSource === expected) audioSource = null
    }

    fun parseAudioSourceResponse(data: ByteArray): Pair<String, AudioSourceType> {
        Log.d(TAG, "Parsing Audio Source Response: len=${data.size} (identity redacted)")
        // 长度判据改为与实际读取上界一致（>=13，见 AacpParsers）：以前 size 9..12 会掉进
        // ArrayIndexOutOfBoundsException；现在短包统一得到 IllegalArgumentException。
        return AacpParsers.parseAudioSource(data)
    }

    /**
     * @param previous 上一包的设备列表：0x2E 帧里没有 type 字段，type 只能从上一包（0x11）继承。
     */
    fun parseConnectedDevicesResponse(
        data: ByteArray,
        previous: List<ConnectedDevice> = emptyList()
    ): List<ConnectedDevice> {
        Log.d(
            TAG,
            "Parsing Connected Devices Response: len=${data.size} (identity redacted)"
        )
        // 长度判据改为与实际读取上界一致（>=9，见 AacpParsers）：以前 size == 8 会掉进
        // ArrayIndexOutOfBoundsException；现在短包统一得到 IllegalArgumentException。
        return AacpParsers.parseConnectedDevices(data, previous) {
            // 原实现的截断告警原样保留（纯解析层不 import android.util.Log）
            Log.w(
                TAG,
                "Incomplete connected devices report discarded"
            )
        }
    }

    fun sendSomePacketIDontKnowWhatItIs() {
        // 2900 00ff ffff ffff ffff -- enables setting EQ
        sendDataPacket(
            byteArrayOf(
                0x29, 0x00,
                0x00, 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(),
                0xFF.toByte(), 0xFF.toByte(),
            )
        )
    }

    fun disconnected() {
        Log.d(TAG, "Disconnected, clearing state")
        controlCommandStatusList.clear()
        // 监听表**不能**在这里清：调用方（ControlCommandRepository.observe）只在初始化时注册一次，
        // 没有重注册路径 —— 清掉之后重连就再也不回调了（静默失效）。
        owns = false
        oldConnectedDevices = listOf()
        connectedDevices = listOf()
        audioSource = null
    }

    fun parseInformationPacket(packet: ByteArray): AirPodsInformation {
        val data = packet.sliceArray(6 until packet.size)

        var index = 0
        while (index < data.size && data[index] != 0x00.toByte()) index++
        if (index < data.size) index++ // Consume the protocol prefix's terminator once.

        val strings = mutableListOf<String>()
        while (index < data.size) {
            val start = index
            while (index < data.size && data[index] != 0x00.toByte()) index++
            strings.add(data.sliceArray(start until index).decodeToString())
            // Every NUL ends exactly one slot. Skipping consecutive NULs would turn
            // a missing model into the manufacturer and permanently reject retryable identity.
            if (index < data.size) index++
        }

        // The descriptor precedes the identity slots. An entirely empty string table
        // is legal and must still reach the owner as an unconfirmed, retryable identity.
        if (strings.isNotEmpty()) strings.removeAt(0)

        return AirPodsInformation(
            name = strings.getOrNull(0) ?: "",
            modelNumber = strings.getOrNull(1) ?: "",
            manufacturer = strings.getOrNull(2) ?: "",
            serialNumber = strings.getOrNull(3) ?: "",
            version1 = strings.getOrNull(4) ?: "",
            version2 = strings.getOrNull(5) ?: "",
            hardwareRevision = strings.getOrNull(6) ?: "",
            updaterIdentifier = strings.getOrNull(7) ?: "",
            leftSerialNumber = strings.getOrNull(8) ?: "",
            rightSerialNumber = strings.getOrNull(9) ?: "",
            version3 = strings.getOrNull(10) ?: "",
        )
    }

    fun sendCustomEqPacket(customEq: CustomEq): Boolean {
        return sendDataPacket(customEq.toPacket())
    }

    /** Compatibility parser: callers requiring a value retain the historical fallback.
     * A fallback is not a device observation; receivePacket uses the nullable parser below.
     */
    fun parseCustomEqPacket(packet: ByteArray): CustomEq =
        tryParseCustomEqPacket(packet) ?: CustomEq(1, 50, 50, 50)

    private fun tryParseCustomEqPacket(packet: ByteArray): CustomEq? {
        val data = packet.sliceArray(6 until packet.size)

        if (data.size < 7) {
            Log.w(TAG, "custom EQ packet length less than 7, ignored")
            return null
        }

        val lengthLow = data[0].toInt() and 0xFF
        val lengthHigh = data[1].toInt() and 0xFF

        val length = (lengthHigh shl 8) or lengthLow

        // Keep the existing parser's extensible prefix: newer payloads may append fields.
        if (length < 5 || data.size < length + 2) {
            Log.w(TAG, "parseCustomEqPacket: incomplete EQ payload (length=$length size=${data.size}), ignored")
            return null
        }

        // 必须按无符号读（上面 lengthLow/High 就是这么写的，这里漏了）：固件回 0xFF 之类的哨兵值
        // 时 toInt() 是 -1，直接送进 CustomEq 的 require(low in 0..100) 会抛
        // IllegalArgumentException，异常穿出 receivePacket → 整包丢、EQ 停在旧值。
        val state = data[3].toInt() and 0xFF
        val low = data[4].toInt() and 0xFF
        val mid = data[5].toInt() and 0xFF
        val high = data[6].toInt() and 0xFF

        if (state !in 1..2) {
            Log.w(TAG, "parseCustomEqPacket: unsupported state ($state), ignored")
            return null
        }

        if (low !in 0..100 || mid !in 0..100 || high !in 0..100) {
            Log.w(TAG, "parseCustomEqPacket: bands out of range (state=$state $low/$mid/$high)")
            return null
        }

        return CustomEq(
            state,
            low,
            mid,
            high
        )
    }
}

/**
 * 纯字节解析（不 import android.util.Log，也不碰任何 Android 类型），供 JVM 单测直接断言报文边界。
 *
 * 为什么单独抽出来：AACPManager 的两个解析方法第一行就写 Log.d，而本工程没有开
 * testOptions.unitTests.returnDefaultValues（全仓 grep 0 命中），JVM 单测里调用 android.util.Log
 * 会抛 "not mocked" —— 于是「短包必须抛 IllegalArgumentException 而不是 ArrayIndexOutOfBoundsException」
 * 这件事在旧结构下根本没法测。AACPManager 的同名方法保留原来的日志行后委托到这里，
 * 正常路径的返回值与日志输出一字不变。
 *
 * 长度判据 = 实际读取上界：
 *  - AUDIO_SOURCE：读 data[4] + mac(6..11) + type[12] -> 至少 [AUDIO_SOURCE_MIN_SIZE]（13）
 *  - CONNECTED_DEVICES：读 data[4] + count[8] -> 至少 [CONNECTED_DEVICES_MIN_SIZE]（9）
 */
internal object AacpParsers {

    fun parseAudioSource(data: ByteArray): Pair<String, AACPManager.Companion.AudioSourceType> {
        if (data.size < AUDIO_SOURCE_MIN_SIZE) {
            throw IllegalArgumentException(
                "Data array too short to parse Audio Source Response " +
                    "(need >= $AUDIO_SOURCE_MIN_SIZE, got ${data.size})"
            )
        }
        if (data[4] != AACPManager.Companion.Opcodes.AUDIO_SOURCE) {
            throw IllegalArgumentException("Data array does not start with AUDIO_SOURCE opcode")
        }
        val mac = formatMac(data, 6, reversed = true)
        val typeByte = data[12]
        val type = AACPManager.Companion.AudioSourceType.fromByte(typeByte)
            ?: throw IllegalArgumentException("Unknown Audio Source Type: $typeByte")
        return Pair(mac, type)
    }

    /**
     * @param onTruncated 声明的设备数多于包里实际有的设备时调用（保留 AACPManager 原来的告警）。
     */
    fun parseConnectedDevices(
        data: ByteArray,
        previous: List<AACPManager.Companion.ConnectedDevice> = emptyList(),
        onTruncated: (() -> Unit)? = null
    ): List<AACPManager.Companion.ConnectedDevice> {
        if (data.size < CONNECTED_DEVICES_MIN_SIZE) {
            throw IllegalArgumentException(
                "Data array too short to parse Connected Devices Response " +
                    "(need >= $CONNECTED_DEVICES_MIN_SIZE, got ${data.size})"
            )
        }
        if (data[4] != AACPManager.Companion.Opcodes.CONNECTED_DEVICES) {
            throw IllegalArgumentException("Data array does not start with CONNECTED_DEVICES opcode")
        }
        val deviceCount = data[8].toInt() and 0xff
        if (data.size < 9 + deviceCount * 8) {
            onTruncated?.invoke()
            throw IllegalArgumentException("Incomplete connected devices report")
        }
        val devices = mutableListOf<AACPManager.Companion.ConnectedDevice>()

        var offset = 9
        for (i in 0 until deviceCount) {
            val mac = formatMac(data, offset, reversed = false)
            val info1 = data[offset + 6]
            val info2 = data[offset + 7]
            // type 只能从**上一包**继承（0x2E 帧里没有 type 字段）。原来这里在新列表 devices 里找，
            // 那一刻必然找不到 —— 于是每刷新一次就把 0x11 学到的 type（iPad/Mac/iPhone）丢掉。
            val existingDevice = previous.firstOrNull { it.mac == mac }
                ?: devices.find { it.mac == mac }
            devices.add(
                AACPManager.Companion.ConnectedDevice(mac, info1, info2, existingDevice?.type,
                    existingDevice?.reliableDisplayName)
            )
            offset += 8
        }

        return devices
    }

    fun parseProximityKeys(
        data: ByteArray,
        onUnknownKeyType: ((Byte) -> Unit)? = null,
        onKeyParsed: ((Byte, Int) -> Unit)? = null
    ): Map<AACPManager.Companion.ProximityKeyType, ByteArray> {
        if (data.size < PROXIMITY_KEYS_MIN_SIZE) {
            throw IllegalArgumentException(
                "Data array too short to parse Proximity Keys Response " +
                    "(need >= $PROXIMITY_KEYS_MIN_SIZE, got ${data.size})"
            )
        }
        if (data[4] != AACPManager.Companion.Opcodes.PROXIMITY_KEYS_RSP) {
            throw IllegalArgumentException("Data array does not start with PROXIMITY_KEYS_RSP opcode")
        }
        val keyCount = data[6].toInt() and 0xFF
        val keys = mutableMapOf<AACPManager.Companion.ProximityKeyType, ByteArray>()
        var offset = 7
        for (i in 0 until keyCount) {
            if (offset + 4 > data.size) {
                throw IllegalArgumentException("Data array too short to parse Proximity Keys Response")
            }
            val keyType = data[offset]
            val keyLength = data[offset + 2].toInt() and 0xFF
            offset += 4
            if (offset + keyLength > data.size) {
                throw IllegalArgumentException("Data array too short to parse Proximity Keys Response")
            }
            val key = ByteArray(keyLength)
            System.arraycopy(data, offset, key, 0, keyLength)
            try {
                keys[AACPManager.Companion.ProximityKeyType.fromByte(keyType)] = key
            } catch (_: Exception) {
                onUnknownKeyType?.invoke(keyType)
            }
            offset += keyLength
            onKeyParsed?.invoke(keyType, keyLength)
        }
        return keys
    }

    /** AUDIO_SOURCE 的最小合法长度：data[4] + mac(6..11) + type[12]。 */
    const val AUDIO_SOURCE_MIN_SIZE = 13

    /** CONNECTED_DEVICES 的最小合法长度：data[4] + count[8]。 */
    const val CONNECTED_DEVICES_MIN_SIZE = 9

    /** PROXIMITY_KEYS_RSP 的最小合法长度：data[4] + count[6]。 */
    const val PROXIMITY_KEYS_MIN_SIZE = 7

    private val UPPER_HEX = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F'
    )

    private fun formatMac(data: ByteArray, start: Int, reversed: Boolean): String {
        val out = CharArray(17)
        val hex = UPPER_HEX
        for (i in 0 until 6) {
            val b = data[if (reversed) start + 5 - i else start + i].toInt() and 0xff
            val pos = i * 3
            out[pos] = hex[b ushr 4]
            out[pos + 1] = hex[b and 0x0f]
            if (i < 5) out[pos + 2] = ':'
        }
        return String(out)
    }
}


