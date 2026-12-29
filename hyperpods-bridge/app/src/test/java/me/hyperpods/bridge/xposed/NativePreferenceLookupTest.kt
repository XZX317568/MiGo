package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class NativePreferenceLookupTest {
    @Test fun externalFindReturnReusesHomeProfilesWithoutCreatingDuplicates() {
        val hfp = Any()
        val a2dp = Any()
        val home = linkedMapOf<String, Any>("HEADSET" to hfp, "A2DP" to a2dp)
        val find = linkedMapOf<String, Any>("FindShow" to Any())
        var current = home
        fun hostFind(key: String) = current[key] ?: NativePreferenceLookup.find(key, listOf(home, find)) {
            screen, target -> screen[target.toString()]
        }
        repeat(3) {
            current = find
            // Host onResume refreshProfiles: create only when findPreference cannot find the existing row.
            for (key in listOf("HEADSET", "A2DP")) if (hostFind(key) == null) home[key + it] = Any()
            assertSame(hfp, hostFind("HEADSET"))
            assertSame(a2dp, hostFind("A2DP"))
            current = home
            assertEquals(2, home.size)
        }
    }

    @Test fun movedAndInlineRowsRemainDiscoverableAndUnknownKeysStayMissing() {
        val row = Any()
        val inline = mapOf("listening" to row)
        val detail = mapOf("RingFind" to row)
        for (key in listOf("listening", "RingFind")) assertSame(row,
            NativePreferenceLookup.find(key, listOf(inline, detail)) { screen, target -> screen[target.toString()] })
        assertNull(NativePreferenceLookup.find("unknown", listOf(detail)) { screen, target -> screen[target.toString()] })
        assertNull(NativePreferenceLookup.find(null, listOf(detail)) { _, _ -> error("must not search") })
        assertNull(NativePreferenceLookup.find("", listOf(detail)) { _, _ -> error("must not search") })
    }

    @Test fun hostLookupHookOnlySupplementsMissesForTheActiveFragment() {
        var directory: File? = File(System.getProperty("user.dir") ?: ".")
        while (directory != null && !File(directory, "src/main/AndroidManifest.xml").isFile) {
            directory = directory.parentFile
        }
        val base = File(requireNotNull(directory), "src/main/java/me/hyperpods/bridge/xposed")
        val injector = File(base, "FeatureUiInjector.kt").readText()
        val hook = injector.substringAfter("// 宿主 onResume/refreshProfiles")
            .substringBefore("clazz.methods.firstOrNull { it.name == \"onPause\"")
        assertTrue(hook.contains("it.name == \"findPreference\""))
        assertTrue(hook.contains("CharSequence::class.java"))
        assertTrue(hook.contains("HookRegistration.hookMethod(\"FeatureUiInjector.navigationLookup\""))
        assertTrue(hook.contains("override fun afterHookedMethod"))
        assertTrue(hook.contains("param.thisObject !== pageSession.activeFragment || param.hasThrowable() || param.result != null"))
        assertTrue(hook.contains("pageSession.nativeNavigator?.find(param.args[0] as? CharSequence)"))
        assertTrue(hook.contains("param.result = it"))
        val navigator = File(base, "NativePreferenceNavigator.kt").readText()
        val lookup = navigator.substringAfter("fun find(key:").substringBefore("/**")
        assertTrue(lookup.contains("NativePreferenceLookup.find"))
        assertTrue(lookup.contains("listOfNotNull(inlineListeningScreen) + pages.values.mapNotNull { it.existingScreen }"))
        assertTrue(lookup.contains("call(screen, \"findPreference\", target)"))
        assertFalse(lookup.contains("it.screen"))
        assertFalse(lookup.contains("call(fragment,"))
    }
}
