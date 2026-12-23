package me.hyperpods.bridge.protocol

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The paired identity key (IRK) is a long-term Bluetooth secret. It may live on the phone, but it
 * must not travel through a cloud backup or a device migration, and a key whose device is gone must
 * be dropped instead of replayed forever.
 */
class LidIdentityAtRestTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    private val manifest: String get() = read("src/main/AndroidManifest.xml")
    private val identity: String get() = read("src/main/java/me/hyperpods/bridge/protocol/LidIdentity.kt")

    @Test
    fun theIdentityPreferenceIsExcludedFromEveryBackupPath() {
        val legacy = read("src/main/res/xml/backup_rules.xml")
        val modern = read("src/main/res/xml/data_extraction_rules.xml")
        assertTrue(
            "backup_rules.xml 必须排除 hyperpods_lid_identity.xml（API 30 及以下的 Auto Backup）",
            legacy.contains("path=\"hyperpods_lid_identity.xml\"")
        )
        assertTrue(
            "data_extraction_rules.xml 必须排除同一个文件（API 31+）",
            modern.contains("path=\"hyperpods_lid_identity.xml\"")
        )
        assertTrue("云备份要排除", modern.contains("<cloud-backup>"))
        assertTrue("设备迁移也要排除", modern.contains("<device-transfer>"))
    }

    @Test
    fun theManifestPointsAtBothRuleSets() {
        assertTrue(
            "manifest 必须引用 backup_rules",
            manifest.contains("android:fullBackupContent=\"@xml/backup_rules\"")
        )
        assertTrue(
            "manifest 必须引用 data_extraction_rules",
            manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\"")
        )
    }

    @Test
    fun aKeyWhoseDeviceIsGoneIsDroppedInsteadOfReplayed() {
        assertTrue("republish 必须先确认目标仍在配对状态", identity.contains("bondState("))
        assertTrue("设备不在了要清掉存储的密钥", identity.contains("edit().clear()"))
        assertTrue("存储用的仍是同一个 prefs 名", identity.contains("hyperpods_lid_identity"))
    }
}
