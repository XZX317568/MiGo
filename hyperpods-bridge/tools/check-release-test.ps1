#requires -Version 7.0
# Fixed offline inputs: no GitHub, APK files, credentials or publishing commands.
$cases = @(
    @{ Label = '实际故障：preview 误标正式'; Tag = 'v0.3.0-preview'; Prerelease = 'false'; ApkName = @('MiGo-0.3.0-preview.apk'); Code = 1 }
    @{ Label = '修正为显式预发布'; Tag = 'v0.3.0-preview'; Prerelease = 'true'; ApkName = @('MiGo-0.3.0-preview.apk'); Code = 0 }
    @{ Label = '上一正式版'; Tag = 'v0.2.0'; Prerelease = 'false'; ApkName = @('MiGo-0.2.0.apk'); Code = 0 }
    @{ Label = '明确的 debug 预览'; Tag = 'v0.3.0-preview'; Prerelease = 'true'; ApkName = @('MiGo-0.3.0-preview-debug.apk'); Code = 0 }
    @{ Label = '预览不得伪装正式文件名'; Tag = 'v0.3.0-preview'; Prerelease = 'true'; ApkName = @('MiGo-0.3.0.apk'); Code = 1 }
    @{ Label = '正式 tag 不得用于预发布'; Tag = 'v0.3.0'; Prerelease = 'true'; ApkName = @('MiGo-0.3.0.apk'); Code = 1 }
    @{ Label = 'APK 版本不匹配'; Tag = 'v0.3.0'; Prerelease = 'false'; ApkName = @('MiGo-0.2.0.apk'); Code = 1 }
    @{ Label = '不接受 APK 路径'; Tag = 'v0.3.0'; Prerelease = 'false'; ApkName = @('../MiGo-0.3.0.apk'); Code = 1 }
    @{ Label = '重复正式 APK'; Tag = 'v0.3.0'; Prerelease = 'false'; ApkName = @('MiGo-0.3.0.apk', 'MiGo-0.3.0.apk'); Code = 1 }
    @{ Label = '混放正式和 debug'; Tag = 'v0.3.0'; Prerelease = 'false'; ApkName = @('MiGo-0.3.0.apk', 'MiGo-0.3.0-debug.apk'); Code = 1 }
)
foreach ($build in @('preview', 'debug', 'unsigned', 'test', 'private')) {
    $cases += @{ Label = "拒绝 $build 正式 APK"; Tag = 'v0.3.0'; Prerelease = 'false'; ApkName = @("MiGo-0.3.0-$build.apk"); Code = 1 }
    $cases += @{ Label = "拒绝 $build 正式 tag"; Tag = "v0.3.0-$build"; Prerelease = 'false'; ApkName = @('MiGo-0.3.0.apk'); Code = 1 }
}
foreach ($tag in @('v00.3.0', 'v0.3', 'v1000000000.3.0', "v0.3.0`n")) {
    $cases += @{ Label = '不兼容的正式版本号'; Tag = $tag; Prerelease = 'false'; ApkName = @('MiGo-0.3.0.apk'); Code = 1 }
}
$failed = 0
foreach ($case in $cases) {
    $inputs = @{ Tag = $case.Tag; Prerelease = $case.Prerelease; ApkName = $case.ApkName }
    & (Join-Path $PSScriptRoot 'check-release.ps1') @inputs *> $null
    $actual = $LASTEXITCODE
    if ($actual -ne $case.Code) {
        Write-Output "FAIL $($case.Label): expected=$($case.Code) actual=$actual"
        $failed++
    }
}
Write-Output "Release metadata regression: $($cases.Count) cases, $failed failed"
if ($failed) { exit 1 }
exit 0
