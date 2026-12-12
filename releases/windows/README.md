# BOND PAD v1.0 — Windows Companion Release Package Guide

## Important Build Environment Note
This repository was built and verified inside a Linux Android build container where Windows 10/11, the `.NET 8` SDK, WPF desktop toolchains, and Windows Bluetooth/ViGEmBus drivers are not available. Consequently, **no pre-compiled `.exe` binary is shipped from this Linux container**, and Windows compilation, `dotnet test`, and physical hardware verification must be run on a Windows 10/11 (x64) PC.

## Building & Packaging on Windows 10/11
### Prerequisites
- Windows 10 (version 1903+) or Windows 11 (64-bit)
- [.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0)

### One-Command Test & Release Package
Open PowerShell in this repository root and run:
```powershell
.\releases\windows\build-windows-release.ps1
```
This script:
1. Executes the complete xUnit automated test suite (`windows\BondPad.Tests`).
2. Publishes `BondPad.Desktop` as a portable `win-x64` release folder (`releases\windows\bond-pad-v1.0-win-x64\`).
3. Bundles `gamepad-diagnostics\index.html` and `docs\*.md`.
4. Packages `releases\windows\bond-pad-v1.0-win-x64.zip`.

## Running the Companion
1. Extract `bond-pad-v1.0-win-x64.zip` to a folder of your choice (no admin installer required).
2. Run `BondPad.Desktop.exe`.
3. Persistent user preferences (stick calibration, preferred transport, port, auto-failover opt-in) are stored locally in:
   `%LocalAppData%\BondPad\settings.json`
4. Optional virtual Xbox 360 controller driver: install the official signed **ViGEmBus** release manually if you want Windows games and browsers to detect BOND PAD as an Xbox 360 controller (see `docs/DRIVER_INSTALLATION.md`).

## Clean Uninstallation
1. Disconnect the virtual controller and close `BondPad.Desktop.exe`.
2. Delete the extracted `bond-pad-v1.0-win-x64` folder.
3. Optionally delete `%LocalAppData%\BondPad` to remove saved calibration/preferences.
4. If you installed ViGEmBus separately and no longer need it, uninstall it from Windows **Settings → Apps**.
