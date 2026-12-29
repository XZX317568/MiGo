package me.hyperpods.bridge.xposed

import me.hyperpods.bridge.protocol.AirPodsModels
import me.hyperpods.bridge.protocol.BoolFeature
import me.hyperpods.bridge.protocol.Capability
import me.hyperpods.bridge.protocol.SharedSettingPermission

/** A display default can never authorize adding Off to a headset's hold-cycle mask. */
internal object HoldCycleOffPolicy {
    fun allowed(modelNumber: String, settingFields: Map<String, String>): Boolean {
        val model = AirPodsModels.of(modelNumber)
        if (!model.supports(Capability.LISTENING_MODE)) return false
        if (!model.supports(Capability.OFF_MODE_PERMISSION)) return true
        return SharedSettingPermission.booleanValue(settingFields, BoolFeature.ALLOW_OFF.id) != false
    }
}
