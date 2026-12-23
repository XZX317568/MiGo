package me.hyperpods.bridge.utils

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-20 审查 S2-5：AArch64 内联 hook 的**可搬迁性**判据。
 *
 * 下面用**真实指令编码**（来自 A64 手册 / 实测固件反汇编）验证 [A64Insn]，并断言
 * `a64_inline_hook.cpp` 里的 mask 常量与这里一致 —— 防止一边改了另一边没改。
 */
class A64InsnTest {

    // ── PC 相对（必须被拒绝）──────────────────────────────────────────────

    @Test
    fun adrAndAdrpAreRejected() {
        assertTrue("adr x0, .+0x10", A64Insn.isPcRelative(0x10000080))
        assertTrue("adrp x8, page", A64Insn.isPcRelative(0x90000008.toInt()))
    }

    @Test
    fun unconditionalBranchesAreRejected() {
        assertTrue("b .+8", A64Insn.isPcRelative(0x14000002))
        assertTrue("bl .+8", A64Insn.isPcRelative(0x94000002.toInt()))
    }

    @Test
    fun conditionalBranchesAreRejected() {
        assertTrue("b.eq .+8", A64Insn.isPcRelative(0x54000040))
        assertTrue("cbz x0, .+8", A64Insn.isPcRelative(0xB4000040.toInt()))
        assertTrue("cbnz x0, .+8", A64Insn.isPcRelative(0xB5000040.toInt()))
        assertTrue("tbz w0,#0,.+8", A64Insn.isPcRelative(0x36000040))
    }

    @Test
    fun literalLoadsAreRejected() {
        assertTrue("ldr x0, [pc,#8]", A64Insn.isPcRelative(0x58000040))
        assertTrue("ldr w0, [pc,#8]", A64Insn.isPcRelative(0x18000040))
        assertTrue("ldr s0, [pc,#8]", A64Insn.isPcRelative(0x1C000040))
        assertTrue("ldr d0, [pc,#8]", A64Insn.isPcRelative(0x5C000040))
        assertTrue("ldr q0, [pc,#8]", A64Insn.isPcRelative(0x9C000040.toInt()))
        assertTrue("ldrsw x0, [pc,#8]", A64Insn.isPcRelative(0x98000040.toInt()))
        assertTrue("prfm [pc,#8]", A64Insn.isPcRelative(0xD8000040.toInt()))
    }

    // ── 普通序言（必须允许）──────────────────────────────────────────────

    @Test
    fun ordinaryFunctionPrologueIsAllowed() {
        // 实测固件里两个目标函数的典型入口：
        //   f81d0ffe  str    x30, [sp, #-48]!
        //   a9bf7bfd  stp    x29, x30, [sp, #-16]!
        //   910003fd  mov    x29, sp
        //   d503201f  nop
        val prologue = intArrayOf(
            0xF81D0FFE.toInt(),
            0xA9BF7BFD.toInt(),
            0x910003FD.toInt(),
            0xD503201F.toInt()
        )
        assertTrue(A64Insn.entryIsRelocatable(prologue, aligned = true))
        // 逐条确认它们都不是 PC 相对，避免上面的整体断言掩盖某一条的误判
        for (insn in prologue) assertFalse(Integer.toHexString(insn), A64Insn.isPcRelative(insn))
    }

    @Test
    fun branchInTheMiddleOfTheFirstFourInstructionsIsRejected() {
        val withBranch = intArrayOf(
            0xF81D0FFE.toInt(), // str x30, [sp,#-48]!
            0x14000002,         // b .+8   ← 危险
            0x910003FD.toInt(),
            0xD503201F.toInt()
        )
        assertFalse(
            "前 4 条里只要有一条引用 PC，就整体不可搬",
            A64Insn.entryIsRelocatable(withBranch, aligned = true)
        )
    }

    @Test
    fun misalignedEntryIsRejected() {
        val prologue = intArrayOf(0xF81D0FFE.toInt(), 0xA9BF7BFD.toInt(), 0x910003FD.toInt(), 0x503201F)
        assertFalse("未对齐的入口不能按固定 16 字节搬", A64Insn.entryIsRelocatable(prologue, aligned = false))
    }

    @Test
    fun tooFewInstructionsIsRejected() {
        assertFalse(A64Insn.entryIsRelocatable(intArrayOf(0xF81D0FFE.toInt()), aligned = true))
    }

    // ── C++ 侧与这里必须一致 ────────────────────────────────────────────

    private fun cpp(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, "src/main/cpp/a64_inline_hook.cpp")
            if (f.isFile) return f.readText()
            dir = dir.parentFile
        }
        throw AssertionError("找不到 a64_inline_hook.cpp（user.dir=" + System.getProperty("user.dir") + "）")
    }

    @Test
    fun theNativeHookContainsTheSameGuards() {
        val src = cpp()
        assertTrue("必须有可搬迁性检查", src.contains("entry_is_relocatable("))
        assertTrue("必须在使用前检查入口能不能搬", src.contains("if (!entry_is_relocatable(target)) return -4;"))
        assertTrue("必须拒绝 4 条指令中的 PC 相对指令", src.contains("is_pc_relative(insn[i])"))
        for (mask in listOf("0x9F000000u", "0xFC000000u", "0xFF000010u", "0x7E000000u", "0xFF000000u", "0x9C000000u")) {
            assertTrue("mask $mask 必须与 Kotlin 侧一致", src.contains(mask))
        }
        assertTrue("搬的字节数必须是 16（=4 条指令）", src.contains("A64_COPY_SIZE 16"))
        assertTrue("拷贝必须用 A64_COPY_SIZE 而不是魔数 16", src.contains("memcpy(tramp, target, A64_COPY_SIZE)"))
        assertTrue("写入顺序必须让 LDR 最后落地", src.indexOf("words[0] = 0x58000050u") > src.indexOf("words[1] = 0xD61F0200u"))
    }
}
