package me.hyperpods.bridge.utils

/**
 * AArch64「这条指令是不是按自己的 PC 算地址」的判据（2026-10-20 审查 S2-5）。
 *
 * 为什么这里会有一份 Kotlin 副本：`a64_inline_hook.cpp` 在装不上 LSPosed 的 `hook_func` 时，
 * 会把目标函数**入口前 16 字节原样搬到 trampoline 再执行**。只要这 4 条指令里有任何一条
 * 引用自己的 PC（ADR / ADRP / B / BL / B.cond / CBZ / TBZ / LDR-literal …），
 * 搬过去之后它算出的地址就是错的 —— 结果是**蓝牙进程（uid 1002）崩掉**，
 * 而本工程既没有 androidTest 也没有 native 单测，这条只能靠纯逻辑镜像来钉。
 *
 * 两份实现必须保持一致：`A64InsnTest` 用**真实指令编码**（含反例）验证本文件的判据，
 * 而 `A64HookGuardTest` 断言 C++ 侧仍然含有同样的 mask 常量（防止一边改了另一边没改）。
 */
internal object A64Insn {

    /** ADR：op[28:24] = 10000 且 op[31] = 0。 */
    private const val ADR_MASK = 0x9F000000.toInt()
    private const val ADR_MATCH = 0x10000000

    /** ADRP：op[28:24] = 10000 且 op[31] = 1。 */
    private const val ADRP_MATCH = 0x90000000.toInt()

    /** B / BL：op[31:26] = 000101 / 100101。 */
    private const val B_MASK = 0xFC000000.toInt()
    private const val B_MATCH = 0x14000000
    private const val BL_MATCH = 0x94000000.toInt()

    /** B.cond：op[31:24] = 01010100，op[4] = 0。 */
    private const val BCOND_MASK = 0xFF000010.toInt()
    private const val BCOND_MATCH = 0x54000000

    /** CBZ / CBNZ 与 TBZ / TBNZ。 */
    private const val CMP_BRANCH_MASK = 0x7E000000
    private const val CBZ_MATCH = 0x34000000
    private const val TBZ_MATCH = 0x36000000

    /**
     * literal 型 LDR / PRFM：op[31:24] 整字节比较。
     *
     * ⚠ 这里踩过一次：**64 位 LDR (literal) 的编码是 0x58**，不是 0x18。
     * op[31:30] = 01（load）、op[29:27] = 011（literal 家族），合起来 0x58；
     * 而 0x18 是 **32 位** LDR literal。BTA 的函数序言里 `ldr x8, [pc, #...]` 正好是 0x58 这一支，
     * 漏掉它就会把"必须拒绝"的指令当成安全指令搬走 —— 那是直接把蓝牙进程打挂。
     * 单元测试 `literalLoadsAreRejected` 用真实编码 0x58000040 抓到了这一条。
     */
    private const val LIT_MASK = 0xFF000000.toInt()
    private val LIT_MATCHES = setOf(
        0x18000000, // LDR (literal) 32-bit
        0x58000000, // LDR (literal) 64-bit  ← 之前漏了
        0x1C000000, // LDR (literal) SIMD 32
        0x5C000000, // LDR (literal) SIMD 64
        0x9C000000.toInt(), // LDR (literal) SIMD 128
        0x98000000.toInt(), // LDRSW (literal)
        0xD8000000.toInt()  // PRFM (literal)
    )

    /**
     * @param insn 一条 AArch64 指令的 32 位编码
     * @return true = 该指令引用自己的 PC，**不能**被搬到别处执行
     */
    fun isPcRelative(insn: Int): Boolean {
        if ((insn and ADR_MASK) == ADR_MATCH) return true
        if ((insn and ADR_MASK) == ADRP_MATCH) return true
        if ((insn and B_MASK) == B_MATCH) return true
        if ((insn and B_MASK) == BL_MATCH) return true
        if ((insn and BCOND_MASK) == BCOND_MATCH) return true
        if ((insn and CMP_BRANCH_MASK) == CBZ_MATCH) return true
        if ((insn and CMP_BRANCH_MASK) == TBZ_MATCH) return true
        if ((insn and LIT_MASK) in LIT_MATCHES) return true
        return false
    }

    /**
     * 目标入口能不能安全搬 4 条指令。
     *
     * @param instructions 入口处的指令（按顺序，至少 4 条）
     * @param aligned 入口地址是否 4 字节对齐（AArch64 指令定长 4 字节）
     */
    fun entryIsRelocatable(instructions: IntArray, aligned: Boolean): Boolean {
        if (!aligned) return false
        if (instructions.size < COPY_INSNS) return false
        for (i in 0 until COPY_INSNS) if (isPcRelative(instructions[i])) return false
        return true
    }

    /** 与 C++ 侧 `A64_COPY_SIZE / A64_INSN_SIZE` 保持一致：搬 16 字节 = 4 条指令。 */
    const val COPY_INSNS = 4
}
