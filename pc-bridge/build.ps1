<#
.SYNOPSIS
  Publishes Prismatica Bridge as one self-contained win-x64 exe into pc-bridge\out\, with FFmpeg's libraries in
  out\ffmpeg\.
.EXAMPLE
  .\build.ps1
  .\build.ps1 -SkipTests
  .\build.ps1 -FfmpegOnly     # only fetch FFmpeg into tools\ffmpeg-cache\ (what the tests load), no build
#>
param(
    [switch]$SkipTests,
    [switch]$FfmpegOnly,
    [string]$Configuration = "Release"
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$out = Join-Path $root "out"

# ---- FFmpeg (decoding the library's files: docs/pc-library-sync.md, "Architecture")
# FFmpeg.AutoGen 9.0.1.1 binds FFmpeg 9.0, so a 9.0 build: BtbN's LGPL shared build for win64 (no GPL parts), from a
# month-end autobuild (those releases are kept), pinned by its SHA-256. Only the four libraries the decoder loads ship.
$FfmpegName = "ffmpeg-n9.0.2-39-g7adfbe40dc-win64-lgpl-shared-9.0"
$FfmpegUrl = "https://github.com/FFmpeg-Builds/FFmpeg-Builds/releases/download/autobuild-2026-10-31-12-59/$FfmpegName.zip"
$FfmpegSha256 = "e907b01fa4783913151237e37df2a10fa97d99a1598a021bf59d4ae62ffed4c0"
$FfmpegLibs = @("avcodec-*.dll", "avformat-*.dll", "avutil-*.dll", "swresample-*.dll")

<#
  Downloads the pinned build once into tools\ffmpeg-cache\, checks its SHA-256, extracts it, and stages what ships in
  tools\ffmpeg-cache\dist\: the DLLs, FFmpeg's LGPL text and a notice. Returns the dist folder. The tests copy the DLLs
  from there (FfmpegLibrary.SearchPath, set by the tests).
#>
function Get-Ffmpeg {
    $cache = Join-Path $root "tools\ffmpeg-cache"
    $zip = Join-Path $cache "$FfmpegName.zip"
    $dir = Join-Path $cache $FfmpegName
    $dist = Join-Path $cache "dist"
    New-Item -ItemType Directory -Force $cache | Out-Null

    # A slim FFmpeg built from source (tools/build-ffmpeg-slim.ps1) is used when it is there: the same four libraries
    # with only the demuxers and decoders the bridge needs, about 3 MB against the full build's 110 MB. Nothing in the
    # app changes (same names, same versions); without it the pinned full build below is downloaded and used unchanged.
    $slim = Join-Path $root "tools/ffmpeg-slim"
    $slimLibs = @("avcodec-63.dll", "avformat-63.dll", "avutil-61.dll", "swresample-7.dll")
    if (@($slimLibs | Where-Object { -not (Test-Path (Join-Path $slim $_)) }).Count -eq 0) {
        $slimStamp = Join-Path $dist "SOURCE.txt"
        $slimHash = (Get-FileHash (Join-Path $slim "avcodec-63.dll") -Algorithm SHA256).Hash.ToLowerInvariant()
        if (-not ((Test-Path $slimStamp) -and ((Get-Content $slimStamp -Raw).Trim() -eq "slim-$slimHash"))) {
            if (Test-Path $dist) { Remove-Item -Recurse -Force $dist }
            New-Item -ItemType Directory -Force $dist | Out-Null
            foreach ($n in $slimLibs) { Copy-Item (Join-Path $slim $n) $dist }
            Copy-Item (Join-Path $slim "LICENSE-FFmpeg-LGPL.txt") (Join-Path $dist "LICENSE-FFmpeg-LGPL.txt")
            Set-Content -Encoding ASCII $slimStamp "slim-$slimHash"
        }
        @"
Prismatica Bridge uses FFmpeg (https://ffmpeg.org) to decode audio files, licensed under the GNU Lesser General
Public License (VERSION: 2.1 or later); these libraries are unmodified parts of a build made from the FFmpeg source,
loaded dynamically from this folder, and you may replace them with your own build of FFmpeg 9.0 (avcodec-63,
avformat-63, avutil-61, swresample-7). The source and the exact configure line are in tools/build-ffmpeg-slim.ps1.

This build carries only what the bridge decodes: Opus, AAC, MP3, FLAC, ALAC, Vorbis and PCM (WAV, AIFF), in the
Matroska/WebM, MP4/MOV, MP3, FLAC, Ogg, WAV and AIFF containers, reading files only; no encoders, filters, programs or
network protocols.
"@ | Set-Content -Encoding UTF8 (Join-Path $dist "NOTICE-FFmpeg.txt")
        return $dist
    }

    $stamp = Join-Path $dist "SOURCE.txt"
    if (-not ((Test-Path $stamp) -and ((Get-Content $stamp -Raw).Trim() -eq $FfmpegSha256))) {
        if (-not (Test-Path $zip) -or (Get-FileHash $zip -Algorithm SHA256).Hash.ToLowerInvariant() -ne $FfmpegSha256) {
            Write-Host "== downloading $FfmpegName" -ForegroundColor Cyan
            $tmp = "$zip.download"
            if (Test-Path $tmp) { Remove-Item -Force $tmp }
            $old = $ProgressPreference
            $ProgressPreference = "SilentlyContinue"   # the progress bar makes Invoke-WebRequest many times slower
            try { Invoke-WebRequest -Uri $FfmpegUrl -OutFile $tmp -UseBasicParsing } finally { $ProgressPreference = $old }
            $got = (Get-FileHash $tmp -Algorithm SHA256).Hash.ToLowerInvariant()
            if ($got -ne $FfmpegSha256) {
                Remove-Item -Force $tmp
                throw "FFmpeg download: SHA-256 $got, expected $FfmpegSha256"
            }
            Move-Item -Force $tmp $zip
        }

        if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
        Expand-Archive -Path $zip -DestinationPath $cache -Force
        if (-not (Test-Path (Join-Path $dir "bin"))) { throw "FFmpeg archive: no $FfmpegName\bin" }

        if (Test-Path $dist) { Remove-Item -Recurse -Force $dist }
        New-Item -ItemType Directory -Force $dist | Out-Null
        foreach ($pattern in $FfmpegLibs) {
            $f = @(Get-ChildItem (Join-Path $dir "bin") -Filter $pattern)
            if ($f.Count -ne 1) { throw "FFmpeg archive: expected one $pattern, found $($f.Count)" }
            Copy-Item $f[0].FullName $dist
        }
        $license = Join-Path $dir "LICENSE.txt"
        if (-not (Test-Path $license)) { throw "FFmpeg archive: no LICENSE.txt" }
        Copy-Item $license (Join-Path $dist "LICENSE-FFmpeg-LGPL.txt")
        Set-Content -Encoding ASCII $stamp $FfmpegSha256
    }

    # Written every time, so a change to it doesn't need a new download.
    @"
Prismatica Bridge uses FFmpeg (https://ffmpeg.org) to decode audio files, licensed under the GNU Lesser General
Public License version 3 or later (LICENSE-FFmpeg-LGPL.txt; this build is configured with --enable-version3, and
the LGPL v3 adds its terms to the GNU GPL v3: https://www.gnu.org/licenses/gpl-3.0.txt). These libraries are
unmodified builds by BtbN FFmpeg-Builds, LGPL configuration (no GPL or non-free parts), loaded dynamically from this
folder; you may replace them with your own build of FFmpeg 9.0 (avcodec-63, avformat-63, avutil-61, swresample-7).

Build:  $FfmpegName
Source: https://github.com/FFmpeg/FFmpeg, branch release/9.0 at commit 7adfbe40dc (n9.0.2 + 39 commits), built by
        the scripts at https://github.com/BtbN/FFmpeg-Builds (autobuild-2026-10-31-12-59)
Binary: $FfmpegUrl
"@ | Set-Content -Encoding UTF8 (Join-Path $dist "NOTICE-FFmpeg.txt")
    return $dist
}

$ffmpegDist = Get-Ffmpeg
$ffmpegSize = (Get-ChildItem $ffmpegDist -File | Where-Object Name -ne "SOURCE.txt" | Measure-Object Length -Sum).Sum / 1MB
Write-Host ("== FFmpeg staged in {0} ({1:N1} MB)" -f $ffmpegDist, $ffmpegSize) -ForegroundColor Green
if ($FfmpegOnly) { return }

if (-not $SkipTests) {
    Write-Host "== dotnet test" -ForegroundColor Cyan
    dotnet test (Join-Path $root "PrismaticaBridge.sln") -c $Configuration
    if ($LASTEXITCODE -ne 0) { throw "tests failed" }
}

# From a clean slate: incremental builds trust file dates, and a clock that went back (or a checkout) can leave newer
# outputs from older sources, which a publish would then pack as they are.
# The output too: publish only copies a file over one that looks older, so an exe dated in the future stays.
if (Test-Path $out) { Remove-Item -Recurse -Force $out }
foreach ($p in @("src\PrismaticaBridge", "src\PrismaticaBridge.Core")) {
    foreach ($d in @("bin", "obj")) {
        $dir = Join-Path (Join-Path $root $p) $d
        if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
    }
}

Write-Host "== dotnet publish (single file, self-contained, win-x64)" -ForegroundColor Cyan
dotnet publish (Join-Path $root "src\PrismaticaBridge\PrismaticaBridge.csproj") `
    -c $Configuration `
    -r win-x64 `
    --self-contained true `
    -p:PublishSingleFile=true `
    -p:IncludeNativeLibrariesForSelfExtract=true `
    -p:EnableCompressionInSingleFile=true `
    -p:DebugType=embedded `
    -o $out
if ($LASTEXITCODE -ne 0) { throw "publish failed" }

# FFmpeg's libraries stay separate files beside the exe (out\ffmpeg\, where FfmpegLibrary looks), with their licence.
$outFfmpeg = Join-Path $out "ffmpeg"
New-Item -ItemType Directory -Force $outFfmpeg | Out-Null
Get-ChildItem $ffmpegDist -File | Where-Object Name -ne "SOURCE.txt" | Copy-Item -Destination $outFfmpeg

$exe = Join-Path $out "PrismaticaBridge.exe"
$size = (Get-Item $exe).Length / 1MB
Write-Host ("== {0} ({1:N1} MB) + ffmpeg\ ({2:N1} MB)" -f $exe, $size, $ffmpegSize) -ForegroundColor Green
