<#
    Build-Repower-1.9.0-UpdateApk.ps1

    Repacks the signed 1.9.0 national APK into the universal update-target APK:
      - keeps resources.arsc STORED (required by Android 11+)
      - DEFLATE-compresses native libraries (extractNativeLibs=true is in the manifest)
      - strips old signature entries, zipaligns and re-signs with the same key
      - produces updates/releases/v1.9.0/Repower-1.9.0-universal.apk (< 100 MB)
        so older builds (1.4-1.8) can download it from raw.githubusercontent.com,
        which their hard-coded trusted-host allowlist accepts without redirects.
#>
[CmdletBinding()]
param(
    [string]$RepoRoot = (Split-Path $PSScriptRoot -Parent),
    [string]$SourceApk,
    [string]$OutputApk,
    [string]$Keystore
)

$ErrorActionPreference = 'Stop'
$RepoRoot = (Resolve-Path -LiteralPath $RepoRoot).Path
if (-not $SourceApk) { $SourceApk = Join-Path $RepoRoot 'Repower-1.9.0-national.apk' }
if (-not $OutputApk) { $OutputApk = Join-Path $RepoRoot 'updates\releases\v1.9.0\Repower-1.9.0-universal.apk' }
if (-not $Keystore) { $Keystore = Join-Path $RepoRoot 'debug - Copy.keystore' }

foreach ($p in @($SourceApk, $Keystore)) {
    if (-not (Test-Path -LiteralPath $p -PathType Leaf)) { throw "Required file not found: $p" }
}
$sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { $env:ANDROID_HOME }
if (-not $sdk) { throw 'Set ANDROID_HOME or ANDROID_SDK_ROOT.' }
$bt = Join-Path $sdk 'build-tools\34.0.0'
if (-not (Test-Path -LiteralPath $bt)) {
    $bt = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory |
        Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
}
$zipalign  = Join-Path $bt 'zipalign.exe'
$apksigner = Join-Path $bt 'apksigner.bat'
$aapt      = Join-Path $bt 'aapt.exe'
foreach ($t in @($zipalign, $apksigner, $aapt)) {
    if (-not (Test-Path -LiteralPath $t -PathType Leaf)) { throw "Android tool not found: $t" }
}
$python = (Get-Command python -ErrorAction Stop).Source

$outDir = Split-Path -Parent $OutputApk
if (-not (Test-Path -LiteralPath $outDir)) { New-Item -ItemType Directory -Path $outDir -Force | Out-Null }
$work = Join-Path $env:TEMP ('repower-update-apk-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $work | Out-Null
$unsigned = Join-Path $work 'Repower-update-unsigned.apk'
$aligned  = Join-Path $work 'Repower-update-aligned.apk'
try {
    & $python (Join-Path $RepoRoot 'scripts\compress_apk_for_update.py') `
        --source-apk $SourceApk --output-apk $unsigned
    if ($LASTEXITCODE -ne 0) { throw 'APK repack failed' }

    & $zipalign -f -p 4 $unsigned $aligned
    if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

    $env:KS_PASS = 'android'
    & $apksigner sign --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true `
        --ks $Keystore --ks-pass env:KS_PASS --ks-key-alias androiddebugkey --key-pass env:KS_PASS `
        --out $OutputApk $aligned
    if ($LASTEXITCODE -ne 0) { throw 'apksigner sign failed' }

    Remove-Item -LiteralPath ($OutputApk + '.idsig') -Force -ErrorAction SilentlyContinue

    & $apksigner verify --print-certs $OutputApk
    if ($LASTEXITCODE -ne 0) { throw 'signature verification failed' }
    & $zipalign -c -p 4 $OutputApk
    if ($LASTEXITCODE -ne 0) { throw 'alignment verification failed' }

    $badging = (& $aapt dump badging $OutputApk 2>&1) | Out-String
    if ($badging -notmatch "versionCode='190'") { throw 'badging check failed: versionCode != 190' }
    if ($badging -notmatch "versionName='1\.9\.0'") { throw 'badging check failed: versionName != 1.9.0' }
    if ($badging -notmatch "package: name='io\.repower\.vpn'") { throw 'badging check failed: package name' }
    $manifestTree = (& $aapt dump xmltree $OutputApk AndroidManifest.xml 2>&1) | Out-String
    if ($manifestTree -notmatch 'extractNativeLibs[^\r\n]*0xffffffff') {
        throw 'manifest check failed: extractNativeLibs=true is missing'
    }
    $size = (Get-Item -LiteralPath $OutputApk).Length
    if ($size -gt 104857600) { throw "update APK is too large for raw hosting: $size bytes" }
    $sha = (Get-FileHash -LiteralPath $OutputApk -Algorithm SHA256).Hash.ToLowerInvariant()
    Write-Host ("update APK ready -> {0} ({1:N1} MB)" -f $OutputApk, ($size / 1MB)) -ForegroundColor Green
    Write-Host ("sha256: {0}" -f $sha) -ForegroundColor Gray
} finally {
    Remove-Item Env:\KS_PASS -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
}
