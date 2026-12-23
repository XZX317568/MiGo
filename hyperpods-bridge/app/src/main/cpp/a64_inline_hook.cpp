/*
 * Minimal AArch64 absolute branch inline hook.
 * Writes: LDR X16, #8; BR X16; .quad abs_addr  (16 bytes)
 * Original 16 bytes copied to executable trampoline + branch back.
 */
#include "a64_inline_hook.h"

#include <android/log.h>
#include <cstring>
#include <sys/mman.h>
#include <unistd.h>

#define LOG_TAG "HyperPodsA64Hook"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static bool make_rwx(void *addr, size_t len) {
    long page = sysconf(_SC_PAGESIZE);
    if (page <= 0) return false;
    const auto pageSize = static_cast<uintptr_t>(page);
    auto start = reinterpret_cast<uintptr_t>(addr) & ~(pageSize - 1);
    auto end = (reinterpret_cast<uintptr_t>(addr) + len + pageSize - 1) & ~(pageSize - 1);
    return mprotect(reinterpret_cast<void *>(start), end - start, PROT_READ | PROT_WRITE | PROT_EXEC) == 0;
}

static void clear_cache(void *addr, size_t len) {
    __builtin___clear_cache((char *) addr, (char *) addr + len);
}

// LDR X16, #8 ; BR X16 ; .quad target  (16 bytes total for first 2 instr + 8 pad? )
// Actually: 4+4+8 = 16 bytes exactly
//   58000050  LDR X16, #8   (PC-relative load of next 8 bytes)
//   D61F0200  BR X16
//   <8-byte absolute address>

static void write_abs_jump(void *at, void *to) {
    auto *p = reinterpret_cast<uint32_t *>(at);
    p[0] = 0x58000050u; // LDR X16, #8
    p[1] = 0xD61F0200u; // BR X16
    auto *abs = reinterpret_cast<uint64_t *>(p + 2);
    *abs = reinterpret_cast<uint64_t>(to);
}

// ── 指令安全性校验（2026-10-20 审查 S2-5）─────────────────────────────────
//
// 原来的 hook 有个正确性缺口：**盲拷目标前 16 字节**到 trampoline 就跳回去。
// 只要这 16 字节里出现下面两类指令之一，拷过去执行就会算错地址 / 崩：
//   · **PC 相对指令**（ADR / ADRP / LDR-lit / B / BL / CBZ 等）：它们按"自己的 PC"算目标，
//     搬到 trampoline 之后 PC 变了，地址就指到别处；
//   · **落在 4 字节边界之外**：AArch64 指令定长 4 字节，若目标没对齐则前 16 字节不是 4 条完整指令。
//
// 本工程只 hook 两个固定符号（l2c_fcr_chk_chan_modes / BTA_DmSetLocalDiRecord），
// 它们在实测固件里都是普通函数序言（stp/mov/sub …），但这不构成保证 ——
// 换个固件版本就可能变。所以这里**显式拒绝**不安全的入口：hook 装不上就退回
// "功能不启用"（调用方 installOneHook 已经按 safe fallback 处理），
// 远好过把蓝牙进程打挂（这块代码跑在 uid 1002 的宿主里）。
#define A64_INSN_SIZE 4
#define A64_COPY_SIZE 16

static bool is_pc_relative(uint32_t insn) {
    // mask 必须盖住 target 里所有为 1 的位，否则比较恒假（编译器 -Wtautological-bitwise-compare 会点出来）。
    // ADR  : op[31] = 0, op[28:24] = 10000
    if ((insn & 0x9F000000u) == 0x10000000u) return true;
    // ADRP : op[31] = 1, op[28:24] = 10000
    if ((insn & 0x9F000000u) == 0x90000000u) return true;
    // B / BL : op[31:26] = 000101 / 100101
    if ((insn & 0xFC000000u) == 0x14000000u) return true;
    if ((insn & 0xFC000000u) == 0x94000000u) return true;
    // B.cond : op[31:24] = 01010100
    if ((insn & 0xFF000010u) == 0x54000000u) return true;
    // CBZ / CBNZ : op[30:25] = 011010
    if ((insn & 0x7E000000u) == 0x34000000u) return true;
    // TBZ / TBNZ : op[30:25] = 011011
    if ((insn & 0x7E000000u) == 0x36000000u) return true;
    // literal 家族：op[31:30]=01(load) + op[29:27]=011 → op[31:24] = 0x58 / 0x5C / 0x98 / 0xD8；
    // 32 位形式是 0x18 / 0x1C。**0x58 是 64 位 LDR literal，最容易漏的一个** ——
    // BTA 函数序言里就有 ldr x8,[pc,#...]，漏判等于把蓝牙进程打挂。
    if ((insn & 0xFF000000u) == 0x18000000u) return true; // LDR (literal) 32
    if ((insn & 0xFF000000u) == 0x58000000u) return true; // LDR (literal) 64
    if ((insn & 0xFF000000u) == 0x1C000000u) return true; // LDR (literal) SIMD 32
    if ((insn & 0xFF000000u) == 0x5C000000u) return true; // LDR (literal) SIMD 64
    if ((insn & 0xFF000000u) == 0x9C000000u) return true; // LDR (literal) SIMD 128
    if ((insn & 0xFF000000u) == 0x98000000u) return true; // LDRSW (literal)
    if ((insn & 0xFF000000u) == 0xD8000000u) return true; // PRFM (literal)
    return false;
}

/** 目标入口是否可以安全地"搬 16 字节"：必须 4 字节对齐，且这 4 条指令都不引用自己的 PC。 */
static bool entry_is_relocatable(void *target) {
    if ((reinterpret_cast<uintptr_t>(target) & (A64_INSN_SIZE - 1)) != 0) {
        LOGE("a64_hook: target %p not 4-byte aligned", target);
        return false;
    }
    const auto *insn = reinterpret_cast<const uint32_t *>(target);
    for (int i = 0; i < A64_COPY_SIZE / A64_INSN_SIZE; ++i) {
        if (is_pc_relative(insn[i])) {
            LOGE("a64_hook: instruction %d at %p is PC-relative (0x%08x); refusing to relocate",
                 i, target, insn[i]);
            return false;
        }
    }
    return true;
}

int a64_hook(void *target, void *replace, void **backup) {
    if (!target || !replace || !backup) return -1;

    // 先判能不能搬：搬不了就**不装**，让调用方走 safe fallback（功能不启用）。
    if (!entry_is_relocatable(target)) return -4;

    // Trampoline: 16 bytes original + 16 bytes jump back = 32 bytes (+page align)
    size_t tsize = 64;
    void *tramp = mmap(nullptr, tsize, PROT_READ | PROT_WRITE | PROT_EXEC,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tramp == MAP_FAILED) {
        LOGE("mmap trampoline failed");
        return -2;
    }

    // Copy first 16 bytes of original (已验证为 4 条非 PC 相对指令)
    memcpy(tramp, target, A64_COPY_SIZE);
    // Jump back to target+16
    write_abs_jump(reinterpret_cast<char *>(tramp) + A64_COPY_SIZE,
                   reinterpret_cast<char *>(target) + A64_COPY_SIZE);
    clear_cache(tramp, 32);

    if (!make_rwx(target, A64_COPY_SIZE)) {
        LOGE("mprotect target failed");
        munmap(tramp, tsize);
        return -3;
    }

    // The replacement can run as soon as its entry is patched. Publish its
    // original trampoline first: lifecycle wrappers must never observe a null
    // original and skip the real stack init/free. All failing setup paths are
    // already past; the release plus patch fence orders this before activation.
    __atomic_store_n(backup, tramp, __ATOMIC_RELEASE);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);

    // 改写入口。三段写入（LDR / BR / .quad）在高并发下若被别的线程看到就可能是半成品，
    // 所以按顺序分两次落：先写"跳到跳板"的两条 GPR 指令之前的填充……这里采用业界通行的
    // 简化做法 —— 先写后面的 8 字节绝对地址，最后写第一条指令（LDR），
    // 因为只有 LDR 被取指之后才会去读那 8 字节。
    auto *words = reinterpret_cast<uint32_t *>(target);
    auto *abs = reinterpret_cast<uint64_t *>(words + 2);
    *abs = reinterpret_cast<uint64_t>(replace);
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    words[1] = 0xD61F0200u; // BR X16
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    words[0] = 0x58000050u; // LDR X16, #8  —— 最后放行入口
    clear_cache(target, A64_COPY_SIZE);

    LOGI("hooked %p -> %p trampoline %p", target, replace, tramp);
    return 0;
}
