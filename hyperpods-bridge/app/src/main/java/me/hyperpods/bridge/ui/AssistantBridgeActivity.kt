package me.hyperpods.bridge.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.protocol.VoiceAssistantLauncher

/**
 * Debug / fallback activity for "测试打开小爱".
 * Shows root + each launch step. Production stem long-press uses
 * [VoiceAssistantLauncher.launch] directly (no overlay covering 小爱).
 */
class AssistantBridgeActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private var resultOkText: String = ""
    private var resultFailText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Activity recreation and implicit assistant requests never re-run a Root experiment.
        if (savedInstanceState != null || !intent.getBooleanExtra(EXTRA_EXPLICIT_ROOT_TEST, false)) {
            finish(); return
        }
        intent.removeExtra(EXTRA_EXPLICIT_ROOT_TEST)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC000000"))
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply {
            setText(R.string.assistant_bridge_opening)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
        }
        root.addView(status)
        setContentView(root)
        resultOkText = getString(R.string.assistant_bridge_result_ok)
        resultFailText = getString(R.string.assistant_bridge_result_fail)

        Thread({
            val log = StringBuilder()
            fun line(s: String) {
                log.append(s).append('\n')
                Log.i(TAG, s)
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    status.text = log.toString()
                }
            }

            line("root: ${VoiceAssistantLauncher.suExec("id").trim().take(80)}")
            line("— launchWithRoot —")
            // 这个全屏浮层只是给"无 root / 无权限"时看的进度与解释。小爱一旦真的被拉起来，
            // 我们必须立刻让开（见下方 afterLaunch），否则 #CC000000 的黑底会压在小爱的
            // 透明面板上。
            // Small delay so user sees the plan, then fire real path and leave
            Thread.sleep(200)
            val report = VoiceAssistantLauncher.launchWithRoot()
            report.lineSequence().forEach { line(it.take(180)) }

            // Verify window exists
            val win = VoiceAssistantLauncher.suExec(
                "dumpsys window windows | grep -F 'package=com.miui.voiceassist' | head -3"
            )
            line("window: ${win.trim().take(120)}")

            val ok = win.contains("package=com.miui.voiceassist") ||
                report.contains("Starting service", ignoreCase = true)
            line(if (ok) resultOkText else resultFailText)

            if (ok) {
                // 成功：先把窗口背景变透明，再尽快 finish —— 不能让它压着小爱的透明面板。
                main.post {
                    if (isFinishing || isDestroyed) return@post
                    runCatching {
                        window.setBackgroundDrawable(
                            android.graphics.drawable.ColorDrawable(0x00000000)
                        )
                    }
                    main.postDelayed({ if (!isFinishing && !isDestroyed) finish() }, 150)
                }
            } else {
                // 失败：这段说明对用户有用，留 4 秒再自己退。
                main.postDelayed({ if (!isFinishing && !isDestroyed) finish() }, 4000)
            }
        }, "XiaoAi-bridge").start()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_EXPLICIT_ROOT_TEST = "explicit_root_assistant_test"
        private const val TAG = "HyperPods/XiaoAiBridge"

        fun intent(ctx: Context): Intent =
            Intent(ctx, AssistantBridgeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
    }
}
