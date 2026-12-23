package me.hyperpods.bridge.backend

/** Historical identity is for presentation only. It never supplies model/control admission. */
internal data class RememberedDevicePresentation(val name: String = "", val model: String = "") {
    companion object {
        fun select(target: String, savedAddress: String, savedName: String, savedModel: String,
                   targetName: String?, targetModel: String?): RememberedDevicePresentation {
            if (target.isBlank()) return RememberedDevicePresentation()
            val same = target.equals(savedAddress, ignoreCase = true)
            return RememberedDevicePresentation(targetName ?: if (same) savedName else "",
                targetModel ?: if (same) savedModel else "")
        }
    }
}
