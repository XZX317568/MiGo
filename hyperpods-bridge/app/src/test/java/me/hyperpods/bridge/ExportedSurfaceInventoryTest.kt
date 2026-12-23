package me.hyperpods.bridge

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导出面清单守卫：manifest 里每一个 `exported=true` 的组件都必须在下面出现，
 * 并说明它靠什么防住第三方（系统权限 / 签名权限 / 自校验 / 无数据面）。
 *
 * 为什么值得一条测试：新增一个 exported 组件不会编译报错、也不会被现有测试发现，
 * 而这是本模块最危险的一类回归（未鉴权可达）。2026-10-27 加。
 */
class ExportedSurfaceInventoryTest {

    private fun manifest(): org.w3c.dom.Document {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val f = File(dir, "src/main/AndroidManifest.xml")
            if (f.isFile) {
                return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                    .newDocumentBuilder().parse(f)
            }
            dir = dir.parentFile
        }
        throw AssertionError("找不到 AndroidManifest.xml")
    }

    private fun exported(): Map<String, String> {
        val ns = "http://schemas.android.com/apk/res/android"
        val doc = manifest()
        val out = mutableMapOf<String, String>()
        for (tag in listOf("activity", "service", "receiver", "provider", "activity-alias")) {
            val nodes = doc.getElementsByTagName(tag)
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as org.w3c.dom.Element
                if (e.getAttributeNS(ns, "exported") == "true") {
                    out[e.getAttributeNS(ns, "name")] = e.getAttributeNS(ns, "permission")
                }
            }
        }
        return out
    }

    @Test fun everyExportedComponentIsAccountedFor() {
        val expected = setOf(
            ".ui.MainActivity",
            ".ui.QuickSettingsActivity",
            ".service.AirPodsControlService",
            ".service.VendorPrefProvider",
            ".service.HostEvidenceProvider",
            ".service.LidIdentityReceiver",
            ".protocol.AirPodsPairingReceiver",
            // 2026-11-13 B1b / D-16：快捷设置磁贴已整块取消（类 + 清单项 + App 入口），
            // 导出面因此少一个（.widget.AirPodsTileService）—— 这不是漏登记，是清单跟着实现收缩。
            ".head.voice.HeadVoiceBridgeService",
            ".head.comms.HeadCommsBridgeService",
            ".head.comms.HeadGestureInCallService",
            ".head.comms.HeadGestureNotificationListener"
        )
        assertEquals("导出面变了：新增组件必须同时评估鉴权并更新本清单", expected, exported().keys)
    }

    @Test fun platformBoundComponentsKeepTheirSystemPermissions() {
        val p = exported()
        assertEquals("android.permission.BLUETOOTH_PRIVILEGED", p[".service.LidIdentityReceiver"])
        assertEquals("android.permission.BLUETOOTH_PRIVILEGED", p[".protocol.AirPodsPairingReceiver"])
        assertEquals("android.permission.BIND_INCALL_SERVICE", p[".head.comms.HeadGestureInCallService"])
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", p[".head.comms.HeadGestureNotificationListener"])
    }

    @Test fun noThirdPartyReachableComponentWasLeftUnprotectedByAccident() {
        // 这些是对外开放但**自身有边界**的：launcher UI、前台服务、
        // 只读 Provider、第三方可触发一次重绘的组件。任何一个新增的无权限组件都会先命中上一条。
        val intentionallyOpen = setOf(
            ".ui.MainActivity",
            ".ui.QuickSettingsActivity",
            ".service.AirPodsControlService",
            ".service.VendorPrefProvider",
            ".service.HostEvidenceProvider", // Exact installed WidgetProvider host UID; evidence only, no read or control access.
            ".head.voice.HeadVoiceBridgeService", // Per-transaction actual XiaoAI UID and exact-version check.
            ".head.comms.HeadCommsBridgeService" // Actual app UID/version plus connection-bound operations.
        )
        val unpermitted = exported().filterValues { it.isEmpty() }.keys
        assertTrue("未声明的无权限导出组件：" + (unpermitted - intentionallyOpen), unpermitted.all { it in intentionallyOpen })
    }
}
