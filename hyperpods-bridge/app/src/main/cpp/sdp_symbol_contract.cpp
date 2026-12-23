#include "sdp_symbol_contract.h"
#include <cstring>

bool hasSdpRecordLayout(const uint8_t* code, size_t size) {
    if (!code || size < 4) return false;
    // Follow the argument's MOV aliases and constant address adjustments. Calls
    // invalidate caller-saved registers. Only field reads from that tracked
    // record qualify; each string read needs its own nearby length bound.
    int64_t base[32];
    for (auto& value : base) value = -1;
    base[0] = 0;
    unsigned fields = 0;
    unsigned strings = 0;
    unsigned recentString = 0;
    size_t stringAt = 0;
    for (size_t offset = 0; offset + 4 <= size; offset += 4) {
        uint32_t word;
        std::memcpy(&word, code + offset, 4);
        const unsigned dest = word & 31U;
        const unsigned source = (word >> 5U) & 31U;
        if ((word & 0xffe0ffe0U) == 0xaa0003e0U) { // mov Xd,Xm
            base[dest] = base[(word >> 16U) & 31U];
        } else if ((word & 0xff800000U) == 0x91000000U) { // add Xd,Xn,#imm
            const unsigned shift = (word & (1U << 22U)) ? 12U : 0U;
            base[dest] = base[source] < 0 ? -1 : base[source] + (((word >> 10U) & 0xfffU) << shift);
        } else if ((word & 0xfc000000U) == 0x94000000U) { // bl
            for (unsigned reg = 0; reg <= 18; ++reg) base[reg] = -1;
        } else if ((word & 0xffc00000U) == 0x39400000U ||
                   (word & 0xffe00c00U) == 0x38400c00U) { // ldrb, or ldrb pre-index
            const bool preindex = (word & 0xffe00c00U) == 0x38400c00U;
            int displacement = static_cast<int>((word >> 10U) & 0xfffU);
            if (preindex) { displacement = static_cast<int>((word >> 12U) & 0x1ffU); if (displacement & 0x100) displacement -= 0x200; }
            const int64_t address = base[source] < 0 ? -1 : base[source] + displacement;
            if (preindex) base[source] = address;
            if (address == 8) fields |= 16;
            const unsigned bit = address == 9 ? 1U : address == 409 ? 2U : address == 809 ? 4U : 0U;
            if (bit) { recentString = bit; stringAt = offset; }
            base[dest] = -1;
        } else if ((word & 0xffc00000U) == 0x79400000U) { // ldrh numeric field
            const int64_t address = base[source] < 0 ? -1 : base[source] + 2 * ((word >> 10U) & 0xfffU);
            if (address == 0) fields |= 1;
            if (address == 2) fields |= 2;
            if (address == 4) fields |= 4;
            if (address == 6) fields |= 8;
            base[dest] = -1;
        } else if ((word & 0x3a000000U) == 0x28000000U) { // load/store pair
            if (word & (1U << 22U)) {
                base[dest] = -1;
                base[(word >> 10U) & 31U] = -1;
            }
            if (word & (1U << 23U)) base[source] = -1; // pre/post-index writeback
        } else if ((word & 0x3a000000U) == 0x38000000U) { // other scalar loads/stores
            if (word & (1U << 22U)) base[dest] = -1;
            if (!(word & (1U << 24U)) && !(word & (1U << 21U)) &&
                (word & (1U << 10U))) base[source] = -1;
        } else if ((word & 0xfffffc1fU) == 0xd63f0000U) { // blr
            for (unsigned reg = 0; reg <= 18; ++reg) base[reg] = -1;
        } else if ((word & 0xfc000000U) == 0x14000000U || // b
                   (word & 0xff000010U) == 0x54000000U || // b.cond
                   (word & 0x7e000000U) == 0x34000000U || // cbz/cbnz
                   (word & 0x7e000000U) == 0x36000000U || // tbz/tbnz
                   (word & 0xfffffc1fU) == 0xd61f0000U || // br
                   (word & 0xfffffc1fU) == 0xd65f0000U) { // ret
            // Branch operands are reads, not assignments to their low-bit register.
        } else {
            // Unrecognized operations cannot retain record provenance in their
            // destination. In particular, a load/ADRP/mov-immediate replacing an
            // alias must not make later unrelated field offsets look valid.
            base[dest] = -1;
        }
        base[31] = -1; // SP/ZR is never a record alias.
        // cmp Xn,#400 (or Wn) in the just-observed string's bounds check.
        if ((word & 0x7ffffc1fU) == 0x7106401fU && recentString && offset - stringAt <= 32) {
            strings |= recentString;
            recentString = 0;
        }
    }
    return fields == 31 && strings == 7;
}

bool hasModernSdpBooleanReturn(const uint8_t* code, size_t size) {
    if (!code) return false;
    for (size_t offset = 0; offset + 8 <= size; offset += 4) {
        uint32_t word, next;
        std::memcpy(&word, code + offset, 4);
        std::memcpy(&next, code + offset + 4, 4);
        if (word == 0x72003c08U && next == 0x1a9f17e0U) return true; // uint16 SDP status -> bool
    }
    return false;
}
