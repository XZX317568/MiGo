package me.hyperpods.bridge.protocol

import java.util.concurrent.TimeUnit

/** Bound both process lifetime and output reads, including a child holding stdout open. */
internal object BoundedCommand {
    fun read(command: List<String>, timeoutMs: Long): String? {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = java.io.ByteArrayOutputStream()
        val reader = Thread({
            runCatching {
                process.inputStream.use { input ->
                    val buf = ByteArray(256)
                    while (output.size() < 4096) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                    }
                }
            }
        }, "HyperPods-command-output").apply { isDaemon = true; start() }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) return null
            reader.join(TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1))
            if (reader.isAlive || process.exitValue() != 0) return null
            return output.toString("UTF-8").trim()
        } finally {
            process.destroy()
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }
            reader.interrupt()
        }
    }
}
