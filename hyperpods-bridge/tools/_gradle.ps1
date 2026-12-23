#requires -Version 7.0
# Build in-process where possible and clean up only processes created by this invocation.
. (Join-Path $PSScriptRoot '_path.ps1')

function Invoke-HyperPodsGradle {
    param([string]$Root, [string[]]$Tasks)
    $realRoot = Resolve-HyperPodsFullPath $Root
    $asciiCtx = Enter-HyperPodsAsciiPath -Path $realRoot
    $prevAndroidHome = $env:ANDROID_HOME
    $prevAndroidSdkRoot = $env:ANDROID_SDK_ROOT
    try {
        $gradleRoot = $asciiCtx.MappedPath
        if ($gradleRoot -ne $realRoot) {
            Write-Host "ASCII build path : $gradleRoot -> $realRoot" -ForegroundColor DarkGray
        }
        $localSdk = Get-HyperPodsLocalPropertiesSdkDir -Root $realRoot
        $hasValidLocalSdk = $localSdk -and (Test-Path -LiteralPath $localSdk -PathType Container)
        if (-not $hasValidLocalSdk) {
            $detectedSdk = Resolve-HyperPodsAndroidSdk -Root $realRoot
            if ($detectedSdk) {
                $curHomeValid = (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) -and (Test-Path -LiteralPath $env:ANDROID_HOME -PathType Container)
                $curRootValid = (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) -and (Test-Path -LiteralPath $env:ANDROID_SDK_ROOT -PathType Container)
                if (-not $curHomeValid) { $env:ANDROID_HOME = $detectedSdk }
                if (-not $curRootValid) { $env:ANDROID_SDK_ROOT = $env:ANDROID_HOME }
                if (-not $curHomeValid -or -not $curRootValid) {
                    Write-Host "Android SDK  : $($env:ANDROID_HOME) (auto-detected)" -ForegroundColor DarkGray
                }
            }
        }

        $existing = @()
        $before = @()
        $existingDaemons = @()
        if ($IsWindows) {
            $existing = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'")
            $before = @($existing | Select-Object -ExpandProperty ProcessId)
            $existingDaemons = @($existing | Where-Object { $_.CommandLine -match 'GradleDaemon' })
        }
        $token = 'hyperpods.build.' + [guid]::NewGuid().ToString('N')
        $jvmArgs = '-Xmx2048m -Dfile.encoding=UTF-8'
        $gradleHome = Get-HyperPodsGradleUserHome
        foreach ($props in @((Join-Path $gradleRoot 'gradle.properties'), (Join-Path $gradleHome 'gradle.properties'))) {
            if (Test-Path -LiteralPath $props -PathType Leaf) {
                $line = Get-Content -LiteralPath $props | Where-Object { $_ -match '^org\.gradle\.jvmargs=' } | Select-Object -Last 1
                if ($line) { $jvmArgs = $line.Substring($line.IndexOf('=') + 1) }
            }
        }
        if ($env:HP_BUILD_JVMARGS) { $jvmArgs = $env:HP_BUILD_JVMARGS }
        $started = Get-Date
        $code = 1
        $wrapper = if ($IsWindows) { '.\gradlew.bat' } else { './gradlew' }
        Push-Location -LiteralPath $gradleRoot
        try {
            & $wrapper --no-daemon "-Dorg.gradle.jvmargs=$jvmArgs -D$token=true" `
                '-Pkotlin.compiler.execution.strategy=in-process' --console=plain @Tasks | Out-Host
            $code = $LASTEXITCODE
        } finally {
            try {
                if ($IsWindows) {
                    $foreignDaemons = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" |
                        Where-Object { $_.CommandLine -match 'GradleDaemon' -and $_.CommandLine -notlike "*$token*" })
                    if ($existingDaemons.Count -eq 0 -and $foreignDaemons.Count -eq 0) {
                        & $wrapper --stop | Out-Host
                    } else {
                        Write-Host 'Existing external Gradle daemons retained; cleaning invocation-owned workers only.'
                    }
                    $processes = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'")
                    $owned = @($processes | Where-Object { $_.CommandLine -like "*$token*" } | Select-Object -ExpandProperty ProcessId)
                    $rootNeedles = [System.Collections.Generic.List[string]]::new()
                    foreach ($cand in @($realRoot, $gradleRoot)) {
                        if (-not $cand) { continue }
                        $trimmed = $cand.Replace('\', '/').TrimEnd('/')
                        if ($trimmed.Length -gt 2) {
                            $rootNeedles.Add($trimmed)
                        } elseif ($asciiCtx.Owned -and $asciiCtx.Drive -and
                            [string]::Equals($trimmed, $asciiCtx.Drive, [System.StringComparison]::OrdinalIgnoreCase)) {
                            $rootNeedles.Add("$trimmed/")
                        }
                    }
                    $rootNeedles = @($rootNeedles | Select-Object -Unique)
                    $left = @($processes |
                        Where-Object {
                            if ($_.ProcessId -in $before -or $_.CreationDate -lt $started) { return $false }
                            $cmd = if ($_.CommandLine) { $_.CommandLine } else { '' }
                            if ($cmd -notmatch 'GradleDaemon|GradleWorkerMain|KotlinCompileDaemon') { return $false }
                            if ($cmd -like "*$token*" -or $_.ParentProcessId -in $owned) { return $true }
                            $normCmd = $cmd.Replace('\', '/')
                            foreach ($needle in $rootNeedles) {
                                if ($normCmd.Contains($needle, [System.StringComparison]::OrdinalIgnoreCase)) { return $true }
                            }
                            return $false
                        })
                    foreach ($process in $left) {
                        # Recheck identity before terminating; PIDs can be reused, and workers may exit concurrently.
                        $live = Get-CimInstance Win32_Process -Filter "ProcessId=$($process.ProcessId)" -ErrorAction SilentlyContinue
                        if ($live -and $live.CreationDate -eq $process.CreationDate) {
                            try {
                                Stop-Process -Id $process.ProcessId -ErrorAction Stop
                                Write-Host "Stopped build process $($process.ProcessId)"
                            } catch {
                                if (-not (Get-Process -Id $process.ProcessId -ErrorAction SilentlyContinue)) {
                                    continue
                                }
                                throw
                            }
                        }
                    }
                    Write-Host 'Build cleanup completed.'
                }
            } finally { Pop-Location }
        }
        return $code
    } finally {
        if ($null -eq $prevAndroidHome) { Remove-Item Env:ANDROID_HOME -ErrorAction SilentlyContinue } else { $env:ANDROID_HOME = $prevAndroidHome }
        if ($null -eq $prevAndroidSdkRoot) { Remove-Item Env:ANDROID_SDK_ROOT -ErrorAction SilentlyContinue } else { $env:ANDROID_SDK_ROOT = $prevAndroidSdkRoot }
        Exit-HyperPodsAsciiPath $asciiCtx
    }
}
