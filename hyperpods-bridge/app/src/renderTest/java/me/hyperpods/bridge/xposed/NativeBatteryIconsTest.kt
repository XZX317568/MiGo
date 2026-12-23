package me.hyperpods.bridge.xposed

import android.app.Activity
import android.graphics.drawable.ColorDrawable
import android.widget.ImageView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class)
class NativeBatteryIconsTest {
    @Test fun unchangedDoesNotRedrawButHostOverwriteAndRebuiltViewAreRepaired() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val icons = NativeBatteryIcons()
        val view = ImageView(activity)
        val resource = android.R.drawable.ic_lock_idle_charging
        assertTrue(icons.applyResource(view, resource))
        val first = view.drawable
        assertFalse(icons.applyResource(view, resource))
        assertSame(first, view.drawable)
        view.setImageDrawable(ColorDrawable(0))
        assertTrue(icons.applyResource(view, resource))
        assertTrue(icons.applyResource(ImageView(activity), resource))
        icons.clear()
        assertTrue(icons.applyResource(view, resource))
        assertTrue(icons.applyResource(view, android.R.drawable.ic_lock_idle_low_battery))
        activity.finish()
    }
}
