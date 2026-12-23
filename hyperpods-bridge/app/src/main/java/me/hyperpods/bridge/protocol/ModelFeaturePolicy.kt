package me.hyperpods.bridge.protocol

/** Model restrictions shared by controls and reconnect replay; local phone features stay local. */
object ModelFeaturePolicy {
    val requirements: Map<String, Capability> = FeatureCatalog.requirements

    /** No restriction added to unrelated existing/local settings. Unknown models fail closed. */
    fun supports(modelNumber: String, feature: String): Boolean {
        val model = AirPodsModels.of(modelNumber)
        if (feature in localFeatures) return true
        if (model === AirPodsModel.UNKNOWN) return false
        return requirements[feature]?.let { model.supports(it) } ?: true
    }

    /** These preferences change only the phone, never an unverified accessory. */
    private val localFeatures = setOf("multi_device")
}
