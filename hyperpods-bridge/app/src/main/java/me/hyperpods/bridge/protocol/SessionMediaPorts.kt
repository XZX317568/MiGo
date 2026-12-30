/* Media boundaries extracted from LibrePods-derived ProtocolSession (GPL-3.0). */
package me.hyperpods.bridge.protocol

import android.bluetooth.BluetoothDevice
import android.content.Context
import me.hyperpods.bridge.protocol.bluetooth.AACPManager

/** Live protocol observations; this port never stores another audio/session truth. */
internal interface SessionMediaWire {
    val owns: Boolean
    val audioSource: AACPManager.Companion.AudioSource?
    fun forgetDisconnectedSource(expected: AACPManager.Companion.AudioSource)
    val connectedDevices: List<AACPManager.Companion.ConnectedDevice>
    val oldConnectedDevices: List<AACPManager.Companion.ConnectedDevice>
    fun sendControlCommand(identifier: Byte, value: Int): Boolean
    fun sendControlCommand(identifier: Byte, value: ByteArray): Boolean
    fun sendMediaInformataion(mac: String, streamingState: Boolean)
    fun sendSmartRoutingShowUI(mac: String)
    fun sendHijackRequest(mac: String)
    fun sendMediaInformationNewDevice(selfMacAddress: String, targetMacAddress: String): Boolean
    fun sendAddTiPiDevice(selfMacAddress: String, targetMacAddress: String): Boolean
}

internal class AacpSessionMediaWire(private val aacp: AACPManager) : SessionMediaWire {
    override val owns get() = aacp.owns
    override val audioSource get() = aacp.audioSource
    override fun forgetDisconnectedSource(expected: AACPManager.Companion.AudioSource) =
        aacp.forgetDisconnectedSource(expected)
    override val connectedDevices get() = aacp.connectedDevices
    override val oldConnectedDevices get() = aacp.oldConnectedDevices
    override fun sendControlCommand(identifier: Byte, value: Int) = aacp.sendControlCommand(identifier, value)
    override fun sendControlCommand(identifier: Byte, value: ByteArray) = aacp.sendControlCommand(identifier, value)
    override fun sendMediaInformataion(mac: String, streamingState: Boolean) { aacp.sendMediaInformataion(mac, streamingState) }
    override fun sendSmartRoutingShowUI(mac: String) { aacp.sendSmartRoutingShowUI(mac) }
    override fun sendHijackRequest(mac: String) { aacp.sendHijackRequest(mac) }
    override fun sendMediaInformationNewDevice(selfMacAddress: String, targetMacAddress: String): Boolean =
        aacp.sendMediaInformationNewDevice(selfMacAddress, targetMacAddress)
    override fun sendAddTiPiDevice(selfMacAddress: String, targetMacAddress: String): Boolean =
        aacp.sendAddTiPiDevice(selfMacAddress, targetMacAddress)
}

internal interface SessionMediaCallbacks {
    fun earPlaybackTarget(): String? = null
    fun wearAllowsReclaim(): Boolean
    fun onMusicReclaimRequested(playbackEpoch: Long)
    fun onMediaStreamingChanged(streaming: Boolean)
    fun peerOwnsAudio(): Boolean

    /**
     * 耳机自己回报「对端正在放音」的证据（`peerAudio.occupancy` 为 remote_media/remote_call）。
     *
     * 与 [peerOwnsAudio] 分开：后者带 `!aacp.owns` 兜底，本机正常播放但所有权字节还没回读时
     * 也会为真，不能用来判断「有没有东西可以切回」。自动抢回只认这里的证据。
     */
    fun peerOccupiesAudio(): Boolean
    fun autoReclaimEnabled(): Boolean
    fun autoReclaimAllowed(): Boolean
    fun reclaimCooldownMs(): Long = 0L
    fun onUserResumedAfterOurPause()
    fun onPlaybackPaused()
}

/** Existing MediaActions retains platform playback effects and its playback epoch policy. */
internal interface SessionMediaPlayback {
    fun bind(callbacks: SessionMediaCallbacks)
    fun start()
    fun isMusicActive(): Boolean
    fun isCommunicationActive(): Boolean
    fun communicationActiveOrNull(): Boolean? = isCommunicationActive()
    fun isMusicReclaimCurrent(epoch: Long): Boolean
    fun isSelfPlayMusicReclaimCurrent(epoch: Long): Boolean = false
    fun cancelTakeoverReplay()
    fun clearEarPause()
    fun resumeReclaimAfterWear()
    fun pauseIfPlaying(resumeOnWear: Boolean): Boolean
    fun playIfWePaused()
    fun clearMultipointState()
    fun beginTakeoverPlayback(): Long
    fun beginAutomaticTakeoverPlayback(): Long {
        cancelTakeoverReplay()
        return beginTakeoverPlayback()
    }
    fun resetPlayerObservation() {}
    fun isTakeoverPlaybackCurrent(epoch: Long): Boolean
    fun sendTakeoverPlay(epoch: Long, replayWhenPaused: Boolean = false): Boolean
    fun onYieldedAgain()
    fun onYieldedToPeer(pause: Boolean)
    fun observeRequestedPause()
    fun cancelPauseObservation()
}

internal class AndroidSessionMediaPlayback(private val media: () -> MediaActions) : SessionMediaPlayback {
    override fun bind(callbacks: SessionMediaCallbacks) {
        media().also { ma ->
            ma.wearAllowsReclaim = callbacks::wearAllowsReclaim
            ma.onMusicTakeOver = callbacks::onMusicReclaimRequested
            ma.onMediaStreamingChanged = callbacks::onMediaStreamingChanged
            ma.peerOwnsAudio = callbacks::peerOwnsAudio
            ma.peerOccupiesAudio = callbacks::peerOccupiesAudio
            ma.autoReclaimEnabled = callbacks::autoReclaimEnabled
            ma.autoReclaimAllowed = callbacks::autoReclaimAllowed
            ma.reclaimCooldownMs = callbacks::reclaimCooldownMs
            ma.onUserResumedAfterOurPause = callbacks::onUserResumedAfterOurPause
            ma.onPlaybackPaused = callbacks::onPlaybackPaused
            ma.earPlaybackTarget = callbacks::earPlaybackTarget
        }
    }
    override fun start() = media().start()
    override fun isMusicActive() = media().isMusicActive()
    override fun isCommunicationActive() = media().isCommunicationActive()
    override fun communicationActiveOrNull() = media().communicationActiveOrNull()
    override fun isMusicReclaimCurrent(epoch: Long) = media().isMusicReclaimCurrent(epoch)
    override fun isSelfPlayMusicReclaimCurrent(epoch: Long) = media().isSelfPlayMusicReclaimCurrent(epoch)
    override fun cancelTakeoverReplay() = media().cancelTakeoverReplay()
    override fun clearEarPause() = media().clearEarPause()
    override fun resumeReclaimAfterWear() = media().resumeReclaimAfterWear()
    override fun pauseIfPlaying(resumeOnWear: Boolean) = media().pauseIfPlaying(resumeOnWear)
    override fun playIfWePaused() = media().playIfWePaused()
    override fun clearMultipointState() = media().clearMultipointState()
    override fun beginTakeoverPlayback() = media().beginTakeoverPlayback()
    override fun beginAutomaticTakeoverPlayback() = media().beginAutomaticTakeoverPlayback()
    override fun resetPlayerObservation() = media().resetPlayerObservation()
    override fun isTakeoverPlaybackCurrent(epoch: Long) = media().isTakeoverPlaybackCurrent(epoch)
    override fun sendTakeoverPlay(epoch: Long, replayWhenPaused: Boolean) = media().sendTakeoverPlay(epoch, replayWhenPaused)
    override fun onYieldedAgain() = media().onYieldedAgain()
    override fun onYieldedToPeer(pause: Boolean) = media().onYieldedToPeer(pause)
    override fun observeRequestedPause() = media().observeRequestedPause()
    override fun cancelPauseObservation() = media().cancelPauseObservation()
}

/** Profile and host publication effects stay on their original calling thread/lock boundary. */
internal interface SessionMediaRoutes {
    fun queryActiveRoute(address: String, reply: (Boolean) -> Unit) = reply(false)
    fun pauseForPeer(token: String, reply: (Boolean) -> Unit) = reply(false)
    fun cancelPeerResume(token: String) {}
    fun resumePeer(token: String) {}
    fun connectAudio()
    fun ensurePhoneSignal()
    fun beginAudioReturn(request: AudioReturnRouteRequest) {}
    fun cancelAudioReturn(request: AudioReturnRouteRequest) {}
    fun connectAudioReturn(request: AudioReturnRouteRequest, select: Boolean, enabled: Boolean, worn: Boolean,
        inCase: Boolean, bothOut: Boolean) {
        if (select) publishWear(request.address, enabled, worn, false, true, inCase, bothOut)
        connectAudio()
        ensurePhoneSignal()
    }
    fun announcePeerHoldsAudio(address: String?, holds: Boolean, passive: Boolean, sharedIdle: Boolean = false)
    fun publishWear(address: String, enabled: Boolean, worn: Boolean, peer: Boolean,
        select: Boolean, inCase: Boolean, bothOut: Boolean)
    fun traceWear(detail: String) = Unit
    fun multiDeviceStatus(enabled: Boolean): String
}

internal class AndroidSessionMediaRoutes(private val context: () -> Context,
    private val device: () -> BluetoothDevice?,
    private val available: () -> Boolean,
    private val headsetCall: () -> Boolean = { false }) : SessionMediaRoutes {
    private var activeReturn: Pair<AudioReturnRouteRequest, DeviceSupportChannel.Token>? = null

    @Synchronized override fun beginAudioReturn(request: AudioReturnRouteRequest) {
        activeReturn?.let { cancelAudioReturn(it.first) }
        val support = DeviceSupportChannel.token(request.address) ?: return
        if (support.session == request.session) activeReturn = request to support
    }
    @Synchronized override fun connectAudioReturn(request: AudioReturnRouteRequest, select: Boolean, enabled: Boolean,
        worn: Boolean, inCase: Boolean, bothOut: Boolean) {
        val (current, support) = activeReturn ?: return
        if (current != request || !available() || DeviceSupportChannel.token(request.address) != support) return
        AudioProfileControl.connectAudioReturn(context(), support, request, select, enabled, worn, inCase, bothOut)
    }
    @Synchronized override fun cancelAudioReturn(request: AudioReturnRouteRequest) {
        val (current, support) = activeReturn ?: return
        if (current != request) return
        activeReturn = null
        // Preserve the original support token even after access, target or connection has changed.
        AudioProfileControl.cancelAudioReturn(context(), support, request)
    }
    override fun queryActiveRoute(address: String, reply: (Boolean) -> Unit) =
        if (available()) PeerAudioBridge.send(context(), "route", address, address, reply) else reply(false)
    override fun pauseForPeer(token: String, reply: (Boolean) -> Unit) =
        if (available()) PeerAudioBridge.send(context(), "pause", token, device()?.address, reply) else reply(false)
    override fun cancelPeerResume(token: String) = PeerAudioBridge.send(context(), "cancel", token, device()?.address)
    override fun resumePeer(token: String) { if (available()) PeerAudioBridge.send(context(), "resume", token, device()?.address) }
    override fun connectAudio() { if (available()) AudioProfileControl.connectAudio(context(), device()) }
    override fun ensurePhoneSignal() { if (available()) AudioProfileControl.ensurePhoneSignal(context(), device()) }
    override fun announcePeerHoldsAudio(address: String?, holds: Boolean, passive: Boolean, sharedIdle: Boolean) {
        if (available() || (passive && sharedIdle && !holds))
            AudioProfileControl.announcePeerHoldsAudio(context(), address, holds, passive, sharedIdle)
    }
    override fun publishWear(address: String, enabled: Boolean, worn: Boolean, peer: Boolean,
        select: Boolean, inCase: Boolean, bothOut: Boolean) =
        if (available()) WearRouteState.publish(context(), address, enabled, worn, peer, select, inCase, bothOut, headsetCall()) else Unit
    override fun traceWear(detail: String) =
        me.hyperpods.bridge.diagnostics.WearRouteTrace.record(context(), "wear_observed", detail)
    override fun multiDeviceStatus(enabled: Boolean) = me.hyperpods.bridge.xposed.ModuleStrings.resolve(
        context(), if (enabled) "status_dual_device_on" else "status_dual_device_off")
}
