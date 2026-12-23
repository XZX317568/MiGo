package me.hyperpods.bridge.protocol

/**
 * 让出时到底要不要发「暂停」：只有**音频源明确是对端**才动手（connection-review M1）。
 *
 * 以前 `owns=false` 一到就强制暂停，从不读 `audioSource` —— 多设备/重连时可能把本机正在放的音乐
 * 直接按暂停（OI-K159 断音的可解释路径之一）。未知/NONE/本机都不是「对端在放」的证据。
 */
internal object YieldPausePolicy {

    fun shouldPause(
        audioSourceMac: String?,
        audioSourceKnown: Boolean,
        localMac: String,
        peerMacs: Set<String>
    ): Boolean {
        if (!audioSourceKnown) return false
        val mac = normalize(audioSourceMac)
        if (mac.isEmpty()) return false
        if (mac == normalize(localMac)) return false
        return peerMacs.any { normalize(it) == mac }
    }

    /**
     * 两边来自不同包（AACP audioSource vs BluetoothDevice），分隔符/大小写不保证一致；
     * 只保留十六进制字符再比较，避免格式差异导致「明明是对端却静默不暂停」（复核 L4）。
     */
    private fun normalize(mac: String?): String =
        mac.orEmpty().filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }.lowercase()
}