package me.hyperpods.bridge.service

import me.hyperpods.bridge.protocol.WidgetHosts
import me.hyperpods.bridge.protocol.WidgetPatchSpec
import me.hyperpods.bridge.protocol.WidgetPatchZip
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class WidgetPatchEngineTest {
    private val icons = WidgetPatchSpec.ICONS.associate { (asset, dest) -> dest to asset.toByteArray() }
    private val xml = javaClass.getResourceAsStream("/widget/wb_40154.xml")!!.bufferedReader().use { it.readText() }
    private fun zip(text: String = xml, phone: ByteArray = byteArrayOf(7, 8)): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out ->
            for ((name, value) in mapOf("manifest.xml" to text.toByteArray(), "assets/phone.webp" to phone)) {
                out.putNextEntry(ZipEntry(name)); out.write(value); out.closeEntry()
            }
        }
    }.toByteArray()
    private fun manifest(bytes: ByteArray): String = ZipInputStream(bytes.inputStream()).use { input ->
        while (input.nextEntry.name != "manifest.xml") input.closeEntry()
        input.readBytes().toString(Charsets.UTF_8)
    }
    private fun path(host: WidgetHosts.Host) = "${host.resourceRoot}/uuid/40154/uuid/widget_2x2"
    private inner class FakeIo : WidgetPatchEngine.Io {
        val files = WidgetHosts.ALL.associate { path(it) to zip() }.toMutableMap()
        val events = mutableListOf<String>()
        var badWrite: String? = null
        var corruptReadback = false
        var throwWrite = false
        var failBackup = false
        var failOfficialBackup = false
        var failStop: WidgetHosts.Host? = null
        var failStart: WidgetHosts.Host? = null
        var failFirstStart: WidgetHosts.Host? = null
        var failRestore = false
        override fun exists(path: String) = files.containsKey(path) || files.keys.any { it.startsWith("$path/") }
        override fun list(root: String) = files.keys.filter { it.startsWith("$root/") }.joinToString("\n")
        override fun read(path: String): ByteArray? { events += "read:$path"; return files[path] }
        override fun copy(from: String, to: String): Boolean {
            events += "copy:$from:$to"
            if (failBackup && to.endsWith("bak_hp_prev")) return false
            if (failOfficialBackup && to.endsWith("bak_hyperpods")) return false
            if (failRestore && from.endsWith("bak_hp_prev")) return false
            files[to] = files[from]?.clone() ?: return false
            return true
        }
        override fun write(path: String, bytes: ByteArray): Boolean {
            events += "write:$path"
            if (path == badWrite) {
                files[path] = byteArrayOf(0)
                if (throwWrite) throw IllegalStateException("write interrupted")
                return corruptReadback
            }
            files[path] = bytes
            return true
        }
        override fun stop(host: WidgetHosts.Host): Boolean { events += "stop:${host.packageName}"; return host != failStop }
        override fun start(host: WidgetHosts.Host): Boolean {
            events += "start:${host.packageName}"
            if (host == failFirstStart) { failFirstStart = null; return false }
            return host != failStart
        }
    }

    @Test fun bothHostsAreInspectedWithoutAnyMutation() {
        val io = FakeIo()
        val result = WidgetPatchEngine(io, icons).inspect()
        assertEquals(2, result.repairable)
        assertEquals(WidgetHosts.ALL.toSet(), result.hosts.keys)
        assertTrue(io.events.all { it.startsWith("read:") })
        assertTrue(result.summary()!!.contains("负一屏：需要修复"))
    }

    @Test fun eachHostIsStoppedBackedUpVerifiedAndRestartedAndRepeatIsANoop() {
        val io = FakeIo()
        val original = io.files.toMap()
        val engine = WidgetPatchEngine(io, icons)
        assertEquals(2, engine.run().patched)
        for (host in WidgetHosts.ALL) {
            val path = path(host)
            assertArrayEquals(original[path], io.files["$path.bak_hyperpods"])
            val stop = io.events.indexOf("stop:${host.packageName}")
            val backup = io.events.indexOf("copy:$path:$path.bak_hp_prev")
            val write = io.events.indexOf("write:$path")
            val read = io.events.lastIndexOf("read:$path")
            val start = io.events.indexOf("start:${host.packageName}")
            assertTrue(stop < backup && backup < write && write < read && read < start)
            assertTrue(WidgetPatchSpec.chargeLayoutCurrent(manifest(io.files.getValue(path))))
            assertTrue(WidgetPatchZip.iconsUpToDate(io.files.getValue(path), icons))
        }
        io.events.clear()
        assertEquals(2, engine.run().skipped)
        assertFalse(io.events.any { it.startsWith("write:") || it.startsWith("stop:") })
    }

    @Test fun currentHomeStaysByteIdenticalWhileAppVaultIsRepaired() {
        val io = FakeIo()
        val home = path(WidgetHosts.HOME)
        io.files[home] = WidgetPatchZip.rebuild(zip(), WidgetPatchSpec.patchManifest(xml)!!, icons)
        val previous = io.files.getValue(home).clone()
        val result = WidgetPatchEngine(io, icons).run()
        assertEquals(1, result.skipped); assertEquals(1, result.patched)
        assertArrayEquals(previous, io.files[home])
        assertFalse(io.events.contains("stop:${WidgetHosts.HOME.packageName}"))
    }

    @Test fun missingAppVaultDoesNotBlockHomeOrClaimAppVaultWasRepaired() {
        val io = FakeIo().apply { files.remove(path(WidgetHosts.ASSISTANT)) }
        val result = WidgetPatchEngine(io, icons).run()
        assertEquals(1, result.patched)
        assertEquals(0, result.hosts.getValue(WidgetHosts.ASSISTANT).patched)
        assertTrue(result.text().contains("未找到组件目录"))
    }

    @Test fun failedPartialWriteAndWrongReadbackAndExceptionAllRestoreExactPreviousBytes() {
        for (mode in 0..2) {
            val io = FakeIo().apply { badWrite = path(WidgetHosts.ASSISTANT); corruptReadback = mode == 1; throwWrite = mode == 2 }
            val original = io.files.getValue(path(WidgetHosts.ASSISTANT)).clone()
            val result = WidgetPatchEngine(io, icons).run()
            assertEquals(1, result.patched); assertEquals(1, result.failed)
            assertEquals(0, result.hosts.getValue(WidgetHosts.HOME).failed)
            assertArrayEquals(original, io.files[path(WidgetHosts.ASSISTANT)])
            assertEquals("start:${WidgetHosts.ASSISTANT.packageName}", io.events.last())
        }
    }

    @Test fun failedBackupOrStopNeverWritesAndEveryStoppedHostIsRestored() {
        for (backup in listOf(true, false)) {
            val io = FakeIo().apply { failBackup = backup; if (!backup) failStop = WidgetHosts.ASSISTANT }
            val result = WidgetPatchEngine(io, icons).run()
            assertTrue(result.failed > 0)
            assertFalse(io.events.contains("write:${path(WidgetHosts.ASSISTANT)}"))
            assertEquals(backup, io.events.contains("start:${WidgetHosts.ASSISTANT.packageName}"))
        }
    }

    @Test fun restartAndRollbackFailuresAreReportedPerHost() {
        val io = FakeIo().apply { failStart = WidgetHosts.ASSISTANT }
        val original = io.files.getValue(path(WidgetHosts.ASSISTANT)).clone()
        val result = WidgetPatchEngine(io, icons).run()
        assertFalse(result.ok)
        assertEquals(1, result.patched)
        assertArrayEquals(original, io.files[path(WidgetHosts.ASSISTANT)])
        assertEquals(0, result.hosts.getValue(WidgetHosts.HOME).failed)
        assertTrue(result.text().contains("宿主重载失败"))
        val broken = FakeIo().apply { badWrite = path(WidgetHosts.ASSISTANT); failRestore = true }
        assertTrue(WidgetPatchEngine(broken, icons).run().text().contains("原文件恢复失败"))
    }

    @Test fun failedReloadRestoresOnlyAffectedHostThenRestartsOriginal() {
        val io = FakeIo().apply { failFirstStart = WidgetHosts.ASSISTANT }
        val original = io.files.getValue(path(WidgetHosts.ASSISTANT)).clone()
        val result = WidgetPatchEngine(io, icons).run()
        assertEquals(1, result.patched)
        assertEquals(1, result.failed)
        assertArrayEquals(original, io.files[path(WidgetHosts.ASSISTANT)])
        assertTrue(WidgetPatchSpec.chargeLayoutCurrent(manifest(io.files.getValue(path(WidgetHosts.HOME)))))
        assertTrue(result.text().contains("已恢复原文件并重新启动"))
        assertEquals(2, io.events.count { it == "start:${WidgetHosts.ASSISTANT.packageName}" })
    }

    @Test fun staleV2RebuildsFromOfficialBackupWithoutStackingBinders() {
        val current = WidgetPatchSpec.patchManifest(xml)!!
        val oldIcon = "ifelse(#hpDeviceKind[0]==1,@hpBudBaseL,ifelse(#hpDeviceKind[0]==2,@hpBudBaseR,ifelse(#hpDeviceKind[0]==3,@hpCaseBase,@deviceIcon_multi)))"
        val unguarded = current.replace(WidgetPatchSpec.iconForCell(0), oldIcon)
        for (stale in listOf(
            current.replace(WidgetPatchSpec.BATTERY_REVISION, "oldBatteryTruth"),
            unguarded.replace(WidgetPatchSpec.ART_REVISION, "hpOutlineArt1"),
            current.replace(WidgetPatchSpec.ART_REVISION, "hpOutlineArt2"),
            unguarded
        )) {
            val io = FakeIo()
            for (host in WidgetHosts.ALL) {
                val path = path(host)
                io.files["$path.bak_hyperpods"] = zip()
                io.files[path] = zip(stale)
            }
            val engine = WidgetPatchEngine(io, icons)
            assertEquals(2, engine.inspect().repairable)
            assertEquals(2, engine.run().patched)
            for (host in WidgetHosts.ALL) {
                val text = manifest(io.files.getValue(path(host)))
                assertTrue(WidgetPatchSpec.chargeLayoutCurrent(text))
                for (slot in 0..3) assertTrue(text.contains(WidgetPatchSpec.iconForCell(slot)))
                assertEquals(1, "me.hyperpods.bridge.action.WIDGET_LAYOUT\"".toRegex().findAll(text).count())
                assertEquals(1, "me.hyperpods.bridge.action.WIDGET_CHARGE\"".toRegex().findAll(text).count())
            }
        }
    }

    @Test fun staleArtworkWithoutCleanBackupNeverStopsOrRewritesHosts() {
        val io = FakeIo()
        val stale = WidgetPatchSpec.patchManifest(xml)!!.replace(WidgetPatchSpec.ART_REVISION, "hpOutlineArt1")
        for (host in WidgetHosts.ALL) io.files[path(host)] = zip(stale)
        val before = io.files.toMap()
        val engine = WidgetPatchEngine(io, icons)
        assertEquals(2, engine.inspect().unsupported)
        val result = engine.run()
        assertEquals(2, result.unsupported)
        assertEquals(0, result.patched)
        assertEquals(0, result.refreshed)
        assertTrue(io.events.all { it.startsWith("read:") })
        for ((path, bytes) in before) assertArrayEquals(bytes, io.files[path])
    }

    @Test fun systemWidgetUpdateSurvivesTheNextArtworkUpgrade() {
        val io = FakeIo()
        val engine = WidgetPatchEngine(io, icons)
        assertEquals(2, engine.run().patched)
        val updatedXml = xml + "\n<!-- New system widget version: keep its content -->\n"
        val updated = zip(updatedXml, byteArrayOf(19, 23, 41))
        for (host in WidgetHosts.ALL) io.files[path(host)] = updated.clone()
        assertEquals(2, engine.run().patched)
        // Changing between private/public artwork is a supported rebuild from the clean baseline.
        for (host in WidgetHosts.ALL) {
            val path = path(host)
            val installed = io.files.getValue(path)
            val previousArt = if (me.hyperpods.bridge.BuildConfig.PUBLIC_ARTWORK) "hpOutlineArt3" else "hpTextArt2"
            io.files[path] = WidgetPatchZip.rebuild(installed,
                manifest(installed).replace(WidgetPatchSpec.ART_REVISION, previousArt), icons)
        }
        assertEquals(2, engine.run().patched)
        for (host in WidgetHosts.ALL) {
            val bytes = io.files.getValue(path(host))
            assertTrue("An artwork upgrade must keep the current system widget content",
                manifest(bytes).contains("New system widget version: keep its content"))
            val phone = ZipInputStream(bytes.inputStream()).use { input ->
                while (input.nextEntry.name != "assets/phone.webp") input.closeEntry()
                input.readBytes()
            }
            assertArrayEquals(byteArrayOf(19, 23, 41), phone)
            assertArrayEquals(updated, io.files["${path(host)}.bak_hyperpods"])
        }
    }

    @Test fun failedSystemUpdateBaselineBackupLeavesTheNewOfficialPackageIntact() {
        val io = FakeIo()
        val engine = WidgetPatchEngine(io, icons)
        assertEquals(2, engine.run().patched)
        val updated = zip(xml + "\n<!-- System update -->\n", byteArrayOf(19, 23, 41))
        for (host in WidgetHosts.ALL) io.files[path(host)] = updated.clone()
        io.events.clear()
        io.failOfficialBackup = true
        val result = engine.run()
        assertEquals("A previous baseline cannot substitute for the current official package", 2, result.failed)
        assertEquals(0, result.patched)
        assertFalse(io.events.any { it.startsWith("write:") })
        for (host in WidgetHosts.ALL) {
            assertArrayEquals(updated, io.files[path(host)])
            assertTrue(io.events.contains("start:${host.packageName}"))
        }
    }

    @Test fun onlyKnownHostRootsAndSafePackagePathsAreAccepted() {
        for (host in WidgetHosts.ALL) {
            val path = path(host)
            val invalid = listOf("$path.bak_hyperpods", "$path.preview", "$path;id", "$path\$(id)",
                "${host.resourceRoot}/../widget_bad", "${host.resourceRoot}Other/widget_bad")
            assertEquals(listOf(path), WidgetPatchEngine.candidatePaths((invalid + path).joinToString("\n")))
        }
    }
}
