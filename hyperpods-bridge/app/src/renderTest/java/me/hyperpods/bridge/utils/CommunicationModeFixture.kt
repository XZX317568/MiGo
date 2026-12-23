package me.hyperpods.bridge.utils

import android.media.AudioManager
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioManager

/** Real AudioManager consumers; only the platform mode read becomes unavailable. */
@Implements(AudioManager::class)
class CommunicationModeFixture : ShadowAudioManager() {
    companion object { var unavailable = false }
    @Implementation override fun getMode(): Int {
        if (unavailable) throw IllegalStateException("audio mode query unavailable")
        return super.getMode()
    }
}
