package me.hyperpods.bridge.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import me.hyperpods.bridge.BuildConfig

/**
 * Generates a strictly sanitized adaptation summary for users reporting HyperOS / system-app
 * version mismatches. Never reads or includes MAC addresses, serial numbers, keys, or user data.
 */
internal object AdaptationReportFormatter {
    val TARGET_PACKAGES: List<String> = listOf(
        "com.android.settings",
        "com.android.bluetooth",
        "com.xiaomi.bluetooth",
        "com.milink.service",
        "com.miui.securitycenter",
        "com.miui.voiceassist",
    )

    @Suppress("DEPRECATION")
    fun readPackageVersions(context: Context): Map<String, String> {
        val pm = context.packageManager
        return TARGET_PACKAGES.associateWith { pkg ->
            try {
                val info = pm.getPackageInfo(pkg, 0)
                val name = info.versionName.orEmpty().ifBlank { "unknown" }
                "$name (${info.longVersionCode})"
            } catch (_: PackageManager.NameNotFoundException) {
                "not_installed"
            } catch (_: Exception) {
                "unreadable"
            }
        }
    }

    fun format(
        phoneManufacturer: String = Build.MANUFACTURER.orEmpty(),
        phoneModel: String = Build.MODEL.orEmpty(),
        androidRelease: String = Build.VERSION.RELEASE.orEmpty(),
        androidApi: Int = Build.VERSION.SDK_INT,
        systemBuild: String = Build.DISPLAY.orEmpty(),
        appVersion: String = BuildConfig.VERSION_NAME,
        headphoneModel: String?,
        paused: Boolean,
        items: List<EnhancementSetupChecklist.Item>,
        packageVersions: Map<String, String>,
    ): String = buildString {
        appendLine("### MiGo 适配信息（已脱敏）")
        appendLine("- 手机：${phoneManufacturer.trim()} ${phoneModel.trim()}".trim())
        appendLine("- 系统：$systemBuild（Android $androidRelease / API $androidApi）")
        appendLine("- MiGo：$appVersion")
        appendLine("- 耳机型号：${DiagnosticExport.safeModel(headphoneModel.orEmpty())}")
        appendLine("- 澎湃系统增强：${if (paused) "已暂停" else "已开启"}")
        appendLine()
        appendLine("#### 增强状态")
        items.forEach { item ->
            val reason = item.reason.ifBlank { "-" }
            appendLine("- ${item.surface.runtimeId}: ${item.state.name} ($reason)")
        }
        appendLine()
        appendLine("#### 相关系统应用版本")
        TARGET_PACKAGES.forEach { pkg ->
            appendLine("- `$pkg`: ${packageVersions[pkg] ?: "unknown"}")
        }
        appendLine()
        appendLine("#### 问题补充（请填写）")
        appendLine("- 未生效的功能：")
        appendLine("- 实际现象 / 截图：")
        appendLine("- 是否已重启手机或强行停止系统设置：是 / 否")
        appendLine("- Root 与 LSPosed 版本（可选）：")
        appendLine()
        append("> 说明：以上内容不含 MAC 地址、序列号、配对密钥或聊天记录。")
    }
}
