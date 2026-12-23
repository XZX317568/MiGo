package me.hyperpods.bridge.protocol.bluetooth

import org.junit.Assert.*
import org.junit.Test

class PeerDisplayIdentityParserTest {
    private val address = "12:34:56:78:9A:BC"
    private fun string(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return (if (bytes.size <= 32) byteArrayOf((0x40 + bytes.size).toByte())
            else byteArrayOf(0x61, bytes.size.toByte())) + bytes
    }
    private fun response(vararg pairs: Pair<String, ByteArray>): ByteArray {
        val body = byteArrayOf(1, (0xE0 + pairs.size).toByte()) +
            pairs.fold(byteArrayOf()) { out, (key, value) -> out + string(key) + value }
        return byteArrayOf(4, 0, 4, 0, 0x11, 0, 0xBC.toByte(), 0x9A.toByte(),
            0x78, 0x56, 0x34, 0x12, body.size.toByte(), (body.size ushr 8).toByte()) + body
    }
    private fun valid(name: String = "iPhone") = response("btAddress" to string(address), "btName" to string(name))
    @Test fun namesComeFromBoundFieldsIncludingUnicodeAndLongStrings() {
        for (name in listOf("iPhone", "小明的 iPhone", "这是一个超过三十二字节的设备名称"))
            assertEquals(PeerDisplayIdentity(address, name), PeerDisplayIdentityParser.parse(valid(name)))
        assertEquals("Desk phone", PeerDisplayIdentityParser.parse(response("playingApp" to string("Mac music"),
            "btName" to string("Desk phone"), "btAddress" to string(address)))?.name)
    }
    @Test fun missingDuplicateOrMismatchedIdentityNeverGetsAName() {
        for (packet in listOf(response("btName" to string("iPhone")),
            response("btAddress" to string(address)),
            response("btName" to string("iPhone"), "btAddress" to string("00:11:22:33:44:55")),
            response("btAddress" to string(address), "btName" to string("iPhone"), "btName" to string("iPhone")),
            response("btAddress" to string(address), "playingApp" to string("btName iPhone"))))
            assertNull(PeerDisplayIdentityParser.parse(packet))
    }
    @Test fun wholeFrameMustBeValid() {
        val good = valid()
        for (end in 0 until good.size) assertNull("length=$end", PeerDisplayIdentityParser.parse(good.copyOf(end)))
        assertNull(PeerDisplayIdentityParser.parse(good + byteArrayOf(0)))
        assertNull(PeerDisplayIdentityParser.parse(good.copyOf().also { it[12] = 0 }))
        for (bad in listOf(byteArrayOf(0xA0.toByte()), byteArrayOf(0xE0.toByte()), byteArrayOf(0x41, 0xFF.toByte())))
            assertNull(PeerDisplayIdentityParser.parse(response("btAddress" to string(address), "btName" to string("iPhone"), "other" to bad)))
    }
    @Test fun unsafeNamesAreNotDisplayedAndScalarMetadataIsAllowed() {
        for (name in listOf(" ", "Phone\n", "a\u202Eb", "a\u2066b", "a\uFFFDb"))
            assertNull(name, PeerDisplayIdentityParser.parse(valid(name)))
        assertEquals("iPhone", PeerDisplayIdentityParser.parse(response("btAddress" to string(address),
            "btName" to string("iPhone"), "number" to byteArrayOf(0x30, 0x64), "flag" to byteArrayOf(1)))?.name)
    }
}
