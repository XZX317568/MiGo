package me.hyperpods.bridge.xposed

import android.bluetooth.BluetoothAdapter
import android.graphics.Color
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.android.bluetooth.ble.app.fastconnect.airpods.AirPodsInfo
import com.android.bluetooth.ble.app.fastconnect.airpods.MiuiAirPodsFastConnectController
import de.robv.android.xposed.XposedHelpers
import me.hyperpods.bridge.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Exercise the production installer: the sheet belongs to Xiaomi, not our artwork renderer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class)
class FastConnectSheetArtReplayTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @org.junit.Before fun supportEnabled() {
        SystemEnhancementGateFixture.enable(context)
        SupportLeaseFixture.resetHost()
    }
    private fun root() = LinearLayout(context).apply {
        addView(ImageView(context).apply { id = R.id.imageViewHeadset })
        addView(ImageView(context).apply { id = R.id.imageViewFindHeadset })
        addView(LinearLayout(context).apply {
            id = R.id.imageViewBoxLayout
            addView(ImageView(context).apply { id = R.id.imageViewBox })
        })
    }
    private fun owner(address: String = "12:34:56:11:22:33") =
        MiuiAirPodsFastConnectController(AirPodsInfo(address)).also {
            SupportLeaseFixture.grant(address)
            NativeFastConnectBatteryDisplay.install(it.javaClass)
            it.mCurrentDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
        }

    @Test fun firstFrameAndHostRepaintsKeepXiaomiPicturesEvenWithUnknownModel() {
        val owner = owner()
        val root = root()
        assertSame(root, XposedHelpers.callMethod(owner, "createView", root))
        assertNull(owner.mView)
        val picture = root.findViewById<ImageView>(R.id.imageViewHeadset)
        assertEquals(Color.BLUE, (picture.drawable as ColorDrawable).color)
        owner.mView = root
        NativeDeviceArt.remember(owner.mCurrentDevice!!.address, "A3049")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        XposedHelpers.callMethod(owner, "createView", root)
        assertEquals(Color.BLUE, (picture.drawable as ColorDrawable).color)
    }

    @Test fun nativeAnimationKeepsItsImageCallbackThroughLayoutAndIdentityUpdates() {
        val owner = owner("12:34:56:44:55:66")
        val root = root()
        owner.mView = root
        XposedHelpers.callMethod(owner, "loadDynamicPicture", root)
        val picture = root.findViewById<ImageView>(R.id.imageViewFindHeadset)
        val animation = owner.nativeAnimation!!
        assertSame(animation, picture.drawable)
        assertSame(picture, animation.callback)
        NativeDeviceArt.remember(owner.mCurrentDevice!!.address, "A3184")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        XposedHelpers.callMethod(owner, "modifyView", root)
        assertSame(animation, picture.drawable)
        assertSame("Replacing the drawable detaches the native frame scheduler", picture, animation.callback)
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.imageViewBoxLayout).visibility)
    }

    @Test fun replacingANativeDrawableReallyDetachesItsScheduler() {
        // Android behavior underlying the regression; no synthetic connection/animation state.
        val picture = ImageView(context)
        val animation = AnimationDrawable().apply { addFrame(ColorDrawable(Color.BLUE), 40) }
        picture.setImageDrawable(animation)
        assertSame(picture, animation.callback)
        picture.setImageDrawable(ColorDrawable(Color.WHITE))
        assertNull(animation.callback)
    }

    @Test fun batteryCorrectionDoesNotOverwriteKnownPercentagesOrNativeImages() {
        val owner = owner().apply { mAirPodsInfo.leftBattery = 0; mAirPodsInfo.rightBattery = 74; mAirPodsInfo.boxBattery = -1 }
        val root = root()
        val ids = com.xiaomi.bluetooth.peripheral.R.id
        val labels = listOf(ids.textViewHeadsetLBatteryPercent, ids.textViewHeadsetRBatteryPercent, ids.textViewBoxBatteryPercent)
        labels.forEach { root.addView(TextView(context).apply { id = it }) }
        XposedHelpers.callMethod(owner, "createView", root)
        val picture = root.findViewById<ImageView>(R.id.imageViewHeadset).drawable
        XposedHelpers.callMethod(owner, "setConnectSuccessLayoutDetail", root)
        assertEquals(listOf("0%", "74%", "—"), labels.map { root.findViewById<TextView>(it).text.toString() })
        assertSame(picture, root.findViewById<ImageView>(R.id.imageViewHeadset).drawable)
    }
}
