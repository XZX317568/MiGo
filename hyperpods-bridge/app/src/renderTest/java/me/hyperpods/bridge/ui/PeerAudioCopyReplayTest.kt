package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import java.util.Locale
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Assert the actual card's bound text, preserving names as data rather than format strings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class PeerAudioCopyReplayTest {
    @Test fun remoteMediaAndCallTitlesPreserveConfirmedNamesIncludingFormatCharacters() {
        val name = "妈妈的 iPad 100% %1\$s & <旅行>"
        for (tag in listOf("zh-CN", "en-US")) {
            val context = localized(tag)
            val card = PeerAudioCardView(context)
            card.showSnapshot(snapshot(name))
            assertTrue(text(card).contains(if (tag.startsWith("en")) "In use on $name" else "正在 $name 上使用"))
            card.showSnapshot(snapshot(name, occupancy = "remote_call"))
            assertTrue(text(card).contains(if (tag.startsWith("en")) "A call is active on $name" else "$name 正在通话"))
        }
    }

    @Test fun aMissingPeerNameUsesTheUnknownDeviceLabelWithoutInventingAnAppleDevice() {
        for (tag in listOf("zh-CN", "en-US")) {
            val context = localized(tag)
            val card = PeerAudioCardView(context)
            card.showSnapshot(snapshot(" \n "))
            assertTrue(text(card).contains(if (tag.startsWith("en")) "In use on another device" else "正在另一台设备上使用"))
            card.showSnapshot(snapshot("", occupancy = "remote_call"))
            assertTrue(text(card).contains(if (tag.startsWith("en")) "A call is active on another device" else "另一台设备正在通话"))
            assertFalse(text(card).any { it.contains("iPad") || it.contains("iPhone") || it.contains("%1\$s") })
        }
    }

    @Test fun requestedAndConfirmedReturnKeepDifferentTitlesAndReadinessDetails() {
        for (tag in listOf("zh-CN", "en-US")) {
            val context = localized(tag)
            val card = PeerAudioCardView(context)
            card.showSnapshot(snapshot("iPad", phase = "requesting"))
            var labels = text(card)
            assertTrue(labels.contains(context.getString(R.string.peer_audio_returning)))
            assertTrue(labels.contains(context.getString(R.string.peer_audio_returning_detail)))
            assertFalse(labels.contains(context.getString(R.string.peer_audio_confirmed)))
            card.showSnapshot(snapshot("iPad", phase = "confirmed", occupancy = "local"))
            labels = text(card)
            assertTrue(labels.contains(context.getString(R.string.peer_audio_confirmed)))
            assertTrue(labels.contains(context.getString(R.string.peer_audio_confirmed_detail)))
            assertFalse(labels.contains(context.getString(R.string.peer_audio_returning)))
        }
    }

    @Test fun unavailableLocalAudioExplainsTheFailureWithoutShowingCallOrSuccess() {
        for (tag in listOf("zh-CN", "en-US")) {
            val context = localized(tag)
            val card = PeerAudioCardView(context)
            val current = snapshot("iPad", phase = "confirmed")
            card.showSnapshot(current.copy(booleanValues = current.booleanValues +
                ("peer_local_audio_unavailable" to true)))
            val labels = text(card)
            assertTrue(labels.contains(context.getString(R.string.peer_audio_state_unavailable)))
            assertTrue(labels.contains(context.getString(R.string.peer_audio_state_unavailable_detail)))
            assertFalse(labels.contains(context.getString(R.string.peer_audio_local_call)))
            assertFalse(labels.contains(context.getString(R.string.peer_audio_confirmed)))
        }
    }

    private fun snapshot(name: String, phase: String = "idle", occupancy: String = "remote_media") =
        ControlUiSnapshot(7, 100, "AA:BB:CC:DD:EE:FF", true, 0,
            textValues = mapOf("peer_name" to name, "peer_phase" to phase,
                "peer_occupancy" to occupancy, "peer_generation" to "9"),
            booleanValues = mapOf("enhancement_entitled" to true, "peer_can_return" to true))

    private fun text(view: View): List<String> =
        (if (view is TextView) listOf(view.text.toString()) else emptyList()) +
            if (view is ViewGroup) (0 until view.childCount).flatMap { text(view.getChildAt(it)) } else emptyList()

    private fun localized(tag: String): Context {
        val application = RuntimeEnvironment.getApplication()
        val localized = application.createConfigurationContext(Configuration(application.resources.configuration).apply {
            setLocales(LocaleList(Locale.forLanguageTag(tag)))
        })
        return ContextThemeWrapper(localized, R.style.Theme_HyperPodsBridge)
    }
}
