package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.LocaleList
import java.util.Locale
import me.hyperpods.bridge.R
import me.hyperpods.bridge.service.NotificationFacts
import me.hyperpods.bridge.service.NotificationPhase
import me.hyperpods.bridge.service.NotificationPresentation
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real packaged strings and native feedback helpers; only package-context acquisition is replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ModuleStringsReplayTest {
    private lateinit var application: Context

    @Before fun setUp() {
        application = RuntimeEnvironment.getApplication()
        ModuleStrings.resetForTest()
    }

    @After fun tearDown() = ModuleStrings.resetForTest()

    @Test fun nativeModeAndFindCopyUseTheCurrentHostLanguageWithoutReloadingTheModule() {
        val module = localized("zh-CN")
        val chinese = Host(localized("zh-CN"), module)
        val english = Host(localized("en-US"), module)

        assertEquals("耳机未确认切换，已显示当前模式", UiCopy.modeUnconfirmed(chinese))
        assertEquals("查找左耳", ModuleStrings.resolve(chinese, "dlg_find_side_left"))
        assertEquals("The earbuds didn't confirm the switch; showing the current mode",
            UiCopy.modeUnconfirmed(english))
        assertEquals("Find left bud", ModuleStrings.resolve(english, "dlg_find_side_left"))
        assertEquals("耳机未确认切换，已显示当前模式", UiCopy.modeUnconfirmed(chinese))
        assertEquals("查找左耳", ModuleStrings.resolve(chinese, "dlg_find_side_left"))
        assertEquals("One module asset context remains sufficient across language changes", 1,
            chinese.packageRequests + english.packageRequests)
    }

    @Test fun nativeErrorsUseTheHostLanguageAndKeepEachActualCode() {
        val english = Host(localized("en-US"), localized("zh-CN"))
        assertEquals("Setting failed (-5)", UiCopy.failure(english, -5))
        assertEquals("Setting failed (-4)", UiCopy.failure(english, -4))
        assertEquals("Rename failed (-7)", ModuleStrings.resolve(english, "inject_rename_failed", -7))
    }

    @Test fun temporaryPackageFailureDoesNotEraseTheCodeOrPoisonLaterLookups() {
        val host = Host(localized("en-US"), localized("en-US")).apply { missing = true }
        assertEquals("inject_copy_set_failed -5", UiCopy.failure(host, -5))
        assertEquals("dlg_find_side_left", ModuleStrings.resolve(host, "dlg_find_side_left"))

        host.missing = false
        assertEquals("Find left bud", ModuleStrings.resolve(host, "dlg_find_side_left"))
        assertEquals("Setting failed (-4)", UiCopy.failure(host, -4))
    }

    @Test fun aTemporaryPackageFailureDoesNotPermanentlyReplaceTheFindTitleWithItsKey() {
        val host = Host(localized("en-US"), localized("en-US")).apply { missing = true }
        assertEquals("dlg_find_side_left", ModuleStrings.resolve(host, "dlg_find_side_left"))
        host.missing = false
        assertEquals("Find left bud", ModuleStrings.resolve(host, "dlg_find_side_left"))
    }

    @Test fun anOlderModuleMissingAStringStillRetainsTheSuppliedFailureDetail() {
        val host = Host(localized("en-US"), localized("en-US"))
        assertEquals("missing_native_media_error -9/AirPods 100% %s",
            ModuleStrings.resolve(host, "missing_native_media_error", -9, "AirPods 100% %s"))
    }

    @Test fun rawTemplateLookupDoesNotReplaceTheNextNativeFormattedMessage() {
        val host = Host(localized("en-US"), localized("en-US"))
        assertEquals("Setting failed (%1\$d)", ModuleStrings.resolve(host, "inject_copy_set_failed"))
        assertEquals("Setting failed (-5)", UiCopy.failure(host, -5))
        assertEquals("Setting failed (-4)", UiCopy.failure(host, -4))
    }

    @Test fun aFormattingFailurePreservesActualArgumentsAndDoesNotPoisonTheNextMessage() {
        val host = Host(localized("en-US"), localized("en-US"))
        assertEquals("inject_copy_set_failed invalid-code",
            ModuleStrings.resolve(host, "inject_copy_set_failed", "invalid-code"))
        assertEquals("Setting failed (-4)", UiCopy.failure(host, -4))
    }

    @Test fun nativeNumericSummariesUseIntegerValuesAndOneLiteralPercent() {
        for (tag in listOf("zh-CN", "en-US")) {
            val host = Host(localized(tag), localized("zh-CN"))
            val english = tag.startsWith("en")
            assertEquals(if (english) "Chime volume 0%" else "提示声音量 0%",
                UiCopy.chimeVolumeToast(host, 0))
            assertEquals(if (english) "Chime volume 100%" else "提示声音量 100%",
                UiCopy.chimeVolumeToast(host, 100))
            assertEquals(if (english) "Custom · Bass 0 Mid 50 Treble 100" else "自定义 · 低0 中50 高100",
                ModuleStrings.resolve(host, "inject_eq_custom_summary", 0, 50, 100))
        }
    }

    @Test fun notificationArgumentsKeepUnknownBatteryAndAcceptedModeSeparateFromConfirmed() {
        for (tag in listOf("zh-CN", "en-US")) {
            val context = localized(tag)
            val english = tag.startsWith("en")
            val mode = context.getString(R.string.mode_anc)
            val connected = NotificationPresentation.present(NotificationFacts(
                true, NotificationPhase.IDLE, mode, "", 0, -1))
            val connectedText = context.getString(connected.textRes, *connected.args.toTypedArray())
            assertEquals(if (english) "Connected · $mode · L 0% · R —" else "已连接 · $mode · 左 0% · 右 —",
                connectedText)
            val pending = NotificationPresentation.present(NotificationFacts(
                true, NotificationPhase.MODE_PENDING, mode, "AirPods 100% %s", 0, -1))
            val pendingText = context.getString(pending.textRes, *pending.args.toTypedArray())
            assertTrue(pendingText.contains("AirPods 100% %s"))
            assertFalse(pendingText.contains(if (english) "Connected" else "已连接"))
        }
    }

    @Test fun strengthResourceArgumentsRetainTheEndpointDirectionAndSentState() {
        for (tag in listOf("zh-CN", "en-US")) {
            val context = localized(tag)
            val english = tag.startsWith("en")
            for (value in listOf(0, 25, 50, 75, 100)) {
                assertEquals(if (english) "Strength $value%" else "强度 $value%",
                    context.getString(R.string.notification_strength_value, value))
                assertEquals(if (english) "Strength $value% · Sent" else "强度 $value% · 已发送",
                    context.getString(R.string.notification_strength_sent, value))
                assertEquals(if (english)
                    "Adaptive strength $value%. 0 lets in more ambient sound; 100 provides stronger noise cancellation"
                    else "自适应强度 $value%。0 为更多环境声，100 为更强降噪",
                    context.getString(R.string.notification_strength_description, value))
            }
        }
    }

    private fun localized(tag: String): Context =
        application.createConfigurationContext(Configuration(application.resources.configuration).apply {
            setLocales(LocaleList(Locale.forLanguageTag(tag)))
        })

    private class Host(base: Context, private val module: Context) : ContextWrapper(base) {
        var packageRequests = 0
        var missing = false
        override fun getPackageName(): String = "com.android.settings"
        override fun createPackageContext(packageName: String, flags: Int): Context {
            packageRequests++
            if (missing) throw PackageManager.NameNotFoundException(packageName)
            return module
        }
    }
}
