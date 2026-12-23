package me.hyperpods.bridge.head.comms

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Exercise real archive selection; only System.load is replaced with a recording boundary. */
class ModernWechatLibraryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val both = listOf(ModernWechatLibrary.MAIN, ModernWechatLibrary.HELPER)

    private fun apk(name: String, entries: List<String> = both, stored: Boolean = true): String {
        val file = temporary.newFile(name)
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { entry ->
                val bytes = "fixture $name $entry".toByteArray()
                zip.putNextEntry(ZipEntry("lib/arm64-v8a/$entry").apply {
                    if (stored) {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        compressedSize = size
                        crc = CRC32().apply { update(bytes) }.value
                    }
                })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file.absolutePath
    }

    @Test fun loadsOnlyTheFirstCompleteCapturedArchiveAndNeverPreloadsHelper() {
        val old = apk("loaded-module.apk")
        val newer = apk("installed-module.apk")
        val empty = apk("base.apk", emptyList())
        val paths = mutableListOf<String>()
        val library = ModernWechatLibrary { paths += it }
        assertTrue(library.load(listOf(empty, old)))
        assertTrue(library.load(listOf(newer)))
        assertEquals(listOf("$old!/lib/arm64-v8a/${ModernWechatLibrary.MAIN}"), paths)
    }

    @Test fun missingSplitOrCompressedLibrariesCannotBeCombinedOrRetried() {
        val mainOnly = apk("main-only.apk", listOf(ModernWechatLibrary.MAIN))
        val helperOnly = apk("helper-only.apk", listOf(ModernWechatLibrary.HELPER))
        val compressed = apk("compressed.apk", stored = false)
        val library = ModernWechatLibrary { fail("Incomplete or compressed libraries must not load") }
        assertFalse(library.load(listOf(mainOnly, helperOnly, compressed, temporary.root.resolve("missing.apk").path)))
        assertFalse(library.load(listOf(apk("later.apk"))))
    }

    @Test fun partialJniFailureNeverLoadsAnotherArchiveOrRetries() {
        val old = apk("loaded-module.apk")
        val newer = apk("installed-module.apk")
        val paths = mutableListOf<String>()
        val library = ModernWechatLibrary { path -> paths += path; throw UnsatisfiedLinkError("partial JNI") }
        assertFalse(library.load(listOf(old, newer)))
        assertFalse(library.load(listOf(newer)))
        assertEquals(listOf("$old!/lib/arm64-v8a/${ModernWechatLibrary.MAIN}"), paths)
    }

    @Test fun concurrentEntrypointsShareOneLoadAttempt() {
        val old = apk("loaded-module.apk")
        val newer = apk("installed-module.apk")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val paths = Collections.synchronizedList(mutableListOf<String>())
        val results = Collections.synchronizedList(mutableListOf<Boolean>())
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val library = ModernWechatLibrary { path ->
            paths += path
            entered.countDown()
            assertTrue("First load was not released", release.await(5, TimeUnit.SECONDS))
        }
        fun caller(path: String) = Thread {
            try { results += library.load(listOf(path)) } catch (failure: Throwable) { failures += failure }
        }.apply { start() }
        val first = caller(old)
        var second: Thread? = null
        try {
            assertTrue("First load did not enter", entered.await(5, TimeUnit.SECONDS))
            second = caller(newer)
        } finally {
            release.countDown()
            listOfNotNull(first, second).forEach { it.join(5_000); assertFalse("Loader did not finish", it.isAlive) }
        }
        assertTrue(failures.toString(), failures.isEmpty())
        assertEquals(listOf(true, true), results)
        assertEquals(listOf("$old!/lib/arm64-v8a/${ModernWechatLibrary.MAIN}"), paths)
    }
}
