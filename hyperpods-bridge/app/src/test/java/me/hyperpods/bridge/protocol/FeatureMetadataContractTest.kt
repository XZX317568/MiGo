package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.ui.AppChoiceTable
import me.hyperpods.bridge.ui.AppFeatureTable
import me.hyperpods.bridge.ui.AppRowVisibility
import me.hyperpods.bridge.xposed.BOOL_TOGGLE_UI
import me.hyperpods.bridge.xposed.CHOICE_UI
import me.hyperpods.bridge.xposed.KEY_HEARING_AID_CAPABILITY
import me.hyperpods.bridge.xposed.NAMED_CAPABILITY_UI
import org.junit.Assert.*
import org.junit.Test

class FeatureMetadataContractTest {
    @Test fun sharedCatalogMatchesFrozenFactsAndUnknownsRemainAbsent() {
        assertEquals(FeatureBaselineContract.requirements, FeatureCatalog.requirements.mapValues { it.value.name })
        assertEquals(FeatureBaselineContract.genericChoices, FeatureCatalog.genericChoices)
        assertNull(FeatureCatalog.capabilityOf("case_low_battery_alert"))
        assertNull(FeatureCatalog.capabilityOf("no_such_feature"))
        assertNull(FeatureCatalog.genericChoices["no_such_feature"])
    }

    @Test fun appMetadataLoadsWithAndroidAndXposedClassesUnavailable() {
        val location = requireNotNull(FeatureCatalog::class.java.protectionDomain).codeSource.location
        // Child-first for production classes; all framework/injector loads are forbidden.
        val isolated = object : java.net.URLClassLoader(arrayOf(location), javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name.startsWith("android.") || name.startsWith("de.robv.") ||
                    name.startsWith("me.hyperpods.bridge.xposed.")) throw ClassNotFoundException(name)
                if (!name.startsWith("me.hyperpods.bridge.")) return super.loadClass(name, resolve)
                return synchronized(this) {
                    (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
                }
            }
        }
        isolated.use {
            val app = Class.forName("me.hyperpods.bridge.ui.AppFeatureTable", true, isolated)
            val instance = app.getField("INSTANCE").get(null)
            assertEquals("ONE_BUD_ANC", app.getMethod("capabilityOf", String::class.java)
                .invoke(instance, "one_bud_anc"))
            val choices = Class.forName("me.hyperpods.bridge.ui.AppChoiceTable", true, isolated)
            val choiceInstance = choices.getField("INSTANCE").get(null)
            assertEquals(FeatureBaselineContract.genericChoices["volume_swipe_interval"],
                choices.getMethod("generic", String::class.java).invoke(choiceInstance, "volume_swipe_interval"))
            assertNull(choices.getMethod("generic", String::class.java).invoke(choiceInstance, "crown_rotation"))
        }
    }

    @Test fun everyConsumerMatchesFrozenRequirementsIndependently() {
        val expected = FeatureBaselineContract
        assertEquals(expected.requirements, ModelFeaturePolicy.requirements.mapValues { it.value.name })
        assertEquals(expected.appRequirements, AppFeatureTable.all())
        assertEquals(expected.appIds, AppFeatureTable.all().keys.toList())
        assertEquals(expected.nativeToggleIds, BOOL_TOGGLE_UI.map { it.id })
        assertEquals(expected.nativeNamedIds, NAMED_CAPABILITY_UI.keys.toList())
        for (row in BOOL_TOGGLE_UI) assertEquals(row.id, expected.requirements[row.id], row.capability)
        for (row in CHOICE_UI) assertEquals(row.id, expected.requirements[row.id], row.capability)
        assertEquals(expected.nativeNamedIds.associateWith { expected.requirements.getValue(it) }, NAMED_CAPABILITY_UI)
        assertEquals("HEARING_AID", KEY_HEARING_AID_CAPABILITY)
    }

    @Test fun bothChoiceConsumersMatchFrozenLabelsAndOrder() {
        val expected = FeatureBaselineContract.visibleGenericChoices
        assertEquals(expected, AppChoiceTable.allGeneric())
        assertEquals(expected.keys.toList(), AppChoiceTable.allGeneric().keys.toList())
        assertEquals(expected, CHOICE_UI.associate { it.id to it.options })
        assertEquals(expected.keys.toList(), CHOICE_UI.map { it.id })
        assertNull(AppChoiceTable.generic("no_such_feature"))
        assertNull(AppChoiceTable.generic("crown_rotation"))
        assertFalse(CHOICE_UI.any { it.id == "crown_rotation" })
    }

    @Test fun boolTypeIdentityOrderWireValuesAndPersistenceStayFixed() {
        assertEquals("me.hyperpods.bridge.protocol.BoolFeature", BoolFeature::class.java.name)
        assertEquals(FeatureBaselineContract.boolWire.map { it.member }, BoolFeature.entries.map { it.name })
        for (expected in FeatureBaselineContract.boolWire) {
            val actual = BoolFeature.byId(expected.id)!!
            assertEquals(expected.id, expected.id, actual.prefKey)
            assertEquals(expected.id, expected.command.toByte(), actual.cmd.value.toInt().toByte())
            assertEquals(expected.id, expected.defaultOn, actual.defaultOn)
            assertEquals(expected.id, expected.readbackOwned, actual.readbackOwned)
            assertSame(actual, BoolFeature.valueOf(expected.member))
        }
    }

    @Test fun choiceTypeIdentityOrderWireValuesAndPersistenceStayFixed() {
        assertEquals("me.hyperpods.bridge.protocol.ChoiceFeature", ChoiceFeature::class.java.name)
        assertEquals(FeatureBaselineContract.choiceWire.map { it.member }, ChoiceFeature.entries.map { it.name })
        for (expected in FeatureBaselineContract.choiceWire) {
            val actual = ChoiceFeature.byId(expected.id)!!
            assertEquals(expected.id, expected.id, actual.prefKey)
            assertEquals(expected.id, expected.command.toByte(), actual.cmd.value.toInt().toByte())
            assertEquals(expected.id, expected.raw, actual.values.toList())
            assertEquals(expected.id, 0, actual.defaultIndex)
            expected.raw.forEachIndexed { index, raw ->
                assertEquals(raw, actual.valueAt(index))
                assertEquals(index, actual.indexOfRaw(raw))
            }
            assertNull(actual.valueAt(-1))
            assertNull(actual.valueAt(expected.raw.size))
            assertNull(actual.indexOfRaw(0xff))
        }
    }

    @Test fun modelAndLocalRulesAreNotReplacedByCommonMetadata() {
        val excluded = listOf("", "A9999", "A2096", "A3184", "A3157", "A1602") +
            BeatsModels.all.flatMap { it.modelNumbers }
        for (unknown in excluded.distinct()) {
            assertFalse(unknown, AirPodsModels.isKnown(unknown))
            for (id in FeatureBaselineContract.requirements.keys.filterNot { it == "multi_device" }) {
                assertFalse("$unknown/$id", ModelFeaturePolicy.supports(unknown, id))
            }
            assertFalse("A local reminder does not authorize device commands",
                ModelFeaturePolicy.supports(unknown, "case_low_battery_alert"))
            assertTrue("The phone-only multi-device preference stays available",
                ModelFeaturePolicy.supports(unknown, "multi_device"))
            assertTrue(AppRowVisibility.visible("SWITCH", "case_low_battery_alert", null,
                AirPodsModels.isKnown(unknown), false, unknown))
            for (retired in listOf("crown_rotation", "heart_rate_sensor", "wired_audio")) {
                assertFalse(AppRowVisibility.visible("ACTION", retired, null, false, false, unknown))
            }
        }
        assertTrue(AppRowVisibility.visible("SWITCH", "case_low_battery_alert", null, true, false, "A3049"))
        for (model in BeatsModels.all) {
            assertFalse(model.name, ModelFeaturePolicy.supports(model.modelNumbers.first(), "auto_connect"))
            assertTrue(model.name, ModelFeaturePolicy.supports(model.modelNumbers.first(), "multi_device"))
        }
    }
}
