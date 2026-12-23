/* AACP boundary extracted from the LibrePods-derived ProtocolSession (GPL-3.0). */
package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.data.CustomEq

/** Records actual writes in tests without sockets, reflection or a session constructor. */
internal interface SessionSettingsWire {
    fun sendControlCommand(identifier: Byte, value: Boolean): Boolean
    fun sendControlCommand(identifier: Byte, value: Int): Boolean
    fun sendControlCommand(identifier: Byte, value: ByteArray): Boolean
    fun createControlCommandPacket(identifier: Byte, data: ByteArray): ByteArray
    fun sendDataPacket(data: ByteArray): Boolean
    fun sendCustomEqPacket(customEq: CustomEq): Boolean
    fun sendNotificationRequest(): Boolean
    fun sendStemConfigPacket(singlePressCustomized: Boolean, doublePressCustomized: Boolean,
        triplePressCustomized: Boolean, longPressCustomized: Boolean): Boolean
}

/** Uses the existing encoders and raw/report-cache distinction unchanged. */
internal class AacpSettingsWire(private val aacp: AACPManager) : SessionSettingsWire {
    override fun sendControlCommand(identifier: Byte, value: Boolean) = aacp.sendControlCommand(identifier, value)
    override fun sendControlCommand(identifier: Byte, value: Int) = aacp.sendControlCommand(identifier, value)
    override fun sendControlCommand(identifier: Byte, value: ByteArray) = aacp.sendControlCommand(identifier, value)
    override fun createControlCommandPacket(identifier: Byte, data: ByteArray) = aacp.createControlCommandPacket(identifier, data)
    override fun sendDataPacket(data: ByteArray) = aacp.sendDataPacket(data)
    override fun sendCustomEqPacket(customEq: CustomEq) = aacp.sendCustomEqPacket(customEq)
    override fun sendNotificationRequest() = aacp.sendNotificationRequest()
    override fun sendStemConfigPacket(singlePressCustomized: Boolean, doublePressCustomized: Boolean,
        triplePressCustomized: Boolean, longPressCustomized: Boolean) =
        aacp.sendStemConfigPacket(singlePressCustomized, doublePressCustomized,
            triplePressCustomized, longPressCustomized)
}
