package me.hyperpods.bridge.protocol

import android.content.Context

/** Automatic ear actions never dispatch global media keys or request an output change. */
internal interface EarPlaybackControl {
    fun pause(token: String, address: String, reply: (Boolean) -> Unit)
    fun resume(token: String, address: String)
    fun cancel(token: String, address: String)
}

internal class HostEarPlaybackControl(private val context: Context) : EarPlaybackControl {
    override fun pause(token: String, address: String, reply: (Boolean) -> Unit) =
        PeerAudioBridge.send(context, "ear_pause", token, address, reply)
    override fun resume(token: String, address: String) =
        PeerAudioBridge.send(context, "ear_resume", token, address)
    override fun cancel(token: String, address: String) =
        PeerAudioBridge.send(context, "ear_cancel", token, address)
}
