package me.hyperpods.bridge.protocol.utils

/**
 * Zero-allocation Bluetooth MAC address validation/parsing and FIPS-197 AES-128
 * single-block encryption for Bluetooth Core Spec `e()` / `ah()` / RPA resolution.
 *
 * Eliminates per-packet Regex compilation, String.split/List boxing, JCA Cipher provider
 * lookups, SecretKeySpec copies, and redundant AES key-schedule expansions on the 24/7
 * BLE advertisement path without retaining key material in static caches.
 */
internal object FastBleCrypto {
    private val SBOX = intArrayOf(
        0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
        0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
        0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
        0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
        0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
        0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
        0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
        0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
        0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
        0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
        0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
        0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
        0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
        0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
        0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
        0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16
    )

    private val RCON = intArrayOf(
        0x01000000, 0x02000000, 0x04000000, 0x08000000, 0x10000000,
        0x20000000, 0x40000000, 0x80000000.toInt(), 0x1b000000, 0x36000000
    )

    private val TE0 = IntArray(256)
    private val TE1 = IntArray(256)
    private val TE2 = IntArray(256)
    private val TE3 = IntArray(256)

    init {
        for (i in 0 until 256) {
            val s = SBOX[i]
            val s2 = ((s shl 1) xor (if ((s and 0x80) != 0) 0x1b else 0)) and 0xff
            val s3 = s2 xor s
            val t0 = (s2 shl 24) or (s shl 16) or (s shl 8) or s3
            TE0[i] = t0
            TE1[i] = Integer.rotateRight(t0, 8)
            TE2[i] = Integer.rotateRight(t0, 16)
            TE3[i] = Integer.rotateRight(t0, 24)
        }
    }

    private val scratchRoundKeys = object : ThreadLocal<IntArray>() {
        override fun initialValue(): IntArray = IntArray(44)
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun hexVal(c: Char): Int = when {
        c in '0'..'9' -> c.code - '0'.code
        c in 'A'..'F' -> c.code - 'A'.code + 10
        c in 'a'..'f' -> c.code - 'a'.code + 10
        else -> -1
    }

    /** Exact equivalent of `Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}").matches(value)` with 0 allocations. */
    fun isMacAddress(value: String): Boolean {
        if (value.length != 17) return false
        if (value[2] != ':' || value[5] != ':' || value[8] != ':' ||
            value[11] != ':' || value[14] != ':'
        ) return false
        return hexVal(value[0]) >= 0 && hexVal(value[1]) >= 0 &&
            hexVal(value[3]) >= 0 && hexVal(value[4]) >= 0 &&
            hexVal(value[6]) >= 0 && hexVal(value[7]) >= 0 &&
            hexVal(value[9]) >= 0 && hexVal(value[10]) >= 0 &&
            hexVal(value[12]) >= 0 && hexVal(value[13]) >= 0 &&
            hexVal(value[15]) >= 0 && hexVal(value[16]) >= 0
    }

    /** Exact uppercase MAC check without trimming; returns the original instance when already uppercase. */
    fun normalizeExactMac(value: String?, rejectZero: Boolean = false): String? {
        if (value == null || value.length != 17) return null
        if (value[2] != ':' || value[5] != ':' || value[8] != ':' ||
            value[11] != ':' || value[14] != ':'
        ) return null
        var needsUpper = false
        var allZero = true
        var i = 0
        while (i < 17) {
            val c = value[i]
            if (i == 2 || i == 5 || i == 8 || i == 11 || i == 14) {
                i++
                continue
            }
            val v = hexVal(c)
            if (v < 0) return null
            if (v != 0) allZero = false
            if (c in 'a'..'f') needsUpper = true
            i++
        }
        if (rejectZero && allZero) return null
        if (!needsUpper) return value
        val chars = CharArray(17)
        for (j in 0 until 17) {
            val c = value[j]
            chars[j] = if (c in 'a'..'f') (c.code - 32).toChar() else c
        }
        return String(chars)
    }

    /** Trims leading/trailing whitespace (same as Kotlin `String.trim()`), validates MAC, returns uppercase. */
    fun normalizeTrimmedMac(value: String?, rejectZero: Boolean = false): String? {
        if (value == null) return null
        var start = 0
        var end = value.length
        while (start < end && value[start] <= ' ') start++
        while (end > start && value[end - 1] <= ' ') end--
        if (end - start != 17) return null
        if (start == 0 && end == value.length) return normalizeExactMac(value, rejectZero)
        if (value[start + 2] != ':' || value[start + 5] != ':' || value[start + 8] != ':' ||
            value[start + 11] != ':' || value[start + 14] != ':'
        ) return null
        val chars = CharArray(17)
        var allZero = true
        for (i in 0 until 17) {
            val c = value[start + i]
            if (i == 2 || i == 5 || i == 8 || i == 11 || i == 14) {
                chars[i] = ':'
                continue
            }
            val v = hexVal(c)
            if (v < 0) return null
            if (v != 0) allZero = false
            chars[i] = if (c in 'a'..'f') (c.code - 32).toChar() else c
        }
        if (rejectZero && allZero) return null
        return String(chars)
    }

    /** Parses a 17-char MAC `AA:BB:CC:DD:EE:FF` into a 48-bit non-negative Long, or -1L if invalid. */
    fun parseMacToLong(address: String): Long {
        if (address.length != 17) return -1L
        if (address[2] != ':' || address[5] != ':' || address[8] != ':' ||
            address[11] != ':' || address[14] != ':'
        ) return -1L
        val h0 = hexVal(address[0]); val l0 = hexVal(address[1])
        val h1 = hexVal(address[3]); val l1 = hexVal(address[4])
        val h2 = hexVal(address[6]); val l2 = hexVal(address[7])
        val h3 = hexVal(address[9]); val l3 = hexVal(address[10])
        val h4 = hexVal(address[12]); val l4 = hexVal(address[13])
        val h5 = hexVal(address[15]); val l5 = hexVal(address[16])
        if ((h0 or l0 or h1 or l1 or h2 or l2 or h3 or l3 or h4 or l4 or h5 or l5) < 0) return -1L
        val b0 = (h0 shl 4) or l0
        val b1 = (h1 shl 4) or l1
        val b2 = (h2 shl 4) or l2
        val b3 = (h3 shl 4) or l3
        val b4 = (h4 shl 4) or l4
        val b5 = (h5 shl 4) or l5
        return (b0.toLong() shl 40) or (b1.toLong() shl 32) or (b2.toLong() shl 24) or
            (b3.toLong() shl 16) or (b4.toLong() shl 8) or b5.toLong()
    }

    /** Writes reversed 6-byte MAC directly into [out] starting at [offset] (used by AACP smart-routing packets). */
    fun parseMacReversedInto(address: String, out: ByteArray, offset: Int = 0): Boolean {
        val mac = parseMacToLong(address)
        if (mac < 0L) return false
        out[offset] = (mac and 0xffL).toByte()
        out[offset + 1] = ((mac ushr 8) and 0xffL).toByte()
        out[offset + 2] = ((mac ushr 16) and 0xffL).toByte()
        out[offset + 3] = ((mac ushr 24) and 0xffL).toByte()
        out[offset + 4] = ((mac ushr 32) and 0xffL).toByte()
        out[offset + 5] = ((mac ushr 40) and 0xffL).toByte()
        return true
    }

    /** Expands a 16-byte Bluetooth LE key (reversed to AES big-endian order) into 44 AES-128 round words. */
    fun expandReversedKey(keyLe: ByteArray, rk: IntArray) {
        rk[0] = ((keyLe[15].toInt() and 0xff) shl 24) or ((keyLe[14].toInt() and 0xff) shl 16) or
            ((keyLe[13].toInt() and 0xff) shl 8) or (keyLe[12].toInt() and 0xff)
        rk[1] = ((keyLe[11].toInt() and 0xff) shl 24) or ((keyLe[10].toInt() and 0xff) shl 16) or
            ((keyLe[9].toInt() and 0xff) shl 8) or (keyLe[8].toInt() and 0xff)
        rk[2] = ((keyLe[7].toInt() and 0xff) shl 24) or ((keyLe[6].toInt() and 0xff) shl 16) or
            ((keyLe[5].toInt() and 0xff) shl 8) or (keyLe[4].toInt() and 0xff)
        rk[3] = ((keyLe[3].toInt() and 0xff) shl 24) or ((keyLe[2].toInt() and 0xff) shl 16) or
            ((keyLe[1].toInt() and 0xff) shl 8) or (keyLe[0].toInt() and 0xff)
        val sbox = SBOX
        val rcon = RCON
        var base = 0
        for (round in 0 until 10) {
            val prev = rk[base + 3]
            val subRot = (sbox[(prev ushr 16) and 0xff] shl 24) or
                (sbox[(prev ushr 8) and 0xff] shl 16) or
                (sbox[prev and 0xff] shl 8) or
                sbox[(prev ushr 24) and 0xff]
            val w0 = rk[base] xor subRot xor rcon[round]
            val w1 = rk[base + 1] xor w0
            val w2 = rk[base + 2] xor w1
            val w3 = rk[base + 3] xor w2
            rk[base + 4] = w0
            rk[base + 5] = w1
            rk[base + 6] = w2
            rk[base + 7] = w3
            base += 4
        }
    }

    /**
     * Computes the final 32-bit word `c3` of AES-128-ECB encryption of `[0..0, prand24]`
     * where `prand24 = (b0 << 16) | (b1 << 8) | b2`. The low 24 bits equal Bluetooth Core `ah()`.
     */
    fun encryptAhWord(rk: IntArray, prand24: Int): Int {
        val te0 = TE0
        val te1 = TE1
        val te2 = TE2
        val te3 = TE3
        var s0 = rk[0]
        var s1 = rk[1]
        var s2 = rk[2]
        var s3 = prand24 xor rk[3]
        var r = 4
        while (r < 40) {
            val t0 = te0[(s0 ushr 24) and 0xff] xor te1[(s1 ushr 16) and 0xff] xor
                te2[(s2 ushr 8) and 0xff] xor te3[s3 and 0xff] xor rk[r]
            val t1 = te0[(s1 ushr 24) and 0xff] xor te1[(s2 ushr 16) and 0xff] xor
                te2[(s3 ushr 8) and 0xff] xor te3[s0 and 0xff] xor rk[r + 1]
            val t2 = te0[(s2 ushr 24) and 0xff] xor te1[(s3 ushr 16) and 0xff] xor
                te2[(s0 ushr 8) and 0xff] xor te3[s1 and 0xff] xor rk[r + 2]
            val t3 = te0[(s3 ushr 24) and 0xff] xor te1[(s0 ushr 16) and 0xff] xor
                te2[(s1 ushr 8) and 0xff] xor te3[s2 and 0xff] xor rk[r + 3]
            s0 = t0; s1 = t1; s2 = t2; s3 = t3
            r += 4
        }
        val sbox = SBOX
        return ((sbox[(s3 ushr 24) and 0xff] shl 24) or
            (sbox[(s0 ushr 16) and 0xff] shl 16) or
            (sbox[(s1 ushr 8) and 0xff] shl 8) or
            sbox[s2 and 0xff]) xor rk[43]
    }

    /** Full 16-byte Bluetooth Core `e(keyLe, dataLe)` -> reversed AES-128 block output. */
    fun encryptBlockReversed(keyLe: ByteArray, dataLe: ByteArray): ByteArray {
        val rk = scratchRoundKeys.get()!!
        try {
            expandReversedKey(keyLe, rk)
            val te0 = TE0
            val te1 = TE1
            val te2 = TE2
            val te3 = TE3
            var s0 = (((dataLe[15].toInt() and 0xff) shl 24) or ((dataLe[14].toInt() and 0xff) shl 16) or
                ((dataLe[13].toInt() and 0xff) shl 8) or (dataLe[12].toInt() and 0xff)) xor rk[0]
            var s1 = (((dataLe[11].toInt() and 0xff) shl 24) or ((dataLe[10].toInt() and 0xff) shl 16) or
                ((dataLe[9].toInt() and 0xff) shl 8) or (dataLe[8].toInt() and 0xff)) xor rk[1]
            var s2 = (((dataLe[7].toInt() and 0xff) shl 24) or ((dataLe[6].toInt() and 0xff) shl 16) or
                ((dataLe[5].toInt() and 0xff) shl 8) or (dataLe[4].toInt() and 0xff)) xor rk[2]
            var s3 = (((dataLe[3].toInt() and 0xff) shl 24) or ((dataLe[2].toInt() and 0xff) shl 16) or
                ((dataLe[1].toInt() and 0xff) shl 8) or (dataLe[0].toInt() and 0xff)) xor rk[3]
            var r = 4
            while (r < 40) {
                val t0 = te0[(s0 ushr 24) and 0xff] xor te1[(s1 ushr 16) and 0xff] xor
                    te2[(s2 ushr 8) and 0xff] xor te3[s3 and 0xff] xor rk[r]
                val t1 = te0[(s1 ushr 24) and 0xff] xor te1[(s2 ushr 16) and 0xff] xor
                    te2[(s3 ushr 8) and 0xff] xor te3[s0 and 0xff] xor rk[r + 1]
                val t2 = te0[(s2 ushr 24) and 0xff] xor te1[(s3 ushr 16) and 0xff] xor
                    te2[(s0 ushr 8) and 0xff] xor te3[s1 and 0xff] xor rk[r + 2]
                val t3 = te0[(s3 ushr 24) and 0xff] xor te1[(s0 ushr 16) and 0xff] xor
                    te2[(s1 ushr 8) and 0xff] xor te3[s2 and 0xff] xor rk[r + 3]
                s0 = t0; s1 = t1; s2 = t2; s3 = t3
                r += 4
            }
            val sbox = SBOX
            val c0 = ((sbox[(s0 ushr 24) and 0xff] shl 24) or (sbox[(s1 ushr 16) and 0xff] shl 16) or
                (sbox[(s2 ushr 8) and 0xff] shl 8) or sbox[s3 and 0xff]) xor rk[40]
            val c1 = ((sbox[(s1 ushr 24) and 0xff] shl 24) or (sbox[(s2 ushr 16) and 0xff] shl 16) or
                (sbox[(s3 ushr 8) and 0xff] shl 8) or sbox[s0 and 0xff]) xor rk[41]
            val c2 = ((sbox[(s2 ushr 24) and 0xff] shl 24) or (sbox[(s3 ushr 16) and 0xff] shl 16) or
                (sbox[(s0 ushr 8) and 0xff] shl 8) or sbox[s1 and 0xff]) xor rk[42]
            val c3 = ((sbox[(s3 ushr 24) and 0xff] shl 24) or (sbox[(s0 ushr 16) and 0xff] shl 16) or
                (sbox[(s1 ushr 8) and 0xff] shl 8) or sbox[s2 and 0xff]) xor rk[43]
            val out = ByteArray(16)
            out[0] = (c3 and 0xff).toByte()
            out[1] = ((c3 ushr 8) and 0xff).toByte()
            out[2] = ((c3 ushr 16) and 0xff).toByte()
            out[3] = ((c3 ushr 24) and 0xff).toByte()
            out[4] = (c2 and 0xff).toByte()
            out[5] = ((c2 ushr 8) and 0xff).toByte()
            out[6] = ((c2 ushr 16) and 0xff).toByte()
            out[7] = ((c2 ushr 24) and 0xff).toByte()
            out[8] = (c1 and 0xff).toByte()
            out[9] = ((c1 ushr 8) and 0xff).toByte()
            out[10] = ((c1 ushr 16) and 0xff).toByte()
            out[11] = ((c1 ushr 24) and 0xff).toByte()
            out[12] = (c0 and 0xff).toByte()
            out[13] = ((c0 ushr 8) and 0xff).toByte()
            out[14] = ((c0 ushr 16) and 0xff).toByte()
            out[15] = ((c0 ushr 24) and 0xff).toByte()
            return out
        } finally {
            rk.fill(0)
        }
    }

    /** Stateless RPA verification with 0 heap allocations and 0 retained key material. */
    fun verifiesRpaStateless(address: String, keyLe: ByteArray, requireRpaPrefix: Boolean): Boolean {
        if (keyLe.size != 16) return false
        val mac = parseMacToLong(address)
        if (mac < 0L) return false
        if (requireRpaPrefix && (((mac ushr 40).toInt() and 0xC0) != 0x40)) return false
        val prand24 = (mac ushr 24).toInt() and 0x00ffffff
        val expectedHash24 = mac.toInt() and 0x00ffffff
        val rk = scratchRoundKeys.get()!!
        return try {
            expandReversedKey(keyLe, rk)
            (encryptAhWord(rk, prand24) and 0x00ffffff) == expectedHash24
        } finally {
            rk.fill(0)
        }
    }

    /**
     * Scoped RPA verifier bound to one paired IRK's lifetime.
     * Pre-expands the AES-128 round keys once and keeps a tiny direct-mapped 64-entry
     * primitive cache for repeated advertisements; [destroy] wipes every round key and cache slot.
     */
    internal class ScopedRpaVerifier(keyLe: ByteArray) {
        private val rk = IntArray(44)
        private val cacheMacs = LongArray(CACHE_SIZE) { -1L }
        private val cacheVerdicts = ByteArray(CACHE_SIZE)
        @Volatile private var destroyed = false

        init {
            require(keyLe.size == 16) { "IRK must be 16 bytes" }
            expandReversedKey(keyLe, rk)
        }

        @Synchronized
        fun verifies(address: String): Boolean {
            if (destroyed) return false
            val mac = parseMacToLong(address)
            if (mac < 0L) return false
            if (((mac ushr 40).toInt() and 0xC0) != 0x40) return false
            val slot = ((mac xor (mac ushr 17) xor (mac ushr 33)).toInt()) and CACHE_MASK
            if (cacheMacs[slot] == mac) {
                val cached = cacheVerdicts[slot].toInt()
                if (cached != 0) return cached == VERDICT_TRUE
            }
            val prand24 = (mac ushr 24).toInt() and 0x00ffffff
            val expectedHash24 = mac.toInt() and 0x00ffffff
            val ok = (encryptAhWord(rk, prand24) and 0x00ffffff) == expectedHash24
            cacheMacs[slot] = mac
            cacheVerdicts[slot] = (if (ok) VERDICT_TRUE else VERDICT_FALSE).toByte()
            return ok
        }

        @Synchronized
        fun destroy() {
            destroyed = true
            rk.fill(0)
            cacheMacs.fill(-1L)
            cacheVerdicts.fill(0)
        }

        private companion object {
            const val CACHE_SIZE = 64
            const val CACHE_MASK = CACHE_SIZE - 1
            const val VERDICT_FALSE = 1
            const val VERDICT_TRUE = 2
        }
    }
}
