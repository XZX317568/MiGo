package me.hyperpods.bridge.service

import me.hyperpods.bridge.service.OfficialWidgetPatcher.Reason
import me.hyperpods.bridge.protocol.WidgetHosts
import me.hyperpods.bridge.protocol.WidgetPatchSpec
import me.hyperpods.bridge.protocol.WidgetPatchZip
import java.util.zip.ZipInputStream

/** The same patch transaction runs against each host, with an independently recoverable original. */
internal class WidgetPatchEngine(private val io: Io, private val icons: Map<String, ByteArray>) {
    interface Io {
        fun exists(path: String): Boolean
        fun list(root: String): String?
        fun read(path: String): ByteArray?
        fun copy(from: String, to: String): Boolean
        fun write(path: String, bytes: ByteArray): Boolean
        fun stop(host: WidgetHosts.Host): Boolean
        fun start(host: WidgetHosts.Host): Boolean
    }

    fun inspect(): OfficialWidgetPatcher.Inspection {
        val hosts = WidgetHosts.ALL.associateWith { host ->
            var current = 0
            var repairable = 0
            var unsupported = 0
            var unreadable = 0
            if (io.exists(host.resourceRoot)) {
                val listing = io.list(host.resourceRoot)
                if (listing == null) unreadable++ else for (path in candidatePaths(listing, host)) {
                    val raw = io.read(path)
                    val text = raw?.let(::manifest)
                    if (raw == null || text == null) { unreadable++; continue }
                    if (!WidgetPatchSpec.isBatteryWidget(text)) continue
                    if (WidgetPatchSpec.chargeLayoutCurrent(text) && WidgetPatchZip.iconsUpToDate(raw, icons)) {
                        current++
                    } else if (target(path, raw, text) != null) repairable++ else unsupported++
                }
            }
            OfficialWidgetPatcher.Inspection(current, repairable, unsupported, unreadable)
        }
        return OfficialWidgetPatcher.Inspection(hosts.values.sumOf { it.current }, hosts.values.sumOf { it.repairable },
            hosts.values.sumOf { it.unsupported }, hosts.values.sumOf { it.unreadable }, hosts)
    }

    fun run(): OfficialWidgetPatcher.Result {
        val hosts = WidgetHosts.ALL.associateWith { runHost(it) }
        return OfficialWidgetPatcher.Result(hosts.values.sumOf { it.patched }, hosts.values.sumOf { it.refreshed },
            hosts.values.sumOf { it.skipped }, hosts.values.sumOf { it.failed }, hosts.values.sumOf { it.unsupported }, hosts = hosts)
    }

    private fun runHost(host: WidgetHosts.Host): OfficialWidgetPatcher.Result {
        if (!io.exists(host.resourceRoot)) return OfficialWidgetPatcher.Result(0, reason = Reason.DIRECTORY_MISSING)
        val listing = io.list(host.resourceRoot)
            ?: return OfficialWidgetPatcher.Result(0, failed = 1, reason = Reason.DIRECTORY_UNREADABLE)
        var patched = 0
        var refreshed = 0
        var skipped = 0
        var failed = 0
        var unsupported = 0
        var stopped = false
        var restored = true
        var reloadFailed = false
        var recoveryFailed = false
        val updated = linkedMapOf<String, ByteArray>()
        try {
            for (path in candidatePaths(listing, host)) {
                val raw = io.read(path)
                val text = raw?.let(::manifest)
                if (raw == null || text == null) { failed++; continue }
                if (!WidgetPatchSpec.isBatteryWidget(text)) continue
                val current = WidgetPatchSpec.chargeLayoutCurrent(text)
                if (current && WidgetPatchZip.iconsUpToDate(raw, icons)) { skipped++; continue }
                val newZip = target(path, raw, text)
                if (newZip == null) { unsupported++; continue }
                if (!stopped) {
                    if (!io.stop(host)) { failed++; continue }
                    stopped = true
                }
                // Keep the clean baseline aligned with the current official package. A ROM/theme
                // update replaces a previously patched package with a new State.NONE package;
                // retaining the old .bak_hyperpods would make the next artwork/layout upgrade
                // silently rebuild from stale system content.
                val official = "$path.bak_hyperpods"
                if (WidgetPatchSpec.state(text) == WidgetPatchSpec.State.NONE) {
                    if (!backup(path, official, raw)) { failed++; continue }
                }
                val previous = "$path.bak_hp_prev"
                if (!backup(path, previous, raw)) { failed++; continue }
                val written = runCatching { io.write(path, newZip) && io.read(path)?.contentEquals(newZip) == true }
                    .getOrDefault(false)
                if (!written) {
                    failed++
                    val recovered = runCatching { io.copy(previous, path) && io.read(path)?.contentEquals(raw) == true }
                        .getOrDefault(false)
                    if (!recovered) recoveryFailed = true
                    continue
                }
                updated[path] = raw
                if (current) refreshed++ else patched++
            }
        } catch (_: Exception) {
            failed++
        } finally {
            // Restore every stopped host, including when all writes failed.
            if (stopped) restored = runCatching { io.start(host) }.getOrDefault(false)
            if (!restored) {
                reloadFailed = true
                failed++
                // A reload is part of the transaction: restore this host's pre-write files.
                for ((path, original) in updated) {
                    val recovered = runCatching {
                        io.copy("$path.bak_hp_prev", path) && io.read(path)?.contentEquals(original) == true
                    }.getOrDefault(false)
                    if (!recovered) recoveryFailed = true
                }
                patched = 0
                refreshed = 0
                restored = runCatching { io.start(host) }.getOrDefault(false)
            }
        }
        val reason = when {
            recoveryFailed -> Reason.RESTORE_FAILED
            !restored -> Reason.HOST_REOPEN_FAILED
            reloadFailed -> Reason.RELOAD_RECOVERED
            failed > 0 -> Reason.REPAIR_FAILED
            patched + refreshed + skipped + unsupported == 0 -> Reason.WIDGET_MISSING
            unsupported > 0 -> Reason.UNSUPPORTED
            else -> null
        }
        return OfficialWidgetPatcher.Result(patched, refreshed, skipped, failed, unsupported, reason)
    }

    private fun backup(path: String, backup: String, expected: ByteArray): Boolean =
        io.copy(path, backup) && io.read(backup)?.contentEquals(expected) == true

    private fun target(path: String, raw: ByteArray, text: String): ByteArray? {
        if (WidgetPatchSpec.chargeLayoutCurrent(text)) return WidgetPatchZip.rebuild(raw, text, icons)
        // Stale V1/V2 must rebuild from a clean official backup, never add a second binder.
        val base = if (WidgetPatchSpec.state(text) == WidgetPatchSpec.State.NONE) raw else {
            io.read("$path.bak_hyperpods")?.takeIf {
                manifest(it)?.let { xml -> WidgetPatchSpec.state(xml) == WidgetPatchSpec.State.NONE } == true
            } ?: return null
        }
        val xml = manifest(base)?.let(WidgetPatchSpec::patchManifest) ?: return null
        return WidgetPatchZip.rebuild(base, xml, icons)
    }

    companion object {
        fun candidatePaths(listing: String, host: WidgetHosts.Host? = null): List<String> =
            listing.lineSequence().map { it.trim() }.filter { path ->
                val name = path.substringAfterLast('/')
                (host?.let { listOf(it) } ?: WidgetHosts.ALL).any { path.startsWith(it.resourceRoot + "/") } &&
                    !path.contains("/../") && !path.contains("/./") &&
                    Regex("[A-Za-z0-9_./+-]+").matches(path) && name.startsWith("widget_") && !name.contains('.')
            }.distinct().toList()

        private fun manifest(zip: ByteArray): String? = runCatching {
            ZipInputStream(zip.inputStream()).use { input ->
                var entry = input.nextEntry
                while (entry != null) {
                    if (entry.name == "manifest.xml") return@use input.readBytes().toString(Charsets.UTF_8)
                    input.closeEntry()
                    entry = input.nextEntry
                }
                null
            }
        }.getOrNull()
    }
}
