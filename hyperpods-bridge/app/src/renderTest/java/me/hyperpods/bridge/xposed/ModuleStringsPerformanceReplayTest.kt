package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.LocaleList
import java.io.File
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Host replay only: Android ART, Bluetooth and page rendering are outside this measurement. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ModuleStringsPerformanceReplayTest {
    private data class Sample(val ns: Double, val bytes: Double, val checksum: Int)

    @After fun tearDown() {
        ModuleStrings.resetForTest()
        LegacyModuleStrings.resetForTest()
    }

    @Test fun frozenAndCurrentResolversProduceIdenticalResultsInAlternatingTimedReplays() {
        // Management APIs are host-JDK-only and absent from the Android compile SDK.
        val bean = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val counter = Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        val threadId = Thread.currentThread().id
        fun measure(count: Int, action: (Int) -> String): Sample {
            val beforeBytes = counter.invoke(bean, threadId) as Long
            var checksum = 1
            val start = System.nanoTime()
            repeat(count) { checksum = 31 * checksum + action(it).hashCode() }
            val elapsed = System.nanoTime() - start
            val allocated = (counter.invoke(bean, threadId) as Long) - beforeBytes
            return Sample(elapsed.toDouble() / count, allocated.toDouble() / count, checksum)
        }

        val rows = mutableListOf("scenario,old_ns,new_ns,speedup,old_bytes,new_bytes")
        val raw = mutableListOf("scenario,round,implementation,ns,bytes,checksum")
        fun compare(name: String, count: Int, old: (Int) -> String, current: (Int) -> String) {
            ModuleStrings.resetForTest()
            LegacyModuleStrings.resetForTest()
            repeat(32) { assertEquals("$name/$it", old(it), current(it)) }
            repeat(4) { measure(count, old); measure(count, current) }
            val before = mutableListOf<Sample>()
            val after = mutableListOf<Sample>()
            repeat(9) { round ->
                if (round % 2 == 0) {
                    before += measure(count, old); after += measure(count, current)
                } else {
                    after += measure(count, current); before += measure(count, old)
                }
                assertEquals("$name round $round output", before.last().checksum, after.last().checksum)
                for ((label, sample) in listOf("old" to before.last(), "new" to after.last())) {
                    raw += String.format(Locale.US, "%s,%d,%s,%.2f,%.2f,%d",
                        name, round, label, sample.ns, sample.bytes, sample.checksum)
                }
            }
            val oldNs = before.map { it.ns }.sorted()[4]
            val newNs = after.map { it.ns }.sorted()[4]
            rows += String.format(Locale.US, "%s,%.2f,%.2f,%.4f,%.2f,%.2f", name, oldNs, newNs,
                oldNs / newNs, before.map { it.bytes }.sorted()[4], after.map { it.bytes }.sorted()[4])
        }

        val module: Context = RuntimeEnvironment.getApplication()
        fun host(tag: String): Context {
            val localized = module.createConfigurationContext(Configuration(module.resources.configuration).apply {
                setLocales(LocaleList(Locale.forLanguageTag(tag)))
            })
            return object : ContextWrapper(localized) {
                override fun getPackageName(): String = "com.android.settings"
                override fun createPackageContext(packageName: String, flags: Int): Context = module
            }
        }
        val english = host("en-US")
        val chinese = host("zh-CN")
        val keys = listOf("dlg_find_side_left", "dlg_find_side_right", "device_info_unread",
            "btn_confirm", "btn_cancel", "mode_change_unconfirmed", "mode_change_send_failed",
            "inject_copy_connecting", "inject_copy_control_connecting", "inject_copy_control_disconnected",
            "inject_copy_control_standby", "inject_copy_allow_off_required")
        compare("repeated_label", 1500,
            { LegacyModuleStrings.resolve(english, keys[0]) },
            { ModuleStrings.resolve(english, keys[0]) })
        compare("settings_12_labels", 1500,
            { LegacyModuleStrings.resolve(english, keys[it % keys.size]) },
            { ModuleStrings.resolve(english, keys[it % keys.size]) })
        compare("formatted_error", 1500,
            { LegacyModuleStrings.resolve(english, "inject_copy_set_failed", -(it % 9)) },
            { ModuleStrings.resolve(english, "inject_copy_set_failed", -(it % 9)) })
        // Cold-path control: replacing the entire configuration on every call is intentionally
        // included so the cost of populating a new cache cannot be hidden by warm-hit numbers.
        compare("language_switch_each_call", 150,
            { LegacyModuleStrings.resolve(if (it % 2 == 0) english else chinese, keys[0]) },
            { ModuleStrings.resolve(if (it % 2 == 0) english else chinese, keys[0]) })

        println(rows.joinToString("\n"))
        System.getenv("HP_MODULE_STRINGS_BENCHMARK_DIR")?.let { path ->
            val directory = File(path).apply { mkdirs() }
            File(directory, "module-strings-benchmark.csv").writeText(rows.joinToString("\n", postfix = "\n"))
            File(directory, "module-strings-samples.csv").writeText(raw.joinToString("\n", postfix = "\n"))
        }
    }
}
