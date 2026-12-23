package me.hyperpods.bridge.head.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/** Queries routing policy; it never starts SCO, changes the active device or requests audio focus. */
internal class HeadVoiceAudioRoute(context: Context) {
    val manager: AudioManager = context.getSystemService(AudioManager::class.java)

    fun reason(address: String, attributes: AudioAttributes? = null): String? {
        if (address.isBlank()) return "尚未绑定本次耳机音频出口"
        if (Build.VERSION.SDK_INT < 33) return "当前 Android 无法核实小爱播报音频出口"
        return runCatching {
            if (manager.mode !in setOf(AudioManager.MODE_NORMAL, AudioManager.MODE_RINGTONE)) return "通话正在占用音频"
            val requested = attributes?.let(::listOf) ?: listOf(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            if (requested.all { attrs ->
                    val routes = manager.getAudioDevicesForAttributes(attrs)
                    routes.isNotEmpty() && routes.all { matches(it, address) }
                }) null else "小爱音频当前未路由到本次耳机；请先将媒体输出切回该耳机"
        }.getOrElse { "无法核实小爱音频出口，请检查蓝牙权限" }
    }

    fun output(address: String): AudioDeviceInfo? = runCatching {
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { matches(it, address) }
    }.getOrNull()

    fun matches(device: AudioDeviceInfo?, address: String): Boolean = device != null &&
        device.type in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER) &&
        runCatching { device.address.equals(address, ignoreCase = true) }.getOrDefault(false)
}
