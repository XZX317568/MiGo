/*
 * Open 小爱 (HyperOS Super XiaoAI) the same way system headset / voice-trigger does.
 *
 * Important findings on HyperOS 3 (com.miui.voiceassist):
 * - `am start -a com.xiaomi.voiceassist.float_activity` returns Status:ok but only
 *   brings an empty FloatActivity shell — no listening UI.
 * - Real UI is a STATUS_BAR_SUB_PANEL overlay owned by voiceassist, started via
 *   VoiceService action `com.miui.voicetrigger.ACTION_VOICE_TRIGGER_START_VOICEASSIST`
 *   (and optionally `cmd voiceinteraction show`).
 * - Bluetooth headset path: `com.xiaoai.ACTION_BLUETOOTH_START_VOICEASSIST`.
 *
 * Normal stem actions use public assistant intents. Root service commands are retained
 * only for the explicit system-enhancement test/setup entry.
 */
package me.hyperpods.bridge.protocol

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import me.hyperpods.bridge.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean

object VoiceAssistantLauncher {

    private const val TAG = "HyperPods/Assistant"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val launching = AtomicBoolean(false)

    private const val PKG = "com.miui.voiceassist"
    private const val VOICE_SERVICE =
        "$PKG/com.xiaomi.voiceassistant.VoiceService"

    /** Proven path: creates real full-screen transparent 小爱 overlay (InputModule). */
    private const val ACTION_VOICE_TRIGGER =
        "com.miui.voicetrigger.ACTION_VOICE_TRIGGER_START_VOICEASSIST"

    /** Headset-style path used by BT voice key. */
    private const val ACTION_BT_START =
        "com.xiaoai.ACTION_BLUETOOTH_START_VOICEASSIST"

    /**
     * Ordinary stem action. True means Android accepted the launch request, not that the
     * assistant is visibly listening. An unavailable public route must never request su.
     */
    fun launch(context: Context): Boolean {
        if (!launching.compareAndSet(false, true)) {
            // 原来这里 return true：调用方据此写「已唤醒手机助理」，其实这次什么都没做。
            Log.i(TAG, "launch already in progress")
            return false
        }
        try {
            for (action in listOf(Intent.ACTION_VOICE_COMMAND, Intent.ACTION_ASSIST)) {
                try {
                    context.applicationContext.startActivity(Intent(action).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                    return true
                } catch (t: RuntimeException) {
                    Log.i(TAG, "public assistant route unavailable: $action (${t.javaClass.simpleName})")
                }
            }
            return false
        } finally {
            mainHandler.postDelayed({ launching.set(false) }, 2500)
        }
    }

    /**
     * Ordered attempts. First one that system accepts is enough; later ones are cheap fallbacks.
     */
    fun launchWithRoot(): String {
        val log = StringBuilder()

        // 1) System voice-interaction session (AssistInteractionService)
        log.appendLine("→ cmd voiceinteraction show")
        log.appendLine(suExec("cmd voiceinteraction show").take(120))

        // 2) Official voice-trigger start (creates real overlay window)
        log.appendLine("→ VoiceService VOICE_TRIGGER wake_up")
        log.appendLine(
            suExec(
                "am start-foreground-service " +
                    "-n $VOICE_SERVICE " +
                    "-a $ACTION_VOICE_TRIGGER " +
                    "--es queryOrigin wake_up " +
                    "--ez openMicWake true"
            ).take(160)
        )

        // 3) Bluetooth headset voice-key path (AirPods long-press equivalent)
        log.appendLine("→ VoiceService BLUETOOTH_START")
        log.appendLine(
            suExec(
                "am start-foreground-service " +
                    "-a $ACTION_BT_START " +
                    "-c android.intent.category.DEFAULT " +
                    "-n $VOICE_SERVICE " +
                    "--es queryOrigin bluetooth_voice_key"
            ).take(160)
        )

        // 4) ASSIST on VoiceService (not activity — avoids resolver / black pages)
        log.appendLine("→ VoiceService ASSIST")
        log.appendLine(
            suExec(
                "am startservice " +
                    "-a android.intent.action.ASSIST " +
                    "-c android.intent.category.DEFAULT " +
                    "-n $VOICE_SERVICE"
            ).take(160)
        )

        return log.toString()
    }

    /**
     * am 的即时回执判据（**不作为唯一判据**，见 [awaitVoiceAssistantVisible]）。
     *
     * 只认 `Starting service` 这种"真的把服务拉起来了"的回执；不再把 bare `code=0` 当成功
     * （`su` 只要命令退出码是 0 就拼 code=0，而 `cmd voiceinteraction show` 并不启动小爱）。
     */
    fun looksSuccessful(out: String): Boolean {
        val o = out.lowercase()
        if (o.contains("su_failed")) return false
        if (o.contains("error:") || o.contains("exception") || o.contains("does not exist")) {
            return false
        }
        return o.contains("starting service")
    }

    /** 效果判据：小爱的窗口是否真的出现（最多等 ~1.6s，给透明面板一点启动时间）。 */
    fun awaitVoiceAssistantVisible(): Boolean {
        repeat(4) { index ->
            val win = suExec("dumpsys window windows | grep -F 'package=$PKG' | head -3")
            if (win.contains("package=$PKG")) {
                Log.i(TAG, "voice assistant window present (check #${index + 1})")
                return true
            }
            if (index < 3) Thread.sleep(400)
        }
        Log.w(TAG, "voice assistant window NOT found after launch attempts")
        return false
    }

    internal fun isExplicitPermissionDenial(code: Int, out: String): Boolean {
        if (code == 0 || code == 126 || code == 127) return false
        val lower = out.lowercase()
        return lower.contains("permission denied") ||
            lower.contains("not allowed") ||
            lower.contains("denied")
    }

    /** Run `su -c <cmd>` and return combined stdout/stderr. */
    fun suExec(cmd: String): String {
        val bins = listOf(
            "su",
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/su/bin/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su",
        )
        var lastError: String? = null
        for (bin in bins) {
            try {
                val p = ProcessBuilder(bin, "-c", cmd)
                    .redirectErrorStream(true)
                    .start()
                val out = p.inputStream.bufferedReader().readText()
                val code = p.waitFor()
                Log.i(TAG, "su($bin) code=$code cmd=$cmd out=${out.take(200)}")
                if (code == 0 || out.contains("Starting", ignoreCase = true) ||
                    out.contains("Status: ok", ignoreCase = true)
                ) {
                    return "code=$code\n$out"
                }
                if (isExplicitPermissionDenial(code, out)) {
                    return "code=$code\n$out"
                }
                if (out.isNotBlank() && lastError == null) lastError = "code=$code\n$out"
            } catch (t: Throwable) {
                Log.d(TAG, "su $bin: ${t.message}")
            }
        }
        if (lastError != null) return lastError
        // 不写死包名：release 变体的 applicationId 没有 .debug 后缀，写死会让报错信息指错应用
        return "su_failed: no working su binary (KernelSU grant ${BuildConfig.APPLICATION_ID}?)"
    }
}
