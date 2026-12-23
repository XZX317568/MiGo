package me.hyperpods.bridge.service

import android.content.Context
import android.content.Intent
import android.os.Process
import android.util.Log
import me.hyperpods.bridge.protocol.WidgetHosts
import me.hyperpods.bridge.protocol.WidgetLayoutContract
import me.hyperpods.bridge.protocol.WidgetPatchSpec
import java.io.File

/**
 * 一键给主屏和负一屏官方「电池」小组件打补丁（左耳 / 右耳 / 充电盒 + 按耳闪电）。
 *
 * 为什么需要 root：补丁要写进两个宿主的私有目录。
 * 为什么**不**推预制的包：桌面/主题更新会换掉那份 MAML，写死版本的包和新版对不上。
 * 这里读**当前**那份包、现场改 manifest、原样保留其它条目；锚点对不上就整体放弃。
 *
 * **为什么一条 shell 语法都不用**（2026-10-22 真机踩到）：在 App 进程里 `su -c "<带引号的命令>"`
 * 的引号**不会被解释**，`find '/data/…' -name 'widget_*'` 会原样把带引号的字符串当路径 →
 * `find: '/data/…': No such file or directory`，而且这行还走 stderr（被合并后又被过滤掉），
 * 于是表现为「候选包 0 个 / 已补0 跳过0 失败0」这种静默失效。
 * 现在全部改成「把命令按参数分开直接 exec」：`su cat <path>` 读、`su cp <tmp> <path>` 写、
 * `su find <root> -type f` 找；不依赖引号、通配、管道、重定向。
 */
internal object OfficialWidgetPatcher {

    private const val TAG = "HyperPods/WidgetPatch"

    data class Inspection(val current: Int = 0, val repairable: Int = 0,
                          val unsupported: Int = 0, val unreadable: Int = 0,
                          val hosts: Map<WidgetHosts.Host, Inspection> = emptyMap(),
                          val reason: Reason? = null) {
        fun summary(english: Boolean = false): String? = hosts.takeIf { it.isNotEmpty() }?.entries?.joinToString("\n") { (host, item) ->
            val status = when {
                item.reason != null -> item.reason.text(english)
                item.unreadable > 0 -> if (english) "Could not verify" else "未能核对"
                item.repairable > 0 -> if (english) "Update available" else "需要修复"
                item.unsupported > 0 -> if (english) "Unsupported widgets found" else "含不支持的组件"
                item.current > 0 -> if (english) "Up to date" else "已是当前版本"
                else -> if (english) "No battery widget found" else "未找到电池组件"
            }
            "${host.label(english)}：$status"
        }
    }

    /** Read-only root inspection; the engine never stops hosts or writes during inspect. */
    @Synchronized
    fun inspect(context: Context): Inspection {
        if (!isHostUser()) return Inspection(unsupported = WidgetHosts.ALL.size,
            hosts = WidgetHosts.ALL.associateWith {
                Inspection(unsupported = 1, reason = Reason.USER_UNSUPPORTED)
            }, reason = Reason.USER_UNSUPPORTED)
        val icons = loadIcons(context)
        detectSuPrefix()
        if (icons == null || suText("id -u").trim() != "0") {
            return Inspection(unreadable = WidgetHosts.ALL.size,
                hosts = WidgetHosts.ALL.associateWith { Inspection(unreadable = 1) })
        }
        return WidgetPatchEngine(rootIo(context), icons).inspect()
    }

    internal fun candidatePaths(listing: String): List<String> = WidgetPatchEngine.candidatePaths(listing)

    /** A result keeps its meaning until the visible page chooses its language. */
    enum class Reason(private val chinese: String, private val english: String) {
        DIRECTORY_MISSING("未找到组件目录", "Widget folder not found"),
        DIRECTORY_UNREADABLE("无法读取组件目录", "Could not read the widget folder"),
        RESTORE_FAILED("原文件恢复失败，请查看日志与备份", "Could not restore the original files; check the logs and backup"),
        HOST_REOPEN_FAILED("宿主重载失败，请重新打开该屏幕", "Could not restart the host; reopen its screen"),
        RELOAD_RECOVERED("宿主重载失败，已恢复原文件并重新启动", "Host reload failed; original files restored and host restarted"),
        REPAIR_FAILED("修复未完成", "Repair did not complete"),
        WIDGET_MISSING("未找到官方电池组件", "No official battery widget found"),
        UNSUPPORTED("部分组件尺寸或版本不支持", "Some widget sizes or versions are unsupported"),
        PAUSED("系统增强已暂停，请先恢复", "System enhancements are paused; resume them first"),
        NOT_ACTIVATED("请先开通增强", "Activate enhancements first"),
        ARTWORK_MISSING("APK 里图标资源不全", "Required icon resources are missing from the app"),
        ROOT_UNAVAILABLE("没有 root 权限", "Root access is unavailable"),
        USER_UNSUPPORTED("请在手机主用户中检查或修复官方组件",
            "Check or repair official widgets from the phone’s primary user");

        fun text(english: Boolean) = if (english) this.english else chinese
    }

    data class Result(
        val patched: Int,
        /** 已经打过补丁、但这版图标比包里的新，只换了图标（用户看到的效果和"补丁"一样）。 */
        val refreshed: Int = 0,
        val skipped: Int = 0,
        val failed: Int = 0,
        /**
         * 找到了「电池」小组件、但锚点对不上（尺寸/版本不支持）的个数。
         *
         * 与 [skipped] 分开：skipped 是「已经是最新，不用动」，本字段是「想动但动不了」。
         * 混成一档时「已补0 / 跳过1 / 失败0」没有任何原因，用户以为成功了 —— 又一次静默失效。
         */
        val unsupported: Int = 0,
        /** 一个都没做成时必须说清原因：不然用户只看到「已补0 / 跳过0 / 失败0」，等于又一次静默失效。 */
        val reason: Reason? = null,
        val hosts: Map<WidgetHosts.Host, Result> = emptyMap()
    ) {
        val ok: Boolean get() = failed == 0 && (patched + refreshed) > 0
        fun text(english: Boolean = false): String {
            if (hosts.isNotEmpty()) return hosts.entries.joinToString("\n") { (host, result) ->
                "${host.label(english)}${if (english) ": " else "："}${result.text(english)}"
            }
            if (english) {
                val head = if (refreshed > 0)
                    "Patched $patched / Icons updated $refreshed / Already current $skipped / Failed $failed"
                else "Patched $patched / Already current $skipped / Failed $failed"
                val summary = if (unsupported > 0) "$head / Unsupported $unsupported" else head
                return if (!ok && reason != null) "$summary (${reason.text(true)})" else summary
            }
            val head = if (refreshed > 0) {
                "已补$patched / 已换图标$refreshed / 跳过$skipped / 失败$failed"
            } else {
                "已补$patched / 跳过$skipped / 失败$failed"
            }
            val withUnsupported = if (unsupported > 0) head + " / 不支持$unsupported" else head
            return if (!ok && reason != null) withUnsupported + "（" + reason.text(false) + "）" else withUnsupported
        }
    }

    /** The fixed cache filename and per-package backups require serialized repair calls. */
    @Synchronized
    fun run(context: Context): Result {
        if (!isHostUser()) return Result(0, failed = WidgetHosts.ALL.size,
            reason = Reason.USER_UNSUPPORTED,
            hosts = WidgetHosts.ALL.associateWith { Result(0, failed = 1, reason = Reason.USER_UNSUPPORTED) })
        if (!EnhancementAccess.active(context)) return Result(0, reason = Reason.PAUSED)
        val icons = loadIcons(context)
        detectSuPrefix()
        val failure = when {
            icons == null -> Reason.ARTWORK_MISSING
            suText("id -u").trim() != "0" -> Reason.ROOT_UNAVAILABLE
            else -> null
        }
        if (failure != null) return Result(0, failed = WidgetHosts.ALL.size, reason = failure,
            hosts = WidgetHosts.ALL.associateWith { Result(0, failed = 1, reason = failure) })
        val result = WidgetPatchEngine(rootIo(context), icons!!).run()
        Log.i(TAG, result.text())
        if (result.patched + result.refreshed > 0) nudgeLayout(context)
        return result
    }

    private fun isHostUser() = Process.myUid() / 100_000 == WidgetHosts.USER_ID

    private fun rootIo(context: Context) = object : WidgetPatchEngine.Io {
        override fun exists(path: String) = suOk("test -e " + path)
        override fun list(root: String): String? = suBytes("find " + root + " -type f")?.toString(Charsets.UTF_8)
        override fun read(path: String) = suBytes("cat " + path)
        override fun copy(from: String, to: String) = suOk("cp " + from + " " + to)
        override fun write(path: String, bytes: ByteArray) = writeBytes(context, path, bytes)
        override fun stop(host: WidgetHosts.Host) = suOk("am force-stop --user ${WidgetHosts.USER_ID} " + host.packageName)
        override fun start(host: WidgetHosts.Host) = startHost(context, host)
    }

    private fun startHost(context: Context, host: WidgetHosts.Host): Boolean {
        if (host == WidgetHosts.HOME) return startHome(context)
        // Home rebinds its overlay after force-stop. Wait for that real binding first:
        // a redundant startservice during startup can be rejected even though recovery is underway.
        return WidgetAssistantReload.restore(
            readState = { suText("dumpsys activity services " + WidgetAssistantReload.COMPONENT) },
            startService = {
                val output = suText("am startservice --user ${WidgetHosts.USER_ID} -n " + WidgetAssistantReload.COMPONENT)
                val accepted = !output.contains("Error", ignoreCase = true) && !output.contains("Exception")
                if (!accepted) Log.w(TAG, "负一屏启动请求失败：" + output.take(300))
                accepted
            },
            pause = { Thread.sleep(300L) },
        )
    }

    /**
     * 桌面列表里可能有多个 MAML 副本：打过补丁的那份重新加载才生效。
     * 停桌面在写之前做（见 run()），这里只负责把它拉起来；拉起后由 [nudgeLayout] 催「槽位归属」重发。
     *
     * **必须走 root**：这条路径大多从后台触发（App 在后台点按钮 / 签名级广播），而 Android 10+
     * 会直接丢弃后台 Activity 启动（本项目真机实测 `Abort background activity starts from 10298`，
     * 见 FeatureUiInjector 的 lidpopup 记录）。`startActivity` 失败**不抛异常**，
     * `runCatching` 捕不到 —— 桌面刚被 force-stop 过，用户会面对黑屏。
     *
     * @return 桌面是否真的被拉起来了（调用方据此决定要不要提示用户手动按 Home）。
     */
    private fun startHome(context: Context): Boolean {
        if (suOk("am start --user ${WidgetHosts.USER_ID} -a android.intent.action.MAIN -c android.intent.category.HOME")) return true
        // root 起不来时退回普通 startActivity：前台触发（App 就在屏幕上）时这条是有效的。
        val ok = runCatching {
            context.startActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
        if (!ok) Log.w(TAG, "桌面没被拉起来（后台起 Activity 会被系统丢弃），用户需按 Home")
        return ok
    }

    /**
     * 催手机管家把「哪个槽里是谁」再发一遍。
     *
     * 补丁会重启桌面，MAML 重新加载的那一刻很容易漏掉上一次广播；而手机管家只在**查询时**补发，
     * 真机实测最长要等 25 秒 —— 这期间第 2 格画的是官方手柄图标。这里在拉起桌面后按几个时间点各催一次
     * （桌面重启 + MAML 加载的时机不确定，一次不够）。
     *
     * 收不到也无害：手机管家自己的 5 秒补发仍然在，最终会自愈。
     */
    private fun nudgeLayout(context: Context) {
        val app = context.applicationContext ?: context
        Thread {
            for (delayMs in longArrayOf(600L, 2_500L, 6_000L, 12_000L)) {
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                runCatching {
                    app.sendBroadcast(
                        Intent(WidgetLayoutContract.ACTION_REQUEST)
                            .setPackage(WidgetLayoutContract.REQUEST_TARGET)
                    )
                }
                // Restarted hosts also lost their last WIDGET_CHARGE variables (artId + validUntilSec).
                // Nudge our own service so standby readings republish WIDGET_CHARGE immediately.
                runCatching {
                    app.sendBroadcast(
                        Intent(AirPodsControlService.ACTION_REQUEST_STATE)
                            .setPackage(app.packageName)
                    )
                }
            }
        }.start()
    }

    /**
     * 读全部补丁图标。**任一个读不到就返回 null**（不是跳过那一个）。
     *
     * 少一份就是静默空图标（真机 2026-10-22 踩到两次）：桌面引擎按 `assets/<基名>_<type>.webp`
     * 找图，缺哪个槽的那一份，那个槽就画成空白；而 `iconsUpToDate` 只比手里这几条，
     * 还会把它判成「已是最新」。宁可整体失败并说清楚。
     */
    private fun loadIcons(context: Context): Map<String, ByteArray>? {
        val out = LinkedHashMap<String, ByteArray>()
        for ((asset, dest) in WidgetPatchSpec.ICONS) {
            val bytes = runCatching {
                if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) PublicWidgetLabels.render(asset)
                else context.assets.open(asset).use { it.readBytes() }
            }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                Log.w(TAG, "缺图标资源：" + asset)
                return null
            }
            out[dest] = bytes
        }
        return out
    }

    /**
     * `su` 的前缀：**必须带 `-M`（--mount-master）**。
     *
     * 真机证据（2026-10-22）：App 进程跑在自己的 mount namespace 里，看不到
     * `/data/user_de/0/com.miui.home`（桌面私有目录），而 `su` 默认继承调用方的 namespace ——
     * 于是「root 也报 No such file or directory」，同一个 uid 从 adb 侧（全局 namespace）跑同样命令却是好的。
     * `-M` 让 su 回到全局 namespace；没有 `-M` 的 su 自动退回不带该参数。
     *
     * 配套约定：命令字符串里**不出现引号 / 通配 / 管道 / 重定向**（全部传纯参数），
     * 这样无论上层怎么解析都不会出现「引号被当成路径的一部分」。
     */
    @Volatile
    private var suPrefix: List<String> = listOf("su", "-c")

    /**
     * 重新探测 `su -M`（--mount-master）是否可用。
     *
     * 以前这里是 `by lazy`：进程内只算一次。首次运行时用户往往还没在 su 弹窗点「允许」，
     * 探测失败就**永久**降级成 `su -c`，之后即便授权成功也永远在调用方的 mount namespace 里
     * 看不到 `/data/user_de/0/com.miui.home`，报的却是「找不到桌面 MAML 目录」—— 归因错误。
     * 现在每次 [run] 开头重探一次（代价是一条 `su -M -c id -u`，可忽略）。
     */
    private fun detectSuPrefix() {
        val probe = runCatching {
            val p = ProcessBuilder("su", "-M", "-c", "id -u").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            text.trim()
        }.getOrDefault("")
        suPrefix = if (probe == "0") listOf("su", "-M", "-c") else listOf("su", "-c")
        if (probe != "0") Log.w(TAG, "su -M 不可用（probe=" + probe.take(60) + "），退回 su -c")
    }

    /** 以 root 执行并把 stdout/stderr 合成文本（只用来看结果，不解析二进制）。 */
    private fun suText(command: String): String = runCatching {
        val p = ProcessBuilder(suPrefix + command).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        text
    }.getOrDefault("")

    /** 以 root 跑一条命令并只看退出码（用来判断文件在不在，避免把 stderr 当成内容）。 */
    private fun suOk(command: String): Boolean = runCatching {
        val p = ProcessBuilder(suPrefix + command).redirectErrorStream(true).start()
        p.inputStream.use { it.readBytes() }
        p.waitFor() == 0
    }.getOrDefault(false)

    /** 以 root 读出原始字节（`su -c "cat <path>"`，没有重定向参与，二进制安全）。 */
    private fun suBytes(command: String): ByteArray? = runCatching {
        val p = ProcessBuilder(suPrefix + command).start()
        val bytes = p.inputStream.use { it.readBytes() }
        val code = p.waitFor()
        if (code == 0) bytes else null
    }.getOrNull()

    /**
     * 写回原文件：先把字节落到 App 自己的 cache（普通写权限），再 `su cp` 覆盖原路径。
     * `cp` 是就地截断，inode / 属主 / SELinux 标签都保持原样 —— 桌面才能继续读。
     */
    private fun writeBytes(context: Context, path: String, data: ByteArray): Boolean = runCatching {
        val tmp = File(context.cacheDir, "widget_patch_tmp.zip")
        try {
            tmp.writeBytes(data)
            val p = ProcessBuilder(suPrefix + ("cp " + tmp.absolutePath + " " + path))
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            val code = p.waitFor()
            if (code != 0) Log.w(TAG, "cp 失败(" + code + ")：" + out.take(200))
            code == 0
        } finally {
            tmp.delete()
        }
    }.getOrDefault(false)
}
