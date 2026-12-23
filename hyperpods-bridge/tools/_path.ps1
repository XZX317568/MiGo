#requires -Version 7.0
<#
  Shared Windows path & Android SDK helpers (dot-sourced by _gradle.ps1, _snapshot.ps1,
  verify.ps1, release.ps1, preflight.ps1, state-regression/run.ps1, daily-regression/run.ps1,
  benchmark-protocol.ps1). No side effects on import.

  Why this exists:
  On Windows, AGP blocks non-ASCII project paths, aidl.exe / aapt2.exe / zipalign.exe /
  apksigner.bat / javac.exe / java.exe / CMake can choke on non-ASCII characters or cmd.exe
  metacharacters, and fresh git worktrees do not carry gitignored local.properties.
  Mapping the repository/worktree root to a temporary ASCII subst drive (Z:..H:) and
  auto-discovering the Android SDK keeps all existing scripts working without moving the checkout.
#>

function Test-HyperPodsPathNeedsAsciiAlias {
    param([string]$Path)
    if ([string]::IsNullOrWhiteSpace($Path)) { return $false }
    if (-not $IsWindows) { return $false }
    # Any non-ASCII char (> 0x7F) or cmd.exe metacharacter (& ^ ! % ;) needs an ASCII subst alias.
    return ($Path -match '[^\x20-\x7E]') -or ($Path -match '[&^!%;]')
}

function Resolve-HyperPodsFullPath {
    param([Parameter(Mandatory)][string]$Path)
    $normalized = $Path
    if (-not [System.IO.Path]::IsPathRooted($normalized)) {
        $base = $ExecutionContext.SessionState.Path.CurrentFileSystemLocation.ProviderPath
        $normalized = [System.IO.Path]::Combine($base, $normalized)
    }
    $full = [System.IO.Path]::GetFullPath($normalized)
    # Trim trailing slash except for bare drive roots like 'Z:\'
    if ($full -match '^[A-Za-z]:\\+$') {
        $full = $full.Substring(0, 3)
    } elseif ($full.Length -gt 3) {
        $full = $full.TrimEnd('\', '/')
    }
    return $full
}

function ConvertFrom-HyperPodsJavaPropertiesValue {
    param([string]$Raw)
    if ($null -eq $Raw) { return '' }
    return [regex]::Replace($Raw.Trim(), '\\(u[0-9a-fA-F]{4}|.)', {
        param($m)
        $esc = $m.Groups[1].Value
        if ($esc.Length -eq 5 -and $esc[0] -eq 'u') {
            return [char][Convert]::ToInt32($esc.Substring(1), 16)
        }
        switch ($esc) {
            't' { return "`t" }
            'n' { return "`n" }
            'r' { return "`r" }
            'f' { return "`f" }
            default { return $esc }
        }
    })
}

function Get-HyperPodsLocalPropertiesSdkDir {
    param([string]$Root)
    if ([string]::IsNullOrWhiteSpace($Root)) { return $null }
    $lp = Join-Path $Root 'local.properties'
    if (-not (Test-Path -LiteralPath $lp -PathType Leaf)) { return $null }
    # Java .properties uses last-entry-wins semantics.
    $line = Get-Content -LiteralPath $lp -Encoding UTF8 |
        Where-Object { $_ -match '^\s*sdk\.dir\s*[=:]' } |
        Select-Object -Last 1
    if (-not $line) { return $null }
    $raw = ($line -replace '^\s*sdk\.dir\s*[=:]', '')
    $sdk = ConvertFrom-HyperPodsJavaPropertiesValue $raw
    if ([string]::IsNullOrWhiteSpace($sdk)) { return $null }
    return $sdk
}

function Get-HyperPodsAndroidSdkCandidates {
    param([string]$Root)

    $candidates = [System.Collections.Generic.List[string]]::new()
    $localSdk = Get-HyperPodsLocalPropertiesSdkDir -Root $Root
    if ($localSdk) { $candidates.Add($localSdk) }

    foreach ($envSdk in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if (-not [string]::IsNullOrWhiteSpace($envSdk)) { $candidates.Add($envSdk.Trim()) }
    }
    if ($IsWindows -and -not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        $candidates.Add((Join-Path $env:LOCALAPPDATA 'Android\Sdk'))
    } elseif ($IsMacOS) {
        $candidates.Add((Join-Path $HOME 'Library/Android/sdk'))
    } else {
        $candidates.Add((Join-Path $HOME 'Android/Sdk'))
    }

    $seen = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::OrdinalIgnoreCase)
    $valid = [System.Collections.Generic.List[string]]::new()
    foreach ($candidate in $candidates) {
        if ([string]::IsNullOrWhiteSpace($candidate)) { continue }
        if (Test-Path -LiteralPath $candidate -PathType Container) {
            $full = Resolve-HyperPodsFullPath $candidate
            if ($seen.Add($full)) { $valid.Add($full) }
        }
    }
    return @($valid)
}

function Resolve-HyperPodsAndroidSdk {
    param([string]$Root)
    $all = @(Get-HyperPodsAndroidSdkCandidates -Root $Root)
    if ($all.Count -gt 0) { return $all[0] }
    return $null
}

function Get-HyperPodsGradleUserHome {
    if (-not [string]::IsNullOrWhiteSpace($env:GRADLE_USER_HOME)) {
        return (Resolve-HyperPodsFullPath $env:GRADLE_USER_HOME)
    }
    return (Join-Path $HOME '.gradle')
}

function Initialize-HyperPodsDosDeviceApi {
    if (-not $IsWindows) { return }
    if (-not ('HyperPodsWin32.DosDevice' -as [type])) {
        Add-Type -Namespace HyperPodsWin32 -Name DosDevice -MemberDefinition @'
[DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
public static extern uint QueryDosDeviceW(string lpDeviceName, System.Text.StringBuilder lpTargetPath, uint ucchMax);
'@
    }
}

function Get-HyperPodsDosDeviceTarget {
    param([Parameter(Mandatory)][string]$Drive)
    if (-not $IsWindows) { return $null }
    Initialize-HyperPodsDosDeviceApi
    $sb = [System.Text.StringBuilder]::new(4096)
    $len = [HyperPodsWin32.DosDevice]::QueryDosDeviceW($Drive.TrimEnd('\', '/').ToUpperInvariant(), $sb, [uint32]$sb.Capacity)
    if ($len -eq 0) { return $null }
    return $sb.ToString()
}

function Get-HyperPodsSubstMap {
    $map = @{}
    if (-not $IsWindows) { return $map }
    Initialize-HyperPodsDosDeviceApi

    foreach ($code in [int][char]'A'..[int][char]'Z') {
        $drive = "$([char]$code):"
        $raw = Get-HyperPodsDosDeviceTarget -Drive $drive
        if ($raw -and $raw.StartsWith('\??\')) {
            $target = $raw.Substring(4).Trim()
            if ($target.StartsWith('UNC\', [System.StringComparison]::OrdinalIgnoreCase)) {
                $target = '\\' + $target.Substring(4)
            }
            if ($target -match '^[A-Za-z]:\\' -or $target -match '^\\\\') {
                if ($target -match '^[A-Za-z]:\\+$') {
                    $target = $target.Substring(0, 3)
                } elseif ($target.Length -gt 3) {
                    $target = $target.TrimEnd('\', '/')
                }
                $map[$drive] = $target
            }
        }
    }
    return $map
}

function ConvertTo-HyperPodsMappedPath {
    param(
        [Parameter(Mandatory)][string]$Path,
        [Parameter(Mandatory)][string]$TargetRoot,
        [Parameter(Mandatory)][string]$Drive
    )
    $full = Resolve-HyperPodsFullPath $Path
    $base = Resolve-HyperPodsFullPath $TargetRoot
    if ([string]::Equals($full, $base, [System.StringComparison]::OrdinalIgnoreCase)) {
        return "$Drive\"
    }
    $prefix = if ($base.EndsWith('\')) { $base } else { "$base\" }
    if ($full.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) {
        $rel = $full.Substring($prefix.Length)
        return "$Drive\$rel"
    }
    return $full
}

<#
  Ensure $Path is reachable through a pure-ASCII Windows path.
  When $Path is inside a repo layout (<repoRoot>\hyperpods-bridge or deeper), maps <repoRoot>
  (not hyperpods-bridge itself) so sibling docs/ remains accessible and relative paths stay valid.
  Reuses ONLY an inherited process-tree subst mapping (HP_SUBST_DRIVE / HP_SUBST_TARGET) with
  Owned=$false so nested scripts share the same drive while concurrent independent sessions
  allocate distinct owned drives and never tear down each other's mappings.
#>
function Enter-HyperPodsAsciiPath {
    param(
        [Parameter(Mandatory)][string]$Path,
        [string]$MapRoot
    )

    $fullPath = Resolve-HyperPodsFullPath $Path
    if (-not (Test-HyperPodsPathNeedsAsciiAlias $fullPath)) {
        return [pscustomobject]@{
            OriginalPath  = $fullPath
            MappedPath    = $fullPath
            TargetRoot    = $null
            Drive         = $null
            Owned         = $false
            TempCopyDir   = $null
            PrevDriveEnv  = $env:HP_SUBST_DRIVE
            PrevTargetEnv = $env:HP_SUBST_TARGET
        }
    }

    # Determine the directory to map to the virtual drive root.
    $targetRoot = $null
    if ($MapRoot) {
        $targetRoot = Resolve-HyperPodsFullPath $MapRoot
    } else {
        # Prefer mapping the repository parent directory when the leaf directory name is ASCII

        $probe = if (Test-Path -LiteralPath $fullPath -PathType Leaf) {
            Split-Path -Parent $fullPath
        } else {
            $fullPath
        }
        $parent = Split-Path -Parent $probe
        $leaf = Split-Path -Leaf $probe
        if ($parent -and $leaf -and -not (Test-HyperPodsPathNeedsAsciiAlias $leaf)) {
            $targetRoot = Resolve-HyperPodsFullPath $parent
        } else {
            $targetRoot = Resolve-HyperPodsFullPath $probe
        }
    }

    # Verify $fullPath is actually under $targetRoot and the relative tail is ASCII-safe;
    # if the relative tail still contains non-ASCII characters, map the closest directory instead.
    $prefix = if ($targetRoot.EndsWith('\')) { $targetRoot } else { "$targetRoot\" }
    $isUnder = [string]::Equals($fullPath, $targetRoot, [System.StringComparison]::OrdinalIgnoreCase) -or
        $fullPath.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)
    if ($isUnder) {
        $relCheck = if ([string]::Equals($fullPath, $targetRoot, [System.StringComparison]::OrdinalIgnoreCase)) {
            ''
        } else {
            $fullPath.Substring($prefix.Length)
        }
        if (Test-HyperPodsPathNeedsAsciiAlias $relCheck) {
            $dirForPath = if (Test-Path -LiteralPath $fullPath -PathType Leaf) {
                Split-Path -Parent $fullPath
            } else {
                $fullPath
            }
            $targetRoot = Resolve-HyperPodsFullPath $dirForPath
        }
    } else {
        $dirForPath = if (Test-Path -LiteralPath $fullPath -PathType Leaf) {
            Split-Path -Parent $fullPath
        } else {
            $fullPath
        }
        $targetRoot = Resolve-HyperPodsFullPath $dirForPath
    }

    $prevDriveEnv = $env:HP_SUBST_DRIVE
    $prevTargetEnv = $env:HP_SUBST_TARGET
    $existingSubst = Get-HyperPodsSubstMap

    # 1) Reuse inherited mapping from an outer HyperPods script in the same process tree
    #    if it still points to the same target and covers $targetRoot.
    if ($env:HP_SUBST_DRIVE -and $env:HP_SUBST_TARGET) {
        $inhDrive = $env:HP_SUBST_DRIVE.TrimEnd('\', '/').ToUpperInvariant()
        if ($existingSubst.ContainsKey($inhDrive)) {
            $inhTarget = Resolve-HyperPodsFullPath $env:HP_SUBST_TARGET
            if ([string]::Equals($existingSubst[$inhDrive], $inhTarget, [System.StringComparison]::OrdinalIgnoreCase)) {
                $rootCheck = ConvertTo-HyperPodsMappedPath -Path $targetRoot -TargetRoot $inhTarget -Drive $inhDrive
                $candidate = ConvertTo-HyperPodsMappedPath -Path $fullPath -TargetRoot $inhTarget -Drive $inhDrive
                if ($rootCheck -ne $targetRoot -and $candidate -ne $fullPath -and
                    -not (Test-HyperPodsPathNeedsAsciiAlias $candidate) -and
                    (Test-Path -LiteralPath "$inhDrive\")) {
                    return [pscustomobject]@{
                        OriginalPath  = $fullPath
                        MappedPath    = $candidate
                        TargetRoot    = $inhTarget
                        Drive         = $inhDrive
                        Owned         = $false
                        TempCopyDir   = $null
                        PrevDriveEnv  = $prevDriveEnv
                        PrevTargetEnv = $prevTargetEnv
                    }
                }
            }
        }
    }

    # 2) If $fullPath is an existing file whose leaf filename itself is non-ASCII, stage an ASCII temp copy
    #    so native SDK tools (aapt2/zipalign/apksigner) can still inspect it safely.
    if (Test-Path -LiteralPath $fullPath -PathType Leaf) {
        $fileLeaf = Split-Path -Leaf $fullPath
        if (Test-HyperPodsPathNeedsAsciiAlias $fileLeaf) {
            $ext = [System.IO.Path]::GetExtension($fullPath)
            if (Test-HyperPodsPathNeedsAsciiAlias $ext) { $ext = '.bin' }
            $tempBase = if ($env:TEMP -and -not (Test-HyperPodsPathNeedsAsciiAlias $env:TEMP)) {
                $env:TEMP
            } else {
                Join-Path $env:SystemDrive '\Temp'
            }
            $stageDir = Join-Path $tempBase ('hp-ascii-file-' + [guid]::NewGuid().ToString('N').Substring(0, 12))
            New-Item -ItemType Directory -Path $stageDir -Force | Out-Null
            $staged = Join-Path $stageDir ("target$ext")
            Copy-Item -LiteralPath $fullPath -Destination $staged -Force
            return [pscustomobject]@{
                OriginalPath  = $fullPath
                MappedPath    = $staged
                TargetRoot    = $null
                Drive         = $null
                Owned         = $true
                TempCopyDir   = $stageDir
                PrevDriveEnv  = $prevDriveEnv
                PrevTargetEnv = $prevTargetEnv
            }
        }
    }

    # 3) Allocate a deterministic free drive letter (Z..H) owned by this invocation,
    #    retrying on races if another process grabs a letter simultaneously.
    $letters = [char[]]('Z', 'Y', 'X', 'W', 'V', 'U', 'T', 'S', 'R', 'Q', 'P', 'O', 'N', 'M', 'L', 'K', 'J', 'I', 'H')
    $savedExit = $global:LASTEXITCODE
    try {
        foreach ($letter in $letters) {
            $drive = "${letter}:"
            if ((Test-Path -LiteralPath "$drive\") -or (Get-HyperPodsDosDeviceTarget -Drive $drive)) { continue }

            & subst $drive $targetRoot 2>$null | Out-Null
            if ($LASTEXITCODE -eq 0 -and (Test-Path -LiteralPath "$drive\")) {
                $mapped = ConvertTo-HyperPodsMappedPath -Path $fullPath -TargetRoot $targetRoot -Drive $drive
                if (Test-HyperPodsPathNeedsAsciiAlias $mapped) {
                    & subst $drive /D 2>$null | Out-Null
                    throw "Mapped path still contains non-ASCII characters: $mapped"
                }
                $env:HP_SUBST_DRIVE = $drive
                $env:HP_SUBST_TARGET = $targetRoot
                return [pscustomobject]@{
                    OriginalPath  = $fullPath
                    MappedPath    = $mapped
                    TargetRoot    = $targetRoot
                    Drive         = $drive
                    Owned         = $true
                    TempCopyDir   = $null
                    PrevDriveEnv  = $prevDriveEnv
                    PrevTargetEnv = $prevTargetEnv
                }
            }
        }
    } finally {
        $global:LASTEXITCODE = $savedExit
    }

    throw "无法为非 ASCII 路径分配临时 subst 盘符（Z:..H: 均已被占用）：$targetRoot"
}

function Exit-HyperPodsAsciiPath {
    param($Context)
    if (-not $Context) { return }
    $savedExit = $global:LASTEXITCODE
    try {
        if ($null -eq $Context.PrevDriveEnv) {
            Remove-Item Env:HP_SUBST_DRIVE -ErrorAction SilentlyContinue
        } else {
            $env:HP_SUBST_DRIVE = $Context.PrevDriveEnv
        }
        if ($null -eq $Context.PrevTargetEnv) {
            Remove-Item Env:HP_SUBST_TARGET -ErrorAction SilentlyContinue
        } else {
            $env:HP_SUBST_TARGET = $Context.PrevTargetEnv
        }

        if ($Context.Owned -and $Context.Drive) {
            try {
                & subst $Context.Drive /D 2>$null | Out-Null
            } catch { }
        }
        if ($Context.Owned -and $Context.TempCopyDir) {
            try {
                Remove-Item -LiteralPath $Context.TempCopyDir -Recurse -Force -ErrorAction SilentlyContinue
            } catch { }
        }
    } finally {
        $global:LASTEXITCODE = $savedExit
    }
}

function Invoke-HyperPodsWithAsciiPath {
    param(
        [Parameter(Mandatory)][string]$Path,
        [string]$MapRoot,
        [Parameter(Mandatory)][scriptblock]$ScriptBlock
    )
    $ctx = Enter-HyperPodsAsciiPath -Path $Path -MapRoot $MapRoot
    try {
        return (& $ScriptBlock $ctx.MappedPath $ctx)
    } finally {
        Exit-HyperPodsAsciiPath $ctx
    }
}
