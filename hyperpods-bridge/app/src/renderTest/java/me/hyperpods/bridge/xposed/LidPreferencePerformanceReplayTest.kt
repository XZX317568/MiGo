package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import me.hyperpods.bridge.ModuleContract
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LidPreferencePerformanceReplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: CountingProvider

    class CountingProvider : ContentProvider() {
        var queries = 0
        var popup = false
        var island = true
        var duringRead: (() -> Unit)? = null
        var unavailable = false
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           args: Array<out String>?, order: String?): Cursor {
            if (uri.lastPathSegment !in setOf("lid_popup_enabled", "lid_island_enabled")) return MatrixCursor(arrayOf("value"))
            queries++
            val value = if (uri.lastPathSegment == "lid_popup_enabled") popup else island
            duringRead?.also { duringRead = null }?.invoke()
            if (unavailable) return MatrixCursor(arrayOf("value"))
            return MatrixCursor(arrayOf("value")).apply { addRow(arrayOf(value.toString())) }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?,
                            args: Array<out String>?) = 0
    }

    @Before fun setup() {
        SystemEnhancementGateFixture.enable(context)
        provider = CountingProvider().also {
            it.attachInfo(context, ProviderInfo().apply { authority = ModuleContract.VENDOR_AUTHORITY })
        }
        ShadowContentResolver.registerProviderInternal(ModuleContract.VENDOR_AUTHORITY, provider)
        LidSettingFixture.reset()
    }

    @After fun cleanup() {
        LidPopupSetting.resetForTest()
        LidSettingFixture.drain()
    }

    @Test fun repeatedOpeningGatesDoNotPerformProviderIoOnCaller() {
        val helper = Any()
        LidPopupSetting.install(helper, context, Handler(Looper.getMainLooper()))
        assertEquals("cold initialization does not query on caller", 0, provider.queries)
        LidSettingFixture.drain()
        assertFalse(LidPopupSetting.enabled(context))
        assertTrue(LidPopupSetting.islandEnabled(context))
        val before = provider.queries
        repeat(20) {
            LidPopupSetting.enabled(context)
            LidPopupSetting.islandEnabled(context)
        }
        assertEquals("40 render/connection gates must not cross the provider", before, provider.queries)
        LidPopupSetting.uninstall(helper)
    }

    private fun changed(key: String) {
        context.contentResolver.notifyChange(Uri.parse("content://${ModuleContract.VENDOR_AUTHORITY}/$key"), null)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun disabledChoiceIsClosedBeforeTheProviderReturns() {
        provider.popup = true
        LidSettingFixture.warm(context)
        assertTrue(LidPopupSetting.enabled(context))
        provider.popup = false
        changed("lid_popup_enabled")
        assertFalse("queued refresh cannot keep the old enabled value", LidPopupSetting.enabled(context))
        val before = provider.queries
        repeat(20) { assertFalse(LidPopupSetting.enabled(context)) }
        assertEquals(before, provider.queries)
        LidSettingFixture.drain()
        assertFalse(LidPopupSetting.enabled(context))
    }

    @Test fun aStaleReadCannotRestoreAnEditedChoice() {
        provider.popup = true
        LidSettingFixture.warm(context)
        changed("lid_popup_enabled")
        provider.duringRead = {
            provider.popup = false
            changed("lid_popup_enabled")
        }
        LidSettingFixture.tasks.removeFirst().run()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("old true result is from before the edit", LidPopupSetting.enabled(context))
        LidSettingFixture.drain()
        assertFalse(LidPopupSetting.enabled(context))
    }

    @Test fun destroyedHelperCannotReinstallObserversFromItsLateRead() {
        val helper = Any()
        LidPopupSetting.install(helper, context, Handler(Looper.getMainLooper()))
        LidPopupSetting.uninstall(helper)
        LidSettingFixture.drain()
        val current = LidPopupSetting::class.java.getDeclaredField("current").apply { isAccessible = true }
        assertNull(current.get(LidPopupSetting))
        assertTrue(shadowOf(context.contentResolver).getContentObservers(
            Uri.parse("content://${ModuleContract.VENDOR_AUTHORITY}/lid_popup_enabled")).isEmpty())
    }

    @Test fun missedObserverRecoversLazilyWithoutPeriodicWakeups() {
        LidSettingFixture.warm(context)
        provider.popup = true
        assertFalse(LidPopupSetting.enabled(context))
        android.os.SystemClock.sleep(60_001)
        assertFalse(LidPopupSetting.enabled(context))
        assertEquals("one coalesced read", 1, LidSettingFixture.tasks.size)
        repeat(20) { LidPopupSetting.enabled(context) }
        assertEquals(1, LidSettingFixture.tasks.size)
        LidSettingFixture.drain()
        assertTrue(LidPopupSetting.enabled(context))
        assertTrue("no idle refresh timer", LidSettingFixture.tasks.isEmpty())
    }

    @Test fun failedProviderCannotEnableEitherSurface() {
        provider.unavailable = true
        LidSettingFixture.warm(context)
        assertFalse(LidPopupSetting.enabled(context))
        assertFalse(LidPopupSetting.islandEnabled(context))
        provider.unavailable = false
        changed("lid_island_enabled")
        LidSettingFixture.drain()
        assertTrue("provider recovery updates the existing cache", LidPopupSetting.islandEnabled(context))
    }

    @Test fun releasingOneHelperKeepsTheOtherObserved() {
        val first = Any()
        val second = Any()
        val handler = Handler(Looper.getMainLooper())
        LidPopupSetting.install(first, context, handler)
        LidPopupSetting.install(second, context, handler)
        LidSettingFixture.drain()
        LidPopupSetting.uninstall(first)
        LidSettingFixture.drain()
        val uri = Uri.parse("content://${ModuleContract.VENDOR_AUTHORITY}/lid_island_enabled")
        assertEquals(1, shadowOf(context.contentResolver).getContentObservers(uri).size)
        provider.island = false
        changed("lid_island_enabled")
        LidSettingFixture.drain()
        assertFalse(LidPopupSetting.islandEnabled(context))
        LidPopupSetting.uninstall(second)
        LidSettingFixture.drain()
        assertTrue(shadowOf(context.contentResolver).getContentObservers(uri).isEmpty())
    }
}
