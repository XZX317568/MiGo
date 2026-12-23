package me.hyperpods.bridge.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 跨进程只读通道（OI-K26）的护栏：只暴露**白名单里的布尔**、写入一律拒绝、manifest 里真的声明了。
 * 这些一旦放松，就等于把 App 私有 prefs 变成了对全设备可读的接口。
 *
 * 2026-10-22 `lidpopup1`：白名单从 1 个布尔扩到 2 个 —— 新增「开盖自定义卡片开关」。
 * 判据没变：**只允许纯布尔偏好**（不含任何设备名 / MAC / IRK 这类设备数据），
 * 且必须逐个列举、新增会被这条测试挡住。
 */
class ExposedPrefsTest {

    private fun moduleDir(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(moduleDir(), rel).readText()

    @Test
    fun onlyApprovedBooleansAreExposed() {
        // 精确集合：多一个键就红，逼人回来这里确认「它真的只是布尔、不含设备数据」。
        assertEquals(
            setOf("vendor_id_spoof", "custom_lid_popup", "lid_popup_enabled", "lid_island_enabled", "peer_island_enabled", "system_enhancements_paused"),
            ExposedPrefs.keys()
        )
        assertTrue(ExposedPrefs.isExposed("vendor_id_spoof"))
        assertEquals(true, ExposedPrefs.defaultFor("vendor_id_spoof"))
        assertTrue(ExposedPrefs.isExposed("custom_lid_popup"))
        assertEquals(false, ExposedPrefs.defaultFor("custom_lid_popup"))
        assertEquals(false, ExposedPrefs.defaultFor("lid_popup_enabled"))
        assertEquals(true, ExposedPrefs.defaultFor("lid_island_enabled"))
        assertEquals(true, ExposedPrefs.defaultFor("peer_island_enabled"))
        // Independent local pause preference; only its boolean is exposed, never host or device evidence.
        assertTrue(ExposedPrefs.isExposed("system_enhancements_paused"))
        assertEquals(false, ExposedPrefs.defaultFor("system_enhancements_paused"))
    }

    @Test
    fun nothingSensitiveIsExposed() {
        val sensitive = listOf(
            "device_name", "bluetooth_address", "address",
            "lid_irk", "hyperpods_lid_identity", "vendor_id", "serial",
            "system_enhancements_changed_elapsed", "system_enhancements_changed_boot",
            "native_settings_wired", "official_widget_wired", "runtime_local_address"
        )
        for (key in sensitive) {
            assertFalse("不该暴露 $key", ExposedPrefs.isExposed(key))
            assertNull(ExposedPrefs.defaultFor(key))
        }
    }

    @Test
    fun theProviderIsReadOnlyAndWhitelistGated() {
        val src = read("src/main/java/me/hyperpods/bridge/service/VendorPrefProvider.kt")
        assertTrue("写入必须抛异常", src.contains("UnsupportedOperationException"))
        assertEquals(
            "insert/delete/update 三处都必须拒绝",
            3,
            Regex("UnsupportedOperationException").findAll(src).count()
        )
        assertTrue("必须先查白名单再读 prefs", src.contains("ExposedPrefs.isExposed(key)"))
    }

    @Test
    fun theProviderIsDeclaredInTheManifestWithAVariantSafeAuthority() {
        val manifest = read("src/main/AndroidManifest.xml")
        assertTrue("manifest 里要声明 provider", manifest.contains("VendorPrefProvider"))
        assertTrue(
            "authority 必须带 \${applicationId}，否则 debug/release 两个变体会冲突",
            manifest.contains("\${applicationId}.vendor")
        )
    }
}
