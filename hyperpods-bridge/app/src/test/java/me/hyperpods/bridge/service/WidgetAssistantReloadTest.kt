package me.hyperpods.bridge.service

import org.junit.Assert.*
import org.junit.Test

class WidgetAssistantReloadTest {
    private val bound = """
        * ServiceRecord{ddc2e4c u0 com.miui.personalassistant/.core.overlay.AssistantOverlayService c:com.miui.home}
          app=ProcessRecord{ce2c38f 27259:com.miui.personalassistant/u0a142}
          intent={act=com.miui.launcher.WINDOW_OVERLAY dat=app://com.miui.home:10150?sv=6&cv=3 pkg=com.miui.personalassistant}
          requested=true received=true hasBound=true doRebind=false
          * Client AppBindRecord{da8462c ProcessRecord{7be234a 6028:com.miui.home/u0a150}}
    """.trimIndent()
    private val pending = bound.replace("received=true hasBound=true", "received=false hasBound=false")

    private fun otherUser(state: String) = state.replace(" u0 ", " u10 ").replace("/u0a", "/u10a")

    @Test fun anotherUsersBoundOverlayCannotConfirmThePrimaryUsersRepair() {
        assertFalse(WidgetAssistantReload.isReady(otherUser(bound)))
        assertFalse(WidgetAssistantReload.isReady(pending + "\n" + otherUser(bound)))
        assertFalse(WidgetAssistantReload.isReady(otherUser(bound) + "\n" + pending))
        assertTrue(WidgetAssistantReload.isReady(bound + "\n" + otherUser(pending)))
    }

    @Test fun pendingAndBoundEvidenceCannotBeCombinedAcrossServiceRecords() {
        val noHome = bound.replace("6028:com.miui.home/", "6028:other.client/")
        assertFalse(WidgetAssistantReload.isReady(noHome + "\n" + pending))
    }

    @Test fun anotherUsersReadyOverlayDoesNotSkipTheTargetsRecovery() {
        var started = false
        var starts = 0
        assertTrue(WidgetAssistantReload.restore(
            { (if (started) bound else pending) + "\n" + otherUser(bound) },
            { starts++; started = true; true }, {},
        ))
        assertEquals(1, starts)
    }

    @Test fun readyRequiresLiveProcessAndCompletedHomeBinding() {
        assertTrue(WidgetAssistantReload.isReady(bound))
        for (state in listOf("", pending,
            bound.replace("app=ProcessRecord", "pending=ProcessRecord"),
            bound.replace("6028:com.miui.home/", "6028:other.client/"),
            bound.replace("27259:com.miui.personalassistant/", "27259:other.process/"))) {
            assertFalse(state, WidgetAssistantReload.isReady(state))
        }
    }

    @Test fun naturalRebindCompletesWithoutRedundantStartRequest() {
        var reads = 0
        var pauses = 0
        assertTrue(WidgetAssistantReload.restore(
            { if (++reads < 3) pending else bound },
            { error("Home is already restoring its overlay") },
            { pauses++ },
        ))
        assertEquals(3, reads)
        assertEquals(2, pauses)
    }

    @Test fun alreadyBoundReturnsImmediately() {
        assertTrue(WidgetAssistantReload.restore({ bound }, { error("unneeded start") }, { error("unneeded wait") }))
    }

    @Test fun explicitStartWaitsForBindingRatherThanJustProcessCreation() {
        var started = false
        var afterStart = 0
        assertTrue(WidgetAssistantReload.restore(
            { if (started && ++afterStart >= 3) bound else pending },
            { started = true; true }, {},
        ))
        assertEquals(3, afterStart)
    }

    @Test fun rejectedStartFailsWithoutRetryingOrAcceptingAPid() {
        var starts = 0
        var reads = 0
        assertFalse(WidgetAssistantReload.restore({ reads++; pending }, { starts++; false }, {}))
        assertEquals(1, starts)
        assertEquals(10, reads)
    }

    @Test fun acceptedStartWithoutBindingStillFailsWithinBoundedWait() {
        var reads = 0
        var starts = 0
        var pauses = 0
        assertFalse(WidgetAssistantReload.restore({ reads++; pending }, { starts++; true }, { pauses++ }))
        assertEquals(1, starts)
        assertEquals(20, reads)
        assertEquals(18, pauses)
    }
}
