package me.hyperpods.bridge

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * README 的「隐私」一节是**对外承诺**，写错了会实打实地误导用户（这是要公开发布的模块）。
 *
 * 为什么值得一条测试：manifest 改了、README 忘了改，**不会编译报错**，也不会被任何现有测试发现
 * （全工程此前没有一条测试读 README 或断言权限清单）。用户看到的还是一份"只申请了 6 个权限、
 * 只在唤醒小爱时用 su"的说明，而实际不是。
 *
 * 对应 OI-K7（`docs/open-items.md`，标注「发布前必改」）。2026-10-16 加。
 */
class PrivacyClaimTest {

    /** `app/` 目录（含 `src/main/AndroidManifest.xml`）。 */
    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    /** 工程根（含 `README.md`）——是 `app/` 的上一级，别和 [module] 混。 */
    private fun projectRoot(): File {
        val m = module()
        val parent = m.parentFile ?: throw AssertionError("app 目录没有父目录：$m")
        if (!File(parent, "README.md").isFile) {
            throw AssertionError("app 的上一级没有 README.md：$parent")
        }
        return parent
    }

    private fun readme(): String = File(projectRoot(), "README.md").readText()

    private fun manifestFile(): File = File(module(), "src/main/AndroidManifest.xml")

    /** manifest 里实际申请的所有 android 权限短名（去掉 `android.permission.` 前缀）。 */
    private fun manifestPermissions(): Set<String> {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifestFile())
        val ns = "http://schemas.android.com/apk/res/android"
        val nodes = doc.getElementsByTagName("uses-permission")
        val out = LinkedHashSet<String>()
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as org.w3c.dom.Element
            val full = e.getAttributeNS(ns, "name")
            if (full.startsWith("android.permission.")) out += full.removePrefix("android.permission.")
        }
        return out
    }

    /**
     * README 的权限声明必须覆盖 manifest 里的**每一个**权限。
     *
     * 窄口径：只要求「README 提到的 ≥ manifest 有的」，不要求逐字一致（README 可以写得更通俗）。
     * 这样测试钉的是「**别漏**」，不是「措辞必须一样」——后者会变成维护负担。
     */
    @Test
    fun readmeListsEveryRequestedPermission() {
        val readmeText = readme()
        val missing = manifestPermissions().filter { !readmeText.contains(it) }.sorted()
        assertTrue(
            "README 没有声明这些 manifest 实际申请的权限（对外承诺不完整，用户会被误导）：" +
                missing.joinToString("、") +
                "\n—— 要么把它们写进 README 的「隐私」一节，要么从 manifest 里去掉。见 OI-K7。",
            missing.isEmpty(),
        )
    }

    /** The two manual-update permissions are the only approved addition. */
    @Test
    fun internetAndPackageRequestsAreLimitedToManualUpdates() {
        assertEquals(setOf("BLUETOOTH", "BLUETOOTH_ADMIN", "BLUETOOTH_CONNECT", "BLUETOOTH_SCAN",
            "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "FOREGROUND_SERVICE",
            "FOREGROUND_SERVICE_CONNECTED_DEVICE", "POST_NOTIFICATIONS", "RECEIVE_BOOT_COMPLETED",
            "MODIFY_AUDIO_SETTINGS", "SYSTEM_ALERT_WINDOW", "INTERNET", "REQUEST_INSTALL_PACKAGES"),
            manifestPermissions())
        assertTrue(readme().contains("手动更新"))
        assertTrue(!readme().contains("不申请 `INTERNET`"))
        val source = File(module(), "src/main/java").walkTopDown().filter { it.extension in setOf("java", "kt") }
        val http = Regex("""openConnection\s*[(]|Https?URLConnection|OkHttpClient|java[.]net[.]http|DownloadManager[.]Request""")
        assertEquals(listOf("UpdateClient.kt"), source.filter { http.containsMatchIn(it.readText()) }.map { it.name }.toList())
        val updates = source.filter { it.name.startsWith("Update") }.joinToString("\n") { it.readText() }
        for (capability in listOf("fun download(", "fun restore(", "prepareInstall(", "application/octet-stream",
            "ACTION_MANAGE_UNKNOWN_APP_SOURCES", "application/vnd.android.package-archive", "migo-update-partial",
            "UpdatePhase.DOWNLOADING", "UpdatePhase.READY", "UpdatePhase.VERIFYING")) {
            assertTrue("P01: unexpected production capability: $capability", capability !in updates)
        }
        val config = File(module(), "src/main/res/xml/network_security_config.xml").readText()
        assertTrue(config.contains("cleartextTrafficPermitted=\"false\""))
        assertTrue(!config.contains("cleartextTrafficPermitted=\"true\""))
        val manifest = manifestFile().readText()
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        assertTrue(!manifest.contains("uses-permission-sdk-"))
        val provider = manifest.substringAfter("android:name=\".ui.UpdateFileProvider\"").substringBefore("</provider>")
        assertTrue(provider.contains("android:exported=\"false\""))
        assertTrue(provider.contains("android:grantUriPermissions=\"true\""))
        assertTrue(provider.contains("@xml/update_paths"))
        val paths = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(module(), "src/main/res/xml/update_paths.xml")).documentElement.getElementsByTagName("*")
        assertEquals(1, paths.length)
        assertEquals("files-path", paths.item(0).nodeName)
        assertEquals("migo-updates/", paths.item(0).attributes.getNamedItem("path").nodeValue)
    }

    /**
     * `network_security_config.xml` 必须**真的被 manifest 引用**，否则它是个死文件——
     * 而 README 却拿它当"网络配置为 cleartextTrafficPermitted=false"的依据，属于误导。
     *
     * 两种正当结局：① manifest 接上 `android:networkSecurityConfig`；② 删掉这个 xml 文件
     * 并把 README 那句改成「靠 targetSdk 的默认值」。**不允许第三种：文件留着、README 照说。**
     */
    @Test
    fun networkSecurityConfigIsEitherWiredOrGone() {
        val xml = File(module(), "src/main/res/xml/network_security_config.xml")
        val manifestText = manifestFile().readText()
        val wired = manifestText.contains("networkSecurityConfig")

        if (xml.exists() && !wired) {
            throw AssertionError(
                "res/xml/network_security_config.xml 存在（${xml.length()} 字节）但 manifest 没引用它 —— " +
                    "它是个死文件，而 README 却拿它当 cleartext 保护的依据。\n" +
                    "两种改法：① 在 <application> 上加 android:networkSecurityConfig=\"@xml/network_security_config\"；" +
                    "② 删掉该文件并把 README 那句改成「靠 targetSdk 35 的默认值」。见 OI-K7。",
            )
        }
        if (wired) {
            assertTrue("manifest 引用了 networkSecurityConfig，但文件不存在", xml.exists())
        }
    }

    /**
     * README 关于 `su` 的说法必须完整。
     *
     * 源码里有**三条**独立路径会调用 su：① `ProtocolSession.resolveLocalMac()`（构造期就会走到）
     * ② `VoiceAssistantLauncher.suExec()`（唤醒小爱）③ `AssistantBridgeActivity`（兜底）。
     * README 只写了①之外的那条，且说"只有这一条路径"，与事实不符。
     *
     * 钉法：不校验措辞，只要求 README **不再声称"只有一条"**——那是可证伪的具体断言。
     */
    @Test
    fun readmeDoesNotClaimSuIsUsedByOnlyOnePath() {
        val text = readme()
        val badClaims = listOf("只有\"长按耳机唤醒小爱\"这一条路径", "只有一条路径")
        val hits = badClaims.filter { text.contains(it) }
        assertTrue(
            "README 声称 su 只有一条调用路径，但源码里有三条" +
                "（ProtocolSession.resolveLocalMac 构造期 / VoiceAssistantLauncher.suExec / AssistantBridgeActivity）。" +
                "命中：" + hits.joinToString("、") + "。见 OI-K7。",
            hits.isEmpty(),
        )
    }

    /**
     * `me.hyperpods.bridge.permission.CONTROL` 是全项目**零使用**的自定义权限声明。
     * 声明一个没人用的权限会误导审阅者以为"控制面受该权限保护"。
     *
     * 钉法：要么它被真正用上（作为组件的 `android:permission`），要么从 manifest 删掉。
     */
    @Test
    fun customControlPermissionIsEitherUsedOrRemoved() {
        val manifestText = manifestFile().readText()
        val declared = manifestText.contains("android:name=\"me.hyperpods.bridge.permission.CONTROL\"")
        if (!declared) return  // 删掉了，正当结局
        // 声明了就必须被引用为某个组件的 android:permission
        val usedAsGuard = Regex("android:permission=\"me\\.hyperpods\\.bridge\\.permission\\.CONTROL\"")
            .containsMatchIn(manifestText)
        assertTrue(
            "自定义权限 permission.CONTROL 被声明但全项目零使用（只出现在声明处和一句 KDoc 注释里）。" +
                "它会让审阅者误以为控制面受此权限保护。要么把它接到某个组件的 android:permission 上，要么删掉声明。见 OI-K7。",
            usedAsGuard,
        )
    }
}
