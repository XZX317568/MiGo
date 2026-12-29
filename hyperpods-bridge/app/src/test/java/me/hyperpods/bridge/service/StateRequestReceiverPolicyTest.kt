package me.hyperpods.bridge.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import me.hyperpods.bridge.testing.SourceTree
import me.hyperpods.bridge.testing.SourceUnit

/**
 * 2026-10-20 审查 OI-K73：`ACTION_REQUEST_STATE` 接收器的发送方分权。
 *
 * **缺陷原形**：只有一个 `RECEIVER_EXPORTED` + 零权限的接收器 —— 设备上任意 App
 * 发一条同名广播就能逼我们反复 `dispatchState()`（主线程 + 通知重建 + 落盘），
 * 是个免费的 DoS 面。
 *
 * **难点**（差点又踩 R17）：合法发送方有**两个**、持有的权限不同 ——
 *  - 设置进程（uid 1000）里的 `BatteryUiInjector` —— **持有** `BLUETOOTH_PRIVILEGED`（实测 dumpsys）；
 *  - 我们自己的 `MainActivity.requestAppState` —— **不持有**。
 * 所以"给唯一那个接收器加权限"会把自己人的请求挡死、App 状态刷新静默失效。
 *
 * **正解**：拆两个接收器、同一个处理函数（EXPORTED+权限 / NOT_EXPORTED），
 * 一次广播只会命中其中一个，`dispatchState` 仍只跑一次。
 */
class StateRequestReceiverPolicyTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun service(): String =
        File(module(), "src/main/java/me/hyperpods/bridge/service/AirPodsControlService.kt").readText()

    @Test
    fun theExportedReceiverRequiresASystemPermission() {
        val code = service()
        assertTrue(
            "导出接收器必须要求 BLUETOOTH_PRIVILEGED（signature|privileged，第三方拿不到）",
            code.contains("android.Manifest.permission.BLUETOOTH_PRIVILEGED")
        )
        assertTrue(
            "权限必须真的传给 registerReceiver（不是只算出来不用）",
            code.contains("receiver, filter, required, null, android.content.Context.RECEIVER_EXPORTED")
        )
        // 注意：本模块的签名级权限在这个文件里**确实**出现过一次（CHARGING_PERMISSION，
        // 用于"我们发充电广播"时要求接收方持有），那是既有且合法的。
        // 所以断言必须收窄到**状态请求接收器这一段**：这里绝不能改用本模块签名权限，
        // 否则设置进程（拿不到我们的签名）的正常请求会被挡死 —— R17/R18 的教训。
        val block = code
            .substringAfter("val filter = android.content.IntentFilter(ACTION_REQUEST_STATE)")
            .substringBefore("selfRequestReceiver = selfReceiver")
        assertTrue("截取到接收器段（锚点必须还在）", block.length > 200)
        assertFalse(
            "状态请求接收器不得改用本模块签名级权限",
            block.contains("me.hyperpods.bridge.permission.")
        )
    }

    @Test
    fun ourOwnAppKeepsAWorkingPath() {
        val code = service()
        assertTrue(
            "本 App 不持有 BLUETOOTH_PRIVILEGED，所以必须有 NOT_EXPORTED 的第二个接收器",
            code.contains("android.content.Context.RECEIVER_NOT_EXPORTED")
        )
        assertTrue("第二个接收器要持有到字段（否则注销不了）", code.contains("private var selfRequestReceiver"))
        assertTrue(
            "两个接收器都要在 onDestroy 注销",
            code.contains("selfRequestReceiver?.let { receiver ->")
        )
        assertTrue(
            "两个接收器都走同一个 dispatchState，不各写一套",
            code.split("val appRequest = i?.getStringExtra(EXTRA_APP_STATE_REQUEST)").size - 1 >= 2 &&
                code.split("dispatchState(appRequest)").size - 1 >= 2
        )
        // 本 App 的发送点必须仍然存在 —— 别为了"安全"把它删了
        val main = SourceTree.unit(SourceUnit.MAIN_ACTIVITY)
        assertTrue(
            "MainActivity.requestAppState 仍要发这条广播（靠 NOT_EXPORTED 那条通）",
            main.contains("AirPodsControlService.ACTION_REQUEST_STATE")
        )
    }

    @Test
    fun theSettingsSideRequiresNoChangeBecauseItHoldsThePermission() {
        // 设置进程那边是发送方，不需要改；这里只钉住"它确实还在发"，
        // 免得将来有人为了收紧而把合法发送点删掉。
        val injector = File(module(), "src/main/java/me/hyperpods/bridge/xposed/BatteryUiInjector.kt").readText()
        assertTrue(
            "设置进程仍要主动要一次状态（它持有 BLUETOOTH_PRIVILEGED，能通过导出接收器）",
            injector.contains("ACTION_REQUEST_STATE")
        )
    }
}
