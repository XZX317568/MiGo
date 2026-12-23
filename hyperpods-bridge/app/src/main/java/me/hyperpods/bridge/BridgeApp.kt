package me.hyperpods.bridge

import android.app.Application
import android.util.Log
import me.hyperpods.bridge.protocol.LidIdentity

class BridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        loadNativeHooks()
        val appContext = applicationContext
        Thread({ runCatching { LidIdentity.republish(appContext) } }, "HpLidIdentityBoot").apply {
            isDaemon = true
        }.start()
        Log.i(TAG, "HyperPods Bridge ${BuildConfig.VERSION_NAME} starting (nativeLoaded=$nativeLoaded)")
    }

    companion object {
        const val TAG = "HyperPods"

        @Volatile
        var nativeLoaded: Boolean = false
            private set

        /**
         * LibrePods loads `bluetooth_socket` so JNI_OnLoad can call
         * VMRuntime.setHiddenApiExemptions for BluetoothSocket constructors.
         * Without this, createBluetoothSocket() is blocked on Android 12+.
         */
        fun loadNativeHooks() {
            if (nativeLoaded) return
            try {
                System.loadLibrary("bluetooth_socket")
                nativeLoaded = true
                Log.i(TAG, "Loaded libbluetooth_socket.so (hidden API exemptions)")
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to load bluetooth_socket", t)
            }
        }

        init {
            // Prefer earliest possible load (before any Bluetooth reflection)
            try {
                System.loadLibrary("bluetooth_socket")
                nativeLoaded = true
            } catch (_: Throwable) {
                // onCreate will retry / log
            }
        }
    }
}
