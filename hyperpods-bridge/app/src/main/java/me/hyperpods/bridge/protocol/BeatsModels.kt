package me.hyperpods.bridge.protocol

/** Model facts: Apple Beats guide, CAPod PodModel, MagicPodsCore AapModelIds (2026-10-31).
 * Control allowlists are intentionally smaller than the hardware feature list. See model-support.md.
 */
object BeatsModels {
    val all: List<AirPodsModel> = listOf(
        AirPodsModel(listOf("A1796"), "Beats Solo3", emptySet(), overEar = true, beats = true),
        AirPodsModel(listOf("A1881"), "Beats Solo Pro", setOf(Capability.LISTENING_MODE), overEar = true, beats = true),
        AirPodsModel(listOf("A3140"), "Beats Solo 4", emptySet(), overEar = true, beats = true),
        // The Solo Buds case is a power pass-through/storage case, not a battery.
        AirPodsModel(listOf("A3150", "A3151"), "Beats Solo Buds", emptySet(), beats = true, hasCaseBattery = false),
        AirPodsModel(listOf("A1914"), "Beats Studio3", setOf(Capability.LISTENING_MODE),
            overEar = true, beats = true, transparency = false),
        AirPodsModel(listOf("A2512", "A2513"), "Beats Studio Buds", setOf(Capability.LISTENING_MODE), beats = true),
        AirPodsModel(listOf("A2871", "A2872"), "Beats Studio Buds +", setOf(Capability.LISTENING_MODE), beats = true),
        AirPodsModel(listOf("A2924"), "Beats Studio Pro", setOf(Capability.LISTENING_MODE), overEar = true, beats = true),
        AirPodsModel(listOf("A3577"), "Beats 360", setOf(Capability.LISTENING_MODE), overEar = true, beats = true),
        AirPodsModel(listOf("A2295"), "Beats Flex", emptySet(), beats = true, singleBattery = true),
        AirPodsModel(listOf("A1763"), "BeatsX", emptySet(), beats = true, singleBattery = true),
        AirPodsModel(listOf("A1747"), "Powerbeats3", emptySet(), beats = true, singleBattery = true),
        AirPodsModel(listOf("A2015"), "Powerbeats", emptySet(), beats = true, singleBattery = true),
        AirPodsModel(listOf("A2047", "A2048", "A2453", "A2454"), "Powerbeats Pro", emptySet(), beats = true),
        AirPodsModel(listOf("A3157", "A3158"), "Powerbeats Pro 2",
            setOf(Capability.LISTENING_MODE, Capability.MIC_SELECTION), beats = true),
        AirPodsModel(listOf("A3476", "A3477"), "Powerbeats Fit",
            setOf(Capability.LISTENING_MODE, Capability.MIC_SELECTION), beats = true),
        AirPodsModel(listOf("A2576", "A2577"), "Beats Fit Pro",
            setOf(Capability.LISTENING_MODE, Capability.MIC_SELECTION), beats = true)
    )

    private val earDetection = setOf("A2047", "A2048", "A2453", "A2454", "A3157", "A3158", "A2576", "A2577", "A3476", "A3477")
    fun supports(model: AirPodsModel, feature: String): Boolean = !model.beats || when (feature) {
        "multi_device" -> true // phone-side connection policy, not an AirPods firmware command
        "ear_detection" -> model.modelNumbers.any { it in earDetection }
        "mic_mode" -> model.supports(Capability.MIC_SELECTION)
        else -> false
    }
}
