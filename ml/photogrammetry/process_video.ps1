<#
  Phone video -> dense coloured point cloud (photogrammetry, COLMAP on the NVIDIA GPU).

  Usage (PowerShell, from D:\MobileLidar\ml\photogrammetry):
    .\process_video.ps1 -FromPhone                 # pulls the newest video from the phone's camera folder
    .\process_video.ps1 -Video C:\path\walk.mp4    # or use a video file you already have
    Optional: -Fps 3 (frames per second to extract, default 2), -MaxSize 1600 (longest image side, px),
              -Quality medium|high (high needs more GPU memory; the RTX 3050 4 GB is fine with medium)

  Output: results\<name>\fused.ply  (dense cloud: x y z, normals, colour) — open in CloudCompare / MeshLab.
  NOTE: photogrammetry alone has no real-world scale or "up" direction. Measure against something of
  known size, or use the app's Street capture (ARCore poses) later for metric, gravity-aligned clouds.

  How to film (this matters more than any setting):
    - Walk SLOWLY (~0.5 m/s) past the pole/object, 5-10 m away; 1-2 minutes.
    - Two passes: one facing it, one turned ~30 degrees; tilt up to cover the top.
    - Avoid pointing at the sun; overcast light is best. Don't zoom.
#>
param(
  [string]$Video,
  [switch]$FromPhone,
  [int]$Fps = 2,
  [int]$MaxSize = 1600,
  [ValidateSet('low', 'medium', 'high')] [string]$Quality = 'medium',
  # For videos recorded in the app's Video tab WITH measurements: crop off the burned-in
  # header (16% of width) and footer (10% of width) so fixed text doesn't confuse COLMAP.
  [switch]$CropOverlay
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$tools = Join-Path (Split-Path -Parent $root) 'tools'
$ffmpeg = Get-ChildItem -Recurse -Filter ffmpeg.exe (Join-Path $tools 'ffmpeg') | Select-Object -First 1 -ExpandProperty FullName
$colmap = Get-ChildItem -Recurse -Filter 'colmap.bat' (Join-Path $tools 'colmap') | Select-Object -First 1 -ExpandProperty FullName
if (-not $colmap) { $colmap = Get-ChildItem -Recurse -Filter 'colmap.exe' (Join-Path $tools 'colmap') | Select-Object -First 1 -ExpandProperty FullName }
if (-not $ffmpeg -or -not $colmap) { throw "ffmpeg/colmap not found under $tools" }

# 1. Get the video
$inbox = Join-Path $root 'inbox'
New-Item -ItemType Directory -Force $inbox | Out-Null
if ($FromPhone) {
  # Newest of: the app's videos (Movies/PoleCheck) and the phone camera's (DCIM/Camera).
  $remote = (& adb shell 'ls -t /sdcard/Movies/PoleCheck/*.mp4 /sdcard/DCIM/Camera/*.mp4 2>/dev/null | head -1').Trim()
  if (-not $remote) { throw 'No .mp4 found in the phone camera folder (/sdcard/DCIM/Camera).' }
  Write-Host "Pulling $remote from phone..."
  & adb pull $remote $inbox | Out-Null
  $Video = Join-Path $inbox (Split-Path -Leaf $remote)
}
if (-not $Video -or -not (Test-Path $Video)) { throw 'Give -Video <file> or -FromPhone.' }
$name = [IO.Path]::GetFileNameWithoutExtension($Video)
$work = Join-Path $root "results\$name"
$frames = Join-Path $work 'frames'
New-Item -ItemType Directory -Force $frames | Out-Null

# 2. Extract frames (ffmpeg honours the phone's rotation flag, so portrait stays portrait)
Write-Host "Extracting frames at $Fps fps (max $MaxSize px)..."
$crop = if ($CropOverlay) { "crop=iw:ih-0.27*iw:0:0.17*iw," } else { "" }
& $ffmpeg -hide_banner -loglevel error -y -i $Video -vf "${crop}fps=$Fps,scale='if(gt(iw,ih),min($MaxSize,iw),-2)':'if(gt(iw,ih),-2,min($MaxSize,ih))'" -q:v 2 (Join-Path $frames '%05d.jpg')
$n = (Get-ChildItem $frames -Filter *.jpg).Count
Write-Host "$n frames extracted."
if ($n -lt 20) { Write-Warning 'Fewer than 20 frames: reconstruction will likely fail. Film longer or raise -Fps.' }

# 3. COLMAP: sparse (camera poses) + dense (GPU stereo + fusion)
Write-Host "Running COLMAP ($Quality quality, GPU). This can take 10-40 minutes..."
$sw = [Diagnostics.Stopwatch]::StartNew()
# COLMAP logs to stderr; with 'Stop' PowerShell would treat that as a failure, so relax it here.
$ErrorActionPreference = 'Continue'
& $colmap automatic_reconstructor `
  --workspace_path $work `
  --image_path $frames `
  --data_type video `
  --quality $Quality `
  --single_camera 1 `
  --dense 1 `
  --use_gpu 1 `
  2>&1 | ForEach-Object { "$_" } | Out-File -Append (Join-Path $work 'colmap.log')
$ErrorActionPreference = 'Stop'
# COLMAP may split the video into several models (dense\0, dense\1, ...); take the biggest cloud.
$fused = Get-ChildItem (Join-Path $work 'dense') -Recurse -Filter fused.ply -ErrorAction SilentlyContinue |
  Sort-Object Length -Descending | Select-Object -First 1 -ExpandProperty FullName
if (-not $fused) { throw "COLMAP finished without a dense cloud. See $work\colmap.log" }
$sw.Stop()
Write-Host ("Done in {0:N1} min -> {1}" -f $sw.Elapsed.TotalMinutes, $fused)
