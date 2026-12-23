package me.hyperpods.bridge.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import me.hyperpods.bridge.R
import me.hyperpods.bridge.backend.ControlUiSnapshot
import me.hyperpods.bridge.protocol.VoiceAssistantLauncher
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

class DeviceCapabilityTierTest {
    private val now = 20_000L

    @Before fun reset() {
        DeviceCapabilityDetector.clearCachedRootForTest()
    }

    @After fun tearDown() {
        DeviceCapabilityDetector.clearCachedRootForTest()
    }

    private fun fakeContext(): Pair<Context, MutableMap<String, MutableMap<String, Any>>> {
        val stores = linkedMapOf<String, MutableMap<String, Any>>()
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val map = stores.getOrPut(name.orEmpty()) { linkedMapOf() }
                val editor = Proxy.newProxyInstance(
                    javaClass.classLoader,
                    arrayOf(SharedPreferences.Editor::class.java)
                ) { proxy, method, args ->
                    when (method.name) {
                        "putBoolean", "putInt", "putLong", "putFloat", "putString", "putStringSet" -> {
                            val key = args!![0] as String
                            val value = args[1]
                            if (value == null) map.remove(key) else map[key] = value
                            proxy
                        }
                        "remove" -> {
                            map.remove(args!![0] as String)
                            proxy
                        }
                        "clear" -> {
                            map.clear()
                            proxy
                        }
                        "apply" -> null
                        "commit" -> true
                        else -> null
                    }
                } as SharedPreferences.Editor
                return Proxy.newProxyInstance(
                    javaClass.classLoader,
                    arrayOf(SharedPreferences::class.java)
                ) { proxy, method, args ->
                    when (method.name) {
                        "edit" -> editor
                        "contains" -> map.containsKey(args!![0])
                        "getAll" -> map.toMap()
                        "getBoolean" -> (map[args!![0]] as? Boolean) ?: (args[1] as Boolean)
                        "getInt" -> (map[args!![0]] as? Int) ?: (args[1] as Int)
                        "getLong" -> (map[args!![0]] as? Long) ?: (args[1] as Long)
                        "getFloat" -> (map[args!![0]] as? Float) ?: (args[1] as Float)
                        "getString" -> (map[args!![0]] as? String) ?: (args[1] as? String)
                        "getStringSet" -> map[args!![0]] ?: args[1]
                        "toString" -> "FakeSharedPreferences($name)"
                        "hashCode" -> System.identityHashCode(map)
                        "equals" -> proxy === args?.get(0)
                        else -> null
                    }
                } as SharedPreferences
            }
        }
        return context to stores
    }

    private fun xiaomiHosts(installed: Boolean = true) = mapOf(
        "com.android.settings" to EnhancementSetupReader.Host(true, "1.0 (1)"),
        "com.milink.service" to EnhancementSetupReader.Host(installed, if (installed) "1.0 (1)" else null),
        "com.miui.securitycenter" to EnhancementSetupReader.Host(installed, if (installed) "1.0 (1)" else null)
    )

    @Test fun unrootedDeviceWithoutHostEvidenceClassifiesAsNoRoot() {
        val profile = DeviceCapabilityDetector.classify(
            manufacturer = "Xiaomi",
            brand = "Redmi",
            hosts = xiaomiHosts(installed = true),
            localStates = listOf(0, 0, 0),
            snapshot = null,
            nowElapsedMs = now,
            rootGranted = null,
            enhancementsPaused = false
        )
        assertEquals(DeviceCapabilityTier.NO_ROOT, profile.tier)
        assertTrue(profile.needsRootOrLsposedHint)
        assertFalse(profile.supportsOnboardingFeature(OnboardingFeatureControls.Feature.LID_ISLAND))
        assertFalse(profile.supportsOnboardingFeature(OnboardingFeatureControls.Feature.MULTI_DEVICE))
        assertTrue(profile.supportsOnboardingFeature(OnboardingFeatureControls.Feature.LID_POPUP))
    }

    @Test fun probeAndVerifiedHostsAreSeparateFromTierAndPauseOverridesBoth() {
        val hosts = listOf("native_settings", "native_hub", "official_widget", "native_island",
            "precise_route", "vendor_id", "multi_device")
        val ready = ControlUiSnapshot(1L, now, "AA:BB:CC:DD:EE:FF", true, 0,
            intValues = hosts.associate { "runtime_${it}_state" to 1 })
        fun profile(root: Boolean?, snapshot: ControlUiSnapshot? = null, paused: Boolean = false) =
            DeviceCapabilityDetector.classify("Xiaomi", "Redmi", xiaomiHosts(), emptyList(), snapshot, now, root, paused)
        assertEquals(R.string.tier_no_root_quiet_hint, profile(null).hintRes)
        assertEquals(R.string.tier_probe_root_missing, profile(false).hintRes)
        assertTrue(profile(true).verifiedFeatures.isEmpty())
        assertEquals(DeviceCapabilityTier.XIAOMI_ENHANCED, profile(true).tier)
        assertEquals(R.string.tier_paused, profile(true, ready, true).hintRes)
        assertTrue(profile(true, ready, true).verifiedFeatures.isEmpty())
        assertEquals(7, profile(null, ready).verifiedFeatures.size)
        assertTrue(R.string.tier_multi in profile(null, ready).verifiedFeatures)
        assertTrue(profile(true, ready.copy(capturedAtElapsedMs = 1)).verifiedFeatures.isEmpty())
        assertNull(DeviceCapabilityDetector.cachedRootResult())
    }

    @Test fun rootedNonXiaomiDeviceClassifiesAsRootGeneral() {
        val profile = DeviceCapabilityDetector.classify(
            manufacturer = "Google",
            brand = "google",
            hosts = xiaomiHosts(installed = false),
            localStates = listOf(0, 0, 0),
            snapshot = null,
            nowElapsedMs = now,
            rootGranted = true,
            enhancementsPaused = false
        )
        assertEquals(DeviceCapabilityTier.ROOT_GENERAL, profile.tier)
        assertFalse(profile.needsRootOrLsposedHint)
        assertFalse(profile.supportsOnboardingFeature(OnboardingFeatureControls.Feature.LID_ISLAND))
        assertTrue(profile.supportsOnboardingFeature(OnboardingFeatureControls.Feature.MULTI_DEVICE))
    }

    @Test fun xiaomiWithActiveLsposedEvidenceClassifiesAsXiaomiEnhancedWithoutNeedingRootProbe() {
        val snap = ControlUiSnapshot(
            1L,
            now,
            "AA:BB:CC:DD:EE:01",
            true,
            0,
            intValues = mapOf("runtime_native_settings_state" to 1)
        )
        val profile = DeviceCapabilityDetector.classify(
            manufacturer = "Xiaomi",
            brand = "Redmi",
            hosts = xiaomiHosts(installed = true),
            localStates = listOf(0, 0, 0),
            snapshot = snap,
            nowElapsedMs = now,
            rootGranted = null,
            enhancementsPaused = false
        )
        assertEquals(DeviceCapabilityTier.XIAOMI_ENHANCED, profile.tier)
        assertEquals(listOf(R.string.tier_settings), profile.verifiedFeatures)
        assertFalse(profile.needsRootOrLsposedHint)
        assertTrue(profile.supportsOnboardingFeature(OnboardingFeatureControls.Feature.LID_ISLAND))
        assertTrue(profile.supportsOnboardingFeature(OnboardingFeatureControls.Feature.MULTI_DEVICE))
    }

    @Test fun xiaomiWithLocalHostEvidenceClassifiesAsXiaomiEnhancedEvenOffline() {
        val profile = DeviceCapabilityDetector.classify(
            manufacturer = "Redmi",
            brand = "Redmi",
            hosts = xiaomiHosts(installed = true),
            localStates = listOf(1, 0, 0),
            snapshot = null,
            nowElapsedMs = now,
            rootGranted = null,
            enhancementsPaused = false
        )
        assertEquals(DeviceCapabilityTier.XIAOMI_ENHANCED, profile.tier)
    }

    @Test fun rootProbeOutputParserAcceptsSuExecHeaderAndRejectsFailures() {
        assertTrue(DeviceCapabilityDetector.parseRootProbeOutput("code=0\n0\n"))
        assertTrue(DeviceCapabilityDetector.parseRootProbeOutput("code=0\nuid=0(root) gid=0(root)\n"))
        assertTrue(DeviceCapabilityDetector.parseRootProbeOutput("0\n"))
        assertFalse(DeviceCapabilityDetector.parseRootProbeOutput("code=1\n0\n"))
        assertFalse(DeviceCapabilityDetector.parseRootProbeOutput("code=0\n10312\n"))
        assertFalse(DeviceCapabilityDetector.parseRootProbeOutput("su_failed: no working su binary"))
        assertFalse(DeviceCapabilityDetector.parseRootProbeOutput(""))
    }

    @Test fun reliesOnRememberedRootTracksExplicitRootWithoutLiveHostEvidence() {
        val noRoot = DeviceCapabilityDetector.classify(
            "Xiaomi", "Redmi", xiaomiHosts(), listOf(0, 0, 0), null, now, null, false
        )
        assertFalse(noRoot.reliesOnRememberedRoot)

        val rememberedOnly = DeviceCapabilityDetector.classify(
            "Xiaomi", "Redmi", xiaomiHosts(), listOf(0, 0, 0), null, now, true, false
        )
        assertEquals(DeviceCapabilityTier.XIAOMI_ENHANCED, rememberedOnly.tier)
        assertTrue(rememberedOnly.reliesOnRememberedRoot)

        val liveHost = DeviceCapabilityDetector.classify(
            "Xiaomi", "Redmi", xiaomiHosts(), listOf(1, 0, 0), null, now, true, false
        )
        assertEquals(DeviceCapabilityTier.XIAOMI_ENHANCED, liveHost.tier)
        assertFalse(liveHost.reliesOnRememberedRoot)
    }

    @Test fun explicitRootPersistsAcrossRestartsAndClearsOnRevocationOrTestReset() {
        val (ctx, stores) = fakeContext()

        // Explicit grant persists across simulated process restart.
        assertTrue(DeviceCapabilityDetector.probeRootExplicit(ctx) { "code=0\n0\n" })
        assertEquals(true, DeviceCapabilityDetector.cachedRootResult())
        assertEquals(true, stores["hyperpods_settings"]?.get("explicit_root_granted"))

        DeviceCapabilityDetector.clearCachedRootForTest()
        assertNull(DeviceCapabilityDetector.cachedRootResult())
        val afterRestart = DeviceCapabilityDetector.detect(ctx, snapshot = null, nowElapsedMs = now)
        assertEquals(true, afterRestart.rootGranted)
        assertTrue(afterRestart.tier.hasRootOrEnhancement)
        assertTrue(afterRestart.reliesOnRememberedRoot)

        // Explicit re-check after Root revocation clears both memory and persisted preference.
        assertFalse(DeviceCapabilityDetector.probeRootExplicit(ctx) { "code=1\nPermission denied\n" })
        assertEquals(false, DeviceCapabilityDetector.cachedRootResult())
        assertNull(stores["hyperpods_settings"]?.get("explicit_root_granted"))
        val afterRevoke = DeviceCapabilityDetector.detect(ctx, snapshot = null, nowElapsedMs = now)
        assertEquals(DeviceCapabilityTier.NO_ROOT, afterRevoke.tier)
        assertEquals(false, afterRevoke.rootGranted)
        assertEquals(R.string.tier_probe_root_missing, afterRevoke.hintRes)
        assertFalse(afterRevoke.reliesOnRememberedRoot)

        // Next restart stays cleanly NO_ROOT.
        DeviceCapabilityDetector.clearCachedRootForTest()
        val afterRevokeRestart = DeviceCapabilityDetector.detect(ctx, snapshot = null, nowElapsedMs = now)
        assertEquals(DeviceCapabilityTier.NO_ROOT, afterRevokeRestart.tier)
        assertNull(afterRevokeRestart.rootGranted)

        // clearCachedRootForTest(context) clears both in-memory cache and persisted preference.
        assertTrue(DeviceCapabilityDetector.probeRootExplicit(ctx) { "code=0\n0\n" })
        assertEquals(true, stores["hyperpods_settings"]?.get("explicit_root_granted"))
        DeviceCapabilityDetector.clearCachedRootForTest(ctx)
        assertNull(DeviceCapabilityDetector.cachedRootResult())
        assertNull(stores["hyperpods_settings"]?.get("explicit_root_granted"))
        assertEquals(DeviceCapabilityTier.NO_ROOT, DeviceCapabilityDetector.detect(ctx, null, now).tier)
    }

    @Test fun explicitPermissionDenialRecognizesDeniedSuWithoutTrippingMissingBinaryCodes() {
        assertTrue(VoiceAssistantLauncher.isExplicitPermissionDenial(1, "Permission denied\n"))
        assertTrue(VoiceAssistantLauncher.isExplicitPermissionDenial(13, "su: not allowed"))
        assertTrue(VoiceAssistantLauncher.isExplicitPermissionDenial(255, "Request denied by user"))
        assertFalse(VoiceAssistantLauncher.isExplicitPermissionDenial(0, "Permission denied"))
        assertFalse(VoiceAssistantLauncher.isExplicitPermissionDenial(126, "Permission denied"))
        assertFalse(VoiceAssistantLauncher.isExplicitPermissionDenial(127, "su: not found"))
        assertFalse(VoiceAssistantLauncher.isExplicitPermissionDenial(1, "No such file or directory"))
        assertFalse(VoiceAssistantLauncher.isExplicitPermissionDenial(1, ""))
    }
}
