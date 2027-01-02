package me.hyperpods.bridge

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the native XZ wrapper in the regular JVM gate, without an Android host. */
class NativeXzDecompressionContractTest {
    private fun source(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            for (path in listOf("src/main/cpp/l2c_fcr_hook.cpp", "app/src/main/cpp/l2c_fcr_hook.cpp")) {
                val file = File(dir, path)
                if (file.isFile) return file.readText()
                    .replace(Regex("""/\*[\s\S]*?\*/|//[^\r\n]*"""), "")
            }
            dir = dir.parentFile
        }
        error("Native hook source not found")
    }

    private fun wrapper(): String = source()
        .substringAfter("static bool decompressXZ(")
        .substringBefore("static bool getLibraryPath(")

    @Test fun crcTablesShareOneInitializationBeforeAnyDecoderUse() {
        val code = wrapper()
        assertTrue(code.contains("static std::once_flag crcInitOnce;"))
        val init = code.substringAfter("std::call_once(crcInitOnce, [] {").substringBefore("});")
        assertTrue(init.contains("xz_crc32_init();"))
        assertTrue(init.contains("#ifdef XZ_USE_CRC64\n        xz_crc64_init();\n#endif"))
        for (crc in listOf("32", "64")) {
            assertEquals(1, Regex("xz_crc${crc}_init\\(\\)").findAll(source()).count())
        }
        assertTrue(code.indexOf("std::call_once(") < code.indexOf("xz_dec_init("))
    }

    @Test fun initialOutputIsNonzeroAndIndependentOfUntrustedInputLength() {
        val code = wrapper()
        assertTrue(code.contains("constexpr size_t kMaxOutputSize = 64U << 20;"))
        assertTrue(code.contains("constexpr size_t kInitialOutputSize = 4096;"))
        assertTrue(code.contains("std::vector<uint8_t> decoded(kInitialOutputSize);"))
        assertFalse(Regex("""input_size\s*\*|\*\s*input_size""").containsMatchIn(code))
    }

    @Test fun everyGrowthChecksTheHardCapBeforeDoubling() {
        val code = wrapper()
        assertTrue(code.contains("if (old == kMaxOutputSize)"))
        assertTrue(code.contains("old > kMaxOutputSize / 2 ? kMaxOutputSize : old * 2"))
        assertEquals(1, Regex("""old\s*\*\s*2""").findAll(code).count())
        assertTrue(code.contains("decoded.resize(next);"))
        assertTrue(code.indexOf("if (old == kMaxOutputSize)") < code.indexOf("decoded.resize(next)"))
    }

    @Test fun atLimitTrailerCanFinishButAnExtraByteIsRejectedBeforeSuccess() {
        val code = wrapper()
        assertTrue(code.contains("buf.out = &overflowByte;"))
        assertTrue(code.contains("buf.out_pos = 0;\n                    buf.out_size = 1;"))
        val rejection = code.substringAfter("if (checkingLimit && buf.out_pos != 0)")
            .substringBefore("if (ret == XZ_STREAM_END)")
        assertTrue(rejection.contains("return false;"))
        assertTrue(code.contains("decoded.resize(checkingLimit ? kMaxOutputSize : buf.out_pos);"))
    }

    @Test fun decoderAndPartialOutputAreOwnedUntilStreamSuccess() {
        val code = wrapper()
        assertTrue(code.contains("std::unique_ptr<xz_dec, decltype(&xz_dec_end)> dec("))
        assertTrue(code.contains("xz_dec_init(XZ_DYNALLOC, 64U << 20), &xz_dec_end)"))
        assertTrue(code.contains("xz_dec_run(dec.get(), &buf)"))
        assertTrue(code.contains("catch (const std::bad_alloc &)"))
        assertFalse(code.contains("output.resize("))
        assertEquals(1, Regex("""output\.swap\(decoded\)""").findAll(code).count())
        val success = code.substringAfter("if (ret == XZ_STREAM_END)").substringBefore("if (ret != XZ_OK)")
        assertTrue(success.contains("output.swap(decoded);"))
        assertTrue(success.contains("return true;"))
    }

    @Test fun zeroLengthOrNullInputReleasesPreviousOutputWithoutCreatingADecoder() {
        val code = wrapper()
        val release = code.indexOf("std::vector<uint8_t>().swap(output);")
        val reject = code.indexOf("if (!input || input_size == 0) return false;")
        assertTrue(release >= 0 && reject > release)
        assertTrue(reject < code.indexOf("xz_dec_init("))
    }
}
