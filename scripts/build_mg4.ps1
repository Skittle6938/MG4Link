# Platform-sign MG4Link (:app) or MG4Play (:carplay) for MG4 (android.uid.system / car flavor).
param(
    [ValidateSet("app", "carplay")]
    [string]$Module = "app",
    [ValidateSet("debug", "release")]
    [string]$BuildType = "debug",
    [string]$PlatformKeysDir = $env:MG4_PLATFORM_KEYS_DIR,
    [string]$BuildTools = $env:ANDROID_BUILD_TOOLS
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
if (-not $PlatformKeysDir) {
    foreach ($candidate in @(
        (Join-Path $Root "tools"),
        "$env:USERPROFILE\AndroidStudioProjects\MG4_V3\tools"
    )) {
        if (Test-Path (Join-Path $candidate "platform.pk8")) { $PlatformKeysDir = $candidate; break }
    }
}
if (-not $PlatformKeysDir) { throw "Set MG4_PLATFORM_KEYS_DIR to folder with platform.pk8 / platform.x509.pem" }
if (-not $BuildTools) {
    $sdk = $env:ANDROID_HOME
    if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
    $BuildTools = (Get-ChildItem (Join-Path $sdk "build-tools") -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName
}

$buildFile = Join-Path $Root "$Module\build.gradle.kts"
$match = Select-String -Path $buildFile -Pattern '^\s*versionName\s*=\s*"([^"]+)"' | Select-Object -First 1
if (-not $match) { throw "Could not read versionName from $buildFile" }
$Version = $match.Matches[0].Groups[1].Value
$Product = if ($Module -eq "carplay") { "MG4Play" } else { "MG4Link" }
$VariantCap = if ($BuildType -eq "release") { "CarRelease" } else { "CarDebug" }

Set-Location $Root
$env:JAVA_HOME = if (Test-Path "C:\Program Files\Android\Android Studio\jbr") {
    "C:\Program Files\Android\Android Studio\jbr"
} else { $env:JAVA_HOME }
& .\gradlew.bat ":${Module}:assemble$VariantCap"
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed for :${Module}:assemble$VariantCap" }

$apkDir = Join-Path $Root "$Module\build\outputs\apk\car\$BuildType"
$apk = Get-ChildItem "$apkDir\*.apk" -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notmatch "-(aligned|signed)\.apk$" } |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (-not $apk) { throw "No car $BuildType APK found in $apkDir" }

$suffix = if ($BuildType -eq "debug") { "-debug" } else { "" }
$aligned = Join-Path $apk.DirectoryName "$Product-$Version$suffix-aligned.apk"
$signed = Join-Path $apk.DirectoryName "$Product-$Version$suffix-signed.apk"
& "$BuildTools\zipalign.exe" -f -p 4 $apk.FullName $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed ($LASTEXITCODE)" }
& "$BuildTools\apksigner.bat" sign --key (Join-Path $PlatformKeysDir "platform.pk8") --cert (Join-Path $PlatformKeysDir "platform.x509.pem") --v4-signing-enabled false --out $signed $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed ($LASTEXITCODE)" }
& "$BuildTools\apksigner.bat" verify --verbose --print-certs $signed
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed ($LASTEXITCODE)" }
$delivery = Join-Path (Split-Path $Root -Parent) "$Product-$Version$suffix.apk"
Copy-Item $signed $delivery -Force
Write-Host $delivery
