package me.hyperpods.bridge.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 宿主锚点类名必须**显式**改动：这些字符串是从 ROM 里猜出来的接口，
 * 改名要是一次有意识的提交，而不是某次重构顺手改掉。
 */
class HostAnchorsTest {

    private val all = mapOf(
        "JAVA_ACTIVITY" to HostAnchors.JAVA_ACTIVITY,
        "AIRPODS_FRAGMENT" to HostAnchors.AIRPODS_FRAGMENT,
        "ANC_CONTROLLER" to HostAnchors.ANC_CONTROLLER,
        "WEAR_CTRL" to HostAnchors.WEAR_CTRL,
        "HEADSET_STATE" to HostAnchors.HEADSET_STATE,
        "TWS_AIRPODS" to HostAnchors.TWS_AIRPODS,
        "TWS_AIRPODS_SINGLE" to HostAnchors.TWS_AIRPODS_SINGLE,
        "TWS_BASE" to HostAnchors.TWS_BASE,
    )

    @Test
    fun anchorClassNamesArePinned() {
        assertEquals("plugin.settings.java.JavaActivity", HostAnchors.JAVA_ACTIVITY)
        assertEquals("plugin.settings.java.airpods.MiuiAirpodsFragment", HostAnchors.AIRPODS_FRAGMENT)
        assertEquals("plugin.settings.java.airpods.AncController", HostAnchors.ANC_CONTROLLER)
        assertEquals("plugin.settings.java.airpods.WearDetectionController", HostAnchors.WEAR_CTRL)
        assertEquals("plugin.settings.java.airpods.AirPodsHeadsetStateContext", HostAnchors.HEADSET_STATE)
        assertEquals("plugin.settings.java.tws.MiuiHeadsetBatteryAirPods", HostAnchors.TWS_AIRPODS)
        assertEquals("plugin.settings.java.tws.MiuiHeadsetBatteryAirPodsSingle", HostAnchors.TWS_AIRPODS_SINGLE)
        assertEquals("plugin.settings.java.tws.MiuiHeadsetBattery", HostAnchors.TWS_BASE)
    }

    @Test fun nativeAutoConnectHelpKeyIsPinnedToThePluginPreference() {
        assertEquals("AutoConnectHelp", HostAnchors.AUTO_CONNECT_HELP)
    }

    @Test
    fun everyAnchorLivesInTheHostPluginNamespace() {
        all.forEach { (key, name) ->
            assertTrue("$key 不在宿主插件命名空间：$name", name.startsWith("plugin.settings.java."))
            assertTrue("$key 缺少类名：$name", name.substringAfterLast('.').isNotBlank())
        }
    }
}
