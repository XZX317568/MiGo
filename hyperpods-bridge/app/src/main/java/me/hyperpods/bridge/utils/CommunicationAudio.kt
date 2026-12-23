package me.hyperpods.bridge.utils

import android.media.AudioManager

/** Null is unavailable evidence, never an observation that automatic media is safe. */
internal object CommunicationAudio {
    fun active(manager: AudioManager?): Boolean? = runCatching {
        manager?.mode?.let(::activeMode)
    }.getOrNull()

    fun activeMode(mode: Int): Boolean? = when (mode) {
        AudioManager.MODE_NORMAL -> false
        AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL,
        AudioManager.MODE_IN_COMMUNICATION -> true
        else -> null
    }
}
