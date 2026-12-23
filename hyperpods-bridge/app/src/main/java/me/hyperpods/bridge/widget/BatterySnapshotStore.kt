package me.hyperpods.bridge.widget

import android.content.Context
import android.provider.Settings
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 电池/模式快照：桌面小部件、快捷设置磁贴、控制服务共用的一份 JSON。
 *
 * 历史上 HyperOS/MIUI 曾把小部件放独立进程（`android:process`），SharedPreferences 跨进程不可靠，
 * 所以用 filesDir 下的原子 JSON 文件。现在 manifest 里已没有独立进程，但文件格式保留 ——
 * 磁贴/小部件读它不依赖控制服务存活，服务被杀后还能按时间戳判断「旧数据」。
 */
object BatterySnapshotStore {

    private const val FILE = "hyperpods_widget_battery.json"
    private const val TAG = "HyperPods/Widget"

    /** 本进程上一次读成功的快照：文件读坏时退回它，别把"读不出来"当成"已断开"。 */
    @Volatile
    private var lastGood: Snapshot? = null

    data class Snapshot(
        val connected: Boolean,
        val left: Int,
        val right: Int,
        val caseBatt: Int,
        val name: String,
        val status: String,
        val updatedMs: Long,
        /** Listening mode (NoiseMode / -1 unknown): the mode tile renders from it. */
        val mode: Int = -1,
        /**
         * 系统蓝牙链路是否还连着（connect1）。只影响**文案**：`connected=false` 但本值为 true 时
         * 磁贴写「待命」而不是「未连接」—— 耳机没掉，只是控制通道没开。
         */
        val systemLinkUp: Boolean = false,
        /**
         * 设备是否支持自适应音频（型号能力）。磁贴/桌面磁贴的「下一个模式」要靠它跳过
         * 自适应那一格（Pro 一代只有 LISTENING_MODE，否则确认态永远不动）。
         * 默认 false：宁可不切到不支持的模式。
         */
        val supportsAdaptive: Boolean = false,
        /** AACP INFORMATION number; old snapshot files deliberately resolve to unknown. */
        val modelNumber: String = "",
        /** Address belonging to these readings; old snapshots cannot identify an opening target. */
        val deviceAddress: String = "",
        /** A file from an earlier phone boot cannot describe this boot’s live connection. */
        val bootCount: Int = -1,
        /** Same-boot age, unaffected by changes to the displayed system date. */
        val elapsedMs: Long? = null
    )

    @JvmOverloads
    fun write(
        context: Context,
        connected: Boolean,
        left: Int,
        right: Int,
        caseBatt: Int,
        name: String,
        status: String,
        mode: Int = -1,
        systemLinkUp: Boolean = false,
        supportsAdaptive: Boolean = false,
        updatedMs: Long = WidgetPresentation.clock.millis(),
        modelNumber: String = "",
        deviceAddress: String = ""
    ) {
        val elapsed = if (updatedMs > 0L)
            SystemClock.elapsedRealtime() - (WidgetPresentation.clock.millis() - updatedMs) else null
        val json = JSONObject()
            .put("connected", connected)
            .put("left", left)
            .put("right", right)
            .put("case", caseBatt)
            .put("name", name)
            .put("status", status)
            .put("mode", mode)
            .put("system_link_up", systemLinkUp)
            .put("supports_adaptive", supportsAdaptive)
            .put("updated_ms", updatedMs)
            .put("model_number", modelNumber)
            .put("device_address", deviceAddress)
            .put("boot_count", currentBoot(context))
            .put("elapsed_ms", elapsed ?: JSONObject.NULL)
            .toString()
        val dir = context.applicationContext.filesDir
        val target = File(dir, FILE)
        val tmp = File(dir, "$FILE.tmp")
        // **永远 tmp + rename**：原来的"rename 失败就就地写回去"会留下半截文件，
        // 而读侧一撞 JSONException 就整体退化成"未连接"——小部件于是把"读不出来"画成"已断开"。
        // 写失败只是这一帧没更新（下次状态变化会再写），绝不留坏文件。
        try {
            tmp.writeText(json)
            // Explicit atomic replacement also works on hosts where File.renameTo cannot replace
            // an existing file. Never fall back to an in-place write of the visible snapshot.
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (t: Throwable) {
            Log.w(TAG, "snapshot write failed: ${t.message}")
            runCatching { tmp.delete() }
        }
    }

    /** A new service has no readings yet; never renew the previous process's timestamp. */
    fun invalidate(context: Context) {
        write(context, false, -1, -1, -1, "", "", updatedMs = 0L)
    }

    private fun currentBoot(context: Context): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun read(context: Context): Snapshot {
        val empty = Snapshot(
            connected = false,
            left = -1,
            right = -1,
            caseBatt = -1,
            name = "",
            status = "",
            updatedMs = 0L
        )
        val boot = currentBoot(context)
        return try {
            val f = File(context.applicationContext.filesDir, FILE)
            if (!f.isFile) return empty
            val o = JSONObject(f.readText())
            Snapshot(
                connected = o.optBoolean("connected", false),
                left = o.optInt("left", -1),
                right = o.optInt("right", -1),
                caseBatt = o.optInt("case", -1),
                name = o.optString("name", ""),
                status = o.optString("status", ""),
                updatedMs = o.optLong("updated_ms", 0L),
                mode = o.optInt("mode", -1),
                systemLinkUp = o.optBoolean("system_link_up", false),
                supportsAdaptive = o.optBoolean("supports_adaptive", false),
                modelNumber = o.optString("model_number", ""),
                deviceAddress = o.optString("device_address", ""),
                bootCount = o.optInt("boot_count", -1),
                elapsedMs = if (o.isNull("elapsed_ms")) null else o.optLong("elapsed_ms", -1L)
            ).takeIf { boot >= 0 && it.bootCount == boot && o.has("elapsed_ms") }?.also { lastGood = it } ?: empty
        } catch (t: Throwable) {
            // 读失败**不等于**断开：回退到本进程上一次读成功的快照，别把磁贴清成"未连接"。
            Log.w(TAG, "snapshot unreadable: ${t.message}")
            lastGood?.takeIf { boot >= 0 && it.bootCount == boot } ?: empty
        }
    }
}
