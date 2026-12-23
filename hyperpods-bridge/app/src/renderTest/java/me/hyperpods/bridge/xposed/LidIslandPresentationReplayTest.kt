package me.hyperpods.bridge.xposed

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.ProviderInfo
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.service.LidPopupPreferences
import me.hyperpods.bridge.service.VendorPrefProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/** Exercise the final native hook, including ROM calls which bypass the fast-connect helper. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class LidIslandPresentationReplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val address = "12:34:56:78:90:AB"
    private lateinit var support: DeviceSupportRegistry.Lease
    private lateinit var host: Host

    class Host(@JvmField val mContext: Context) {
        val rendered = mutableListOf<Int>()
        var duringRender: (() -> Unit)? = null
        fun showConnectToastForAirPods(state: Int, device: BluetoothDevice, wearType: Int) {
            rendered += state
            duringRender?.invoke()
        }
    }

    @Before fun setup() {
        LidSettingFixture.reset()
        SystemEnhancementGateFixture.enable(context)
        SupportLeaseFixture.resetHost()
        support = SupportLeaseFixture.grant(address)
        val provider = VendorPrefProvider()
        provider.attachInfo(context, ProviderInfo().apply { authority = ModuleContract.VENDOR_AUTHORITY })
        ShadowContentResolver.registerProviderInternal(ModuleContract.VENDOR_AUTHORITY, provider)
        LidPopupPreferences.setEnabled(context, false)
        LidSettingFixture.warm(context)
        NativeIslandArt.install(Host::class.java)
        host = Host(context)
    }

    private fun native(state: Int = 2, target: String = address) {
        XposedHelpers.callMethod(host, "showConnectToastForAirPods", state,
            BluetoothAdapter.getDefaultAdapter().getRemoteDevice(target), 2)
    }

    @Test fun directUnlockAndQueuedSuccessCannotRestartOpeningAnimation() {
        native()
        LidIslandPresentation.withOpening(support, { true }) {
            native()
            native()
        }
        native()
        assertEquals(listOf(2), host.rendered)
    }

    @Test fun closeOrNewOpeningInvalidatesTheScopedRequestBeforeNativeWork() {
        var current = true
        LidIslandPresentation.withOpening(support, { current }) {
            current = false
            native()
        }
        assertTrue(host.rendered.isEmpty())
    }

    @Test fun newSameAddressSessionCannotConsumeTheOldOpening() {
        LidIslandPresentation.withOpening(support, { true }) {
            SupportLeaseFixture.grant(address, session = support.session + 1)
            native()
        }
        assertTrue(host.rendered.isEmpty())
    }

    @Test fun pausingEnhancementsRevokesEvenAnAlreadyScopedRequest() {
        LidIslandPresentation.withOpening(support, { true }) {
            SystemEnhancementGateFixture.setPaused(true)
            native()
        }
        assertTrue(host.rendered.isEmpty())
        native()
        assertEquals("the unmodified ROM regains ownership after pause", listOf(2), host.rendered)
    }

    @Test fun recursiveNativeCallCannotStartASecondVideo() {
        host.duringRender = { native() }
        LidIslandPresentation.withOpening(support, { true }) { native() }
        assertEquals(listOf(2), host.rendered)
    }

    @Test fun failedNativeRequestCannotLeakItsPermissionToLaterUnlocks() {
        val failure = IllegalStateException("native host failed")
        try {
            LidIslandPresentation.withOpening(support, { true }) {
                throw failure
            }
        } catch (actual: IllegalStateException) {
            assertSame(failure, actual)
        }
        native()
        assertTrue(host.rendered.isEmpty())
        LidIslandPresentation.withOpening(support, { true }) { native() }
        assertEquals(listOf(2), host.rendered)
    }

    @Test fun newOpeningHasItsOwnSinglePresentation() {
        repeat(2) {
            LidIslandPresentation.withOpening(support, { true }) { native(); native() }
        }
        assertEquals(listOf(2, 2), host.rendered)
    }

    @Test fun connectionHintOtherDevicesAndNativePopupKeepTheirNativeFlow() {
        native(state = 1)
        native(target = "AA:BB:CC:DD:EE:FF")
        LidPopupPreferences.setEnabled(context, true)
        LidSettingFixture.drain()
        native()
        assertEquals(listOf(1, 2, 2), host.rendered)
    }
}
