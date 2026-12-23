package me.hyperpods.bridge.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Keep the opt-in, real-View state regression connected to the ordinary delivery gate. */
class UiStatePolishWiringTest {
    private fun source(name: String) = File("src/main/java/me/hyperpods/bridge/ui/$name.kt").readText()

    @Test fun unknownStateAndDisabledInputUseTheRealControls() {
        val row = source("IosRow")
        assertTrue(row.contains("kind != Kind.SWITCH || switchValueKnown"))
        assertTrue(row.contains("switchView?.visibility = View.VISIBLE"))
        assertTrue(row.contains("unreadSwitchView?.visibility = View.GONE"))
        val main = source("MainActivity")
        assertTrue(main.contains("showUnavailable("))
        assertTrue(main.contains("renameInput?.error = getString(R.string.rename_name_required)"))
        val replay = File("src/renderTest/java/me/hyperpods/bridge/ui/UiStatePolishRenderTest.kt").readText()
        for (name in listOf("disabledEqualizerCannotBeEditedWithTheKeyboard",
            "unreadEqualizerDoesNotAnnounceOrShowGuessedValues", "anUnreadSwitchDoesNotSendAGuessedOppositeValue",
            "switchRowsOfferOneLabeledAccessibleTarget", "remainingPagesNarrowLargeText",
            "switchingToANoCaseModelKeepsLocalPopupAndOfflineReminderUsable",
            "anUnrecordedMicrophoneHasNoSelectedOptionUntilTheUserChooses",
            "emptyNameSubmittedFromTheKeyboardKeepsFocusAndExplainsWhatIsMissing")) {
            assertTrue(name, replay.contains("fun $name("))
        }
        assertTrue("Drive the actual App callback, not only row fan-out", replay.contains("it.onStateChanged("))
    }

    @Test fun repairProgressIsFiniteAndCannotOverwriteAnUnrelatedFailure() {
        val main = source("MainActivity")
        assertTrue(main.contains("diagnosticsModel.updateConnectionRepair(recovery)"))
        assertTrue(main.contains("diagnosticsModel.failConnectionRepair(message)"))
        val model = source("DiagnosticsModel")
        assertTrue(model.contains("main.postDelayed(connectionRepairTimeout, ConnectionRecovery.TIMEOUT_MS)"))
        assertTrue(model.contains("main.removeCallbacks(connectionRepairTimeout)"))
        val finish = model.substringAfter("private fun finishConnectionRepair(").substringBefore("fun refreshConnection()")
        assertTrue(finish.contains("val repairWidgetNext = widgetRepairAfterConnection"))
        assertTrue(finish.lineSequence().any { it.trim() == "if (repairWidgetNext) repairWidget(true) else work(true, true)" })
        assertFalse("Keep the repair busy until readback", finish.contains("busy = false"))
        val work = model.substringAfter("private fun work(").substringBefore("private data class Sample")
        assertTrue(work.contains("componentAction: Boolean = false, action: (() -> ActionResult)? = null"))
        assertTrue(work.indexOf("busy = true") in 0 until work.indexOf("enqueueRead(action, componentAction)"))
        assertTrue(model.contains("listOfNotNull(connectionNotice, failure)"))
        assertTrue(model.contains("if (it == previous) null else it.removePrefix(\"\$previous\\n\")"))
        val refresh = File("src/renderTest/java/me/hyperpods/bridge/ui/ReturnRefreshReplayTest.kt").readText()
        assertTrue(refresh.contains("fun connectionReadbackStaysBusyAndResolvesOnlyTheBluetoothPrerequisite("))
        assertTrue(refresh.contains("fun passiveScansCannotReplayAConsumedComponentFailureNotice("))
        val replay = File("src/renderTest/java/me/hyperpods/bridge/ui/UiStatePolishRenderTest.kt").readText()
        for (name in listOf("diagnosticConnectionRepairDisablesDuplicateActionsAndSurvivesRotation",
            "diagnosticTimeoutIsRetryableAndTheWarningDisappearsWhenConnectionRecovers",
            "diagnosticImmediateFailureKeepsItsActualReasonRatherThanInventingATimeout",
            "recoveredConnectionDoesNotEraseASeparateWidgetFailure",
            "widgetRepairRequiresConfirmationBeforeItCanQueueBehindConnection")) {
            assertTrue(name, replay.contains("fun $name("))
        }
    }

    @Test fun ordinaryConnectionRecoveryRetainsItsOriginalRequestAndDeadline() {
        val main = source("MainActivity")
        assertTrue(main.contains("ViewModelProvider(this)[ConnectionRecoveryModel::class.java].recovery"))
        assertTrue(main.contains("connectionRecovery.remainingMs(now)"))
        assertTrue(main.contains("uiHandler.postDelayed(connectionTimeout, remaining)"))
        val replay = File("src/renderTest/java/me/hyperpods/bridge/ui/ConnectionRecoveryActivityTest.kt").readText()
        for (name in listOf("recreationWhileWaitingForTheBinderKeepsTheExplicitRequest",
            "recreationAfterDispatchKeepsWaitingWithoutResendingOrExtendingItsDeadline",
            "recreationAfterConnectionTimeoutKeepsTheRetryState",
            "recreationAfterTheDeadlineCannotDispatchTheOldUnsentRequest",
            "finishingTheActivityDoesNotGiveANewLaunchItsOldRequest")) {
            assertTrue(name, replay.contains("fun $name("))
        }
        assertTrue(replay.contains("controller.recreate()"))
    }
}
