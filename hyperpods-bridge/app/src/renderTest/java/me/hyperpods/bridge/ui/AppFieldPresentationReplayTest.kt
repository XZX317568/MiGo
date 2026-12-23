package me.hyperpods.bridge.ui

import android.app.Application
import android.content.Context
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import me.hyperpods.bridge.IAirPodsControl
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.backend.ControlUiSnapshotCodec
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual App rows and mode/status consumers, replacing only the service boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "zh-rCN-w400dp-h800dp-mdpi", application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AppFieldPresentationReplayTest {
    private val clients = mutableListOf<HpControlBus.Client>()
    private val context: Context get() = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_HyperPodsBridge)

    @After fun cleanUp() {
        clients.forEach(HpControlBus::unregister)
        HpControlBus.attach(null)
    }

    private class Control : IAirPodsControl.Default() {
        var connected = true
        var available = true
        var snapshot = capture()
        var liveModel = "A3049"
        var liveName = "AirPods Pro 2"
        var liveFirmware = "9A348"
        var liveSerial = "FIXTURE-ONE"
        var localEnabled = false
        var stem = 1
        var state = 0
        var status = "captured event"
        var fieldReads = 0
        var captures = 0
        override fun isConnected() = connected
        override fun isCaseConnected() = connected
        override fun isBridgeStarted() = true
        override fun getConnectedDeviceAddress() = ADDRESS
        override fun getUiSnapshot(): android.os.Bundle? {
            captures++
            return if (available) ControlUiSnapshotCodec.encode(snapshot) else null
        }
        override fun getModelNumber(): String { fieldReads++; return liveModel }
        override fun getModelName(): String { fieldReads++; return liveName }
        override fun getFirmwareVersion(): String { fieldReads++; return liveFirmware }
        override fun getSerialNumber(): String { fieldReads++; return liveSerial }
        override fun isMultiDeviceEnabled(): Boolean { fieldReads++; return localEnabled }
        override fun isAutomaticConnectionEnabled(): Boolean { fieldReads++; return localEnabled }
        override fun getStemPressAction(type: Int): Int { fieldReads++; return stem + type }
        override fun getLinkState(): Int { fieldReads++; return state }
        override fun getStatusMessage(): String { fieldReads++; return status }
        override fun getNoiseMode() = 1
        override fun getAdaptiveAncStrength() = 75
    }

    private fun client(block: () -> Unit) {
        val client = object : HpControlBus.Client { override fun onHpStateChanged() = block() }
        clients += client
        HpControlBus.register(client)
    }

    private fun row(kind: Int, feature: String) = IosRow(context, Robolectric.buildAttributeSet()
        .addAttribute(R.attr.hpKind, kind.toString())
        .addAttribute(R.attr.hpFeature, feature).build())

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun text(row: IosRow) = descendants(row).filterIsInstance<TextView>().last().text.toString()

    @Test fun actualInformationRowsShareOneDeviceEvenWhenLiveGettersChangeMidPaint() {
        val control = Control()
        HpControlBus.attach(control)
        val rows = listOf("about_name", "about_model", "about_firmware", "about_serial").map { row(3, "info:$it") }
        val values = mutableListOf<String>()
        var reads = 0
        rows.forEachIndexed { index, row -> client {
            val before = control.fieldReads
            row.onHpStateChanged()
            reads += control.fieldReads - before
            values += text(row)
            if (index == 0) {
                control.liveModel = "A3063"; control.liveFirmware = "10B123"; control.liveSerial = "FIXTURE-TWO"
            }
        } }
        val captures = control.captures
        HpControlBus.notifyChanged()
        println("APP_FIELDS rows=4 captures=${control.captures - captures} renderFieldReads=$reads values=$values")
        assertEquals(listOf("AirPods Pro 2", "A3049", "9A348", "FIXTURE-ONE"), values)
        assertEquals(1, control.captures - captures)
        assertEquals(0, reads)
        control.snapshot = capture().copy(textValues = capture().textValues + mapOf(
            "model_number" to "A3063", "firmware" to "10B123", "serial" to "FIXTURE-TWO"))
        values.clear()
        HpControlBus.notifyChanged()
        assertEquals(listOf("AirPods Pro 2", "A3063", "10B123", "FIXTURE-TWO"), values)
    }

    @Test fun missingSnapshotFieldsStayUnreadInsteadOfBorrowingLiveDeviceInformation() {
        val control = Control().apply { snapshot = capture().copy(textValues = capture().textValues - listOf("model_name", "firmware", "serial")) }
        HpControlBus.attach(control)
        val rows = listOf("about_name", "about_firmware", "about_serial").map { row(3, "info:$it") }
        HpControlBus.withPresentation {
            rows.forEach { it.onHpStateChanged() }
            assertEquals(List(3) { context.getString(R.string.device_info_unread) }, rows.map(::text))
        }
    }

    @Test fun localSwitchesAndPressActionsUseTheirCapturedValuesWithoutExtraReads() {
        val control = Control()
        HpControlBus.attach(control)
        val switches = listOf("multi_device", "auto_connect").map { row(1, "switch:$it") }
        val choices = listOf("stem_single", "stem_double", "stem_triple").map { row(2, "choice:$it") }
        control.localEnabled = true
        control.stem = 4
        HpControlBus.withPresentation {
            val before = control.fieldReads
            switches.forEach { it.onHpStateChanged() }
            val actual = switches.map { descendants(it).filterIsInstance<IosSwitch>().single().isChecked }
            assertEquals(listOf(false, false), actual)
            assertEquals(listOf(1, 2, 3), choices.map { it.choiceIndex() })
            assertEquals(0, control.fieldReads - before)
        }
    }

    @Test fun disconnectedSnapshotKeepsLocalChoicesButClearsDeviceInformation() {
        // A newer live connection must not fill fields of the disconnected capture being painted.
        val control = Control().apply { snapshot = capture().copy(connected = false,
            textValues = capture().textValues + mapOf("model_number" to "", "model_name" to "", "firmware" to "", "serial" to "")) }
        HpControlBus.attach(control)
        val firmware = row(3, "info:about_firmware")
        val choice = row(2, "choice:stem_single")
        control.stem = 5
        HpControlBus.withPresentation {
            firmware.onHpStateChanged()
            assertEquals(context.getString(R.string.device_info_unread), text(firmware))
            assertEquals(1, choice.choiceIndex())
        }
    }

    @Test fun actualModeWidgetDoesNotReadTheModelAgainDuringThePaint() {
        val control = Control()
        HpControlBus.attach(control)
        val row = IosSegmented(context)
        HpControlBus.withPresentation {
            val before = control.fieldReads
            row.onHpStateChanged()
            assertEquals(View.VISIBLE, row.visibility)
            assertTrue(row.isEnabled)
            assertEquals(0, control.fieldReads - before)
        }
    }

    @Test fun connectionStatusAndRecentEventComeFromTheSameDisconnectedCapture() {
        val control = Control().apply {
            connected = false; state = 2; status = "later event"
            snapshot = capture().copy(connected = false, linkState = 1)
        }
        HpControlBus.attach(control)
        HpControlBus.withPresentation {
            val line = LabStatus.resolve(context, "lab_status")!!
            val head = context.getString(AppStatusCopy.statusRes(false, true, 1)!!)
            assertEquals(head + "\n" + context.getString(R.string.lab_recent_fmt, "captured event"), line.text.toString())
            assertEquals(StatusTone.NEUTRAL, line.tone)
        }
    }

    @Test fun legacyServicesAndReadsOutsidePaintingKeepTheOriginalGetters() {
        val control = Control().apply { available = false }
        HpControlBus.attach(control)
        val firmware = row(3, "info:about_firmware")
        val choice = row(2, "choice:stem_single")
        HpControlBus.withPresentation {
            firmware.onHpStateChanged()
            assertEquals("9A348", text(firmware))
            assertEquals(1, choice.choiceIndex())
        }
        control.available = true
        HpControlBus.notifyChanged()
        control.liveFirmware = "10B123"
        control.stem = 4
        firmware.onHpStateChanged()
        assertEquals("10B123", text(firmware))
        assertEquals(4, choice.choiceIndex())
    }

    @Test fun nestedObservationKeepsThisPaintButPublishesTheNewOffPermissionAfterwards() {
        fun permission(value: Boolean) = capture().copy(textValues = capture().textValues + mapOf(
            "setting_allow_off_state" to "confirmed", "setting_allow_off_confirmed" to value.toString()))
        val control = Control().apply { snapshot = permission(true) }
        HpControlBus.attach(control)
        assertEquals(true, HpControlBus.allowOffOrNull())
        HpControlBus.withPresentation {
            control.snapshot = permission(false)
            HpControlBus.notifyChangedSoon()
            assertEquals(true, HpControlBus.allowOffOrNull())
        }
        assertEquals(false, HpControlBus.allowOffOrNull())
        HpControlBus.withPresentation { assertEquals(false, HpControlBus.allowOffOrNull()) }
    }

    @Test fun aMissingLocalValueRemainsUnknownAndAZeroPressActionRemainsKnown() {
        val control = Control().apply { snapshot = capture().copy(booleanValues = emptyMap(), intValues = mapOf("stem_single" to 0)) }
        HpControlBus.attach(control)
        val toggle = row(1, "switch:auto_connect")
        val single = row(2, "choice:stem_single")
        val double = row(2, "choice:stem_double")
        HpControlBus.withPresentation {
            toggle.onHpStateChanged()
            assertEquals(View.VISIBLE, descendants(toggle).filterIsInstance<IosSwitch>().single().visibility)
            assertEquals(0, single.choiceIndex())
            assertEquals(IosRow.UNREAD_CHOICE, double.choiceIndex())
        }
    }

    companion object {
        private const val ADDRESS = "AA:BB:CC:DD:EE:01"
        private fun capture() = ControlUiSnapshot(1, 123, ADDRESS, true, 0,
            textValues = mapOf("model_number" to "A3049", "model_name" to "AirPods Pro 2", "firmware" to "9A348",
                "serial" to "FIXTURE-ONE", "status" to "captured event", "setting_adaptive_strength_state" to "confirmed",
                "setting_adaptive_strength_confirmed" to "75", "mode_operation_phase" to "idle",
                "mode_operation_revision" to "0", "mode_operation_session" to "1", "mode_operation_address" to ADDRESS),
            booleanValues = mapOf("case_connected" to true, "multi_device" to false, "auto_connect" to false),
            intValues = mapOf("noise_mode" to 1, "stem_single" to 1, "stem_double" to 2, "stem_triple" to 3))
    }
}
