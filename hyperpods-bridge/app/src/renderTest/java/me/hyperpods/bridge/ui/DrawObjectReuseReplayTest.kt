package me.hyperpods.bridge.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import me.hyperpods.bridge.R

/** Object-identity regressions during real draws/measures, not a frame-time/allocation benchmark. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DrawObjectReuseReplayTest {
    private val context get() = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_HyperPodsBridge)

    @Test fun equalizerRetainsItsPathNodesMetricsAndUnchangedGeometryAcrossDraws() {
        val graph = IosEqGraph(context)
        graph.setBands(70, 50, 35)
        layout(graph, 320, 220)
        val image = Bitmap.createBitmap(400, 220, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(image)
            graph.draw(canvas)
            val retained = listOf("curvePath", "nodeXs", "nodeYs", "labelMetrics", "cachedBounds")
                .associateWith { field(graph, it) }
            repeat(24) { graph.draw(canvas) }
            retained.forEach { (name, instance) -> assertSame(name, instance, field(graph, name)) }
            layout(graph, 400, 220)
            graph.draw(canvas)
            val resized = field(graph, "cachedBounds")
            assertNotSame("real size changes invalidate geometry once", retained["cachedBounds"], resized)
            repeat(24) { graph.draw(canvas) }
            assertSame(resized, field(graph, "cachedBounds"))
            for (name in listOf("curvePath", "nodeXs", "nodeYs", "labelMetrics"))
                assertSame(name, retained[name], field(graph, name))
        } finally { image.recycle() }
    }

    @Test fun bothPublicPreviewSurfacesReuseTheirRectanglesDuringRealDraws() {
        for (surface in PublicPreviewIllustration.Surface.values()) {
            val view = PublicPreviewIllustration(context, surface)
            layout(view, 320, 800)
            val shapes = descendants(view).mapNotNull { child ->
                child.javaClass.declaredFields.firstOrNull { it.type == RectF::class.java }?.let { rectangle ->
                    rectangle.isAccessible = true
                    Triple(child, rectangle, rectangle.get(child))
                }
            }
            assertTrue("the intended custom drawing views are present", shapes.isNotEmpty())
            val image = Bitmap.createBitmap(320, 800, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(image)
                repeat(24) { view.draw(canvas) }
                shapes.forEach { (child, rectangle, retained) -> assertSame(retained, rectangle.get(child)) }
            } finally { image.recycle() }
        }
    }

    @Test fun onboardingKeepsLayoutParamsUntilTheMeasuredWidthActuallyChanges() {
        val view = OnboardingView(context)
        layout(view, 320, 640)
        val body = field(view, "body") as View
        val actions = field(view, "actions") as View
        val bodyParams = body.layoutParams
        val actionParams = actions.layoutParams
        val initialBodyWidth = bodyParams.width
        val initialActionWidth = actionParams.width
        repeat(24) { view.forceLayout(); layout(view, 320, 640) }
        assertSame(bodyParams, body.layoutParams)
        assertSame(actionParams, actions.layoutParams)
        assertEquals(initialBodyWidth, body.layoutParams.width)
        assertEquals(initialActionWidth, actions.layoutParams.width)
        layout(view, 400, 640)
        val widerBody = body.layoutParams
        val widerActions = actions.layoutParams
        assertSame("width change updates LayoutParams in place without allocating", bodyParams, widerBody)
        assertSame("width change updates LayoutParams in place without allocating", actionParams, widerActions)
        assertNotEquals(initialBodyWidth, widerBody.width)
        assertNotEquals(initialActionWidth, widerActions.width)
        repeat(24) { view.forceLayout(); layout(view, 400, 640) }
        assertSame(widerBody, body.layoutParams)
        assertSame(widerActions, actions.layoutParams)
    }

    private fun field(target: Any, name: String): Any = target.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(target)!!

    private fun layout(view: View, width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
