package me.hyperpods.bridge.xposed

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import me.hyperpods.bridge.R
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ModuleStringsCacheReplayTest {
    private lateinit var module: CountingStringModule

    @Before fun setUp() {
        ModuleStrings.resetForTest()
        LegacyModuleStrings.resetForTest()
        module = CountingStringModule(RuntimeEnvironment.getApplication())
    }

    @After fun tearDown() {
        ModuleStrings.resetForTest()
        LegacyModuleStrings.resetForTest()
    }

    @Test fun successfulIdsAreReusedButEveryCallReadsAndFormatsTheCurrentText() {
        val host = module.host("en-US")
        assertEquals("Setting failed (%1\$d)", ModuleStrings.resolve(host, "inject_copy_set_failed"))
        repeat(40) { code ->
            assertEquals("Setting failed ($code)", ModuleStrings.resolve(host, "inject_copy_set_failed", code))
        }
        assertEquals(1, module.identifiers.get())
        assertEquals(41, module.stringReads.get())
        assertEquals(1, module.configurations.size)
    }

    @Test fun missingAndThrowingLookupsRetryAndKeepTheActualArguments() {
        val host = module.host("en-US")
        module.missing = true
        assertEquals("inject_copy_set_failed -5", ModuleStrings.resolve(host, "inject_copy_set_failed", -5))
        assertEquals("inject_copy_set_failed -4", ModuleStrings.resolve(host, "inject_copy_set_failed", -4))
        module.missing = false
        module.lookupFailure = true
        assertEquals("inject_copy_set_failed -3", ModuleStrings.resolve(host, "inject_copy_set_failed", -3))
        module.lookupFailure = false
        assertEquals("Setting failed (-2)", ModuleStrings.resolve(host, "inject_copy_set_failed", -2))
        assertEquals("Setting failed (-1)", ModuleStrings.resolve(host, "inject_copy_set_failed", -1))
        assertEquals(4, module.identifiers.get())
    }

    @Test fun aFailedTextReadEvictsTheIdAndTheNextRequestCanRecover() {
        val host = module.host("en-US")
        assertEquals("Find left bud", ModuleStrings.resolve(host, "dlg_find_side_left"))
        module.readFailure = true
        assertEquals("dlg_find_side_left", ModuleStrings.resolve(host, "dlg_find_side_left"))
        assertEquals(1, module.identifiers.get())
        module.readFailure = false
        assertEquals("Find left bud", ModuleStrings.resolve(host, "dlg_find_side_left"))
        assertEquals(2, module.identifiers.get())
    }

    @Test fun configurationSnapshotsSurviveInPlaceLocaleThemeFontDensityAndWidthChanges() {
        val host = module.host("zh-CN")
        assertEquals("查找左耳", ModuleStrings.resolve(host, "dlg_find_side_left"))
        val originalSnapshot = module.configurations.single()
        assertNotSame(host.configuration, originalSnapshot)
        host.configuration.setLocales(LocaleList(Locale.US))
        assertEquals("Find left bud", ModuleStrings.resolve(host, "dlg_find_side_left"))
        assertEquals("zh-CN", originalSnapshot.locales[0].toLanguageTag())

        val changes: List<(Configuration) -> Unit> = listOf(
            { it.uiMode = (it.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if ((it.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
                    Configuration.UI_MODE_NIGHT_NO else Configuration.UI_MODE_NIGHT_YES },
            { it.fontScale = 1.8f },
            { it.densityDpi += 80 },
            { it.screenWidthDp += 100 }
        )
        changes.forEachIndexed { index, change ->
            change(host.configuration)
            assertEquals("Find left bud", ModuleStrings.resolve(host, "dlg_find_side_left"))
            assertEquals("Find left bud", ModuleStrings.resolve(host, "dlg_find_side_left"))
            assertEquals(index + 3, module.configurations.size)
            assertEquals(index + 3, module.identifiers.get())
        }
        host.configuration.setTo(originalSnapshot)
        assertEquals("查找左耳", ModuleStrings.resolve(host, "dlg_find_side_left"))
        assertEquals(7, module.identifiers.get())
    }

    @Test fun equivalentHostsReuseTheCacheAndResetReacquiresTheModule() {
        val first = module.host("en-US")
        val second = module.host("en-US")
        assertEquals("Find left bud", ModuleStrings.resolve(first, "dlg_find_side_left"))
        assertEquals("Find left bud", ModuleStrings.resolve(second, "dlg_find_side_left"))
        assertEquals(1, module.packages.get())
        assertEquals(1, module.identifiers.get())
        ModuleStrings.resetForTest()
        assertEquals("Find left bud", ModuleStrings.resolve(second, "dlg_find_side_left"))
        assertEquals(2, module.packages.get())
        assertEquals(2, module.identifiers.get())
    }

    @Test fun unavailableHostsKeepArgumentsAndDoNotTouchModuleResources() {
        assertEquals("missing -5/100% %s", ModuleStrings.resolve(null, "missing", -5, "100% %s"))
        val host = module.host("en-US", "")
        assertEquals("missing -4", ModuleStrings.resolve(host, "missing", -4))
        assertEquals(0, module.packages.get())
        assertEquals(0, module.identifiers.get())
    }

    @Test fun everyPackagedStringAndFormattedFeedbackMatchesTheFrozenBaseline() {
        val names = R.string::class.java.fields.map { it.name }.sorted()
        assertTrue("Exercise the complete packaged string inventory", names.size > 100)
        for (tag in listOf("zh-CN", "en-US", "zh-CN")) {
            val host = module.host(tag)
            for (key in names) {
                val expected = LegacyModuleStrings.resolve(host, key)
                assertEquals("$tag/$key", expected, ModuleStrings.resolve(host, key))
                assertEquals("$tag/$key cached", expected, ModuleStrings.resolve(host, key))
            }
            for (code in listOf(-9, -5, -1, 0, 100)) {
                for (key in listOf("inject_copy_set_failed", "inject_rename_failed", "inject_copy_chime_volume_toast")) {
                    assertEquals(LegacyModuleStrings.resolve(host, key, code), ModuleStrings.resolve(host, key, code))
                }
            }
        }
    }

    @Test fun simultaneousHostsKeepTheirOwnLanguageAndFormattingArguments() {
        val hosts = listOf(module.host("zh-CN"), module.host("en-US"))
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 4).map { worker ->
                pool.submit {
                    repeat(40) { iteration ->
                        val code = worker * 40 + iteration
                        val english = worker % 2 == 1
                        val expected = if (english) "Setting failed ($code)" else "设置失败($code)"
                        assertEquals(expected, ModuleStrings.resolve(hosts[worker % 2], "inject_copy_set_failed", code))
                    }
                }
            }
            tasks.forEach { it.get(20, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}

/** Delegate to real packaged Resources; count only the lookup/read boundaries being optimized. */
@Suppress("DEPRECATION")
internal class CountingStringModule(base: Context) : ContextWrapper(base) {
    val identifiers = AtomicInteger()
    val stringReads = AtomicInteger()
    val packages = AtomicInteger()
    val configurations = CopyOnWriteArrayList<Configuration>()
    var missing = false
    var lookupFailure = false
    var readFailure = false

    fun host(tag: String, packageName: String = "com.android.settings"): StringHost =
        StringHost(this, tag, packageName)

    override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
        configurations += overrideConfiguration
        val configured = baseContext.createConfigurationContext(overrideConfiguration)
        val delegate = configured.resources
        val counted = object : Resources(delegate.assets, delegate.displayMetrics, delegate.configuration) {
            override fun getIdentifier(name: String, defType: String?, defPackage: String?): Int {
                identifiers.incrementAndGet()
                if (lookupFailure) throw Resources.NotFoundException(name)
                return if (missing) 0 else delegate.getIdentifier(name, defType, defPackage)
            }
            override fun getString(id: Int): String {
                stringReads.incrementAndGet()
                if (readFailure) throw Resources.NotFoundException(id.toString())
                return delegate.getString(id)
            }
            override fun getString(id: Int, vararg formatArgs: Any): String {
                stringReads.incrementAndGet()
                if (readFailure) throw Resources.NotFoundException(id.toString())
                return delegate.getString(id, *formatArgs)
            }
        }
        return object : ContextWrapper(configured) {
            override fun getResources(): Resources = counted
        }
    }
}

@Suppress("DEPRECATION")
internal class StringHost(
    private val module: CountingStringModule,
    tag: String,
    private val hostPackageName: String
) : ContextWrapper(module.baseContext) {
    val configuration = Configuration(baseContext.resources.configuration).apply {
        setLocales(LocaleList(Locale.forLanguageTag(tag)))
    }
    private val hostResources = object : Resources(assets, baseContext.resources.displayMetrics, configuration) {
        override fun getConfiguration(): Configuration = this@StringHost.configuration
    }
    override fun getResources(): Resources = hostResources
    override fun getPackageName(): String = hostPackageName
    override fun createPackageContext(packageName: String, flags: Int): Context {
        module.packages.incrementAndGet()
        return module
    }
}
