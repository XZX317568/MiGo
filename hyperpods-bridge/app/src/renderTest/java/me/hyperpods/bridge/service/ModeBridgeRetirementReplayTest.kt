package me.hyperpods.bridge.service

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Looper
import android.os.Process
import java.time.Duration
import me.hyperpods.bridge.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ModeBridgeRetirementReplayTest {
    @Test fun evenTrustedLegacyCommandsCannotStartOrBindTheControlService() {
        val context = RecordingContext(RuntimeEnvironment.getApplication())
        val receiver = ModeBridgeReceiver()
        // Reproduce a sender accepted by the old relay. A missing sender would only test
        // its old rejection branch, not whether privileged commands remain inert.
        val pending = BroadcastReceiver.PendingResult::class.java.declaredConstructors
            .single { it.parameterCount == 12 }.apply { isAccessible = true }
            .newInstance(0, null, null, 0, false, false, true, null, 0, 0,
                Process.myUid(), context.packageName)
        ReflectionHelpers.setField(receiver, "mPendingResult", pending)
        assertEquals(Process.myUid(), receiver.sentFromUid)

        for (mode in NoiseMode.OFF..NoiseMode.ADAPTIVE) {
            receiver.onReceive(context, Intent(ModeBridgeReceiver.ACTION)
                .putExtra(ModeBridgeReceiver.EXTRA_NOISE, mode)
                .putExtra("request_connect", true)
                .putExtra(InternalControlService.EXTRA_REQUIRE_FOREGROUND, true))
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))

        assertEquals(emptyList<String>(), context.effects)
        assertFalse(shadowOf(receiver).wentAsync())
    }

    private class RecordingContext(base: Context) : ContextWrapper(base) {
        val effects = mutableListOf<String>()

        override fun startService(service: Intent): ComponentName? {
            effects += "startService"
            return service.component
        }

        override fun startForegroundService(service: Intent): ComponentName? {
            effects += "startForegroundService"
            return service.component
        }

        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
            effects += "bindService"
            return false
        }

        override fun sendBroadcast(intent: Intent) {
            effects += "sendBroadcast"
        }

        override fun sendBroadcast(intent: Intent, receiverPermission: String?) {
            effects += "sendBroadcastWithPermission"
        }
    }
}
