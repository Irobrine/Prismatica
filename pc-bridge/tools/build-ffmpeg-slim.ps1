# Builds a slim FFmpeg for Prismatica Bridge: the four libraries the bridge loads, with only the demuxers and decoders
# it decodes (Opus, AAC, MP3, FLAC, ALAC, Vorbis and PCM), about 3 MB instead of the prebuilt full build's 110 MB.
# Nothing in the app changes: same library names and versions (avcodec-63, avformat-63, avutil-61, swresample-7).
#
# Needed once, by hand:
#   - a MinGW-w64 gcc/make: w64devkit (https://github.com/skeeto/w64devkit), its bin on PATH
#   - NASM 2.16 (https://www.nasm.us), on PATH, so the SIMD paths are in (without it the decode differs by rounding)
#   - Git Bash's sh, which FFmpeg's ./configure needs: run this script from Git Bash's pwsh, or set SH to it
#
# Then: .\tools\build-ffmpeg-slim.ps1
# It writes tools\ffmpeg-slim\, which build.ps1 prefers from then on (it needs no other change). The folder is
# gitignored; keep it, or rebuild it, on each machine that publishes the bridge.
#
# The build is unmodified FFmpeg source with the configure line below; the LGPL text ships with it.
param(
    [string] $Version = "9.0.2",
    [string] $Sha256 = "8c3850283eb25fa026482078a04051e0be17347b09ef81a0849bec15a96e002e",
    [string] $Url = "https://ffmpeg.org/releases/ffmpeg-$Version.tar.xz"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)   # the pc-bridge folder
$work = Join-Path $root "tools\ffmpeg-slim\work"
$out = Join-Path $root "tools\ffmpeg-slim"
$src = Join-Path $work "ffmpeg-$Version"
New-Item -ItemType Directory -Force $work | Out-Null

# What the bridge decodes (pc-bridge/src/PrismaticaBridge.Core/Media/FfmpegDecoder.cs): the containers it is sent and
# the codecs inside them, reading files only. No encoders, filters, programs, devices or network protocols.
$configure = @(
    "--target-os=mingw32", "--arch=x86_64",
    "--enable-shared", "--disable-static", "--disable-programs", "--disable-doc", "--disable-everything",
    "--enable-swresample", "--enable-protocol=file",
    "--enable-demuxer=matroska,mov,mp4,mp3,flac,ogg,wav,aiff",
    "--enable-decoder=opus,aac,mp3,flac,alac,vorbis,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,pcm_f64le,pcm_u8,pcm_s16be,pcm_s24be,pcm_s32be,pcm_f32be,pcm_s16le_planar,pcm_f32le_planar",
    "--enable-parser=opus,aac,mpegaudio,flac,vorbis"
)

$tarball = Join-Path $work "ffmpeg-$Version.tar.xz"
if (-not (Test-Path $tarball) -or (Get-FileHash $tarball -Algorithm SHA256).Hash.ToLowerInvariant() -ne $Sha256) {
    Write-Host "== downloading ffmpeg-$Version" -ForegroundColor Cyan
    Invoke-WebRequest -Uri $Url -OutFile "$tarball.download" -UseBasicParsing
    $got = (Get-FileHash "$tarball.download" -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($got -ne $Sha256) { Remove-Item -Force "$tarball.download"; throw "ffmpeg source: SHA-256 $got, expected $Sha256" }
    Move-Item -Force "$tarball.download" $tarball
}
if (-not (Test-Path $src)) {
    Write-Host "== extracting" -ForegroundColor Cyan
    tar -xf $tarball -C $work
}

$sh = (Get-Command sh -ErrorAction SilentlyContinue)?.Source
if (-not $sh) { throw "no sh on PATH: run from Git Bash (its sh is needed by FFmpeg's ./configure)" }
if (-not (Get-Command gcc -ErrorAction SilentlyContinue)) { throw "no gcc on PATH: put w64devkit's bin on PATH" }
if (-not (Get-Command nasm -ErrorAction SilentlyContinue)) { Write-Host "warning: no NASM: the decode will differ from the usual build by rounding (the SIMD paths are skipped)" -ForegroundColor Yellow }

Push-Location $src
try {
    Write-Host "== configure" -ForegroundColor Cyan
    & $sh ./configure @configure
    if ($LASTEXITCODE -ne 0) { throw "configure failed" }
    # FFmpeg's library rule makes symlinks (ln -s), which Windows refuses without a privilege: a copy does as well.
    (Get-Content ffbuild/config.mak) -replace '^LN_S=.*', 'LN_S=cp -f' | Set-Content ffbuild/config.mak
    Write-Host "== make" -ForegroundColor Cyan
    make -j8
    if ($LASTEXITCODE -ne 0) { throw "make failed" }
    Write-Host "== strip and copy" -ForegroundColor Cyan
    $libs = @("libavcodec/avcodec-63.dll", "libavformat/avformat-63.dll", "libavutil/avutil-61.dll", "libswresample/swresample-7.dll")
    foreach ($l in $libs) { strip --strip-unneeded $l }
    foreach ($l in $libs) { Copy-Item -Force $l (Join-Path $out (Split-Path -Leaf $l)) }
    Copy-Item -Force COPYING.LGPLv2.1 (Join-Path $out "LICENSE-FFmpeg-LGPL.txt")
}
finally { Pop-Location }

$size = (Get-ChildItem $out -Filter *.dll | Measure-Object Length -Sum).Sum / 1MB
Write-Host ("== tools\ffmpeg-slim: {0:N1} MB (build.ps1 uses it from now on)" -f $size) -ForegroundColor Green

# configure compiles tiny test programs in %TEMP%/ffconf.* (test.exe) and normally deletes them; an
# interrupted run, or an antivirus holding them, can leave them. The work tree is no use once the DLLs are out.
Get-ChildItem (Join-Path $env:TEMP "ffconf.*") -Directory -ErrorAction SilentlyContinue | Remove-Item -Recurse -Force -ErrorAction SilentlyContinue
if (Test-Path $work) { Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue }
Write-Host "== temp build files removed"
