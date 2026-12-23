package me.hyperpods.bridge.head.comms

import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import java.util.Enumeration
import java.util.zip.ZipInputStream

internal data class ModernWechatDexEntry(val size: Long, val sha256: String)
internal class ModernWechatDexException(val reason: String) : RuntimeException(reason)

/** Profile all classes, code, strings and type/prototype tables in the retained APK. */
internal object ModernWechatDexDigest {
    fun verify(input: InputStream, expected: Map<String, ModernWechatDexEntry>): Boolean {
        val found = mutableSetOf<String>()
        val buffer = ByteArray(64 * 1024)
        val zip = ZipInputStream(input)
        while (true) {
            val entry = zip.nextEntry ?: break
            if (!entry.name.matches(Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex"))) {
                if (entry.name.endsWith(".dex")) return false
                continue
            }
            val pinned = expected[entry.name] ?: return false
            if (!found.add(entry.name)) return false
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            while (true) {
                val count = zip.read(buffer)
                if (count < 0) break
                size += count
                if (size > pinned.size) return false
                digest.update(buffer, 0, count)
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            if (size != pinned.size || actual != pinned.sha256) return false
        }
        return found == expected.keys
    }
}

/** Reads the loader already owning host code; no PackageManager or appInfo source path. */
internal object ModernWechatLoadedDex {
    private val anchors = listOf("vs5.w0", "vs5.g", "vs5.c3", "vs5.x1", "vs5.b0",
        "nt5.c0", "nt5.d0", "bt5.h", "lu4.y", "lu4.h0", "ok0.l1", "ok0.q",
        "com.tencent.mm.plugin.voipmp.platform.x0", "com.tencent.wechat.zidl2.ZidlBaseCaller",
        "com.tencent.mm.plugin.voipmp.platform.ZIDL_ibmKH7hbMB", "kotlin.coroutines.Continuation",
        "com.tencent.mm.ui.widget.dialog.u1", "com.tencent.mm.flutter.ui.FlutterPageStyle")

    private fun reject(reason: String): Nothing = throw ModernWechatDexException(reason)
    private fun field(owner: Any, name: String): Any? {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            val target = type
            val found = runCatching { target.getDeclaredField(name) }.getOrNull()
            if (found != null) return found.apply { isAccessible = true }.get(owner)
            type = target.superclass
        }
        reject("loaded_dex_introspection_unavailable")
    }

    private class Element(val element: Any, val dex: Any, val cookie: Any?, val values: List<Long>, val name: String)
    internal fun sameCookieIdentity(first: Any?, second: Any?): Boolean =
        if (first is Long && second is Long) first == second else first === second

    /** Os.access throws for access(2)'s -1; reflection wraps that exception. Only
     * the two denied-write errno values establish that this path is not writable. */
    internal fun sourceIsWritable(path: String): Boolean {
        val os = Class.forName("android.system.Os")
        val constants = Class.forName("android.system.OsConstants")
        val errnoType = Class.forName("android.system.ErrnoException")
        return try {
            os.getMethod("access", String::class.java, Int::class.javaPrimitiveType)
                .invoke(null, path, constants.getField("W_OK").getInt(null)) as? Boolean
                ?: reject("loaded_dex_introspection_unavailable")
        } catch (failure: InvocationTargetException) {
            val cause = failure.cause ?: throw failure
            if (!errnoType.isInstance(cause)) throw failure
            val errno = errnoType.getField("errno").getInt(cause)
            if (errno == constants.getField("EACCES").getInt(null) ||
                errno == constants.getField("EROFS").getInt(null)) false
            else throw failure
        }
    }
    private fun elements(loader: ClassLoader): List<Element> {
        if (loader.javaClass.name != "dalvik.system.PathClassLoader") reject("loaded_dex_loader_unsupported")
        val list = field(loader, "pathList") ?: reject("loaded_dex_pathlist_missing")
        val array = field(list, "dexElements") as? Array<*> ?: reject("loaded_dex_elements_missing")
        if (array.isEmpty()) reject("loaded_dex_elements_empty")
        return array.map { raw ->
            val element = raw ?: reject("loaded_dex_element_missing")
            val dex = field(element, "dexFile") ?: reject("loaded_dex_element_unverifiable")
            val name = dex.javaClass.getMethod("getName").invoke(dex) as? String
                ?: reject("loaded_dex_location_missing")
            val cookie = field(dex, "mCookie")
            val values = when (cookie) {
                is LongArray -> cookie.toList()
                is Long -> listOf(cookie)
                else -> reject("loaded_dex_cookie_unsupported")
            }
            if (values.isEmpty() || values.all { it == 0L }) reject("loaded_dex_cookie_closed")
            Element(element, dex, cookie, values, name)
        }
    }

    private data class Stat(val dev: Long, val ino: Long, val size: Long, val modified: Long, val changed: Long)
    private fun stat(fd: FileDescriptor): Stat {
        val value = Class.forName("android.system.Os").getMethod("fstat", FileDescriptor::class.java).invoke(null, fd)
        fun number(name: String) = (value.javaClass.getField(name).get(value) as Number).toLong()
        return Stat(number("st_dev"), number("st_ino"), number("st_size"), number("st_mtime"), number("st_ctime"))
    }

    private val WHITESPACE = Regex("\\s+")

    internal fun mapsContains(maps: Sequence<String>, path: String, dev: Long, inode: Long): Boolean {
        val major = ((dev ushr 8) and 0xfffL) or ((dev ushr 32) and 0xfffff000L)
        val minor = (dev and 0xffL) or ((dev ushr 12) and 0xffffff00L)
        return maps.any { line ->
            if (!line.endsWith(path)) return@any false
            val parts = line.trim().split(WHITESPACE, limit = 6)
            if (parts.size != 6 || parts[5] != path || parts[4].toLongOrNull() != inode) false
            else {
                val device = parts[3].split(':')
                device.size == 2 && device[0].toLongOrNull(16) == major && device[1].toLongOrNull(16) == minor
            }
        }
    }

    fun verify(loader: ClassLoader, profile: Map<String, ModernWechatDexEntry>): ModernWechatDexLease {
        var stream: FileInputStream? = null
        try {
            val captured = elements(loader)
            // An extra or shadowing loader source is an unsupported profile, even
            // when its current classes happen to have matching method signatures.
            val locations = captured.map { File(it.name).canonicalPath }.toSet()
            if (locations.size != 1) reject("loaded_dex_multiple_sources")
            val path = locations.single()
            if (!path.startsWith("/data/app/") || !path.endsWith("/base.apk")) reject("loaded_dex_source_unsupported")
            if (sourceIsWritable(path)) reject("loaded_dex_source_writable")
            val pinned = FileInputStream(path).also { stream = it }
            val initial = stat(pinned.fd)
            fun mapped() = File("/proc/self/maps").bufferedReader().useLines {
                mapsContains(it, path, initial.dev, initial.ino)
            }
            if (!mapped()) reject("loaded_dex_source_not_mapped")
            if (!ModernWechatDexDigest.verify(pinned, profile)) reject("loaded_dex_profile_mismatch")
            if (stat(pinned.fd) != initial || !mapped()) reject("loaded_dex_source_changed")
            val names = mutableSetOf<String>()
            captured.forEach { item ->
                @Suppress("UNCHECKED_CAST")
                val entries = item.dex.javaClass.getMethod("entries").invoke(item.dex) as Enumeration<String>
                while (entries.hasMoreElements()) if (!names.add(entries.nextElement())) reject("loaded_dex_duplicate_definition")
            }
            anchors.forEach { name ->
                if (name !in names || Class.forName(name, false, loader).classLoader !== loader)
                    reject("loaded_dex_defining_loader_mismatch")
            }
            val lease = object : ModernWechatDexLease {
                private var closed = false
                override fun current(): Boolean = !closed && runCatching {
                    val now = elements(loader)
                    now.size == captured.size && now.indices.all { index ->
                        val a = now[index]; val b = captured[index]
                        a.element === b.element && a.dex === b.dex && sameCookieIdentity(a.cookie, b.cookie) &&
                            a.values == b.values && a.name == b.name
                    } && stat(pinned.fd) == initial && mapped()
                }.getOrDefault(false)
                override fun close() { if (!closed) { closed = true; pinned.close() } }
            }
            if (!lease.current()) reject("loaded_dex_source_changed")
            stream = null // Retain the actual mapped inode through the whole installed lifetime.
            return lease
        } catch (failure: ModernWechatDexException) { throw failure }
        catch (_: Throwable) { reject("loaded_dex_introspection_unavailable") }
        finally { stream?.close() }
    }
}
