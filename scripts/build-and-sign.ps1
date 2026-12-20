# Build HY 字幕播放器 + VoxTrans 骁龙版 / 天玑版 debug APKs, align to 16 KB page size and re-sign with the dev keystore.
# Requirements: JDK 17+ (JAVA_HOME), Android SDK (ANDROID_HOME / ANDROID_SDK_ROOT) with platform 35 + build-tools.
$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (-not $env:JAVA_HOME) {
  if (Test-Path "D:\dev\jdk21") { $env:JAVA_HOME = "D:\dev\jdk21" } else { throw "JAVA_HOME is not set (need JDK 17+)" }
}
if (-not $env:GRADLE_USER_HOME -and (Test-Path "D:\dev\gradle-home")) { $env:GRADLE_USER_HOME = "D:\dev\gradle-home" }

$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { $null }
if (-not $sdk -and (Test-Path "D:\dev\android-sdk")) { $sdk = "D:\dev\android-sdk" }
if (-not $sdk) { throw "ANDROID_HOME / ANDROID_SDK_ROOT is not set" }

$bt = Join-Path $sdk "build-tools\35.0.0"
if (-not (Test-Path (Join-Path $bt "zipalign.exe"))) {
  $cand = Get-ChildItem (Join-Path $sdk "build-tools") -Directory -ErrorAction SilentlyContinue | Sort-Object Name | Select-Object -Last 1
  if (-not $cand) { throw "Android build-tools not found under $sdk\build-tools" }
  $bt = $cand.FullName
}

if (-not (Test-Path "local.properties")) {
  $sdkPosix = $sdk -replace "\\", "/"
  Set-Content -Path "local.properties" -Value "sdk.dir=$sdkPosix" -Encoding Ascii
  Write-Output "created local.properties -> $sdk"
}

& .\gradlew.bat --no-daemon --console=plain assembleHymtDebug assembleVoxnexusDebug assembleVoxdimDebug
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed" }

$lines = Get-Content "app\build.gradle"
$hyLine = $lines | Select-String -Pattern 'versionName\s+"([^"]+)"' | Select-Object -First 1
$hyVer = $hyLine.Matches[0].Groups[1].Value
$voxIdx = ($lines | Select-String -Pattern 'voxnexus\s*\{' | Select-Object -First 1).LineNumber
$voxTail = $lines[$voxIdx..($lines.Length - 1)]
$voxLine = $voxTail | Select-String -Pattern 'versionName\s+"([^"]+)"' | Select-Object -First 1
$voxVer = $voxLine.Matches[0].Groups[1].Value

$outDir = "dist"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

function Sign-Apk([string]$src, [string]$out) {
  $tmp = Join-Path $env:TEMP ("hymvp-align-" + [guid]::NewGuid().ToString("N") + ".apk")
  & (Join-Path $bt "zipalign.exe") -f -P 16 4 $src $tmp
  if ($LASTEXITCODE -ne 0) { throw "zipalign failed: $src" }
  & (Join-Path $bt "apksigner.bat") sign `
    --ks "keystore\debug.keystore" `
    --ks-pass pass:android `
    --key-pass pass:android `
    --ks-key-alias androiddebugkey `
    --out $out $tmp
  if ($LASTEXITCODE -ne 0) { Remove-Item $tmp -Force -ErrorAction SilentlyContinue; throw "apksigner failed: $src" }
  Remove-Item $tmp -Force -ErrorAction SilentlyContinue
  & (Join-Path $bt "zipalign.exe") -c -P 16 4 $out
  if ($LASTEXITCODE -ne 0) { throw "16 KB alignment verification failed: $out" }
  Write-Output "OK: $out"
}

Sign-Apk "app\build\outputs\apk\hymt\debug\app-hymt-debug.apk" (Join-Path $outDir "HYSubtitlePlayer-$hyVer-debug.apk")
Sign-Apk "app\build\outputs\apk\voxnexus\debug\app-voxnexus-debug.apk" (Join-Path $outDir "VoxTransPlayer-$voxVer-snapdragon-debug.apk")
Sign-Apk "app\build\outputs\apk\voxdim\debug\app-voxdim-debug.apk" (Join-Path $outDir "VoxTransPlayer-$voxVer-dimensity-debug.apk")