package me.hyperpods.bridge.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.PathInterpolator
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import me.hyperpods.bridge.BuildConfig
import me.hyperpods.bridge.NoiseMode
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ScopedNoiseModeEdit
import me.hyperpods.bridge.backend.ScopedNoiseModeEditCodec
import me.hyperpods.bridge.xposed.NativeAdaptiveStrength
import me.hyperpods.bridge.xposed.NativeModeDrawables
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class ListeningWorkbenchActivity : AppCompatActivity() {
    internal val control = WorkbenchControl()
    private val feedback = ModeOperationFeedback()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var row: IosSegmented
    private lateinit var stage: FrameLayout
    private lateinit var status: TextView
    private lateinit var durationInput: EditText
    private lateinit var curveInput: EditText
    private lateinit var scenarioInput: Spinner
    private lateinit var videoMarker: View
    private lateinit var previewContext: android.content.Context
    private var style = "settings"
    private var currentScenario: JSONObject? = null
    private var startedAt = 0L
    private var firstSession = 0L
    private var downAt = 0L
    private var running = false
    private var repeatsLeft = 0
    private var repeatIndex = 0
    private var events = JSONArray()
    private var screenshots = JSONArray()
    private val frameDurations = mutableListOf<Long>()
    private val layoutDurations = mutableListOf<Long>()
    private var droppedMetrics = 0
    private var output: File? = null
    private var frameListener: Window.OnFrameMetricsAvailableListener? = null
    private var durationMs = 280L
    private var curve = floatArrayOf(.4f, 0f, .2f, 1f)
    private var runName = "manual"
    private val source = object : ListeningRowSource {
        override val strength = NativeAdaptiveStrength({ control }, { display().mode },
            { control.sessionId to WorkbenchControl.ADDRESS }, { control.snapshot() },
            afterWrite = { refreshSoon() })
        override fun state(): ListeningRowState {
            val display = display()
            return ListeningRowState(control.connected, true, true, display.mode ?: -1,
                offAvailable = true, modePending = display.pending,
                modeFailure = ModeOperationFeedback.currentFailure(control.snapshot()))
        }
        override fun select(mode: Int): Boolean {
            record("click", mapOf("mode" to mode))
            val snapshot = control.snapshot()
            val edit = ScopedNoiseModeEdit(snapshot.deviceAddress, snapshot.sessionId, mode)
            feedback.begin(snapshot, edit.token, mode, SystemClock.uptimeMillis())
            val result = control.setExtendedConfigJson(ScopedNoiseModeEditCodec.encode(edit))
            feedback.complete(edit.token, result == 0)
            refreshSoon()
            return result == 0
        }
    }

    override fun onCreate(state: Bundle?) {
        delegate.localNightMode = if (intent.getBooleanExtra("night", false))
            androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
            else androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
        super.onCreate(state)
        val config = Configuration(baseContext.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (intent.getBooleanExtra("night", false)) Configuration.UI_MODE_NIGHT_YES
                else Configuration.UI_MODE_NIGHT_NO
            fontScale = intent.getFloatExtra("font_scale", 1f).coerceIn(1f, 2f)
        }
        previewContext = android.view.ContextThemeWrapper(createConfigurationContext(config), R.style.Theme_HyperPodsBridge)
        require(packageName.endsWith(".preview"))
        style = intent.getStringExtra("style") ?: "settings"
        runName = intent.getStringExtra("run_id") ?: "manual"
        require(runName.matches(Regex("[a-zA-Z0-9_-]{1,80}")))
        require(style in listOf("app", "settings"))
        durationMs = intent.getLongExtra("duration_ms", 280).coerceIn(0, 2000)
        curve = parseCurve(intent.getStringExtra("curve") ?: "0.4,0,0.2,1")
        control.changed = { refreshSoon() }
        control.modes.event = ::record
        control.event = ::record
        buildScreen()
        control.reset()
        mountRow()
        val scenario = intent.getStringExtra("scenario")
        if (scenario != null) {
            runName = intent.getStringExtra("run_id") ?: scenario
            require(runName.matches(Regex("[a-zA-Z0-9_-]{1,80}")))
            val input = intent.getStringExtra("events_json")?.let(WorkbenchScenarios::parse)
                ?: WorkbenchScenarios.scenario(scenario)
            repeatsLeft = intent.getIntExtra("repeat", 1).coerceIn(1, 20)
            handler.postDelayed({ startReplay(input) }, 500)
        }
    }

    private fun buildScreen() {
        val root = LinearLayout(previewContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        setContentView(ScrollView(previewContext).apply { addView(root) })
        videoMarker = View(previewContext).apply { setBackgroundColor(android.graphics.Color.MAGENTA); alpha = 0f }
        root.addView(videoMarker, LinearLayout.LayoutParams(-1, dp(12)))
        root.addView(TextView(previewContext).apply { text = "聆听模式工作台"; textSize = 22f })
        root.addView(TextView(previewContext).apply {
            text = "隔离预览 · 模拟耳机状态\n${BuildConfig.VERSION_NAME}"
            textSize = 12f
        })
        val styles = LinearLayout(previewContext)
        root.addView(styles)
        listOf("app" to "App", "settings" to "Settings").forEach { (value, title) ->
            styles.addView(Button(previewContext).apply {
                text = title
                setOnClickListener { stopReplay(); style = value; mountRow() }
            }, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
        stage = FrameLayout(previewContext).apply { setPadding(dp(8), dp(16), dp(8), dp(16)) }
        val width = intent.getIntExtra("width_dp", 0)
        root.addView(stage, LinearLayout.LayoutParams(if (width > 0) dp(width) else -1, -2))
        status = TextView(previewContext).apply { textSize = 12f; minHeight = dp(52) }
        root.addView(status)
        durationInput = EditText(previewContext).apply {
            setText(durationMs.toString()); hint = "动画时长（ms）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            contentDescription = "动画时长"
        }
        root.addView(durationInput)
        curveInput = EditText(previewContext).apply {
            setText(curve.joinToString(",")); hint = "贝塞尔曲线 x1,y1,x2,y2"
            setSingleLine(); contentDescription = "动画曲线"
        }
        root.addView(curveInput)
        val actions = LinearLayout(previewContext)
        root.addView(actions)
        actions.addView(Button(previewContext).apply {
            text = "应用参数"
            setOnClickListener {
                runCatching {
                    val duration = durationInput.text.toString().toLong()
                    require(duration in 0..2000)
                    val next = parseCurve(curveInput.text.toString())
                    durationMs = duration; curve = next; applyParameters()
                    status.text = "参数已应用于下一次切换"
                }.onFailure { status.text = "请输入 0–2000ms 和四个 0–1 的曲线参数" }
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        actions.addView(Button(previewContext).apply {
            text = "恢复基线"
            setOnClickListener {
                stopReplay(); durationMs = 280; curve = floatArrayOf(.4f, 0f, .2f, 1f)
                durationInput.setText("280"); curveInput.setText("0.4,0,0.2,1")
                control.reset(); feedback.clear(); mountRow()
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        scenarioInput = Spinner(previewContext).apply {
            adapter = ArrayAdapter(previewContext,
                android.R.layout.simple_spinner_dropdown_item, WorkbenchScenarios.names)
        }
        root.addView(scenarioInput)
        root.addView(Button(previewContext).apply {
            text = "回放三轮并导出"
            setOnClickListener {
                stopReplay(); repeatIndex = 0; repeatsLeft = 3
                runName = "manual-${System.currentTimeMillis()}"
                startReplay(WorkbenchScenarios.scenario(scenarioInput.selectedItem.toString()))
            }
        })
        root.addView(Button(previewContext).apply {
            text = "停止并导出"
            setOnClickListener { stopReplay() }
        })
    }

    private fun mountRow() {
        if (::row.isInitialized) row.cancelInput()
        stage.removeAllViews()
        row = IosSegmented(previewContext)
        if (style == "settings") {
            val drawables = NativeModeDrawables(previewContext, previewContext,
                previewContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
            row.useHostAppearance(object : ListeningRowAppearance {
                override fun icon(mode: Int, selected: Boolean) = drawables.icon(mode, selected)
                override fun labelColor(selected: Boolean) =
                    if (selected) 0xFF0D84FF.toInt() else 0xFF8C8C91.toInt()
                override val textSize = 13f * previewContext.resources.displayMetrics.scaledDensity
                override val typeface = Typeface.DEFAULT
            })
        }
        row.useExternalSource(source)
        applyParameters()
        stage.addView(row, FrameLayout.LayoutParams(-1, -2))
        refreshSoon()
    }

    private fun applyParameters() {
        row.previewTransitionDurationMs = durationMs
        row.previewTransitionInterpolator = PathInterpolator(curve[0], curve[1], curve[2], curve[3])
    }

    private fun display() = feedback.observe(control.snapshot(), SystemClock.uptimeMillis())
        ?: ModeOperationFeedback.Display(control.mode, false)

    private fun refreshSoon() {
        handler.post {
            if (!::row.isInitialized || isDestroyed) return@post
            row.refresh()
            val display = display()
            status.text = "$style · 显示 ${display.mode} · 回报 ${control.mode} · " +
                "${control.modes.operation.phase}\n模式写入 ${control.modes.writes} · 强度写入 ${control.strengthWrites}"
            record("state", mapOf("reportedMode" to control.mode, "displayedMode" to (display.mode ?: -1),
                "pending" to display.pending, "phase" to control.modes.operation.phase,
                "session" to control.sessionId, "revision" to control.modes.operation.revision,
                "strength" to control.strength))
        }
    }

    private fun record(kind: String, values: Map<String, Any>) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { record(kind, values) }; return
        }
        if (!running) return
        events.put(JSONObject(values).put("kind", kind).put("actualMs", SystemClock.uptimeMillis() - startedAt))
    }

    internal fun startReplay(scenario: JSONObject) {
        stopReplay()
        currentScenario = WorkbenchScenarios.parse(scenario.toString())
        control.reset(scenario.getInt("initialMode"))
        feedback.clear()
        mountRow()
        repeatIndex++
        output = File(filesDir, "workbench/$runName/$repeatIndex").apply { mkdirs() }
        require(!File(output, "result.json").exists()) { "Replay output already exists" }
        handler.postDelayed({
            events = JSONArray(); screenshots = JSONArray()
            frameDurations.clear(); layoutDurations.clear(); droppedMetrics = 0
            firstSession = control.sessionId
            startedAt = SystemClock.uptimeMillis()
            running = true
            videoMarker.alpha = 1f
            handler.postDelayed({ videoMarker.alpha = 0f }, 96)
            frameListener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
                if (running) {
                    frameDurations.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION))
                    layoutDurations.add(metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION))
                    droppedMetrics += dropped
                }
            }.also { window.addOnFrameMetricsAvailableListener(it, handler) }
            record("start", mapOf("scenario" to scenario.getString("name")))
            val inputs = scenario.getJSONArray("events")
            repeat(inputs.length()) { index ->
                val input = inputs.getJSONObject(index)
                handler.postAtTime({
                    if (running) {
                        record("input", mapOf("index" to index, "plannedMs" to input.getLong("atMs"),
                            "action" to input.getString("kind"), "value" to input.opt("value").let { it ?: "" }))
                        runCatching { dispatch(input) }.onFailure {
                            record("error", mapOf("message" to it.toString()))
                        }
                    }
                }, startedAt + input.getLong("atMs"))
            }
            handler.postAtTime({ if (running) finishReplay(false) }, startedAt + scenario.getLong("durationMs"))
        }, 100)
    }

    private fun dispatch(input: JSONObject) {
        when (input.getString("kind")) {
            "tap" -> {
                val label = when (input.getInt("value")) {
                    0 -> R.string.mode_off
                    1 -> R.string.mode_anc
                    2 -> R.string.mode_transparency
                    else -> R.string.mode_adaptive
                }
                val target = descendants(row).single { it.contentDescription == getString(label) }
                check(target.isEnabled && target.isShown)
                check(target.performClick())
            }
            "report" -> control.modes.report(input.getInt("value"))
            "old_session_report" -> control.modes.report(input.getInt("value"), firstSession)
            "delay" -> control.modes.confirmationDelayMs = input.getLong("value").takeIf { it >= 0 }
            "fail" -> control.modes.failWrites = input.getBoolean("value")
            "connected" -> control.connection(input.getBoolean("value"))
            "refresh" -> refreshSoon()
            "down", "move", "up" -> {
                val editor = descendants(row).filterIsInstance<IosAdaptiveStrengthControl>().single()
                val action = when (input.getString("kind")) {
                    "down" -> MotionEvent.ACTION_DOWN
                    "move" -> MotionEvent.ACTION_MOVE
                    else -> MotionEvent.ACTION_UP
                }
                if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
                val location = IosAdaptiveStrengthControl::class.java.getDeclaredMethod(
                    "xForDisplay", Float::class.javaPrimitiveType).apply { isAccessible = true }
                    .invoke(editor, input.getInt("value").toFloat()) as Float
                val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action,
                    location, editor.height / 2f, 0)
                try { check(editor.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
        }
    }

    private fun finishReplay(cancelled: Boolean) {
        if (!running) return
        val display = display()
        val expected = currentScenario?.optJSONObject("expected")
        val checks = JSONObject()
        if (expected != null) {
            checks.put("mode", display.mode == expected.getInt("mode"))
            checks.put("writes", control.modes.writes == expected.getInt("writes"))
            checks.put("attempts", control.modes.attempts == expected.getInt("attempts"))
            checks.put("phase", control.modes.operation.phase == expected.getString("phase"))
            checks.put("settled", !display.pending)
            if (expected.has("strength")) checks.put("strength",
                kotlin.math.abs(control.strength - expected.getInt("strength")) <= 1 && control.strengthWrites > 0)
        }
        checks.put("noReplayErrors", (0 until events.length()).none { events.getJSONObject(it).getString("kind") == "error" })
        record("finish", mapOf("cancelled" to cancelled))
        running = false
        frameListener?.let { window.removeOnFrameMetricsAvailableListener(it) }
        frameListener = null
        control.modes.cancelPending()
        row.cancelInput()
        if (row.width > 0 && row.height > 0) {
            val image = Bitmap.createBitmap(row.width, row.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            canvas.drawColor(if (intent.getBooleanExtra("night", false)) 0xFF191919.toInt() else 0xFFFFFFFF.toInt())
            row.draw(canvas)
            File(output, "final.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
            screenshots.put(JSONObject().put("file", "final.png").put("atMs", SystemClock.uptimeMillis() - startedAt))
        }
        val result = JSONObject().put("schema", 1).put("build", BuildConfig.VERSION_NAME)
            .put("startUptimeMs", startedAt).put("videoMarker", "magenta_96ms")
            .put("origin", currentScenario?.getString("origin")).put("scenario", currentScenario)
            .put("style", style).put("repeat", repeatIndex).put("cancelled", cancelled)
            .put("passed", !cancelled && checks.keys().asSequence().all { checks.getBoolean(it) })
            .put("checks", checks).put("events", events).put("screenshots", screenshots)
            .put("settings", JSONObject().put("durationMs", durationMs).put("curve", JSONArray(curve.toList()))
                .put("density", previewContext.resources.displayMetrics.density).put("fontScale", previewContext.resources.configuration.fontScale)
                .put("night", previewContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                .put("width", row.width).put("displayId", displayIdCompat())
                .put("refreshRate", window.decorView.display?.refreshRate ?: 0f))
            .put("final", JSONObject().put("mode", display.mode).put("reportedMode", control.mode)
                .put("phase", control.modes.operation.phase).put("writes", control.modes.writes)
                .put("attempts", control.modes.attempts).put("strength", control.strength)
                .put("strengthWrites", control.strengthWrites))
            .put("frameMetrics", JSONObject().put("totalNs", JSONArray(frameDurations))
                .put("layoutNs", JSONArray(layoutDurations)).put("droppedCallbacks", droppedMetrics))
        File(output, "result.json").writeText(result.toString(2))
        status.text = "${if (result.getBoolean("passed")) "通过" else "未通过"} · 第 $repeatIndex 轮\n${output?.absolutePath}"
        if (!cancelled && --repeatsLeft > 0) {
            handler.postDelayed({ currentScenario?.let(::startReplay) }, 300)
        }
    }

    internal fun stopReplay() {
        if (running) finishReplay(true)
        handler.removeCallbacksAndMessages(null)
        control.modes.cancelPending()
        if (::row.isInitialized) row.cancelInput()
        if (::videoMarker.isInitialized) videoMarker.alpha = 0f
    }

    override fun onStop() {
        stopReplay()
        super.onStop()
    }

    private fun displayIdCompat() = window.decorView.display?.displayId ?: -1
    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun parseCurve(text: String): FloatArray {
        val values = text.split(',').map { it.trim().toFloat() }
        require(values.size == 4 && values.all { it.isFinite() && it in 0f..1f })
        return values.toFloatArray()
    }
}
