package me.hyperpods.bridge.protocol

import me.hyperpods.bridge.protocol.data.Battery
import me.hyperpods.bridge.protocol.data.BatteryComponent as Part
import me.hyperpods.bridge.protocol.data.BatteryStatus as Status
import org.junit.Assert.*
import org.junit.Test

class BeatsModelsTest {
    @Test fun allRetiredBeatsHeadsetsAndCasesAreExcluded() {
        assertEquals(17, BeatsModels.all.size)
        val numbers = AirPodsModels.all.flatMap { it.modelNumbers }
        assertEquals(numbers.size, numbers.toSet().size)
        val excluded = BeatsModels.all.flatMap { it.modelNumbers } +
            listOf("A3153", "A2514", "A2952", "A3159", "A2578", "A3479")
        for (number in excluded) {
            assertSame(number, AirPodsModel.UNKNOWN, AirPodsModels.of(" $number "))
            assertFalse(number, AirPodsModels.isKnown(number))
            for (cap in Capability.entries) assertFalse("$number/$cap", AirPodsModels.supports(number, cap))
            for (feature in ModelFeaturePolicy.requirements.keys + listOf("ear_detection", "auto_connect", "eq_enabled"))
                assertFalse("$number/$feature", ModelFeaturePolicy.supports(number, feature))
            assertTrue(ModelFeaturePolicy.supports(number, "multi_device"))
            assertEquals(0, AirPodsModels.of(number).listeningModeMask())
        }
    }

    @Test fun supportedAirPodsRetainBothBudsAndCaseBatteryParts() {
        val report = listOf(Battery(Part.LEFT, 0, Status.NOT_CHARGING),
            Battery(Part.RIGHT, 53, Status.CHARGING), Battery(Part.CASE, 91, Status.NOT_CHARGING))
        for (model in AirPodsModels.all) {
            assertFalse(model.singleBattery)
            assertTrue(model.hasCaseBattery)
            assertEquals(report, ModelBatteryTopology.normalize(model, report))
        }
    }
}
