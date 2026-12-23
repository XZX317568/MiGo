package me.hyperpods.bridge

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import org.robolectric.Shadows.shadowOf

/** Model real preinstalled hosts explicitly; a bare package name is not a trusted host. */
internal object SystemHostFixture {
    fun install(context: Context, vararg packages: String) {
        packages.forEachIndexed { index, name ->
            shadowOf(context.packageManager).installPackage(PackageInfo().apply {
                packageName = name
                applicationInfo = ApplicationInfo().apply {
                    packageName = name; uid = 12000 + index; flags = ApplicationInfo.FLAG_SYSTEM
                }
            })
        }
    }
    fun installBatteryHosts(context: Context) = install(context,
        "com.miui.securitycenter", "com.android.bluetooth", "com.xiaomi.bluetooth", "com.google.android.bluetooth")
}
