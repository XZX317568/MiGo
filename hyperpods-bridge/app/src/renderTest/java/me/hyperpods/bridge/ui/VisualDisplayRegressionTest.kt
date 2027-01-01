package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.AudioManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.RemoteViews
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.time.Duration
import me.hyperpods.bridge.R
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.preferences.*
import me.hyperpods.bridge.widget.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE,application=Application::class,qualifiers="zh-rCN-w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class VisualDisplayRegressionTest {
    @Before fun useTheDeclaredSystemAppearance() { androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM) }
    private val app get()=RuntimeEnvironment.getApplication()
    private fun mediaPercent(row: IosRow): Int? = IosRow::class.java.getDeclaredField("displayedMediaVolumePercent")
        .apply { isAccessible=true }.get(row) as Int?
    private fun walk(v: View): List<View> = listOf(v)+if(v is ViewGroup) (0 until v.childCount).flatMap { walk(v.getChildAt(it)) } else emptyList()
    private fun fit(v: View,w: Int=786,h: Int=1704) {
        v.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));v.layout(0,0,w,h)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        v.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));v.layout(0,0,w,h)
    }
    private fun bitmap(v: View): Bitmap = Bitmap.createBitmap(v.width,v.height,Bitmap.Config.ARGB_8888).also { v.draw(Canvas(it)) }
    private fun evidence(id: String,v: View) {
        val root=System.getenv("HP_VISUAL_REVIEW_DIR")?:return
        val b=bitmap(v);try { File(root,"after/$id.png").also { it.parentFile.mkdirs() }.outputStream().use { b.compress(Bitmap.CompressFormat.PNG,100,it) } } finally { b.recycle() }
        File(root,"check-$id.json").writeText(org.json.JSONObject().put("id",id).put("title","回归 · $id")
            .put("before",org.json.JSONObject.NULL).put("after","after/$id.png")
            .put("route",if(id.contains("widget")) "app_widget/mode" else if(id.contains("backup")) "preference_transfer" else "app/narrow")
            .put("theme",if(v.resources.configuration.uiMode and 48 == 32) "dark" else "light")
            .put("state","offline regression; locale=${v.resources.configuration.locales[0]}; font=${v.resources.configuration.fontScale}")
            .put("source",if(id.contains("widget")) "offline-host-fixture/RemoteViews" else "real-app-view/offline-state")
            .put("reason","新增回归场景；不替代原清单。" ).toString(2))
    }
    private fun narrowPages() {
        RuntimeEnvironment.setFontScale(1.8f)
        HpControlBus.attach(null)
        val device=UiStatePolishRenderTest.PolishControl()
        UiStatePolishRenderTest.PolishActivity.pending=device
        val c=Robolectric.buildActivity(UiStatePolishRenderTest.PolishActivity::class.java).setup().visible()
        try {
            for(route in listOf("home","sounds","a11y","system_enhancements")) {
                if(route!="home") c.get().openPage(route)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
                val root=c.get().findViewById<View>(R.id.appRoot);fit(root,640,1280)
                for(text in walk(root).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() && it.id!=R.id.tvNavTitle }) {
                    val layout=requireNotNull(text.layout)
                    assertTrue("Readable body is not vertically clipped: ${text.text}",layout.height<=text.height-text.compoundPaddingTop-text.compoundPaddingBottom+1)
                }
                evidence("check-narrow-$route-${app.resources.configuration.locales[0].language}",root)
            }
        } finally { c.close();UiStatePolishRenderTest.PolishActivity.pending=null;HpControlBus.attach(null);RuntimeEnvironment.setFontScale(1f) }
    }
    @Test @Config(qualifiers="zh-rCN-w320dp-h640dp-notnight-xhdpi")
    fun narrowChineseHomeAndSettingsKeepReadableBodies()=narrowPages()
    @Test @Config(qualifiers="en-rUS-w320dp-h640dp-notnight-xhdpi")
    fun narrowEnglishHomeAndSettingsKeepReadableBodies()=narrowPages()
    @Test @Config(qualifiers="zh-rCN-w320dp-h640dp-notnight-xhdpi")
    fun recoveryBarReservesItsMeasuredHeightAndTheLastHomeEntryRemainsClickable() {
        RuntimeEnvironment.setFontScale(1.8f)
        HpControlBus.attach(null)
        UiStatePolishRenderTest.PolishActivity.pending=UiStatePolishRenderTest.PolishControl().apply { connected=false }
        val c=Robolectric.buildActivity(UiStatePolishRenderTest.PolishActivity::class.java).setup().visible()
        try {
            val root=c.get().findViewById<ViewGroup>(R.id.appRoot);fit(root,640,1280)
            val scroll=root.findViewById<androidx.core.widget.NestedScrollView>(R.id.pageScroll)
            scroll.scrollTo(0,scroll.getChildAt(0).height);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
            val last=walk(root).filterIsInstance<IosRow>().single { it.titleText()==c.get().getString(R.string.help_settings_title) }
            val bar=root.findViewById<View>(R.id.connectionRecovery)
            assertTrue(bar.isShown && bar.height>bar.minimumHeight)
            val rowBounds=android.graphics.Rect(0,0,last.width,last.height).also { root.offsetDescendantRectToMyCoords(last,it) }
            val barBounds=android.graphics.Rect(0,0,bar.width,bar.height).also { root.offsetDescendantRectToMyCoords(bar,it) }
            assertTrue("The complete last row must stay above the floating bar: $rowBounds / $barBounds",rowBounds.bottom<=barBounds.top)
            evidence("check-recovery-narrow-large",root)
            assertTrue(last.performClick());shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
            assertEquals(c.get().getString(R.string.help_settings_title),c.get().findViewById<TextView>(R.id.tvNavTitle).text.toString())
        } finally { c.close();UiStatePolishRenderTest.PolishActivity.pending=null;HpControlBus.attach(null);RuntimeEnvironment.setFontScale(1f) }
    }
    @Test fun softwareNavigationCoversTitleAndOnlyFadesAtTheTail() {
        for(color in listOf(0xfff2f2f7.toInt(),Color.BLACK)) {
            val v=NavBarGlassView(app).apply { baseTintColor=color }
            fit(v,786,160)
            for((fraction,alpha) in listOf(0f to 0,.5f to 127,1f to 255)) {
                v.scrollFraction=fraction
                val b=bitmap(v);try {
                    assertEquals(alpha,Color.alpha(b.getPixel(50,30)))
                    assertTrue("Only the tail dissolves",Color.alpha(b.getPixel(50,159)) <= alpha)
                    if(fraction==1f) assertEquals(color,b.getPixel(50,90))
                } finally { b.recycle() }
            }
        }
    }
    @Test fun optionSelectionClearsOnRefreshAndRejectedReselectionDoesNotInventACheckmark() {
        val row=IosOptionRow(app);row.bind("选项",true,"当前值");fit(row,640,110)
        assertTrue(row.isSelected)
        row.bind("选项",false,"未读取");assertFalse(row.isSelected)
        row.onSelected={false};row.performClick();assertFalse(row.isSelected)
        row.setCheckedOnly(true);assertTrue(row.isSelected)
        row.setCheckedOnly(false);assertFalse(row.isSelected)
        row.isEnabled=false
        assertEquals(1f,row.alpha,0f)
        assertTrue("Readable value is retained",walk(row).filterIsInstance<TextView>().any { it.text=="未读取" && it.alpha==1f })
        row.bindAction("动作")
        row.bind("普通选项",false)
        assertEquals("An action-to-choice rebind must clear its old accent",app.getColor(R.color.hp_text_primary),
            walk(row).filterIsInstance<TextView>().single { it.text=="普通选项" }.currentTextColor)
    }
    @Test fun zeroReadyEnhancementsKeepAnInformationMarkerAndAccurateCount() {
        HpControlBus.attach(null)
        val c=Robolectric.buildActivity(VisualBaselineSurfacesTest.Host::class.java).setup()
        try {
            val v=SystemEnhancementsView(c.get());v.refreshRuntime()
            val icon=SystemEnhancementsView::class.java.getDeclaredField("runtimeBadgeIcon").apply { isAccessible=true }.get(v) as ImageView
            assertEquals(R.drawable.hp_ios_ic_info,shadowOf(icon.drawable).createdFromResId)
            fit(v)
            val pixels=bitmap(icon)
            try {
                var glyph=0
                for(y in 0 until pixels.height) for(x in 0 until pixels.width) {
                    val p=pixels.getPixel(x,y)
                    if(Color.alpha(p)>128 && Color.red(p)>230 && Color.green(p)>230 && Color.blue(p)>230) glyph++
                }
                assertTrue("The two-tone information glyph must not turn into a solid tinted dot",glyph>10)
            } finally { pixels.recycle() }
            val detail=SystemEnhancementsView::class.java.getDeclaredField("runtimeDetail").apply { isAccessible=true }.get(v) as TextView
            assertTrue(detail.text.contains("0"))
        } finally { c.close() }
    }
    @Test fun lidLabelsAndReadingsShareEachColumnCenter() {
        val c=Robolectric.buildActivity(Activity::class.java).setup();try {
            c.get().setTheme(R.style.Theme_HyperPodsBridge)
            val v=LidPopupWindow.build(c.get(),BatterySnapshotStore.Snapshot(true,93,100,68,"AirPods Pro","",1L,modelNumber="A3049"))
            v.measure(View.MeasureSpec.makeMeasureSpec(786,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));v.layout(0,0,786,v.measuredHeight)
            for(id in listOf(R.string.lid_popup_left,R.string.lid_popup_right,R.string.lid_popup_case)) {
                val label=walk(v).filterIsInstance<TextView>().single { it.text==c.get().getString(id) }
                val column=label.parent as ViewGroup;val reading=column.getChildAt(0) as TextView
                assertEquals(android.view.Gravity.CENTER_HORIZONTAL,label.gravity and android.view.Gravity.HORIZONTAL_GRAVITY_MASK)
                assertEquals(column.width,label.width);assertEquals(reading.width,label.width)
            }
        } finally { c.close() }
    }
    @Test @Config(qualifiers="zh-rCN-w320dp-h640dp-xhdpi")
    fun narrowBackupRetainsEveryTitleValueAndActionAtLargeFont() {
        RuntimeEnvironment.setFontScale(1.8f)
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("sInstance").apply { isAccessible=true }.set(null,null)
        val c=Robolectric.buildActivity(PreferenceTransferActivity::class.java);c.get().setTheme(R.style.Theme_HyperPodsBridge);c.setup().visible()
        try {
            val m=ViewModelProvider(c.get())[PreferenceTransferModel::class.java]
            (m.state as MutableLiveData).value=PreferenceTransferState(document=LocalPreferenceTransfer("offline",PhonePreferences(false,true,true,true,true),null,null),importing=true)
            val root=c.get().findViewById<View>(android.R.id.content);fit(root,640,1280)
            for(text in walk(root).filterIsInstance<TextView>().filter { it.isShown && it.text.isNotBlank() }) {
                val layout=requireNotNull(text.layout)
                assertEquals(text.text.length,layout.getLineEnd(layout.lineCount-1))
                for(i in 0 until layout.lineCount) assertEquals("No ellipsis: ${text.text}",0,layout.getEllipsisCount(i))
                assertTrue("No vertical clipping: ${text.text}",layout.height<=text.height-text.compoundPaddingTop-text.compoundPaddingBottom+1)
            }
            evidence("check-backup-narrow-large",root)
        } finally { c.close();RuntimeEnvironment.setFontScale(1f) }
    }
    @Implements(AudioManager::class)
    class ReadOnlyVolumeShadow {
        companion object { var current=5;var maximum=10;var reads=0;var maxReads=0;var writes=0 }
        @Implementation fun getStreamMaxVolume(stream: Int): Int { maxReads++;return maximum }
        @Implementation fun getStreamVolume(stream: Int): Int { reads++;return current }
        @Implementation fun setStreamVolume(stream: Int,value: Int,flags: Int) { writes++ }
    }
    @Test @Config(shadows=[ReadOnlyVolumeShadow::class])
    fun volumeLabelUsesExistingReadbackAndLocalProgressWithoutNewIOOrUnknownZero() {
        val c=Robolectric.buildActivity(VisualBaselineSurfacesTest.Host::class.java).setup();try {
            val v=c.get().layoutInflater.inflate(R.layout.page_home,null)
            val row=v.findViewById<IosRow>(R.id.rowVolume)
            val sync=IosRow::class.java.getDeclaredMethod("syncMediaVolume").apply { isAccessible=true }
            ReadOnlyVolumeShadow.reads=0;ReadOnlyVolumeShadow.maxReads=0;ReadOnlyVolumeShadow.writes=0
            sync.invoke(row)
            assertEquals(50,mediaPercent(row))
            assertEquals(1,ReadOnlyVolumeShadow.reads);assertEquals(1,ReadOnlyVolumeShadow.maxReads);assertEquals(0,ReadOnlyVolumeShadow.writes)
            val bar=walk(row).filterIsInstance<SeekBar>().single()
            val listener=org.robolectric.util.ReflectionHelpers.getField<SeekBar.OnSeekBarChangeListener>(bar,"mOnSeekBarChangeListener")
            listener.onProgressChanged(bar,6,true)
            assertEquals(60,mediaPercent(row));assertEquals(1,ReadOnlyVolumeShadow.writes);assertEquals(1,ReadOnlyVolumeShadow.reads)
            ReadOnlyVolumeShadow.maximum=0;sync.invoke(row);assertNull(mediaPercent(row))
        } finally { c.close();ReadOnlyVolumeShadow.maximum=10;ReadOnlyVolumeShadow.current=5 }
    }
    private fun remoteWidget(name: String,snap: BatterySnapshotStore.Snapshot): View {
        val companion=if(name=="battery") AirPodsBatteryWidgetProvider.Companion else AirPodsModeWidgetProvider.Companion
        val method=companion.javaClass.declaredMethods.single { it.name=="buildViews" && it.parameterCount==2 }.apply { isAccessible=true }
        val rv=method.invoke(companion,app,snap) as RemoteViews
        val widget=rv.apply(app,FrameLayout(app))
        return FrameLayout(app).apply { setBackgroundResource(R.color.hp_grouped_bg)
            addView(widget,FrameLayout.LayoutParams(720,if(name=="battery")340 else 280).apply { leftMargin=32;topMargin=96 }) }.also { fit(it) }
    }
    @Test fun dailyNativeRemoteViewsDrawCompleteRingsInsteadOfFourCorners() {
        for(online in listOf(true,false)) {
            val snap=BatterySnapshotStore.Snapshot(online,93,100,68,"AirPods Pro","",System.currentTimeMillis(),mode=3,modelNumber="A3049",deviceAddress="00:00:00:00:00:01",bootCount=0,elapsedMs=android.os.SystemClock.elapsedRealtime())
            val root=remoteWidget("battery",snap)
            val ring=root.findViewById<View>(if(online) R.id.widget_ring_left else R.id.widget_empty_left)
            assertEquals(84,ring.width)
            val b=bitmap(ring);try {
                assertEquals("The center holds the 22dp icon",0,Color.alpha(b.getPixel(42,42)))
                assertEquals("Outside the circle is transparent, not a clipped corner",0,Color.alpha(b.getPixel(5,5)))
                assertTrue("The top of the circular track is present",Color.alpha(b.getPixel(42,5))>200)
            } finally { b.recycle() }
        }
    }
    private fun modeMatrix(dark: Boolean) {
        val bg=if(dark)0xff2c2c2e.toInt() else 0xfff5f5f7.toInt()
        for(mode in listOf(NoiseMode.OFF,NoiseMode.TRANSPARENCY,NoiseMode.NOISE_CANCELLATION,NoiseMode.ADAPTIVE)) for(online in listOf(true,false)) {
            val snap=BatterySnapshotStore.Snapshot(online,93,100,68,"AirPods Pro","",System.currentTimeMillis(),mode=mode,supportsAdaptive=true,modelNumber="A3049",deviceAddress="00:00:00:00:00:01",bootCount=0,elapsedMs=android.os.SystemClock.elapsedRealtime())
            val root=remoteWidget("mode",snap);val icon=root.findViewById<ImageView>(R.id.widget_mode_icon)
            val b=bitmap(icon);try {
                var contrasted=0
                for(y in 0 until b.height) for(x in 0 until b.width) {
                    val pixel=b.getPixel(x,y)
                    if(Color.alpha(pixel)>128 && ColorUtils.calculateContrast(ColorUtils.compositeColors(pixel,bg),bg)>=3.0) contrasted++
                }
                assertTrue("Mode $mode online=$online dark=$dark needs a >=3:1 visible glyph",contrasted>20)
            } finally { b.recycle() }
            assertEquals(app.getString(if(online) ModeVisuals.labelRes(mode) else R.string.widget_mode_disconnected),root.findViewById<TextView>(R.id.widget_mode_label).text.toString())
            evidence("check-widget-mode-$mode-${if(online) "connected" else "disconnected"}-${if(dark) "dark" else "light"}",root)
        }
    }
    @Test fun allFourDesktopModesAndOfflineLightHaveVisibleGlyphs()=modeMatrix(false)
    @Test @Config(qualifiers="zh-rCN-w393dp-h852dp-night-xhdpi")
    fun allFourDesktopModesAndOfflineDarkHaveVisibleGlyphs()=modeMatrix(true)
}
