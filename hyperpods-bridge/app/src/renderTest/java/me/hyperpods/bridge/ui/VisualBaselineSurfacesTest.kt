package me.hyperpods.bridge.ui

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.app.Notification
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.RemoteViews
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModelProvider
import androidx.preference.PreferenceScreen
import androidx.preference.PreferenceGroupAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import me.hyperpods.bridge.R
import me.hyperpods.bridge.preferences.*
import me.hyperpods.bridge.protocol.transparency.*
import me.hyperpods.bridge.widget.*
import me.hyperpods.bridge.service.NotificationCardRenderer
import me.hyperpods.bridge.service.NotificationCardState
import me.hyperpods.bridge.xposed.*
import org.json.JSONArray
import org.json.JSONObject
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

/** Baseline only: state is injected at existing test/UI seams, never at device/security seams. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE, application=Application::class, qualifiers="zh-rCN-w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class VisualBaselineSurfacesTest {
    @Before fun captureOnlyWhenExplicitlyRequested() { Assume.assumeTrue(System.getenv("HP_VISUAL_REVIEW_DIR") != null) }
    class Host : AppCompatActivity() {
        override fun onCreate(state: Bundle?) { setTheme(R.style.Theme_HyperPodsBridge); super.onCreate(state) }
    }
    private val out get() = File(requireNotNull(System.getenv("HP_VISUAL_REVIEW_DIR")))
    private val phase get() = System.getenv("HP_VISUAL_PHASE") ?: "before"
    private val entries = JSONArray()
    private var theme = "light"
    private var category = "surfaces"
    private fun walk(v: View): List<View> = listOf(v) + if(v is ViewGroup)
        (0 until v.childCount).flatMap { walk(v.getChildAt(it)) } else emptyList()
    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
    private fun fit(v: View, height: Int = 1704) {
        v.measure(View.MeasureSpec.makeMeasureSpec(786,View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
        v.layout(0,0,786,height)
    }
    private fun entry(id: String,title: String,route: String,state: String,source: String,before: String?=null,reason: String?=null) {
        entries.put(JSONObject().put("id",id).put("title",title).put("route",route).put("theme",theme)
            .put("state",state).put("source",source).put("before",before?:JSONObject.NULL).put("reason",reason?:JSONObject.NULL)
            .put("after",if(phase=="after" && before!=null) "after/$id.png" else JSONObject.NULL)
            .put("sdk",35).put("widthDp",393).put("heightDp",852).put("density",2).put("locale","zh-CN").put("fontScale",1).put("settleMs",700))
        File(out,"manifest-${if(phase=="after") "after-" else ""}$category-$theme.json").writeText(entries.toString(2))
    }
    private fun raw(id: String,v: View) {
        val b = Bitmap.createBitmap(v.width,v.height,Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        val file=File(out,"$phase/$id.png").also { it.parentFile.mkdirs() }
        if(phase=="before") assertFalse("Frozen baseline must not be overwritten",file.exists())
        file.outputStream().use { assertTrue(b.compress(Bitmap.CompressFormat.PNG,100,it)) }
        b.recycle()
        File(out,"texts-$phase/$id.txt").also { it.parentFile.mkdirs() }.writeText(walk(v).filterIsInstance<TextView>()
            .filter { it.isShown }.joinToString("\n") { it.text.toString() })
    }
    private fun capture(id: String,title: String,route: String,state: String,v: View,source: String="real-app-view/offline-state",measure: Boolean=true) {
        if(phase=="after" && !measure && source=="real-app-view/offline-state") visualBaselineHeight(out,id)?.let { fit(v,it) }
        if(measure) fit(v); settle(); if(measure) fit(v)
        raw(id,v); entry(id,title,route,"$state; scroll=0",source,"before/$id.png")
        val scroll = walk(v).filterIsInstance<NestedScrollView>().firstOrNull { it.isShown && it.childCount>0 } ?: return
        val end=(scroll.getChildAt(0).height-scroll.height+scroll.paddingTop+scroll.paddingBottom).coerceAtLeast(0)
        for((id2,y) in visualScrollAnchors(out,id,end,scroll.height,phase)) {
            scroll.scrollTo(0,y);settle()
            raw(id2,v)
            entry(id2,"$title · 第${id2.substringAfterLast("part").toInt()}屏",route,"$state; scroll=${scroll.scrollY} px; end=$end px; frozen-anchor-or-new-tail",source,"before/$id2.png")
        }
        scroll.scrollTo(0,0)
    }
    private fun field(o: Any,name: String) = o.javaClass.getDeclaredField(name).apply { isAccessible=true }.get(o)
    private fun call(o: Any,name: String,vararg args: Any?) = o.javaClass.declaredMethods.single {
        it.name==name && it.parameterCount==args.size }.apply { isAccessible=true }.invoke(o,*args)
    private fun attempt(id: String,title: String,route: String,source: String="real-app-view/offline-state",body:()->Unit) {
        try { body() } catch(e: Throwable) {
            val cause=(e as? java.lang.reflect.InvocationTargetException)?.targetException?:e
            entry("$id-$theme-gap",title,route,"offline",source,reason="${cause.javaClass.simpleName}: ${cause.message}")
        }
    }
    private fun scaffold(host: Activity,title: Int,content: View): View = IosSubpageScaffold(host).apply {
        setTitle(title);this.content.addView(content)
    }.also { host.setContentView(it) }
    private fun dialogCapture(id: String,title: String,route: String,d: Dialog) {
        val v=d.window!!.decorView; fit(v);settle();fit(v)
        capture("$id-$theme",title,route,"dialog-open; no-confirm-click",v)
        d.dismiss()
    }
    private fun surfaces(dark: Boolean) {
        theme=if(dark) "dark" else "light";RuntimeEnvironment.setFontScale(1f)
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(if(dark) androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES else androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO)
        RuntimeEnvironment.setQualifiers("zh-rCN-w393dp-h852dp-${if(dark) "night" else "notnight"}-xhdpi")
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("sInstance").apply { isAccessible=true }.set(null,null)
        val owner=Robolectric.buildActivity(Host::class.java).setup().visible();val host=owner.get()
        try {
            attempt("paired","已配对设备","paired_airpods") {
                val v=PairedAirPodsView(host)
                v.showDevices(listOf(PairedAirPodsDevice("AirPods Pro","00:00:00:00:00:01","A3049",true),
                    PairedAirPodsDevice("AirPods","00:00:00:00:00:02","A1523"),PairedAirPodsDevice("备用耳机","00:00:00:00:00:03")))
                val root=scaffold(host,R.string.paired_airpods_title,v)
                capture("paired-list-$theme","已配对设备","paired_airpods","3 synthetic devices; current=Pro2",root)
                v.showDevices(emptyList());capture("paired-empty-$theme","配对列表 · 空","paired_airpods","empty",root)
                v.showPermissionRequired(false);capture("paired-permission-$theme","配对列表 · 权限提示","paired_airpods","permission-required",root)
            }
            attempt("transparency","通透调节","transparency_tuning") {
                val v=TransparencyTuningView(host);val root=scaffold(host,R.string.transparency_title,v)
                v.render(TransparencyTuningState());capture("transparency-off-$theme","通透调节 · 未读取","transparency_tuning","off; no endpoint opened",root)
                val body=ByteArray(108);ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putFloat(0,1f);putFloat(36,-.2f);putFloat(84,.2f);putFloat(40,-.4f);putFloat(88,.6f);putFloat(48,.25f);putFloat(96,.75f);putFloat(92,1f)
                }
                v.render(TransparencyTuningState(TransparencyPhase.READY,TransparencySettings.decode(body)))
                capture("transparency-ready-$theme","通透调节 · 已读取","transparency_tuning","108-byte existing regression fixture; UI injection only",root)
            }
            attempt("update","更新弹层","update") {
                val v=UpdateCard(host);host.setContentView(v)
                for((name,state) in listOf("idle" to UpdateState(),"available" to UpdateState(UpdatePhase.AVAILABLE,
                    UpdateRelease("v0.3.0","### 本次更新\n- **离线示例**：用于保持前后采集状态一致\n- 不触发检查或下载",bytes=32715571L)),
                    "failed" to UpdateState(UpdatePhase.FAILED,issue=UpdateIssue.NETWORK))) {
                    v.render(state);v.measure(View.MeasureSpec.makeMeasureSpec(786,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1533,View.MeasureSpec.AT_MOST))
                    v.layout(0,0,786,v.measuredHeight)
                    capture("update-$name-$theme","更新 · $name","update","phase=$name; synthetic release; no HTTP",v,measure=false)
                }
            }
            attempt("support","支持开发者","support") {
                val channels=listOf("wechat.img" to R.string.about_wechat,"alipay.img" to R.string.about_alipay)
                    .filter { it.first in host.assets.list("support").orEmpty() }
                val v=SupportCard(host,channels,true,true);host.setContentView(v)
                v.measure(View.MeasureSpec.makeMeasureSpec(786,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1533,View.MeasureSpec.AT_MOST));v.layout(0,0,786,v.measuredHeight)
                capture("support-$theme","支持开发者","support","public packaged artwork; no external action",v,measure=false)
            }
            attempt("confirm","确认浮层","confirmation") {
                dialogCapture("confirm-find","查找 · 安全确认","find/confirmation",
                    showFloatingConfirmSheet(host,R.string.row_find_left_sub,R.string.dlg_find_tone_body,R.string.btn_find_play) { error("No playback authorized") })
                dialogCapture("confirm-root","小爱 Root 测试确认","assistant_root_test/confirmation",
                    showFloatingConfirmSheet(host,R.string.enhancement_root_test_action,R.string.enhancement_root_test_confirm,R.string.enhancement_root_test_start) { error("No root operation authorized") })
                dialogCapture("floating-choice","选择浮层","floating_choice",
                    showFloatingChoiceSheet(host,R.string.transfer_title,listOf("AirPods Pro","备用耳机")) { error("No operation authorized") })
                dialogCapture("floating-info","信息提示浮层","floating_info",
                    showFloatingInfoSheet(host,R.string.about_updates,host.getString(R.string.update_download_deferred),buttonRes=R.string.update_close))
                val report=DiagnosticReport(listOf(
                    DiagnosticItem(DiagnosticKind.CONNECTION,R.string.diag_connection_title,DiagnosticLevel.ISSUE,R.string.diag_disconnected,DiagnosticAction.RECONNECT),
                    DiagnosticItem(DiagnosticKind.BLUETOOTH,R.string.diag_bluetooth_title,DiagnosticLevel.UNKNOWN,R.string.diag_bluetooth_permission,DiagnosticAction.BLUETOOTH)))
                val issues=showDiagnosticIssuesSheet(host,report,{ error("No repair authorized") },{ error("No repair authorized") })
                dialogCapture("diagnostic-issues","诊断 · 待处理问题","diagnostics/issues",issues.dialog)
            }
            attempt("lid","自定义开盖卡","lid_popup") {
                val snap=BatterySnapshotStore.Snapshot(true,93,100,68,"AirPods Pro","",System.currentTimeMillis(),modelNumber="A3049")
                val card=LidPopupWindow.build(host,snap)
                val screen=FrameLayout(host).apply { setBackgroundResource(R.color.hp_grouped_bg)
                    addView(card,FrameLayout.LayoutParams(786,ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin=96 }) }
                host.setContentView(screen);capture("lid-popup-$theme","自定义开盖卡","lid_popup","stable built View; no overlay attachment; 93/100/68",screen)
            }
            attempt("widgets","桌面组件","app_widget","offline-host-fixture/RemoteViews") {
                val snap=BatterySnapshotStore.Snapshot(true,93,100,68,"AirPods Pro","",System.currentTimeMillis(),mode=3,
                    supportsAdaptive=true,modelNumber="A3049",deviceAddress="00:00:00:00:00:01",bootCount=0,elapsedMs=android.os.SystemClock.elapsedRealtime())
                for((name,companion) in listOf("battery" to AirPodsBatteryWidgetProvider.Companion,"mode" to AirPodsModeWidgetProvider.Companion)) {
                    val method=companion.javaClass.declaredMethods.single { it.name=="buildViews" && it.parameterCount==2 }.apply { isAccessible=true }
                    for(connected in listOf(true,false)) {
                        val rv=method.invoke(companion,host,snap.copy(connected=connected)) as RemoteViews
                        // A launcher inflates framework RemoteViews, not an AppCompat Activity's Factory2.
                        val app=RuntimeEnvironment.getApplication()
                        val view=rv.apply(app,FrameLayout(app))
                        val screen=FrameLayout(host).apply { setBackgroundResource(R.color.hp_grouped_bg)
                            addView(view,FrameLayout.LayoutParams(720,if(name=="mode") 280 else 340).apply { leftMargin=32;topMargin=96 }) }
                        host.setContentView(screen)
                        capture("widget-$name-${if(connected) "connected" else "disconnected"}-$theme","桌面组件 · $name","app_widget/$name","connected=$connected; synthetic fresh identity",screen,"offline-host-fixture/RemoteViews")
                    }
                }
            }
            attempt("notification","运行通知","notification/service","offline-host-fixture/framework-notification-template") {
                val notification=NotificationCardRenderer(host).build(NotificationCardState(),"offline-baseline").apply { `when`=0L }
                val rv=Notification.Builder.recoverBuilder(host,notification).createContentView()
                requireNotNull(rv)
                val v=rv.apply(host,FrameLayout(host))
                val root=FrameLayout(host).apply { setBackgroundResource(R.color.hp_grouped_bg)
                    addView(v,FrameLayout.LayoutParams(786,ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin=96 }) }
                host.setContentView(root)
                capture("notification-service-$theme","MiGo 运行通知","notification/service","built only; never posted; timestamp fixture=0; SDK35 framework template, no SystemUI",root,"offline-host-fixture/framework-notification-template")
            }
        } finally { owner.pause().stop().destroy();HpControlBus.attach(null) }
        attempt("preferences","偏好导入导出","preference_transfer") {
            val c=Robolectric.buildActivity(PreferenceTransferActivity::class.java);c.get().setTheme(R.style.Theme_HyperPodsBridge);c.setup().visible()
            try {
                val a=c.get();val root=a.findViewById<View>(android.R.id.content)
                capture("preferences-initial-$theme","偏好导入导出","preference_transfer","initial; sandbox preferences",root)
                val m=ViewModelProvider(a)[PreferenceTransferModel::class.java]
                val doc=LocalPreferenceTransfer("offline-baseline",PhonePreferences(false,true,true,true,true),
                    HeadPreferences(true,false,false,0,setOf("com.android.settings")),DevicePreferences(false,0,1,4))
                val live=m.state as MutableLiveData
                live.value=PreferenceTransferState(document=doc)
                capture("preferences-export-$theme","偏好 · 导出预览","preference_transfer/export","UI fixture; no file saved",root)
                live.value=PreferenceTransferState(document=doc,importing=true)
                capture("preferences-import-$theme","偏好 · 导入预览","preference_transfer/import","UI fixture; no import applied",root)
            } finally { c.close() }
        }
        attempt("diagnostics","兼容性与诊断报告","diagnostic_support") {
            val c=Robolectric.buildActivity(DiagnosticSupportActivity::class.java);c.get().setTheme(R.style.Theme_HyperPodsBridge);c.setup().visible()
            try {
                val a=c.get();val m=ViewModelProvider(a)[DiagnosticSupportModel::class.java]
                repeat(200) { if(m.current.busy) { Thread.sleep(5);settle() } }
                val sample=call(DiagnosticSupportRenderTest(),"snapshot") as DiagnosticExportSnapshot
                (m.state as MutableLiveData).value=DiagnosticSupportState(sample)
                val root=a.findViewById<View>(android.R.id.content)
                capture("diagnostics-compatibility-$theme","本机兼容性","diagnostic_support","existing sanitized regression snapshot",root)
                walk(root).filterIsInstance<TextView>().first { it.text==a.getString(R.string.support_export_preview) }.performClick()
                capture("diagnostics-report-$theme","诊断报告","diagnostic_support/report","same snapshot; no save/share",root)
            } finally { c.close() }
        }
        attempt("eq-confirmed","均衡器 · 已确认","eq") {
            val device=UiStatePolishRenderTest.PolishControl()
            UiStatePolishRenderTest.PolishActivity.pending=device
            val c=Robolectric.buildActivity(UiStatePolishRenderTest.PolishActivity::class.java).setup().visible()
            try {
                val a=c.get();a.openPage("eq");settle()
                val root=a.findViewById<View>(R.id.appRoot)
                assertNotNull("Existing physical snapshot fixture must supply confirmed EQ",HpControlBus.eqSnapshot())
                capture("eq-confirmed-custom-$theme","均衡器 · 已确认自定义","eq","existing PolishControl snapshot; custom=true; bands=70,50,35; no command",root)
                device.custom=false;device.publishState();settle()
                capture("eq-confirmed-recommended-$theme","均衡器 · 已确认推荐","eq","same snapshot fixture; custom=false; bands=70,50,35; no command",root)
                device.connected=false;device.publishState();settle()
                capture("eq-disconnected-$theme","均衡器 · 断连","eq","same fixture; connected=false",root)
            } finally { c.close();UiStatePolishRenderTest.PolishActivity.pending=null }
        }
        nativeSurfaces()
        assertTrue("at least one real surface captured",entries.length()>0)
    }
    private fun nativeSurfaces(includeHub: Boolean=true) {
        attempt("native-bluetooth","注入蓝牙页","native_settings","offline-host-fixture/androidx-preferences") {
            val fixture=NativeFeaturePageReplayTest();fixture.setUp()
            try {
                val controller=field(fixture,"activityController") as org.robolectric.android.controller.ActivityController<*>
                val a=controller.get()
                a.setTheme(if(theme=="dark") androidx.appcompat.R.style.Theme_AppCompat else androidx.appcompat.R.style.Theme_AppCompat_Light)
                a.theme.applyStyle(androidx.preference.R.style.PreferenceThemeOverlay,true)
                val fragment=field(fixture,"fragment") as NativeFeaturePageReplayTest.HostFragment
                // The merged host recognizer requires a real list, not the old empty FrameLayout fixture.
                fragment.view=RecyclerView(a).apply { id=android.R.id.list;layoutManager=LinearLayoutManager(a);adapter=PreferenceGroupAdapter(fragment.preferenceScreen);itemAnimator=null }
                a.setContentView(fragment.view);fit(fragment.view);settle()
                val preparedPage=field(fixture,"page") as NativeFeaturePageSession
                preparedPage.onFragmentUi(fragment)
                // Keep one pageUiSeq while cold preference types and the recording Binder finish.
                call(fixture,"awaitSubscriptions");settle()
                call(field(fixture,"services")!!,"deliver",field(fixture,"api"),true)
                call(fixture,"awaitSubscriptions")
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1700))
                val page=field(fixture,"page") as NativeFeaturePageSession
                val navigator=requireNotNull(page.nativeNavigator)
                val screens=linkedMapOf("home" to fragment.preferenceScreen)
                for(key in PAGE_CONTENTS.keys) { navigator.open(key);settle();screens[key]=navigator.currentScreen as PreferenceScreen }
                for((key,screen) in screens) {
                    val adapter=PreferenceGroupAdapter(screen)
                    val list=RecyclerView(a).apply { layoutManager=LinearLayoutManager(a);this.adapter=adapter;itemAnimator=null;setBackgroundResource(R.color.hp_grouped_bg) }
                    a.setContentView(list);fit(list,(adapter.itemCount*400).coerceAtLeast(1704));settle();fit(list,(adapter.itemCount*400).coerceAtLeast(1704))
                    val last=requireNotNull(list.findViewHolderForAdapterPosition(adapter.itemCount-1)).itemView
                    // A long native View retains every actual adapter row without stitching or source drawing.
                    fit(list,last.bottom.coerceAtLeast(1));settle()
                    capture("native-settings-$key-$theme","注入蓝牙页 · $key","native_settings/$key","authenticated recording IPC fixture; actual PreferenceGroupAdapter; all rows",list,"offline-host-fixture/androidx-preferences",false)
                    list.adapter=null
                }
            } finally { fixture.tearDown() }
        }
        if(includeHub) attempt("native-hub","设备中心融合控制卡","native_hub","offline-host-fixture/native-card-mount") {
            val fixture=NativeHubControlCardTest()
            try {
                val a=field(fixture,"activity") as Activity
                val context=call(fixture,"getHostContext") as android.content.Context
                val sample=call(fixture,"sample",context,android.widget.SeekBar(context))!!
                val method=fixture.javaClass.declaredMethods.single { it.name=="mount\$default" }.apply { isAccessible=true }
                method.invoke(null,fixture,sample,null,2,null)
                val card=field(sample,"card") as LinearLayout
                val screen=card.parent as FrameLayout
                card.layoutParams=FrameLayout.LayoutParams(720,ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin=32;topMargin=48 }
                capture("native-hub-expanded-$theme","设备中心 · 融合控制卡","native_hub","existing native mount; offline spatial engine; volume sandbox default; expanded",screen,"offline-host-fixture/native-card-mount")
            } finally { fixture.release() }
        }
    }
    @Test fun surfacesLight()=surfaces(false)
    @Test @Config(qualifiers="zh-rCN-w393dp-h852dp-night-xhdpi")
    fun surfacesDark()=surfaces(true)
    @Test fun missingNativeLight() {
        category="native补齐"
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO)
        RuntimeEnvironment.setQualifiers("zh-rCN-w393dp-h852dp-notnight-xhdpi")
        nativeSurfaces(false)
    }
    private fun extras(dark: Boolean) {
        theme=if(dark) "dark" else "light";category="extra"
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(if(dark) androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES else androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO)
        RuntimeEnvironment.setQualifiers("zh-rCN-w393dp-h852dp-${if(dark) "night" else "notnight"}-xhdpi")
        val c=Robolectric.buildActivity(Host::class.java).setup().visible();val a=c.get()
        try {
            val v=SystemEnhancementsView(a);val root=scaffold(a,R.string.system_enhancements_title,v)
            call(v,"setCoreExpanded",true);call(v,"setTechnicalExpanded",true)
            capture("system-enhancements-expanded-$theme","系统增强 · 展开详情","system_enhancements","core/technical expanded; offline runtime",root)
            call(v,"showHubSetup")
            dialogCapture("hub-setup","设备中心 · 设置说明","system_enhancements/hub_setup",field(v,"hubSetupDialog") as Dialog)
            for(time in listOf(0f,120f)) {
                val launch=MiGoLaunchView(a,null,onFinish={})
                MiGoLaunchView::class.java.getDeclaredField("time").apply { isAccessible=true }.setFloat(launch,time)
                capture("launch-${time.toInt()}-$theme","启动画面 · ${time.toInt()}ms","launch","actual native View; fallback; fixed time=$time; unattached, no clock started",launch)
            }
        } finally { c.close() }
    }
    @Test fun extrasLight()=extras(false)
    @Test @Config(qualifiers="zh-rCN-w393dp-h852dp-night-xhdpi")
    fun extrasDark()=extras(true)
}
