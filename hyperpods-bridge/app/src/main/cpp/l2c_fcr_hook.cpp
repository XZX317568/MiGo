/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

#include <android/log.h>
#include <cerrno>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <vector>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <elf.h>
#include <atomic>
#include <jni.h>

#include "l2c_fcr_hook.h"
#include "a64_inline_hook.h"
#include "sdp_hook_runtime.h"
#include "sdp_symbol_contract.h"

extern "C" {
#include "xz.h"
}

#define LOG_TAG "HyperPodsHook"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static HookFunType hook_func = nullptr;

static uint8_t (*original_l2c_fcr_chk_chan_modes)(void *) = nullptr;

static std::atomic<bool> sdpInstalled(false);
static std::atomic<uintptr_t> sdpOwnerBase(0);
static std::atomic<uintptr_t> jniExhaustedBase(0);
static std::atomic<uintptr_t> qtiExhaustedBase(0);

static bool isSdpHookEnabled() { return sdpRewriteDesired(); }

// native_init.list loads this library in several hosts. Only the profile process
// owns the stack; auxiliary Xiaomi evidence must never grant VendorID capability.
static bool isProfileProcess() {
    static std::atomic<int> cached(-1);
    const int value = cached.load(std::memory_order_acquire);
    if (value >= 0) return value != 0;
    char name[128]{};
    FILE* file = fopen("/proc/self/cmdline", "r");
    if (!file) return false;
    const size_t size = fread(name, 1, sizeof(name) - 1, file);
    fclose(file);
    const bool profile = size && (!strcmp(name, "com.android.bluetooth") ||
                    !strcmp(name, "com.google.android.bluetooth"));
    cached.store(profile ? 1 : 0, std::memory_order_release);
    return profile;
}

/*
 * 2026-10-30 OI-K205：hookLibrary 的「先查后装」不是原子的。
 *
 * 三个入口可能同时首次进入 hookLibrary：
 *   · 主线程      native_init → tryHookAlreadyLoaded()
 *   · dlopen 线程 on_library_loaded()
 *   · 工作线程    setSdpHook() / installHooksNow()（HyperPods-vendor-pref）
 *
 * 旧写法是 `if (offset && !original_xxx) installOneHook(...)`。两个线程同时判到
 * original_xxx 为空就会各装一次：走 a64_hook 时第二次把第一次的跳转当成原函数前缀
 * 拷进跳板，original_xxx 指回 fake —— fake 调 original 又回到 fake，无限递归，
 * 蓝牙进程栈溢出。双设备伪装走的正是这条路径。
 *
 * 修法：每个目标一个「安装权」占位，compare_exchange 抢到才装，装失败复位让别人重试。
 * **不用 mutex**：on_library_loaded 是在 dlopen 内部回调进来的，持锁再进
 * hook_func 可能与链接器锁互等。
 *
 * 抢不到的那个线程直接跳过 —— 装成功的那个线程会写好 original_xxx，功能不受影响。
 */
static std::atomic<bool> chkInstallClaimed(false);
static std::atomic<bool> sdpInstallClaimed(false);

uint8_t fake_l2c_fcr_chk_chan_modes(void *p_ccb) {
    LOGI("fake_l2c_fcr_chk_chan_modes called");
    uint8_t orig = 0;
    if (const auto original = loadHookOriginal(&original_l2c_fcr_chk_chan_modes))
        orig = original(p_ccb);

    LOGI("fake_l2c_fcr_chk_chan_modes: orig = %d, returning 1", orig);
    return 1;
}

static bool decompressXZ(const uint8_t *input, size_t input_size, std::vector<uint8_t> &output) {
    LOGI("decompressXZ called with input_size: %zu", input_size);

    // The dictionary limit does not bound decompressed .gnu_debugdata output.
    constexpr size_t kMaxOutputSize = 64U << 20;
    constexpr size_t kInitialOutputSize = 4096;
    std::vector<uint8_t>().swap(output);
    if (!input || input_size == 0) return false;

    // Symbol resolution runs before the hook installation claims are acquired.
    static std::once_flag crcInitOnce;
    std::call_once(crcInitOnce, [] {
        xz_crc32_init();
#ifdef XZ_USE_CRC64
        xz_crc64_init();
#endif
    });

    std::unique_ptr<xz_dec, decltype(&xz_dec_end)> dec(
        xz_dec_init(XZ_DYNALLOC, 64U << 20), &xz_dec_end);
    if (!dec) {
        LOGE("decompressXZ: xz_dec_init failed");
        return false;
    }
    LOGI("decompressXZ: xz_dec_init succeeded");

    // Publish only a complete stream; all failures free the buffer and decoder.
    try {
        std::vector<uint8_t> decoded(kInitialOutputSize);
        struct xz_buf buf{};
        buf.in = input;
        buf.in_size = input_size;
        buf.out = decoded.data();
        buf.out_size = decoded.size();
        uint8_t overflowByte = 0;
        bool checkingLimit = false;

        while (true) {
            const enum xz_ret ret = xz_dec_run(dec.get(), &buf);
            if (checkingLimit && buf.out_pos != 0) {
                LOGE("decompressXZ: output exceeds %zu bytes", kMaxOutputSize);
                return false;
            }
            if (ret == XZ_STREAM_END) {
                decoded.resize(checkingLimit ? kMaxOutputSize : buf.out_pos);
                output.swap(decoded);
                LOGI("decompressXZ: decompression successful, output size: %zu", output.size());
                return true;
            }
            if (ret != XZ_OK) {
                LOGE("decompressXZ: xz_dec_run error (%d)", ret);
                return false;
            }

            if (buf.out_pos == buf.out_size) {
                const size_t old = decoded.size();
                if (old == kMaxOutputSize) {
                    // Allow the trailer of an exactly-at-limit stream to finish,
                    // but reject even one additional byte without growing the vector.
                    checkingLimit = true;
                    buf.out = &overflowByte;
                    buf.out_pos = 0;
                    buf.out_size = 1;
                } else {
                    const size_t next = old > kMaxOutputSize / 2 ? kMaxOutputSize : old * 2;
                    decoded.resize(next);
                    buf.out = decoded.data();
                    buf.out_size = decoded.size();
                }
            }
        }
    } catch (const std::bad_alloc &) {
        LOGE("decompressXZ: output allocation failed");
        return false;
    }
}

static bool getLibraryPath(const char *name, std::string &out) {
    LOGI("getLibraryPath called with name: %s", name);

    FILE *fp = fopen("/proc/self/maps", "r");
    if (!fp) {
        LOGE("getLibraryPath: fopen failed");
        return false;
    }

    char line[1024];

    LOGI("getLibraryPath: scanning /proc/self/maps");
    while (fgets(line, sizeof(line), fp)) {
        if (strstr(line, name)) {
            LOGI("getLibraryPath: found line containing %s", name);
            char *path = strchr(line, '/');
            if (path) {
                out = path;
                // 2026-10-20 审查 S2-3：**不能直接 erase(find('\n'))**。
                // /proc/self/maps 的**最后一行可能没有换行符**（这是 POSIX 允许的，实测也存在），
                // 此时 find 返回 std::string::npos，erase(npos) 抛 std::out_of_range；
                // 而这个函数是从 libxposed 的 native_init 链上下来的，异常一旦穿过
                // 那个 extern "C" 入口就是 std::terminate —— **uid 1002 的蓝牙宿主进程直接崩**。
                // 正确做法：先判 npos 再截，另外把 '\r' 也一并去掉（某些内核行尾）。
                const auto nl = out.find('\n');
                if (nl != std::string::npos) out.erase(nl);
                const auto cr = out.find('\r');
                if (cr != std::string::npos) out.erase(cr);
                if (out.empty() || out[0] != '/') {
                    LOGE("getLibraryPath: bad path token, skipping");
                    continue;
                }
                LOGI("getLibraryPath: path found: %s", out.c_str());
                fclose(fp);
                return true;
            }
        }
    }

    fclose(fp);
    LOGI("getLibraryPath: failed to find path for %s", name);
    return false;
}

static uintptr_t getModuleBase(const char *name) {
    LOGI("getModuleBase called with name: %s", name);

    FILE *fp = fopen("/proc/self/maps", "r");
    if (!fp) {
        LOGE("getModuleBase: fopen failed");
        return 0;
    }

    char line[1024];
    uintptr_t base = 0;

    LOGI("getModuleBase: scanning /proc/self/maps");
    while (fgets(line, sizeof(line), fp)) {
        if (strstr(line, name)) {
            base = strtoull(line, nullptr, 16);
            LOGI("getModuleBase: found base at 0x%lx", base);
            break;
        }
    }

    fclose(fp);
    if (!base) {
        LOGI("getModuleBase: failed to find base for %s", name);
    }
    return base;
}

struct Symbol {
    uint64_t offset = 0;
    uint64_t size = 0;
};

struct SymbolQuery {
    const char* target;
    bool exact;
    Symbol* out;
};

// Single-pass ELF symbol resolver to avoid scanning large Bluetooth symbol tables 12+ times.
static void findSymbols(const std::vector<uint8_t>& elf, SymbolQuery* queries, size_t count) {
    if (elf.size() < sizeof(Elf64_Ehdr) || count == 0) return;
    size_t remaining = 0;
    for (size_t k = 0; k < count; ++k) if (!queries[k].out->offset) ++remaining;
    if (remaining == 0) return;
    const auto* eh = reinterpret_cast<const Elf64_Ehdr*>(elf.data());
    if (memcmp(eh->e_ident, ELFMAG, SELFMAG) || eh->e_ident[EI_CLASS] != ELFCLASS64 ||
        eh->e_ident[EI_DATA] != ELFDATA2LSB || eh->e_machine != EM_AARCH64 ||
        eh->e_shentsize != sizeof(Elf64_Shdr) || eh->e_shoff > elf.size() ||
        eh->e_shnum > (elf.size() - eh->e_shoff) / sizeof(Elf64_Shdr)) return;
    const auto* sections = reinterpret_cast<const Elf64_Shdr*>(elf.data() + eh->e_shoff);
    for (size_t i = 0; i < eh->e_shnum && remaining > 0; ++i) {
        const auto& section = sections[i];
        if ((section.sh_type != SHT_SYMTAB && section.sh_type != SHT_DYNSYM) ||
            section.sh_link >= eh->e_shnum || section.sh_entsize != sizeof(Elf64_Sym) ||
            section.sh_offset > elf.size() || section.sh_size > elf.size() - section.sh_offset) continue;
        const auto& strings = sections[section.sh_link];
        if (strings.sh_offset > elf.size() || strings.sh_size > elf.size() - strings.sh_offset) continue;
        const auto* symbols = reinterpret_cast<const Elf64_Sym*>(elf.data() + section.sh_offset);
        const auto* names = reinterpret_cast<const char*>(elf.data() + strings.sh_offset);
        for (size_t j = 0; j < section.sh_size / sizeof(Elf64_Sym) && remaining > 0; ++j) {
            const auto& symbol = symbols[j];
            if (ELF64_ST_TYPE(symbol.st_info) != STT_FUNC || symbol.st_shndx == SHN_UNDEF ||
                symbol.st_name >= strings.sh_size) continue;
            const char* name = names + symbol.st_name;
            if (!memchr(name, 0, strings.sh_size - symbol.st_name)) continue;
            for (size_t k = 0; k < count; ++k) {
                if (queries[k].out->offset) continue;
                const bool matched = queries[k].exact
                    ? !strcmp(name, queries[k].target)
                    : strstr(name, queries[k].target) != nullptr;
                if (matched) {
                    LOGI("symbol %s @ 0x%llx size=%llu", name,
                         (unsigned long long)symbol.st_value, (unsigned long long)symbol.st_size);
                    *queries[k].out = {symbol.st_value, symbol.st_size};
                    --remaining;
                }
            }
        }
    }
}

// Both normal and mini-debug ELF tables are untrusted lengths. Require a full
// exact symbol for every SDP ABI; substring matching is retained only for chk.
[[maybe_unused]] static Symbol findSymbol(const std::vector<uint8_t>& elf, const char* target,
                         bool exact = true) {
    Symbol result{};
    SymbolQuery query{target, exact, &result};
    findSymbols(elf, &query, 1);
    return result;
}

static const uint8_t* symbolCode(const std::vector<uint8_t>& elf, Symbol symbol) {
    if (!symbol.offset || !symbol.size || elf.size() < sizeof(Elf64_Ehdr)) return nullptr;
    const auto* eh = reinterpret_cast<const Elf64_Ehdr*>(elf.data());
    if (eh->e_phentsize != sizeof(Elf64_Phdr) || eh->e_phoff > elf.size() ||
        eh->e_phnum > (elf.size() - eh->e_phoff) / sizeof(Elf64_Phdr)) return nullptr;
    const auto* headers = reinterpret_cast<const Elf64_Phdr*>(elf.data() + eh->e_phoff);
    for (size_t i = 0; i < eh->e_phnum; ++i) {
        const auto& h = headers[i];
        if (h.p_type != PT_LOAD || !(h.p_flags & PF_X) || symbol.offset < h.p_vaddr) continue;
        const uint64_t relative = symbol.offset - h.p_vaddr;
        if (relative > h.p_filesz || symbol.size > h.p_filesz - relative || h.p_offset > elf.size() ||
            relative > elf.size() - h.p_offset || symbol.size > elf.size() - h.p_offset - relative) continue;
        return elf.data() + h.p_offset + relative;
    }
    return nullptr;
}

static alarm_t* (*knownAlarmNew)(const char*, bool) = nullptr;
static void (*knownAlarmSet)(alarm_t*, uint64_t, void (*)(void*), void*, void*, bool) = nullptr;
static alarm_t* newKnownAlarm(const char* name) { return knownAlarmNew(name, false); }
static void setKnownAlarm(alarm_t* alarm, uint64_t delay, void (*callback)(void*), void* data) {
    knownAlarmSet(alarm, delay, callback, data, nullptr, true);
}

static bool installOneHook(void *target, void *replace, void **backup, const char *name) {
    if (!target) {
        LOGE("hook target missing for %s; leaving native path untouched", name);
        return false;
    }
    if (hook_func) {
        const int rc = hook_func(target, replace, backup);
        if (rc == 0) {
            LOGI("hooked %s via LSPosed hook_func", name);
            return true;
        }
        LOGE("LSPosed hook_func failed for %s rc=%d; safe fallback remains active", name, rc);
        return false;
    }
    // Fallback: our AArch64 inline hook (classic Xposed path has no native_init)
    int rc = a64_hook(target, replace, backup);
    if (rc != 0) {
        LOGE("a64_inline_hook failed for %s rc=%d; safe fallback remains active", name, rc);
    } else {
        LOGI("hooked %s via a64_inline_hook rc=%d", name, rc);
    }
    return rc == 0;
}

static bool hookLibrary(const char *libname) {
    if (sdpInstalled.load(std::memory_order_acquire) && loadHookOriginal(&original_l2c_fcr_chk_chan_modes)) return true;
    const uintptr_t existingBase = getModuleBase(libname);
    if (!existingBase) {
        LOGE("hookLibrary: getModuleBase failed");
        return false;
    }
    std::atomic<uintptr_t>* exhaustedSlot =
        !strcmp(libname, "libbluetooth_jni.so") ? &jniExhaustedBase :
        !strcmp(libname, "libbluetooth_qti.so") ? &qtiExhaustedBase : nullptr;
    if (exhaustedSlot && exhaustedSlot->load(std::memory_order_acquire) == existingBase) {
        return sdpInstalled.load(std::memory_order_acquire) ||
               loadHookOriginal(&original_l2c_fcr_chk_chan_modes) != nullptr;
    }
    LOGI("hookLibrary called with libname: %s hook_func=%p", libname, (void *) hook_func);

    std::string path;
    if (!getLibraryPath(libname, path)) {
        LOGE("Failed to locate %s", libname);
        return false;
    }
    LOGI("hookLibrary: located path: %s", path.c_str());

    int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) {
        LOGE("hookLibrary: open failed");
        return false;
    }

    struct stat st{};
    if (fstat(fd, &st) != 0) {
        LOGE("hookLibrary: fstat failed");
        close(fd);
        return false;
    }
    LOGI("hookLibrary: opened file, size: %lld", (long long) st.st_size);

    // 2026-10-20 审查 S2-4：读文件要**校验三件事**，否则下面全是野指针。
    //  ① st_size 至少得装下一个 Elf64_Ehdr；
    //  ② read() 的返回值要到位（短读 = 后半段是未初始化内存）；
    //  ③ e_ident 必须是 ELF magic、class 必须是 64 位、e_shoff/e_shnum/e_shstrndx 要落在文件内。
    // 旧代码三样都没做：空文件 / 被截断的 so / 非 ELF 文件都会让它直接解引用越界内存，
    // 而这段跑在 **uid 1002 的蓝牙宿主进程**里 —— 崩了就是"模块装上了但蓝牙挂了"。
    constexpr size_t kElfHeader = sizeof(Elf64_Ehdr);
    if (static_cast<size_t>(st.st_size) < kElfHeader) {
        LOGE("hookLibrary: file too small (%lld bytes)", (long long) st.st_size);
        close(fd);
        return false;
    }

    std::vector<uint8_t> file(static_cast<size_t>(st.st_size));
    size_t totalRead = 0;
    while (totalRead < file.size()) {
        const ssize_t n = read(fd, file.data() + totalRead, file.size() - totalRead);
        if (n < 0) {
            if (errno == EINTR) continue;
            LOGE("hookLibrary: read error (%d) after %zu of %zu", errno, totalRead, file.size());
            close(fd);
            return false;
        }
        if (n == 0) break;
        totalRead += static_cast<size_t>(n);
    }
    close(fd);
    if (totalRead != file.size()) {
        LOGE("hookLibrary: short read (%zu of %zu)", totalRead, file.size());
        return false;
    }

    if (file[0] != 0x7f || file[1] != 'E' || file[2] != 'L' || file[3] != 'F') {
        LOGE("hookLibrary: not an ELF file");
        return false;
    }
    if (file[4] != ELFCLASS64) {
        LOGE("hookLibrary: not ELF64 (class=%u)", (unsigned) file[4]);
        return false;
    }

    auto *eh = reinterpret_cast<Elf64_Ehdr *>(file.data());
    const uint64_t shoff = eh->e_shoff;
    const uint16_t shnum = eh->e_shnum;
    const uint16_t shstrndx = eh->e_shstrndx;
    if (eh->e_ident[EI_DATA] != ELFDATA2LSB || eh->e_machine != EM_AARCH64 ||
        eh->e_shentsize != sizeof(Elf64_Shdr) || shoff == 0 || shnum == 0 || shstrndx >= shnum ||
        shoff > file.size() || shnum > (file.size() - shoff) / sizeof(Elf64_Shdr)) {
        LOGE("hookLibrary: bogus section table (shoff=%llu shnum=%u shstrndx=%u file=%zu)",
             (unsigned long long) shoff, (unsigned) shnum, (unsigned) shstrndx, file.size());
        return false;
    }
    auto *shdr = reinterpret_cast<Elf64_Shdr *>(file.data() + shoff);

    // 2026-10-20 审查 S2-4（续）：节表内部的越界同样要挡。
    // 旧代码直接 file.data() + shdr[shstrndx].sh_offset 再 strcmp —— sh_offset 越界就是野读。
    const uint64_t shstrOff = shdr[shstrndx].sh_offset;
    const uint64_t shstrSize = shdr[shstrndx].sh_size;
    if (shstrOff >= file.size() || shstrSize == 0 || shstrSize > file.size() - shstrOff) {
        LOGE("hookLibrary: bogus .shstrtab (off=%llu size=%llu file=%zu)",
             (unsigned long long) shstrOff, (unsigned long long) shstrSize, file.size());
        return false;
    }
    const size_t shstrLimit = static_cast<size_t>(shstrSize);
    const char *shstr = reinterpret_cast<const char *>(file.data() + shstrOff);

    Symbol chk{};
    Symbol modern{};
    Symbol legacy{};
    Symbol recordApi{};
    Symbol init{};
    Symbol free{};
    Symbol cleanup{};
    Symbol alarmFree{};
    Symbol alarmNew{};
    Symbol alarmSet{};
    Symbol internalNew{};
    Symbol internalSet{};
    SymbolQuery queries[] = {
        {"l2c_fcr_chk_chan_modes", false, &chk},
        {"_Z22BTA_DmSetLocalDiRecordP15t_sdp_di_record", true, &modern},
        {"_Z22BTA_DmSetLocalDiRecordP15t_sdp_di_recordPj", true, &legacy},
        {"_Z20SDP_SetLocalDiRecordPK15t_sdp_di_recordPj", true, &recordApi},
        {"_Z8sdp_initv", true, &init},
        {"_Z8sdp_freev", true, &free},
        {"_Z13alarm_cleanupv", true, &cleanup},
        {"_Z10alarm_freeP7alarm_t", true, &alarmFree},
        {"_Z9alarm_newPKc", true, &alarmNew},
        {"_Z18alarm_set_on_mloopP7alarm_tmPFvPvES1_", true, &alarmSet},
        // Only this exact LTO clone has been inspected in the captured current ROM.
        {"_ZL18alarm_new_internalPKcb.llvm.18346387527545098210", true, &internalNew},
        {"_ZL18alarm_set_internalP7alarm_tmPFvPvES1_P13fixed_queue_tb.llvm.18346387527545098210", true, &internalSet},
    };
    constexpr size_t queryCount = sizeof(queries) / sizeof(queries[0]);

    for (int i = 0; i < eh->e_shnum; ++i) {
        // sh_name 是 .shstrtab 内的偏移，必须先确认它没越过该节的长度。
        if (shdr[i].sh_name >= shstrLimit) continue;
        if (!memchr(shstr + shdr[i].sh_name, 0, shstrLimit - shdr[i].sh_name)) continue;
        if (!strcmp(shstr + shdr[i].sh_name, ".gnu_debugdata")) {
            LOGI("hookLibrary: found .gnu_debugdata section");

            if (shdr[i].sh_offset > file.size() || shdr[i].sh_size > file.size() - shdr[i].sh_offset) {
                LOGE("hookLibrary: .gnu_debugdata out of bounds (off=%llu size=%llu file=%zu)",
                     (unsigned long long) shdr[i].sh_offset,
                     (unsigned long long) shdr[i].sh_size, file.size());
                return false;
            }
            // Decompress directly from file buffer without copying compressed debugdata onto the heap.
            std::vector<uint8_t> debugSymbols;
            if (decompressXZ(file.data() + shdr[i].sh_offset, static_cast<size_t>(shdr[i].sh_size), debugSymbols)) {
                findSymbols(debugSymbols, queries, queryCount);
            } else {
                LOGE("debugdata decompress failed");
            }

            break;
        }
    }

    findSymbols(file, queries, queryCount);
    const uint64_t chk_offset = chk.offset;
    const bool publicDispatch = symbolCode(file, alarmNew) && symbolCode(file, alarmSet);
    const bool knownDispatch = symbolCode(file, internalNew) && symbolCode(file, internalSet);
    const bool recordLayout = hasSdpRecordLayout(symbolCode(file, recordApi), recordApi.size);
    const bool modernAbi = modern.offset && !legacy.offset &&
        hasModernSdpBooleanReturn(symbolCode(file, modern), modern.size);
    const bool legacyAbi = symbolCode(file, legacy) && !modern.offset;
    const uint64_t sdp_offset = modernAbi ? modern.offset : legacyAbi ? legacy.offset : 0;
    const bool lifecycle = symbolCode(file, init) && symbolCode(file, free) &&
        symbolCode(file, cleanup) && symbolCode(file, alarmFree);
    const bool completeRoute = recordLayout && sdp_offset && lifecycle && (publicDispatch || knownDispatch);
    // Release the multi-megabyte ELF buffer before installing hooks.
    std::vector<uint8_t>().swap(file);

    uintptr_t base = existingBase;

    bool any = false;
    if (chk_offset && !loadHookOriginal(&original_l2c_fcr_chk_chan_modes)) {
        bool expected = false;
        if (chkInstallClaimed.compare_exchange_strong(expected, true)) {
            void *target = reinterpret_cast<void *>(base + chk_offset);
            bool ok = installOneHook(target, (void *) fake_l2c_fcr_chk_chan_modes,
                                     (void **) &original_l2c_fcr_chk_chan_modes, "chk");
            any |= ok;
            // 装失败要放掉占位，让后续重试（C10 的有界重试依赖这一点）还能再试一次。
            if (!ok) chkInstallClaimed.store(false);
        } else {
            LOGI("chk install already claimed by another thread; skipping duplicate install");
        }
    }

    if (completeRoute && !sdpInstalled.load(std::memory_order_acquire)) {
        bool expected = false;
        if (sdpInstallClaimed.compare_exchange_strong(expected, true)) {
            const uintptr_t owner = sdpOwnerBase.load();
            if (owner && owner != base) {
                sdpInstallClaimed.store(false);
                LOGE("VendorID already bound to another stack library; refusing mixed lifecycle");
                return loadHookOriginal(&original_l2c_fcr_chk_chan_modes) != nullptr;
            }
            const auto address = [&](Symbol symbol) { return reinterpret_cast<void*>(base + symbol.offset); };
            if (!owner) {
                // Populate dispatcher pointers once, before any lifecycle hook.
                // Partial-install retries never rewrite pointers read by hooks.
                sdpPlatform.alarmFree = reinterpret_cast<decltype(sdpPlatform.alarmFree)>(address(alarmFree));
                if (publicDispatch) {
                    sdpPlatform.alarmNew = reinterpret_cast<decltype(sdpPlatform.alarmNew)>(address(alarmNew));
                    sdpPlatform.alarmSet = reinterpret_cast<decltype(sdpPlatform.alarmSet)>(address(alarmSet));
                } else {
                    knownAlarmNew = reinterpret_cast<decltype(knownAlarmNew)>(address(internalNew));
                    knownAlarmSet = reinterpret_cast<decltype(knownAlarmSet)>(address(internalSet));
                    sdpPlatform.alarmNew = newKnownAlarm;
                    sdpPlatform.alarmSet = setKnownAlarm;
                }
                sdpOwnerBase.store(base);
            }
            // Hook lifecycle first. A partial installation can retry safely;
            // record rewriting is not installed until every boundary exists.
            bool ok = loadHookOriginal(&sdpPlatform.init) || installOneHook(address(init), (void*)fake_sdp_init,
                (void**)&sdpPlatform.init, "sdp_init");
            ok = ok && (loadHookOriginal(&sdpPlatform.free) || installOneHook(address(free), (void*)fake_sdp_free,
                (void**)&sdpPlatform.free, "sdp_free"));
            ok = ok && (loadHookOriginal(&sdpPlatform.cleanup) || installOneHook(address(cleanup), (void*)fake_alarm_cleanup,
                (void**)&sdpPlatform.cleanup, "alarm_cleanup"));
            if (ok && modernAbi) ok = installOneHook(address(modern),
                (void*)fake_BTA_DmSetLocalDiRecordModern, (void**)&sdpPlatform.modern, "sdp(bool)");
            else if (ok) ok = installOneHook(address(legacy),
                (void*)fake_BTA_DmSetLocalDiRecordLegacy, (void**)&sdpPlatform.legacy, "sdp(status)");
            sdpInstalled.store(ok, std::memory_order_release);
            any |= ok;
            if (!ok) sdpInstallClaimed.store(false);
        } else {
            LOGI("sdp install already claimed by another thread; skipping duplicate install");
        }
    }

    const bool sdpReady = sdpInstalled.load(std::memory_order_acquire);
    const bool chkReady = loadHookOriginal(&original_l2c_fcr_chk_chan_modes) != nullptr;
    const bool installed = sdpReady || chkReady;
    const bool noMoreWorkHere = (!chk_offset || chkReady) && (!completeRoute || sdpReady);
    if (exhaustedSlot && noMoreWorkHere) {
        exhaustedSlot->store(base, std::memory_order_release);
    }
    if (!completeRoute && !sdpReady) {
        LOGE("VendorID route unsupported: abi=%d layout=%d lifecycle=%d dispatch=%d; basic Bluetooth unchanged",
             sdp_offset ? 1 : 0, recordLayout ? 1 : 0,
             lifecycle ? 1 : 0,
             publicDispatch || knownDispatch ? 1 : 0);
    }
    if (!installed) LOGE("hookLibrary %s: no hook installed", libname);
    else LOGI("hookLibrary %s: hooks present chk=%d sdp=%d new=%d", libname,
              chkReady ? 1 : 0, sdpReady ? 1 : 0, any ? 1 : 0);
    return installed;
}

static void on_library_loaded(const char *name, void *) {
    if (!name || !isProfileProcess()) return;

    if (strstr(name, "libbluetooth_jni.so")) {
        LOGI("Bluetooth JNI loaded");
        hookLibrary("libbluetooth_jni.so");
    }

    if (strstr(name, "libbluetooth_qti.so")) {
        LOGI("Bluetooth QTI loaded");
        hookLibrary("libbluetooth_qti.so");
    }
}

/** Try hooking already-loaded bluetooth libs (apex path loads before module inject). */
static void tryHookAlreadyLoaded() {
    if (!isProfileProcess()) return;
    LOGI("tryHookAlreadyLoaded: attempting libbluetooth_jni / qti");
    bool ok = hookLibrary("libbluetooth_jni.so");
    LOGI("tryHookAlreadyLoaded jni=%d", ok ? 1 : 0);
    if (!sdpInstalled.load(std::memory_order_acquire)) {
        ok = hookLibrary("libbluetooth_qti.so");
        LOGI("tryHookAlreadyLoaded qti=%d", ok ? 1 : 0);
    }
}

extern "C" [[gnu::visibility("default")]]
[[gnu::used]]
NativeOnModuleLoaded native_init(const NativeAPIEntries *entries) {
    LOGI("native_init called with entries: %p", entries);
    if (entries) {
        hook_func = (HookFunType) entries->hook_func;
    }
    LOGI("HyperPodsNativeHook initialized, sdp hook enabled: %d hook_func=%p",
         isSdpHookEnabled(), (void *) hook_func);
    // Critical on HyperOS / BT apex: libbluetooth_jni.so is usually already mapped
    // before the module injects, so on_library_loaded never fires for it.
    tryHookAlreadyLoaded();
    return on_library_loaded;
}

// Optional VendorID spoof, enabled only after the authenticated desired state arrives.
extern "C" JNIEXPORT void JNICALL
Java_me_hyperpods_bridge_xposed_NativeBridge_setSdpHook(JNIEnv *, jobject thiz,
                                                        jboolean enable) {
    LOGI("setSdpHook called with enable: %d", enable);
    setSdpDesired(enable == JNI_TRUE);
    // Retry install if native_init already ran and lib is present
    tryHookAlreadyLoaded();
}

/** A loaded hook is not evidence that the stack accepted the current SDP identity. */
extern "C" JNIEXPORT jboolean JNICALL
Java_me_hyperpods_bridge_xposed_NativeBridge_isSdpRewriteApplied(JNIEnv *, jobject) {
    return sdpInstalled.load(std::memory_order_acquire) && sdpRewriteApplied() ? JNI_TRUE : JNI_FALSE;
}

/** Java can force a re-attempt after loadLibrary (when native_init ran first). */
extern "C" JNIEXPORT jboolean JNICALL
Java_me_hyperpods_bridge_xposed_NativeBridge_installHooksNow(JNIEnv *, jobject thiz) {
    LOGI("installHooksNow hook_func=%p sdp_installed=%d",
         (void *) hook_func, sdpInstalled.load() ? 1 : 0);
    // Works with LSPosed hook_func OR a64_inline_hook fallback
    tryHookAlreadyLoaded();
    jboolean ok = sdpInstalled.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
    LOGI("installHooksNow result=%d", ok);
    return ok;
}

// Wait for the module preference before rewriting SDP records.
static void __attribute__((constructor)) hyperpods_default_sdp() {
    // Java applies the desired preference only after the independent pause gate is known.
    // Runtime state is function-local and begins disabled; do not reset a live generation here.
    LOGI("constructor: enableSdpHook=false (waiting for authenticated preference)");
}
