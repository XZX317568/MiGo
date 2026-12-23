package me.hyperpods.bridge.head.comms

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ModernWechatModuleCaptureTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun apk(name: String): String {
        val file = temporary.newFile(name)
        ZipOutputStream(file.outputStream()).use { zip ->
            listOf(ModernWechatLibrary.MAIN, ModernWechatLibrary.HELPER).forEach { name ->
                val bytes = byteArrayOf(1, 2, 3)
                zip.putNextEntry(ZipEntry("lib/arm64-v8a/$name").apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    compressedSize = size
                    crc = CRC32().apply { update(bytes) }.value
                })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file.absolutePath
    }

    @Test fun moduleCaptureSurvivesCallerMutationAndLaterEntrypointMetadata() {
        val original = apk("loaded-module.apk")
        val updated = apk("updated-module.apk")
        val loaded = mutableListOf<String>()
        val library = ModernWechatLibrary { loaded += it }
        val source = mutableListOf(original)
        library.capture(source)
        source[0] = updated
        library.capture(listOf(updated))
        assertTrue(library.loadCaptured())
        assertTrue(library.loadCaptured())
        assertEquals(listOf("$original!/lib/arm64-v8a/${ModernWechatLibrary.MAIN}"), loaded)
    }

    @Test fun missingCaptureCannotBecomeANewLoadingAttemptLater() {
        val library = ModernWechatLibrary { fail("No module archive was captured") }
        assertFalse(library.loadCaptured())
        library.capture(listOf(apk("later-module.apk")))
        assertFalse(library.loadCaptured())
    }

    @Test fun emptyEntrypointMetadataCannotBeReplacedByAnotherArchive() {
        val library = ModernWechatLibrary { fail("The first module identity was unavailable") }
        library.capture(emptyList())
        library.capture(listOf(apk("later-module.apk")))
        assertFalse(library.loadCaptured())
    }
}
