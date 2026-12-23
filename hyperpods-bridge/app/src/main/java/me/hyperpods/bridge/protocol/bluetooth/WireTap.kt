package me.hyperpods.bridge.protocol.bluetooth

import android.content.Context
import me.hyperpods.bridge.BuildConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug-only AACP wire record. Writes every sent/received frame to
 * files/aacp-wire.log (app-private) and accepts one-line probe packets from
 * files/probe.cmd so a debug build can be exercised over adb without a UI.
 *
 * Identity, routing and key payloads are reduced to opcode/length in both directions.
 */
internal object WireTap {
    private const val MAX_BYTES = 256 * 1024L
    private val started = AtomicBoolean(false)

    @Volatile private var appContext: Context? = null

    /** AACPManager registers the only legal way to put bytes on the wire. */
    @Volatile var sender: ((ByteArray) -> Boolean)? = null

    /** Raw frame sender: the probe can exercise the handshake, which bypasses the 04 00 04 00 prefix. */
    @Volatile var rawSender: ((ByteArray) -> Boolean)? = null

    fun install(context: Context) {
        // 抓包本身留在 debug（record/trace）；文件探针会让任何能写应用私有目录的人
        // 往耳机发任意帧，所以只在 -Pwiretap=true 的调试构建里启动。
        if (!BuildConfig.DEBUG || !BuildConfig.WIRETAP) return
        appContext = context.applicationContext
        if (!started.compareAndSet(false, true)) return
        Thread({
            var lastCommand = ""
            while (true) {
                try {
                    Thread.sleep(600)
                    val files = appContext?.filesDir ?: continue
                    val cmd = File(files, "probe.cmd")
                    if (!cmd.isFile) continue
                    val text = cmd.readText().trim()
                    if (text.isEmpty() || text == lastCommand) continue
                    lastCommand = text
                    val body = text.removePrefix("raw:").removePrefix("RAW:")
                    val bytes = parseHex(body)
                    val raw = text.startsWith("raw:", true)
                    val ok = if (bytes == null) false
                    else (if (raw) rawSender?.invoke(bytes) else sender?.invoke(bytes)) ?: false
                    val diagnostic = bytes?.let { me.hyperpods.bridge.protocol.PacketPrivacy.diagnostic(
                        if (raw) it else byteArrayOf(4, 0, 4, 0) + it) } ?: "invalid packet"
                    File(files, "probe.out").writeText((if (ok) "ok " else "fail ") + diagnostic)
                    trace("probe", "$diagnostic -> $ok")
                } catch (_: InterruptedException) {
                    return@Thread
                } catch (_: Throwable) {
                    // diagnostics must never take the service down
                }
            }
        }, "HyperPods-WireProbe").apply { isDaemon = true }.start()
    }

    fun send(bytes: ByteArray) = record("send", bytes)

    fun recv(bytes: ByteArray) = record("recv", bytes)

    fun trace(stage: String, detail: String) {
        if (!BuildConfig.DEBUG) return
        append("$stage $detail")
    }

    private fun record(direction: String, bytes: ByteArray) {
        if (!BuildConfig.DEBUG || appContext == null) return
        val body = me.hyperpods.bridge.protocol.PacketPrivacy.diagnostic(bytes)
        append("$direction $body")
    }

    @Synchronized
    private fun append(line: String) {
        try {
            val files = appContext?.filesDir ?: return
            val log = File(files, "aacp-wire.log")
            if (log.length() > MAX_BYTES) log.writeText("")
            log.appendText(System.currentTimeMillis().toString() + " " + line + "\n")
        } catch (_: Throwable) {
            // diagnostics are best effort
        }
    }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 3)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            if (v < 0x10) sb.append('0')
            sb.append(Integer.toHexString(v)).append(' ')
        }
        return sb.toString().trim()
    }

    private fun parseHex(text: String): ByteArray? {
        val clean = text.replace(" ", "").replace(",", "")
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return try {
            ByteArray(clean.length / 2) { i ->
                Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16).toByte()
            }
        } catch (_: NumberFormatException) {
            null
        }
    }
}

