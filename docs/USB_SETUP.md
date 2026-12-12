# BOND PAD — Phase 2 USB Setup Guide

Phase 2 establishes a local, authenticated wired TCP link over **Android USB Tethering** between the Android BOND PAD controller app and the Windows WPF Companion diagnostics app.

> **Scope Notice:** Phase 2 verifies real-time wired input transmission and live Windows diagnostics. Virtual Xbox driver emulation (ViGEmBus / XInput) is scheduled for Phase 3.

---

## 1. Prerequisites

- **Android Phone:** Android 8.1 (API 27) or newer (APK supports API 24+).
- **USB Cable:** A **data-capable** USB cable (charge-only cables will not expose USB tethering).
- **Windows PC:** Windows 10 or Windows 11 with [.NET 8 Desktop Runtime](https://dotnet.microsoft.com/download/dotnet/8.0) (or .NET 8 SDK to build from source). No administrator privileges are required for normal networking.

---

## 2. Building the Applications

### Android Debug APK
```bash
./gradlew :app:assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

### Windows Companion (.NET 8 WPF)
On Windows (PowerShell / Command Prompt inside `windows/`):
```powershell
dotnet test BondPad.sln
dotnet build BondPad.Desktop/BondPad.Desktop.csproj -c Release
```
To create a standalone publish folder with `BondPad.Companion.exe`:
```powershell
dotnet publish BondPad.Desktop/BondPad.Desktop.csproj -c Release -r win-x64 --self-contained false -o publish/win-x64
```
Launch `publish/win-x64/BondPad.Companion.exe`.

---

## 3. Step-by-Step USB Connection Procedure

1. **Connect USB Cable:** Plug your Android phone into your Windows PC using a data-capable USB cable.
2. **Enable USB Tethering on Android:**
   - Open **BOND PAD** on Android → tap the **Connection Status** pill at the top center → tap **USB Connection**.
   - Tap **Tethering Settings** (or manually open Android *Settings → Network & internet → Hotspot & tethering → USB tethering*) and toggle **USB tethering ON**.
   - *(Android requires the user to enable USB tethering manually; BOND PAD never claims to silently toggle it.)*
3. **Start Android USB Server:**
   - Return to BOND PAD's USB Connection screen and tap **Refresh** if your interface (`rndis0`, `usb0`, `ncm0`, etc.) was just brought up.
   - Verify the detected USB interface and port (default `39421`), then tap **Start USB Session**.
   - Note the temporary **6-digit pairing code** (valid for 2 minutes).
4. **Discover Phone on Windows:**
   - Open **BOND PAD — Windows Companion** on your PC.
   - Click **Find Phone**. Windows enumerates active RNDIS/USB tethering adapters, reads the phone's IPv4 gateway address, and verifies BOND PAD via a `HELLO`/`HELLO_ACK` handshake.
   - *(Fallback: If your OEM adapter uses an unusual name, type the Phone IPv4 shown on Android directly into the Phone IPv4 box.)*
5. **Complete Pairing:**
   - Enter the 6-digit pairing code shown on Android and click **Connect**.
6. **Test Live Input Transmission:**
   - Return to the main BOND PAD controller screen on Android.
   - Press face buttons (`A`, `B`, `X`, `Y`), bumpers (`LB`, `RB`), analog triggers (`LT`, `RT`), dual sticks, `L3`/`R3`, 8-way D-pad diagonals, `View`, `Menu`, and `Guide`.
   - Watch every input appear immediately in the Windows Live Input Diagnostics visualizer along with live packet rate (Hz), sequence counter, and round-trip ping (RTT).
