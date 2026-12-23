package me.hyperpods.bridge.xposed

/** Only vendor Bluetooth clients compete with the module for this Apple control PSM. */
internal fun blocksVendorAacpSocket(packageName: String, type: Int, port: Int,
    address: String? = null, ownsAddress: (String?) -> Boolean = { false }): Boolean =
    packageName in setOf("com.android.bluetooth", "com.google.android.bluetooth", "com.xiaomi.bluetooth") &&
        type == 3 && port == 4097 && DeviceSupportRegistry.address(address) != null && ownsAddress(address)
