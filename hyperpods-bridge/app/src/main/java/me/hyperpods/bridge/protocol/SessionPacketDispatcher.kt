/* Decoded-event routing extracted from LibrePods-derived ProtocolSession (GPL-3.0). */
package me.hyperpods.bridge.protocol

import android.util.Log
import me.hyperpods.bridge.protocol.bluetooth.AACPManager
import me.hyperpods.bridge.protocol.data.Capability
import me.hyperpods.bridge.protocol.data.CustomEq

/** Only routes already-decoded events; no device state, platform resources or timers.
 * Transport admits raw packets under the owner's monitor and physical identity before AACP
 * can call this router. Report owners retain their original error/settlement semantics.
 */
internal class SessionPacketDispatcher(
    private val battery: (ByteArray) -> Unit,
    private val ear: (ByteArray) -> Unit,
    private val conversation: (ByteArray) -> Unit,
    private val control: (ByteArray) -> Unit,
    private val information: (AACPManager.Companion.AirPodsInformation) -> Unit,
    private val proximity: (ByteArray) -> Unit,
    private val stem: (ByteArray) -> Unit,
    private val audioSource: (ByteArray) -> Unit,
    private val ownership: (Boolean) -> Unit,
    private val connectedDevices: (List<AACPManager.Companion.ConnectedDevice>) -> Unit,
    private val yieldRequest: (String, Boolean) -> Unit,
    private val nearby: (String) -> Unit,
    private val equalizer: (CustomEq) -> Unit,
    private val peerIdentity: () -> Unit = {},
    private val headTracking: (ByteArray) -> Unit = {},
) : AACPManager.PacketCallback {
    override fun onBatteryInfoReceived(batteryInfo: ByteArray) = battery(batteryInfo)
    override fun onEarDetectionReceived(earDetection: ByteArray) = guarded("onEarDetectionReceived") { ear(earDetection) }
    override fun onConversationAwarenessReceived(conversationAwareness: ByteArray) =
        guarded("onConversationAwarenessReceived") { conversation(conversationAwareness) }
    override fun onControlCommandReceived(controlCommand: ByteArray) = control(controlCommand)
    override fun onDeviceInformationReceived(deviceInformation: AACPManager.Companion.AirPodsInformation) = information(deviceInformation)
    override fun onProximityKeysReceived(proximityKeys: ByteArray) = proximity(proximityKeys)
    override fun onStemPressReceived(stemPress: ByteArray) = guarded("onStemPressReceived") { stem(stemPress) }
    override fun onAudioSourceReceived(audioSource: ByteArray) = this.audioSource(audioSource)
    override fun onOwnershipChangeReceived(owns: Boolean) = ownership(owns)
    override fun onConnectedDevicesReceived(connectedDevices: List<AACPManager.Companion.ConnectedDevice>) = this.connectedDevices(connectedDevices)
    override fun onPeerIdentityChanged() = peerIdentity()
    override fun onOwnershipToFalseRequest(sender: String, reasonReverseTapped: Boolean) = yieldRequest(sender, reasonReverseTapped)
    override fun onShowNearbyUI(sender: String) = nearby(sender)
    override fun onCustomEqReceived(customEq: CustomEq) = guarded("onCustomEqReceived") { equalizer(customEq) }
    override fun onHeadTrackingReceived(headTracking: ByteArray) =
        guarded("onHeadTrackingReceived") { this.headTracking(headTracking) }
    override fun onUnknownPacketReceived(packet: ByteArray) {}
    override fun onHeadphoneAccommodationReceived(eqData: FloatArray) {}
    override fun onCapabilitiesReceived(capabilities: List<Capability>) {}

    private inline fun guarded(label: String, action: () -> Unit) {
        try { action() } catch (t: Throwable) { Log.w("HyperPods/Protocol", label, t) }
    }
}
