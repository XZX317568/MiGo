package me.hyperpods.bridge.diagnostics

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class WearRouteTraceReplayTest {
    @Test fun changedStateIsPersistedWithoutPollingAndTheHistoryIsBounded() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("hyperpods_wear_trace", Context.MODE_PRIVATE)
        val delegate = WearRouteTrace::class.java.getDeclaredField("writer\$delegate")
            .apply { isAccessible = true }.get(WearRouteTrace) as Lazy<*>
        if (delegate.isInitialized()) flush()
        (WearRouteTrace::class.java.getDeclaredField("latest").apply { isAccessible = true }
            .get(WearRouteTrace) as MutableMap<*, *>).clear()
        (WearRouteTrace::class.java.getDeclaredField("events").apply { isAccessible = true }
            .get(WearRouteTrace) as ArrayDeque<*>).clear()
        prefs.edit().clear().commit()
        WearRouteTrace.record(context, "wear_observed", "session=1 left=unknown")
        WearRouteTrace.record(context, "wear_observed", "session=1 left=unknown")
        flush()
        assertEquals(1, prefs.getString("events", "")!!.lines().size)
        assertEquals(me.hyperpods.bridge.xposed.FeatureUiInjector.BUILD_MARK, prefs.getString("build", ""))
        for (session in 2..120) {
            WearRouteTrace.record(context, "wear_observed", "session=$session left=stable")
        }
        WearRouteTrace.record(context, "release_executed", "session=120 epoch=4")
        flush()
        val lines = prefs.getString("events", "")!!.lines()
        assertEquals(96, lines.size)
        assertTrue(lines.last().contains("release_executed session=120 epoch=4"))
        assertFalse(lines.any { it.contains("session=1 ") })
    }

    private fun flush() {
        val writer = WearRouteTrace::class.java.getDeclaredField("writer\$delegate")
            .apply { isAccessible = true }.get(WearRouteTrace) as Lazy<*>
        (writer.value as ExecutorService).submit {}.get(5, TimeUnit.SECONDS)
    }
}
