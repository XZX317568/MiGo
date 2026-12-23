package me.hyperpods.bridge.service

import android.app.AlarmManager
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** The manifest closes external delivery; this checks that all authorized recovery stays intact. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BootRecoveryReceiverReplayTest {
    @Test fun bootAndUpdateActivateThroughTheInternalService() {
        for (action in BootTriggers.ACTIONS) {
            val context = RecordingContext()
            BootReceiver().onReceive(context, Intent(action).putExtra("request_connect", true))
            assertEquals(1, context.internalStarts.size)
            assertEquals(InternalControlService::class.java.name,
                context.internalStarts.single().component!!.className)
            assertFalse("broadcast extras must not become commands",
                context.internalStarts.single().hasExtra("request_connect"))
            assertTrue(context.foregroundStarts.isEmpty())
            assertTrue(context.alarms().isEmpty())
        }
    }

    @Test fun nullOrUnrelatedActionsDoNotActivateAnything() {
        val context = RecordingContext()
        for (intent in listOf(null, Intent(), Intent("other").putExtra("request_connect", true))) {
            BootReceiver().onReceive(context, intent)
        }
        assertTrue(context.internalStarts.isEmpty())
        assertTrue(context.foregroundStarts.isEmpty())
        assertTrue(context.alarms().isEmpty())
    }

    @Test fun deniedBackgroundStartKeepsOneSelfRetryAndDoesNotLoop() {
        val context = RecordingContext(refuseInternal = true)
        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, context.internalStarts.size)
        assertEquals(AirPodsControlService::class.java.name,
            context.foregroundStarts.single().component!!.className)
        assertEquals(1, context.alarms().size)
        val alarm = shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm!!
        val pending = alarm.operation!!
        assertTrue("the scheduled command cannot be changed by its holder",
            shadowOf(pending).isImmutable)
        val retry = shadowOf(pending).savedIntent
        assertEquals(BootReceiver::class.java.name, retry.component!!.className)
        assertEquals(BootReceiver.ACTION_RETRY, retry.action)
        BootReceiver().onReceive(context, retry)
        assertEquals(2, context.internalStarts.size)
        assertEquals(2, context.foregroundStarts.size)
        assertTrue("a denied retry must not schedule another retry", context.alarms().isEmpty())
    }

    @Test fun successfulSelfRetryDoesNotScheduleAnyFurtherWork() {
        val context = RecordingContext()
        BootReceiver().onReceive(context, Intent(BootReceiver.ACTION_RETRY))
        assertEquals(1, context.internalStarts.size)
        assertTrue(context.foregroundStarts.isEmpty())
        assertTrue(context.alarms().isEmpty())
    }

    @Test fun theNinetySecondRetryUsesElapsedTimeWithoutAddingAWakeup() {
        val context = RecordingContext(refuseInternal = true)
        val scheduledAt = android.os.SystemClock.elapsedRealtime()

        BootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

        val alarm = context.alarms().single()
        assertEquals("A relative boot-recovery delay must not follow wall-clock corrections",
            AlarmManager.ELAPSED_REALTIME, alarm.type)
        assertEquals(scheduledAt + 90_000L, alarm.triggerAtTime)
        assertEquals(0L, alarm.interval)
        assertEquals(BootReceiver.ACTION_RETRY, shadowOf(alarm.operation!!).savedIntent.action)
    }

    private class RecordingContext(private val refuseInternal: Boolean = false) :
        ContextWrapper(RuntimeEnvironment.getApplication()) {
        val internalStarts = mutableListOf<Intent>()
        val foregroundStarts = mutableListOf<Intent>()
        override fun startService(service: Intent): ComponentName? {
            internalStarts += Intent(service)
            if (refuseInternal) throw IllegalStateException("background start refused")
            return service.component
        }
        override fun startForegroundService(service: Intent): ComponentName? {
            foregroundStarts += Intent(service)
            return service.component
        }
        fun alarms() = shadowOf(getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms
    }
}
