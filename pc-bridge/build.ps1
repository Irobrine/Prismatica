<#
.SYNOPSIS
  Publishes Prismatica Bridge as one self-contained win-x64 exe into pc-bridge\out\.
.EXAMPLE
  .\build.ps1
  .\build.ps1 -SkipTests
#>
param(
    [switch]$SkipTests,
    [string]$Configuration = "Release"
)

$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$out = Join-Path $root "out"

if (-not $SkipTests) {
    Write-Host "== dotnet test" -ForegroundColor Cyan
    dotnet test (Join-Path $root "PrismaticaBridge.sln") -c $Configuration
    if ($LASTEXITCODE -ne 0) { throw "tests failed" }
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

$exe = Join-Path $out "PrismaticaBridge.exe"
$size = (Get-Item $exe).Length / 1MB
Write-Host ("== {0} ({1:N1} MB)" -f $exe, $size) -ForegroundColor Green
