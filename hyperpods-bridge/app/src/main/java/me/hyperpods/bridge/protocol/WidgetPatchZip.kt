package me.hyperpods.bridge.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 用改好的 manifest + 图标重建 MAML 的 zip：其它条目原样保留（顺序、STORED/DEFLATED 都不动）。
 *
 * **幂等**：包里已经有的图标条目会**原地换内容**，而不是在末尾再追加一份 ——
 * 否则重复打补丁会留下两个同名条目，桌面引擎读第一个，旧图标（例如深色模式下偏暗的那版）
 * 会一直生效，看起来像"补丁没生效"。
 */
object WidgetPatchZip {

    fun rebuild(originalZip: ByteArray, manifest: String, iconBytes: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        val zout = ZipOutputStream(out)
        val replaced = HashSet<String>()
        ZipInputStream(ByteArrayInputStream(originalZip)).use { zin ->
            var entry: ZipEntry? = zin.nextEntry
            while (entry != null) {
                val name = entry.name
                val original = zin.readBytes()
                val data = when {
                    name == "manifest.xml" -> manifest.toByteArray(Charsets.UTF_8)
                    iconBytes.containsKey(name) -> iconBytes.getValue(name).also { replaced += name }
                    else -> original
                }
                val copy = ZipEntry(name)
                if (entry.method == ZipEntry.STORED) {
                    copy.method = ZipEntry.STORED
                    copy.size = data.size.toLong()
                    copy.crc = CRC32().apply { update(data) }.value
                } else {
                    copy.method = ZipEntry.DEFLATED
                }
                zout.putNextEntry(copy)
                zout.write(data)
                zout.closeEntry()
                zin.closeEntry()
                entry = zin.nextEntry
            }
        }
        for ((dest, bytes) in iconBytes) {
            if (dest in replaced) continue
            zout.putNextEntry(ZipEntry(dest))
            zout.write(bytes)
            zout.closeEntry()
        }
        zout.close()
        return out.toByteArray()
    }

    /**
     * 包里这些图标是不是都已经和要写的一致（用来判断「已经打过补丁的那份，图标要不要换」）。
     *
     * 缺条目、或字节不同一律算不一致 —— 前者说明上一次补丁没打全，后者说明图标换了新版。
     */
    fun iconsUpToDate(originalZip: ByteArray, iconBytes: Map<String, ByteArray>): Boolean {
        if (iconBytes.isEmpty()) return false
        val found = HashMap<String, ByteArray>()
        runCatching {
            ZipInputStream(ByteArrayInputStream(originalZip)).use { zin ->
                var entry: ZipEntry? = zin.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (iconBytes.containsKey(name) && !found.containsKey(name)) {
                        found[name] = zin.readBytes()
                    } else {
                        zin.readBytes()
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        }.getOrElse { return false }
        for ((dest, want) in iconBytes) {
            val have = found[dest] ?: return false
            if (!have.contentEquals(want)) return false
        }
        return true
    }
}
