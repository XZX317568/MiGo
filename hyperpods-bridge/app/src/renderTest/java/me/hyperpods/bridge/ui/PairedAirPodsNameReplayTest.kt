package me.hyperpods.bridge.ui

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PairedAirPodsNameReplayTest {
    private val first = "AA:BB:CC:DD:EE:01"
    private val second = "AA:BB:CC:DD:EE:02"
    private fun panel() = PairedAirPodsView(ContextThemeWrapper(
        RuntimeEnvironment.getApplication(), R.style.Theme_HyperPodsBridge)).apply {
        showDevices(listOf(PairedAirPodsDevice("蓝牙缓存旧名", first, "A3049"),
            PairedAirPodsDevice("另一副原名", second, "A2032")))
    }
    private fun observation(address: String, name: String, connected: Boolean = true) =
        ControlUiSnapshot(12, 1_000, address, connected, 1,
            mapOf(ControlUiSnapshot.MODEL_NUMBER to "A3049", ControlUiSnapshot.DEVICE_NAME to name))
    private fun labels(view: View): List<String> = buildList {
        if (view is TextView) add(view.text.toString())
        if (view is ViewGroup) for (index in 0 until view.childCount) addAll(labels(view.getChildAt(index)))
    }

    @Test fun aLongUnicodeReportKeepsItsFullLabelAndSelectionTarget() {
        val view = panel()
        val name = "iPad 的完整🎧名称 100% \${iPad} " + "书房".repeat(24)
        view.showConnection(observation(first, name))
        assertTrue(labels(view).contains(name))
        assertTrue(labels(view).contains("另一副原名"))
        var selected: PairedAirPodsDevice? = null
        view.onSelect = { selected = it }
        view.findViewWithTag<View>(first).performClick()
        assertEquals(first, selected?.address)
        assertEquals(name, selected?.name)
    }

    @Test fun liveNameUpdatesTheMatchingRowWithoutReloadingOrRenamingAnotherPair() {
        val view = panel()
        view.showConnection(observation(first, "iPad 改过的名称"))
        assertTrue(labels(view).contains("iPad 改过的名称"))
        assertFalse(labels(view).contains("蓝牙缓存旧名"))
        assertTrue(labels(view).contains("另一副原名"))

        view.showConnection(observation(first, "小米刚改的名称"))
        assertTrue(labels(view).contains("小米刚改的名称"))
        assertFalse(labels(view).contains("iPad 改过的名称"))
        assertTrue(labels(view).contains("另一副原名"))
    }

    @Test fun unconfirmedOrBlankNamesDoNotReplaceTheBondedCandidate() {
        val view = panel()
        view.showConnection(observation(first, "未核实名称", connected = false))
        assertTrue(labels(view).contains("蓝牙缓存旧名"))
        assertFalse(labels(view).contains("未核实名称"))
        view.showConnection(observation(first, ""))
        assertTrue(labels(view).contains("蓝牙缓存旧名"))
        view.showConnection(observation(second, "第二副已核实名"))
        assertTrue(labels(view).contains("蓝牙缓存旧名"))
        assertTrue(labels(view).contains("第二副已核实名"))
    }
}
