<#
.SYNOPSIS
    Builds, tests, and packages the BOND PAD v1.0 Windows Companion application (win-x64).
.DESCRIPTION
    Run on Windows 10/11 (64-bit) with the .NET 8 SDK installed.
    1. Executes the complete xUnit automated test suite (BondPad.Tests).
    2. Publishes BondPad.Desktop as a self-contained win-x64 release folder.
    3. Bundles the offline Browser Gamepad API Diagnostic tool and v1.0 docs.
    4. Produces releases/windows/bond-pad-v1.0-win-x64.zip.
#>
[CmdletBinding()]
param(
    [switch]$FrameworkDependent
)

$ErrorActionPreference = "Stop"

$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..\..")
$SolutionPath = Join-Path $RepoRoot "windows\BondPad.sln"
$DesktopProj = Join-Path $RepoRoot "windows\BondPad.Desktop\BondPad.Desktop.csproj"
$TestsProj = Join-Path $RepoRoot "windows\BondPad.Tests\BondPad.Tests.csproj"
$StageDir = Join-Path $PSScriptRoot "bond-pad-v1.0-win-x64"
$ZipPath = Join-Path $PSScriptRoot "bond-pad-v1.0-win-x64.zip"

Write-Host "=== BOND PAD v1.0 Windows Release Packager ===" -ForegroundColor Green
Write-Host "Repository root: $RepoRoot"

Write-Host "`n[1/4] Restoring and running xUnit automated test suite..." -ForegroundColor Cyan
dotnet test $TestsProj -c Release --verbosity normal

Write-Host "`n[2/4] Publishing BondPad.Desktop (Release, win-x64)..." -ForegroundColor Cyan
if (Test-Path $StageDir) {
    Remove-Item -Recurse -Force $StageDir
}
New-Item -ItemType Directory -Path $StageDir | Out-Null

$selfContainedFlag = if ($FrameworkDependent) { "false" } else { "true" }
dotnet publish $DesktopProj `
    -c Release `
    -r win-x64 `
    --self-contained $selfContainedFlag `
    -p:PublishSingleFile=false `
    -p:DebugType=None `
    -p:DebugSymbols=false `
    -o $StageDir

Write-Host "`n[3/4] Bundling offline Browser Gamepad API diagnostic & v1.0 docs..." -ForegroundColor Cyan
$DiagDest = Join-Path $StageDir "gamepad-diagnostics"
New-Item -ItemType Directory -Path $DiagDest -Force | Out-Null
Copy-Item (Join-Path $RepoRoot "windows\gamepad-diagnostics\index.html") -Destination $DiagDest -Force

$DocsDest = Join-Path $StageDir "docs"
New-Item -ItemType Directory -Path $DocsDest -Force | Out-Null
Copy-Item (Join-Path $RepoRoot "docs\*.md") -Destination $DocsDest -Force

Write-Host "`n[4/4] Creating portable ZIP package..." -ForegroundColor Cyan
if (Test-Path $ZipPath) {
    Remove-Item -Force $ZipPath
}
Compress-Archive -Path "$StageDir\*" -DestinationPath $ZipPath -CompressionLevel Optimal

Write-Host "`nSUCCESS: Package created at $ZipPath" -ForegroundColor Green
Write-Host "Note: Virtual Xbox 360 output requires user-installed ViGEmBus (see docs\DRIVER_INSTALLATION.md)." -ForegroundColor Yellow
