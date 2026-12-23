package me.hyperpods.bridge.xposed

import android.content.Context
import android.content.pm.ProviderInfo
import java.util.concurrent.Executor
import me.hyperpods.bridge.ModuleContract
import me.hyperpods.bridge.service.VendorPrefProvider
import org.robolectric.shadows.ShadowContentResolver

internal object PeerIslandSettingFixture {
    fun install(context: Context) {
        val provider = VendorPrefProvider().apply {
            attachInfo(context, ProviderInfo().apply { authority = ModuleContract.VENDOR_AUTHORITY })
        }
        ShadowContentResolver.registerProviderInternal(ModuleContract.VENDOR_AUTHORITY, provider)
        PeerIslandSetting.executorForTest = Executor(Runnable::run)
    }

    fun resetHost() {
        fun field(name: String) = NativePeerIsland::class.java.getDeclaredField(name).apply { isAccessible = true }
        (field("setting").get(NativePeerIsland) as? PeerIslandSetting)?.close()
        field("setting").set(NativePeerIsland, null)
        field("pending").set(NativePeerIsland, null)
        PeerIslandSetting.executorForTest = null
    }
}
