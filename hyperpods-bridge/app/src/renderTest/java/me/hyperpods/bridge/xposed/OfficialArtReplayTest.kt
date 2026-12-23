package me.hyperpods.bridge.xposed

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.ui.AppleDeviceArt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfficialArtReplayTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun modelChangeAndHostRepaintUpdateOnlyProductSlots() {
        val root = LinearLayout(context)
        val product = ImageView(context).apply { id = R.id.heroProductImage }
        val battery = ImageView(context).apply { id = R.id.batteryLeft; setImageDrawable(ColorDrawable(Color.GREEN)) }
        val text = TextView(context).apply { text = "74%" }
        root.addView(product); root.addView(battery); root.addView(text)
        val batteryIcon = battery.drawable
        NativeDeviceArt.apply(root, "A3049", setOf("heroProductImage"))
        val pro = product.drawable
        assertNotNull(pro)
        NativeDeviceArt.apply(root, "A1523", setOf("heroProductImage"))
        val airPods = product.drawable
        assertNotSame(pro, airPods)
        NativeDeviceArt.apply(root, "A1523", setOf("heroProductImage"))
        assertSame(airPods, product.drawable)
        product.setImageDrawable(ColorDrawable(Color.RED)) // async host resource loader
        NativeDeviceArt.apply(root, "A1523", setOf("heroProductImage"))
        assertFalse(product.drawable is ColorDrawable)
        NativeDeviceArt.apply(root, "A9999", setOf("heroProductImage"))
        assertTrue(product.drawable is ColorDrawable)
        NativeDeviceArt.apply(root, "A3454", setOf("heroProductImage"))
        assertTrue(product.drawable is ColorDrawable)
        assertSame(batteryIcon, battery.drawable)
        assertEquals("74%", text.text.toString())
        assertEquals(setOf("tic"), NativeDeviceArt.settingsSlots)
    }

    @Test fun everyWidgetCatalogueEntryHasBothNativeTypeSuffixesAndDecodableImages() {
        val entries = AppleDeviceArt.widgetImages(context)
        assertEquals(me.hyperpods.bridge.protocol.WidgetPatchSpec.OFFICIAL_ART_COUNT * 4 * 2, entries.size)
        for ((number, spec) in AppleDeviceArt.byNumber) {
            val id = AppleDeviceArt.id(number)
            assertTrue(id in 1..me.hyperpods.bridge.protocol.WidgetPatchSpec.OFFICIAL_ART_COUNT)
            assertEquals(spec, AppleDeviceArt.byId[id])
            for (kind in listOf("device", "left", "right", "case")) for (type in listOf(3, 5)) {
                val bytes = entries["assets/hp${kind}_${id}_$type.png"]!!
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                assertNotNull("$number/$kind/$type", bitmap)
                assertEquals(160, bitmap.width); assertEquals(160, bitmap.height)
                bitmap.recycle()
            }
        }
        assertEquals(0, AppleDeviceArt.id("unknown"))
    }

    @Test fun nativeWidgetPatcherLoadsOnlyTheOutlineAssets() {
        val patcher = me.hyperpods.bridge.service.OfficialWidgetPatcher
        val load = patcher.javaClass.getDeclaredMethod("loadIcons", Context::class.java)
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val entries = load.invoke(patcher, context) as Map<String, ByteArray>
        val icons = me.hyperpods.bridge.protocol.WidgetPatchSpec.ICONS
        assertEquals(icons.map { it.second }.toSet(), entries.keys)
        assertEquals(10, entries.size)
        for ((asset, dest) in icons) {
            if (!me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) {
                assertArrayEquals(context.assets.open(asset).use { it.readBytes() }, entries.getValue(dest))
            } else {
                assertFalse("Public package must not contain private widget artwork",
                    context.assets.list("widgetpatch").orEmpty().contains(asset.substringAfterLast('/')))
            }
            val bytes = entries.getValue(dest)
            val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertNotNull(dest, image)
            assertEquals(110, image.width); assertEquals(110, image.height)
            image.recycle()
        }
    }
}
