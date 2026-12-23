package me.hyperpods.bridge.xposed

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wiring contracts complement the executable C++ behavior regression. */
class VendorRuntimeIntegrationTest {
    private fun source(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, "src/$path")
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        throw AssertionError("Missing source $path")
    }

    @Test fun completeRouteAndTypedAdaptersGateNativeInstallation() {
        val native = source("main/cpp/l2c_fcr_hook.cpp")
        assertTrue(native.contains("hasSdpRecordLayout(symbolCode(file, recordApi), recordApi.size)"))
        assertTrue(native.contains("completeRoute && !sdpInstalled.load"))
        assertTrue(native.contains("_Z22BTA_DmSetLocalDiRecordP15t_sdp_di_recordPj"))
        assertTrue(native.contains("fake_BTA_DmSetLocalDiRecordModern"))
        assertTrue(native.contains("fake_BTA_DmSetLocalDiRecordLegacy"))
        assertFalse(native.contains("findSymbolOffset(decompressed, \"BTA_DmSetLocalDiRecord\")"))
    }

    @Test fun nativeProofHasAConcreteObserverInBothEntryPaths() {
        val hooks = source("main/java/me/hyperpods/bridge/xposed/BluetoothHooks.kt")
        assertTrue(hooks.contains("NativeBridge.setSdpStateListener(Runnable { notifyRuntimeChanged() })"))
        assertTrue(hooks.contains("BluetoothA2dpBridge.notifyRuntimeCapabilitiesChanged()"))
        assertTrue(hooks.contains("runCatching { observeNativeState() }"))
        assertTrue(hooks.contains("NativeBridge.isSdpRewriteApplied()"))
        val module = source("main/java/me/hyperpods/bridge/xposed/HyperPodsModule.kt")
        assertTrue(module.contains("BluetoothHooks.installVendorHookWithRetry()"))
        assertTrue(module.contains("BluetoothHooks.isProfileHost(param.packageName)"))
    }

    @Test fun preferenceObservationKeepsUnknownDisabledAndNotifiesChanges() {
        val hooks = source("main/java/me/hyperpods/bridge/xposed/BluetoothHooks.kt")
        assertTrue(hooks.contains("vendorPreference.beginRead()"))
        assertTrue(hooks.contains("vendorPreference.accept(token, value)"))
        assertTrue(hooks.contains("registerContentObserver(uri, false"))
        assertTrue(hooks.contains("listOf(me.hyperpods.bridge.ModuleContract.APPLICATION_ID)"))
        assertFalse(hooks.contains("listOf(\"me.hyperpods.bridge.debug\", \"me.hyperpods.bridge\")"))
        assertFalse(hooks.contains("readVendorPref() }.getOrDefault(true)"))
        val provider = source("main/java/me/hyperpods/bridge/service/VendorPrefProvider.kt")
        assertTrue(provider.contains("if (key == \"vendor_id_spoof\")"))
        assertTrue(provider.contains("notifyChange"))
        assertTrue(provider.contains("unregisterOnSharedPreferenceChangeListener"))
    }
}
