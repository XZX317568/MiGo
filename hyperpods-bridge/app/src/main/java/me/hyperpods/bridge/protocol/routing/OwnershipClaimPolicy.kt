package me.hyperpods.bridge.protocol.routing

/**
 * Multipoint control connections subscribe to state without attaching A2DP/HFP or claiming
 * OWNS_CONNECTION. A missing/stale peer-audio report is not permission to take over media.
 * Explicit playback/takeOverAudio has its own path; single-device connections retain their
 * existing profile setup. Listening-mode and other configuration writes never use that path.
 */
internal fun mayAttachAudioForControl(multiDeviceEnabled: Boolean): Boolean = !multiDeviceEnabled
