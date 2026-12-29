package me.hyperpods.bridge.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class,
    qualifiers = "zh-rCN-w392dp-h832dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpdateCardRenderTest {
    class Host : AppCompatActivity() {
        override fun onCreate(state: Bundle?) {
            setTheme(R.style.Theme_HyperPodsBridge)
            super.onCreate(state)
        }
    }

    private val sample = UpdateRelease(
        "v0.3.0",
        "模拟说明 · 优化连接提示，改善大字号下的阅读体验。",
        bytes = 32_715_571L,
    )
    private val markdownSample = UpdateRelease(
        "v0.3.0",
        "### 本次更新\n- **连接体验**：优化开盖后状态同步速度\n- **界面细节**：改进大字号与深色模式对比度\n- 修复若干已知问题",
        bytes = 32_715_571L,
    )

    @Test fun lightShowsVersionAndRealControlsWithoutClaimingAnUpdate() = render("light", UpdateState())

    @Test @Config(qualifiers = "zh-rCN-w392dp-h832dp-night-xhdpi")
    fun darkRelease() = render("dark-simulated", UpdateState(UpdatePhase.AVAILABLE, sample))

    @Test fun lightReleaseWithMarkdown() = render("markdown-simulated", UpdateState(UpdatePhase.AVAILABLE, markdownSample))

    @Test fun checkingSpinner() = render("checking-simulated", UpdateState(UpdatePhase.CHECKING))
    @Test fun upToDate() = render("current-simulated", UpdateState(UpdatePhase.CURRENT, sample))

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night-mdpi")
    fun narrowLargeType() = render("large-expanded", UpdateState(UpdatePhase.FAILED, sample, UpdateIssue.WRONG_CHANNEL), 2f)

    @Test fun noReleases() = render("empty-simulated", UpdateState(UpdatePhase.EMPTY))
    @Test fun rateLimited() = failed("rate-limited", UpdateIssue.LIMITED)
    @Test fun invalidMetadata() = failed("invalid-metadata", UpdateIssue.METADATA)
    @Test fun untrustedSource() = failed("untrusted", UpdateIssue.SOURCE)
    @Test fun missingAsset() = failed("no-asset", UpdateIssue.NO_ASSET)
    @Test fun sizeLimit() = failed("oversized", UpdateIssue.SIZE)
    @Test fun networkRetry() = failed("network", UpdateIssue.NETWORK)

    private fun failed(name: String, issue: UpdateIssue) = render(name, UpdateState(UpdatePhase.FAILED, issue = issue))

    private fun render(name: String, state: UpdateState, scale: Float = 1f) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        try {
            val activity = controller.get()
            val view = UpdateCard(activity)
            view.expand(scale > 1f)
            view.render(state)
            val metrics = activity.resources.displayMetrics
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((height * .9f).toInt(), View.MeasureSpec.AT_MOST))
            view.layout(0, 0, width, view.measuredHeight)
            assertTrue(view.height <= height * .9f)
            assertTrue(view.close.height >= 48 * metrics.density)
            assertTrue(view.version.height >= 48 * metrics.density)
            assertTrue(view.web.height >= 48 * metrics.density)
            if (state.phase != UpdatePhase.CHECKING) {
                assertTrue(view.action.height >= 48 * metrics.density)
            } else {
                assertEquals(View.GONE, view.action.visibility)
            }
            val labels = visible(view).filterIsInstance<TextView>()
            if (state.release == null || state.phase != UpdatePhase.AVAILABLE) {
                assertTrue(labels.any { it.text.toString() == BuildConfig.VERSION_NAME.substringBefore('+') })
            } else {
                assertTrue(labels.any { it.text.toString() == state.release.version })
                assertTrue(labels.any { it.text.toString().contains(BuildConfig.VERSION_NAME.substringBefore('+')) })
            }
            if (state.phase == UpdatePhase.IDLE) {
                assertTrue(view.height in (height * .4f).toInt()..(height * .65f).toInt())
                assertEquals(activity.getString(R.string.about_updates), view.action.text.toString())
                assertFalse(labels.any { it.text.contains(activity.getString(R.string.update_current_title)) })
            }
            if (state.phase == UpdatePhase.AVAILABLE) {
                assertEquals(activity.getString(R.string.update_again), view.action.text.toString())
                assertTrue(labels.any { it.text.contains(activity.getString(R.string.update_download_deferred)) })
                if (state.release === sample) {
                    assertTrue(labels.any { it.text.contains(sample.notes) })
                } else {
                    assertTrue(labels.any { it.text.contains("本次更新") && it.text.contains("• 连接体验") })
                }
            }
            val forbidden = listOf(R.string.update_cancel, R.string.update_resume, R.string.update_grant,
                R.string.update_install).map { activity.getString(it) }
            assertFalse(labels.any { it.text.toString() in forbidden })
            if (state.phase == UpdatePhase.FAILED) {
                assertEquals(activity.getString(R.string.update_retry), view.action.text.toString())
                assertTrue(labels.any { it.text.toString() == activity.getString(R.string.update_error) })
            }
            if (scale > 1f) {
                assertTrue(labels.any { it.text.contains(BuildConfig.VERSION_NAME) })
                assertTrue(labels.any { it.text.contains(activity.getString(R.string.update_channel)) })
            }
            for (label in labels) {
                assertTrue("zero height: "+label.text, label.height > 0)
                val lines = requireNotNull(label.layout)
                for (i in 0 until lines.lineCount) assertEquals(label.text.toString(), 0, lines.getEllipsisCount(i))
                assertTrue("clipped: "+label.text, lines.height <= label.height)
            }
            val dir = System.getenv("MIGO_UPDATE_RENDER_DIR")?.let(::File) ?: return
            dir.mkdirs()
            val file = File(dir, "$name.png")
            assertFalse(file.exists())
            val image = Bitmap.createBitmap(width, view.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            canvas.drawColor(activity.getColor(R.color.hp_grouped_bg))
            canvas.drawColor(Color.argb(72, 0, 0, 0))
            view.draw(canvas)
            file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            if (scale > 1f) {
                val scroller = visible(view).filterIsInstance<androidx.core.widget.NestedScrollView>().single()
                scroller.scrollTo(0, scroller.getChildAt(0).height)
                assertTrue(scroller.scrollY > 0)
                canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
                canvas.drawColor(activity.getColor(R.color.hp_grouped_bg))
                canvas.drawColor(Color.argb(72, 0, 0, 0))
                view.draw(canvas)
                val end = File(dir, "$name-scrolled.png")
                assertFalse(end.exists())
                end.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
            image.recycle()
        } finally {
            controller.close()
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    private fun visible(view: View): List<View> = buildList {
        if (view.visibility != View.VISIBLE) return@buildList
        add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) addAll(visible(view.getChildAt(i)))
    }
}
