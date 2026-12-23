package me.hyperpods.bridge

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 20261022-mamlcharge1：给**官方**桌面「电池」小组件的耳机槽补闪电角标。
 *
 * 那条 MAML 的角标写死了 `visibility=#chargeIcon_visibility**#is_phone_N`（只对手机槽），
 * provider 的 5 列里也没有充电位 —— 所以只能在打的补丁里加一个条件，并由本 App 喂一个布尔。
 * 这条测试钉住「喂数据」这一半：契约、发送点、以及它**不能**依赖设备数据。
 */
class WidgetChargeWiringTest {

    private fun module(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile
        }
        throw AssertionError("找不到模块根目录")
    }

    private fun src(rel: String): String = File(module(), "src/main/" + rel).readText()

    @Test
    fun theServiceFeedsTheChargeBoolean() {
        val service = src("java/me/hyperpods/bridge/service/AirPodsControlService.kt")
        assertTrue("要有发送点", service.contains("publishWidgetCharge()"))
        assertTrue("要真的发契约 action", service.contains("WidgetChargeContract.ACTION"))
        assertTrue("发送到共用宿主列表", service.contains("WidgetHostBroadcasts.send(this,"))
        assertTrue("左耳用同会话快照的充电位", service.contains("battery_left_charging"))
        assertTrue("右耳也要单独发", service.contains("EXTRA_CHARGE_RIGHT"))
        assertTrue("读数时效不能随重播刷新", service.contains("WIDGET_CHARGE_TTL_MS"))
        assertTrue("公开组件展示不能超过接管租期", service.contains("remainingLeaseMs"))
    }

    @Test
    fun theContractCarriesNothingSensitive() {
        val contract = src("java/me/hyperpods/bridge/protocol/WidgetChargeContract.kt")
        assertTrue("左耳一个布尔", contract.contains("EXTRA_CHARGE_LEFT"))
        assertTrue("右耳一个布尔", contract.contains("EXTRA_CHARGE_RIGHT"))
        assertTrue("充电盒一个布尔", contract.contains("EXTRA_CHARGE_CASE"))
        val forbidden = listOf("EXTRA_ADDRESS", "address", "name", "serial")
        val leaked = forbidden.filter { contract.contains(it) }
        assertTrue("这条通道不能夹带设备信息：" + leaked, leaked.isEmpty())
    }
}
