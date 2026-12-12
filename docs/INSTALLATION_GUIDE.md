# BOND PAD v1.0 — Installation Guide

This guide walks through installing **BOND PAD** on Android 8.1+ smartphones and Windows 10/11 PCs, setting up the optional virtual Xbox 360 driver, and performing a clean uninstall.

---

## 1. System Requirements

### Android Smartphone
- **OS:** Android 8.1 (API 27) or newer
- **RAM:** 3 GB RAM or more
- **Orientation:** Landscape touchscreen display with multitouch support
- **Connectivity:**
  - **USB Mode (Recommended for lowest latency):** USB data cable + Android USB Tethering
  - **Bluetooth Mode:** Bluetooth Classic (RFCOMM/SPP) radio

### Windows PC
- **OS:** Windows 10 (1903+) or Windows 11 (64-bit)
- **Runtime/SDK (for building from source):** `.NET 8 SDK`
- **Virtual Gamepad Driver:** Official signed **ViGEmBus** driver (installed manually by the user; BOND PAD never downloads or silently installs kernel drivers)
- **Bluetooth Mode:** Built-in or USB Bluetooth Classic adapter paired via Windows Settings

---

## 2. Installing the Android App

1. Build or obtain the Android APK:
   - Debug APK (compiled & verified): `app/build/outputs/apk/debug/app-debug.apk`
   - Signed Release APK: run `./gradlew :app:assembleRelease` (`app/build/outputs/apk/release/app-release.apk`)
2. Transfer the APK to your Android phone and install it (or run `adb install -r app-debug.apk`).
3. Launch **BOND PAD** in landscape mode.
4. Optional permissions:
   - **USB Mode:** No extra runtime permissions required (optional notification permission on Android 13+ lets the foreground USB session badge appear in the status bar).
   - **Bluetooth Mode:** On Android 12+, grant **Nearby devices (`BLUETOOTH_CONNECT`)** when opening Bluetooth settings.

---

## 3. Installing the Windows Companion

1. On your Windows 10/11 PC with the `.NET 8 SDK` installed, open PowerShell in the repository root and run:
   ```powershell
   .\releases\windows\build-windows-release.ps1
   ```
2. Extract `releases\windows\bond-pad-v1.0-win-x64.zip` to a local folder (for example, `C:\Tools\BondPad\`).
3. Run `BondPad.Desktop.exe`.
4. To enable Windows games and browsers (such as Xbox Cloud Gaming) to recognize BOND PAD as an Xbox 360 controller:
   - Follow `docs/DRIVER_INSTALLATION.md` to manually install the official signed **ViGEmBus** driver.
   - In the **Virtual Controller** section of BOND PAD Windows Companion, acknowledge the legacy driver notice and click **Create Virtual Controller**.
   - Confirm the controller appears in `joy.cpl` (*Set up USB game controllers*) and via **Open Browser Gamepad Test**.

---

## 4. Connecting Your Phone

- **Wired USB (Lowest Latency):** Follow `docs/USB_SETUP.md`. Enable Android **USB Tethering**, start the USB session on Android to generate a temporary 6-digit pairing code, then connect in the Windows Companion **Connection** tab.
- **Wireless Bluetooth Classic:** Follow `docs/BLUETOOTH_SETUP.md`. Pair your phone and PC once in OS Bluetooth Settings, click **Start Bluetooth Listener** in Windows Companion, select your paired PC on Android, and enter the temporary 6-digit Bluetooth session code.

---

## 5. Preserved Settings & Clean Uninstallation

### Where Settings Are Stored
- **Android:** App-private `SharedPreferences` (dead zone, haptic feedback, button layout preferences). Never stores pairing codes.
- **Windows:** `%LocalAppData%\BondPad\settings.json` (independent Left/Right stick calibration, dead zones, sensitivity curves, axis inversions, preferred transport, port, and opt-in auto-failover). Never stores pairing codes.

### Clean Uninstall
- **Android:** Open **Settings → Apps → BOND PAD → Uninstall**.
- **Windows:** Click **Disconnect Virtual Controller**, close `BondPad.Desktop.exe`, delete the extracted folder, and optionally delete `%LocalAppData%\BondPad`. If you no longer need ViGEmBus, uninstall it from Windows **Settings → Apps**.
