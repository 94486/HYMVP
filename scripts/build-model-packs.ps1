# Build the two offline model packs for HYMVP 0.5.1.
# Packs are stored (no compression) because GGUF/ONNX/QNN weights barely compress
# and stored entries import much faster on tablets.
#
# Output:
#   HYSubtitlePlayer-0.5.1-modelpack.zip   (hymt: SenseVoice + Parakeet CPU + Hy-MT3-1.8B + CAM++ speaker)
#   VoxTransPlayer-0.5.1-modelpack.zip     (voxtrans: SenseVoice + Parakeet CPU + VoxNexus + Parakeet QNN + CAM++ speaker)
#
# Parakeet QNN entries are marked `requires = "snapdragon-htp-v75"` in model-pack.json.
# Devices without Snapdragon HTP v75 (e.g. Dimensity builds) skip those files on import.
$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
$models = Join-Path $root "resources\models"
$outDir = Join-Path $root "dist"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

function Get-Sha256Hex([string]$path) {
  return (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function New-ModelPack {
  param(
    [string]$PackId,
    [string]$PackName,
    [string]$OutName,
    [object[]]$Entries
  )
  $outPath = Join-Path $outDir $OutName
  $tmpPath = "$outPath.tmp"
  if (Test-Path -LiteralPath $tmpPath) { Remove-Item -LiteralPath $tmpPath -Force }

  $files = @()
  foreach ($e in $Entries) {
    $src = Join-Path $models $e.source
    if (-not (Test-Path -LiteralPath $src -PathType Leaf)) {
      throw "missing model source: $src"
    }
    $size = (Get-Item -LiteralPath $src).Length
    $sha = Get-Sha256Hex $src
    $item = [ordered]@{
      path = $e.path
      size = $size
      sha256 = $sha
    }
    if ($e.ContainsKey("requires") -and $e.requires) {
      $item.requires = $e.requires
    }
    $files += $item
    Write-Host ("  hashed {0} ({1:N0} B){2}" -f $e.path, $size, $(if ($e.requires) { " [$($e.requires)]" } else { "" }))
  }

  $hasRequires = @($Entries | Where-Object { $_.ContainsKey("requires") -and $_.requires }).Count -gt 0
  $manifest = [ordered]@{
    format = 1
    packId = $PackId
    name = $PackName
    version = "0.5.1"
    created = "2026-12-18"
  }
  if ($hasRequires) {
    $manifest.notes = "requires=snapdragon-htp-v75: 仅骁龙 HTP v75（SM8650 / SM8635 / SM7675）生效，不匹配设备导入时跳过"
  }
  $manifest.files = $files
  $manifestJson = $manifest | ConvertTo-Json -Depth 6
  $manifestBytes = [System.Text.UTF8Encoding]::new($false).GetBytes($manifestJson)

  $fs = [System.IO.File]::Open($tmpPath, [System.IO.FileMode]::Create, [System.IO.FileAccess]::ReadWrite)
  try {
    $zip = [System.IO.Compression.ZipArchive]::new($fs, [System.IO.Compression.ZipArchiveMode]::Create, $false)
    try {
      $entry = $zip.CreateEntry("model-pack.json", [System.IO.Compression.CompressionLevel]::NoCompression)
      $es = $entry.Open()
      try { $es.Write($manifestBytes, 0, $manifestBytes.Length) } finally { $es.Dispose() }

      for ($i = 0; $i -lt $Entries.Count; $i++) {
        $e = $Entries[$i]
        $src = Join-Path $models $e.source
        $entry = $zip.CreateEntry($e.path, [System.IO.Compression.CompressionLevel]::NoCompression)
        $es = $entry.Open()
        $in = [System.IO.File]::OpenRead($src)
        try { $in.CopyTo($es, 4 * 1024 * 1024) } finally { $in.Dispose(); $es.Dispose() }
      }
    } finally { $zip.Dispose() }
  } finally { $fs.Dispose() }

  if (Test-Path -LiteralPath $outPath) { Remove-Item -LiteralPath $outPath -Force }
  Move-Item -LiteralPath $tmpPath -Destination $outPath
  $packSize = (Get-Item -LiteralPath $outPath).Length
  $packSha = Get-Sha256Hex $outPath
  Write-Host ("OK: {0} | {1:N0} B ({2:N2} GB) | sha256={3}" -f $OutName, $packSize, ($packSize / 1GB), $packSha)
  return [pscustomobject]@{ Name = $OutName; Size = $packSize; Sha256 = $packSha }
}

$sv = @(
  @{ source = "SenseVoice\model.int8.onnx"; path = "asr/model.int8.onnx" },
  @{ source = "SenseVoice\tokens.txt";     path = "asr/tokens.txt" }
)
$speaker = @(@{ source = "speaker\3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"; path = "speaker/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx" })
$parakeet = @(@{ source = "parakeet\parakeet-tdt-0.6b-v3-Q4_K_M.gguf"; path = "parakeet/parakeet-tdt-0.6b-v3-Q4_K_M.gguf" })
$qnn = @(
  @{ source = "parakeet_qnn\libencoder.so"; path = "parakeet_qnn/libencoder.so"; requires = "snapdragon-htp-v75" },
  @{ source = "parakeet_qnn\libdecoder.so"; path = "parakeet_qnn/libdecoder.so"; requires = "snapdragon-htp-v75" },
  @{ source = "parakeet_qnn\libjoiner.so";  path = "parakeet_qnn/libjoiner.so";  requires = "snapdragon-htp-v75" },
  @{ source = "parakeet_qnn\tokens.txt";    path = "parakeet_qnn/tokens.txt";    requires = "snapdragon-htp-v75" }
)

$results = @()
$results += New-ModelPack "hymt" "HY 字幕播放器模型包" "HYSubtitlePlayer-0.5.1-modelpack.zip" ($sv + $parakeet + $speaker + @(
  @{ source = "Hy-MT3-1.8B-Q4_K_M.gguf"; path = "models/Hy-MT3-1.8B-Q4_K_M.gguf" }
))
$results += New-ModelPack "voxtrans" "VoxTrans 完整模型包" "VoxTransPlayer-0.5.1-modelpack.zip" ($sv + $parakeet + $speaker + @(
  @{ source = "VoxNexus-MT-0.6B-Q4_0.gguf"; path = "models/VoxNexus-MT-0.6B-Q4_0.gguf" }
) + $qnn)

# Remove superseded per-chipset packs so dist only carries the two current packs.
foreach ($old in @(
  "VoxTransPlayer-0.3.4-modelpack-dimensity.zip",
  "VoxTransPlayer-0.3.4-modelpack-snapdragon.zip"
)) {
  $p = Join-Path $outDir $old
  if (Test-Path -LiteralPath $p) { Remove-Item -LiteralPath $p -Force; Write-Host "removed old pack: $old" }
}

$lines = $results | ForEach-Object { "{0}  {1}  {2}" -f $_.Sha256, $_.Size, $_.Name }
[System.IO.File]::WriteAllLines((Join-Path $outDir "model-packs-0.5.1.sha256"), $lines, [System.Text.UTF8Encoding]::new($false))
Write-Host "wrote dist\model-packs-0.5.1.sha256"