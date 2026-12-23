package me.hyperpods.bridge.xposed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AacpSocketPolicyTest {
    @Test fun `only an explicitly owned vendor AACP target is intercepted`() {
        for (pkg in listOf("com.android.bluetooth", "com.google.android.bluetooth", "com.xiaomi.bluetooth")) {
            assertTrue(blocksVendorAacpSocket(pkg, 3, 4097, "AA:BB:CC:DD:EE:FF") { true })
            assertFalse(blocksVendorAacpSocket(pkg, 3, 4097))
            assertFalse(blocksVendorAacpSocket(pkg, 3, 4097, "11:22:33:44:55:66") { false })
            assertFalse(blocksVendorAacpSocket(pkg, 3, 4097, "unknown") { true })
        }
    }

    @Test fun `module control channel is allowed`() {
        assertFalse(blocksVendorAacpSocket("me.hyperpods.bridge.debug", 3, 4097))
        assertFalse(blocksVendorAacpSocket("me.hyperpods.bridge", 3, 4097))
    }

    @Test fun `call and other bluetooth channels are allowed`() {
        assertFalse(blocksVendorAacpSocket("com.xiaomi.bluetooth", 1, 4097))
        assertFalse(blocksVendorAacpSocket("com.xiaomi.bluetooth", 3, 31))
        assertFalse(blocksVendorAacpSocket("com.xiaomi.bluetooth", 4, 4097))
        assertFalse(blocksVendorAacpSocket("com.xiaomi.bluetooth", 3, -1))
    }
}
