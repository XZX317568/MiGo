#requires -Version 7.0
<# Offline, read-only release metadata gate. Does not inspect APK contents or publish. #>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Tag,
    [Parameter(Mandatory)][ValidateSet('true', 'false')][string]$Prerelease,
    [Parameter(Mandatory)][string[]]$ApkName
)

$ErrorActionPreference = 'Stop'
try {
    # Keep numeric components within UpdateReleases.tagPattern's accepted range.
    $version = '[vV]?(?:0|[1-9][0-9]{0,8})(?:\.(?:0|[1-9][0-9]{0,8})){2}'
    $preview = $Prerelease -eq 'true'
    $pattern = if ($preview) { "\A$version-preview\z" } else { "\A$version\z" }
    if ($Tag -cnotmatch $pattern) {
        throw '正式版须为 vX.Y.Z；预览须为 vX.Y.Z-preview 且显式 Prerelease=true。'
    }
    if ($ApkName.Count -ne 1) {
        throw '须提供全部待发 APK 文件名，且只能有一个渠道明确的 APK。'
    }
    $name = $ApkName[0]
    $base = 'MiGo-' + $Tag.TrimStart([char[]]'vV')
    $allowed = @("$base.apk")
    if ($preview) { $allowed += "$base-debug.apk" }
    if ($name -cnotin $allowed) {
        throw "APK 文件名须为 $($allowed -join ' 或 ')；拒绝其他版本、路径及 debug/unsigned/test/private 等正式包。"
    }
    Write-Output "PASS metadata: tag=$Tag prerelease=$Prerelease apk=$name"
    exit 0
} catch {
    Write-Error "FAIL metadata: $($_.Exception.Message)" -ErrorAction Continue
    exit 1
}
