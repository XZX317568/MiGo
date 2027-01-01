package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.FrameLayout
import android.app.Activity
import android.content.res.Configuration
import org.json.JSONArray
import org.json.JSONObject
import androidx.core.widget.NestedScrollView
import java.io.File
import java.time.Duration
import me.hyperpods.bridge.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.Assume
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

/** Test-only native Android baseline. No hardware, networking or production changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class VisualBaselineCaptureTest {
    @Before fun captureOnlyWhenExplicitlyRequested() {
        Assume.assumeTrue(System.getenv("HP_VISUAL_REVIEW_DIR") != null && me.hyperpods.bridge.BuildConfig.APPLICATION_ID.endsWith(".preview"))
    }
    private val previewClass get() = Class.forName("me.hyperpods.bridge.ui.UiPreviewActivity").asSubclass(MainActivity::class.java)
    private class Fixture(private val value: Any) {
        var connected: Boolean
            get() = value.javaClass.getMethod("isConnected").invoke(value) as Boolean
            set(v) { value.javaClass.getMethod("setConnected",Boolean::class.javaPrimitiveType).invoke(value,v) }
        var customEq: Boolean
            get() = value.javaClass.getMethod("getCustomEq").invoke(value) as Boolean
            set(v) { value.javaClass.getMethod("setCustomEq",Boolean::class.javaPrimitiveType).invoke(value,v) }
        fun notifyChanged() { value.javaClass.getMethod("notifyChanged").invoke(value) }
    }
    private val MainActivity.fixture get() = Fixture(javaClass.getMethod("getFixture").invoke(this))
    private val output get() = File(requireNotNull(System.getenv("HP_VISUAL_REVIEW_DIR")))
    private val phase get() = System.getenv("HP_VISUAL_PHASE") ?: "before"
    private val entries = JSONArray()
    private var theme = "light"
    private var manifestTag = ""
    private fun item(id: String, title: String, route: String, state: String, source: String,
                     before: String? = null, reason: String? = null) {
        entries.put(JSONObject().put("id", id).put("title", title).put("route", route)
            .put("theme", theme).put("state", state).put("source", source)
            .put("before", before ?: JSONObject.NULL).put("reason", reason ?: JSONObject.NULL)
            .put("after", if (phase == "after" && before != null) "after/$id.png" else JSONObject.NULL)
            .put("sdk",35).put("widthDp",393).put("heightDp",852).put("density",2)
            .put("fontScale",1).put("locale","zh-CN").put("settleMs",700))
        File(output, "manifest-${if (phase == "after") "after-" else ""}$manifestTag$theme.json").writeText(entries.toString(2))
    }
    private fun descendants(v: View): List<View> = listOf(v) +
        if (v is ViewGroup) (0 until v.childCount).flatMap { descendants(v.getChildAt(it)) } else emptyList()
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
    private fun layout(v: View) {
        v.measure(View.MeasureSpec.makeMeasureSpec(786, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1704, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, 786, 1704)
    }
    private fun capture(id: String, view: View) {
        assertTrue(view.width > 0 && view.height > 0)
        val b = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(b))
        val file = File(output, "$phase/$id.png").also { it.parentFile.mkdirs() }
        if (phase == "before") assertFalse("Frozen baseline must not be overwritten",file.exists())
        file.outputStream().use { assertTrue(b.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        b.recycle()
        File(output, "texts-$phase/$id.txt").also { it.parentFile.mkdirs() }.writeText(
            descendants(view).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }
                .joinToString("\n") { it.text.toString() })
    }
    private fun record(id: String, title: String, route: String, state: String, view: View,
                       source: String = "real-app-view/offline-state", measure: Boolean = true) {
        if (measure) layout(view)
        settle(); if (measure) layout(view)
        capture(id,view)
        item(id,title,route,"$state; scroll=0",source,"before/$id.png")
        val scroll = descendants(view).filterIsInstance<NestedScrollView>().firstOrNull { it.isShown && it.childCount > 0 } ?: return
        val end = (scroll.getChildAt(0).height - scroll.height + scroll.paddingTop + scroll.paddingBottom).coerceAtLeast(0)
        for ((sub,y) in visualScrollAnchors(output,id,end,scroll.height,phase)) {
            scroll.scrollTo(0,y); settle()
            val actual = scroll.scrollY
            capture(sub,view)
            item(sub,"$title · 第${sub.substringAfterLast("part").toInt()}屏",route,"$state; scroll=$actual px; end=$end px; frozen-anchor-or-new-tail",source,"before/$sub.png")
        }
        scroll.scrollTo(0,0)
    }
    private fun invoke(owner: Any, name: String, vararg args: Any?): Any? = owner.javaClass.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(owner,*args)
    private fun invokeMain(owner: MainActivity, name: String, vararg args: Any?): Any? = MainActivity::class.java.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(owner,*args)
    private fun appPages(dark: Boolean, selected: Set<String>? = null) {
        theme = if (dark) "dark" else "light"
        manifestTag = if(selected==null) "" else "info-"
        RuntimeEnvironment.setFontScale(1f)
        val routes = listOf("home","a11y","gestures","head_gestures","calls","presentation","sounds","connect","device","find",
            "battery","eq","hha","hpp","about","version","lab","experiments","system_enhancements","bluetooth_preview","native_battery_preview","onboarding","more")
        val choices = mutableSetOf<String>()
        for (route in routes) {
            if(selected!=null && route !in selected) continue
            HpControlBus.attach(null)
            val model = if (route == "hpp") "A3063" else "A3049"
            val controller = Robolectric.buildActivity(previewClass,
                Intent().putExtra("night",dark).putExtra("model",model).putExtra("page",route)).setup().visible()
            try {
                val a = controller.get(); settle()
                val root = a.findViewById<View>(R.id.appRoot)
                layout(root); settle(); layout(root)
                val page = MainActivity::class.java.getDeclaredField("livePageView").apply { isAccessible=true }.get(a) as View
                val expected = a.resources.getIdentifier("page_$route","layout",a.packageName)
                val title = a.findViewById<TextView>(R.id.tvNavTitle).text.toString()
                val source = if (route in listOf("bluetooth_preview","native_battery_preview")) "system-preview-only/app-owned-view" else "real-app-view/offline-state"
                if (route != "home" && a.findViewById<View>(R.id.btnBack).visibility != View.VISIBLE) {
                    item("$route-$theme",route,route,"model=$model",source,reason="现有生产能力门控未打开该路由；没有绕过门控")
                    continue
                }
                record(if (route == "home") "home-connected-$theme" else "$route-$theme",title,route,
                    "connected=true; model=$model; left=93; right=100; case=68; mode=transparency",root,source)
                if (route == "home") {
                    a.fixture.connected=false; a.fixture.notifyChanged(); settle()
                    record("home-disconnected-$theme","首页 · 断连",route,"connected=false; model=$model",root)
                    continue
                }
                if (route == "eq") {
                    a.fixture.customEq=true; a.fixture.notifyChanged(); settle()
                    record("eq-custom-$theme","均衡器 · 预览夹具未读取",route,"connected=true; model=$model; rawCustom=true; displayedEQ=unread",root)
                }
                if (route == "device") {
                    val row = a.findViewById<IosRow>(R.id.rowName)
                    a.openRenamePage(row); settle()
                    record("rename-$theme","重命名","rename","connected=true; model=$model; keyboard=hidden",root)
                } else if (route == "onboarding") {
                    for (step in listOf(1,16)) {
                        invokeMain(a,"moveOnboarding",step); settle()
                        record("onboarding-step$step-$theme","引导 · 步骤$step","onboarding","step=$step; connected=true; model=$model; capabilities=offline",root)
                    }
                } else {
                    // The row itself owns the actual production navigation. Capture each distinct key once.
                    val rows = descendants(page).filterIsInstance<IosRow>().filter { it.isShown && it.choiceLabels().isNotEmpty() }
                    for (row in rows) {
                        val key = row.choiceKey()
                        if (key.isBlank() || !choices.add(key)) continue
                        if (key.startsWith("press_hold")) a.openPressHoldPage(row) else a.openChoicePage(row)
                        settle()
                        record("choice-${key.replace(':','-')}-$theme",row.titleText().toString(),"choice:$key",
                            "connected=true; model=$model; choice=${row.choiceIndex()}",root)
                        a.onBackPressedDispatcher.onBackPressed(); settle()
                    }
                }
            } catch (e: Throwable) {
                item("$route-$theme-error",route,route,"model=$model","real-app-view/offline-state",reason="${e.javaClass.simpleName}: ${e.message}")
            } finally { controller.pause().stop().destroy() }
        }
    }
    @Test fun pagesLight() = appPages(false)
    @Test @Config(qualifiers = "zh-rCN-w393dp-h852dp-night-xhdpi")
    fun pagesDark() = appPages(true)
    @Test fun infoUpdatedLight() = appPages(false,setOf("onboarding","system_enhancements"))
    @Test @Config(qualifiers = "zh-rCN-w393dp-h852dp-night-xhdpi")
    fun infoUpdatedDark() = appPages(true,setOf("onboarding","system_enhancements"))
    @Test fun pilot() {
        RuntimeEnvironment.setFontScale(1f)
        val owner = Robolectric.buildActivity(previewClass,
            Intent().putExtra("night", false)).setup().visible()
        try {
            val activity = owner.get()
            settle()
            val root = activity.findViewById<View>(R.id.appRoot)
            layout(root); settle(); layout(root)
            assertEquals("93%", activity.findViewById<TextView>(R.id.tvBatteryLeft).text.toString())
            capture("home-connected-light", root)
        } finally { owner.pause().stop().destroy() }
    }
}
