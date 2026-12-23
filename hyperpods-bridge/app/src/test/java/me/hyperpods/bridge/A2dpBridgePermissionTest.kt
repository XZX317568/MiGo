package me.hyperpods.bridge

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A2DP/HFP 桥广播的**签名级闸门**守卫（OI-K8，挑刺第 14 轮）。
 *
 * 为什么值得一条测试：这个接收器跑在**蓝牙进程**（uid 1002，持 `BLUETOOTH_PRIVILEGED`）里，
 * 收到的 Intent extra 直接变成对**任意已配对设备**的 `setConnectionPolicy` / `connect` /
 * `disconnect`，而且它是**动态**注册的（不受 Android 14 隐式广播限制）。所以"收端有没有闸门"
 * 是一道安全边界，而**这条边界在源码里只体现为三处参数**（一个声明 + 一个注册 + 一个发送），
 * 接收端要求发送者持权；发送端不要求蓝牙宿主持有模块签名权限。
 *
 * 历史教训（本测试正是为了不让它复发）：
 *  · 最初完全没闸门 → S1；
 *  · 挑刺第 2 轮用 **uid 白名单** 修 → **判据是错的**（接收器在蓝牙进程、发送方在 App 进程，
 *    uid 不可比），会把模块自己的广播挡死，第 8 轮回退（见 retractions R17）；
 *  · 现在用 **signature 级权限**，由 OS 按签名校验 —— 把判断交给系统，不再自己猜 uid。
 *
 * 本工程无 androidTest / 无 Robolectric，所以这里钉的是**源码结构**（照 `SurfaceSeparationTest`
 * / `InternalControlBoundaryTest` 的既有做法），不是运行时行为。
 */
class A2dpBridgePermissionTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录（user.dir=" + System.getProperty("user.dir") + "）")
    }

    private fun read(rel: String): String = File(module(), rel).readText()

    private val permission = "\${applicationId}.permission.A2DP_CONTROL"
    private val manifest: String get() = read("src/main/AndroidManifest.xml")
    private val bridge: String get() = read("src/main/java/me/hyperpods/bridge/xposed/BluetoothA2dpBridge.kt")
    private val profile: String get() = read("src/main/java/me/hyperpods/bridge/protocol/AudioProfileControl.kt")

    /** 权限必须声明为 signature 级 —— normal 级等于人人可拿，等于没闸门。 */
    @Test
    fun thePermissionIsDeclaredAtSignatureLevel() {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(module(), "src/main/AndroidManifest.xml"))
        val ns = "http://schemas.android.com/apk/res/android"
        val nodes = doc.getElementsByTagName("permission")
        var found: String? = null
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as org.w3c.dom.Element
            if (e.getAttributeNS(ns, "name") == permission) {
                found = e.getAttributeNS(ns, "protectionLevel")
            }
        }
        assertEquals(
            "manifest 必须把 $permission 声明为 protectionLevel=\"signature\"（否则第三方也能拿到，闸门失效）",
            "signature",
            found,
        )
    }

    /** 本 App 要能发这个广播，就得自己持有这个权限。 */
    @Test
    fun ourAppHoldsThePermissionSoTheNormalPathStillWorks() {
        assertTrue(
            "manifest 必须 <uses-permission android:name=\"$permission\" />，" +
                "否则本 App 自己发不出这两条桥广播（音频接管会静默失效）",
            manifest.contains("uses-permission") && manifest.contains(permission),
        )
    }

    /** 注册端必须要求该权限（少这个参数 = 退回"谁都能投递"）。 */
    @Test
    fun theReceiverRequiresThePermissionToRegister() {
        val anchor = bridge.indexOf("private fun registerCompat(")
        assertTrue("找不到 registerCompat", anchor > 0)
        val body = bridge.substring(anchor, minOf(bridge.length, anchor + 900))
        assertTrue(
            "registerCompat 必须在两个分支都用 registerReceiver(..., PERMISSION, ...) 注册 —— " +
                "只用 RECEIVER_EXPORTED 会让任意 App 投递进来",
            Regex("""registerReceiver\(receiver,\s*filter,\s*PERMISSION""").containsMatchIn(body),
        )
        assertTrue("权限串必须是 BluetoothA2dpBridge.PERMISSION 常量，别写字面量", body.contains("PERMISSION"))
    }

    /** Only the receiver requires the sender permission; Bluetooth is not module-signed. */
    @Test
    fun everyBridgeBroadcastAllowsTheBluetoothReceiverWithoutOurSignature() {
        val sends = Regex("""sendBroadcast\(\s*i\s*(,\s*[A-Za-z0-9_.]*PERMISSION\s*)?\)""")
            .findAll(profile).toList()
        assertEquals(3, sends.size)
        assertTrue(sends.all { !it.value.contains("PERMISSION") })
        assertTrue("Keep package scoping", profile.contains("setPackage(pkg)"))
    }

    /**
     * 回归守卫：**别再退回 uid 白名单**。
     *
     * 曾经写过一个 `A2dpBridgeCallerPolicy` 在那条链上比对 uid，判据是错的（跨进程不可比）已删除。
     */
    @Test
    fun theBrokenUidWhitelistIsNotReintroduced() {
        val text = bridge + profile
        assertTrue(
            "A2DP 桥的鉴权必须交给 OS 的签名校验（PERMISSION），不得再自己比对 uid —— " +
                "接收器在蓝牙进程、发送方在 App 进程，uid 比对必然误伤（retractions R17）",
            !text.contains("isTrustedSender") && !text.contains("A2dpBridgeCallerPolicy"),
        )
    }
}
