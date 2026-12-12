# BOND PAD — Phase 4 Bluetooth Classic Setup & Build Guide

This guide explains how to pair an Android phone (Android 8.1 / API 27 or newer) with a Windows 10/11 PC using **Bluetooth Classic RFCOMM**, drive the shared **Virtual Xbox 360 Controller**, and switch safely between USB and Bluetooth.

---

## 1. Prerequisites

- **Android Phone:** Android 8.1 (API 27) or newer with Bluetooth Classic hardware, running the BOND PAD Android app.
- **Windows PC:** Windows 10 (19041 / 2004+) or Windows 11 with a Bluetooth Classic adapter enabled.
- **Windows Virtual Controller Driver (Phase 3):** Official signed ViGEmBus installed and approved in **DRIVER DETAILS** (only needed to expose the Virtual Xbox Controller to games/browsers; Bluetooth diagnostics work even before creating the virtual controller).

---

## 2. Step-by-Step Bluetooth Pairing & Connection

### Step 1 — OS-Level Bluetooth Pairing (Level 1 Security)
1. On Windows, open **Settings → Bluetooth & devices** and ensure **Bluetooth is ON**.
2. Pair your Android phone with your Windows PC through the standard Windows / Android Bluetooth pairing dialog (confirm the 6-digit OS PIN on both devices).
   - *BOND PAD never bypasses OS pairing or uses insecure unencrypted RFCOMM sockets.*

### Step 2 — Start the Windows RFCOMM Service
1. Launch **BOND PAD Companion** (`BondPad.Companion.exe`) on Windows.
2. In the **BLUETOOTH CLASSIC (RFCOMM SPP)** card on the left pane, click **START BLUETOOTH SERVICE**.
3. Verify the status shows:
   - **RFCOMM Service:** `Running (Secure RFCOMM)`
   - **Advertising (SPP):** `Active (00001101-0000-1000-8000-00805F9B34FB)`
4. Note the rotating **6-Digit Bluetooth Session Code** shown in green (valid for 2 minutes; click **ROTATE CODE** anytime for a fresh code).

### Step 3 — Connect from Android
1. Open **BOND PAD** on your Android phone and tap the **Connect / Transport** pill at the top center, then tap **Bluetooth Classic**.
2. Grant the requested Bluetooth permissions:
   - **Android 12+ (API 31+):** `BLUETOOTH_CONNECT` (and `BLUETOOTH_SCAN` only if you tap *Discover Devices*; flagged `neverForLocation`).
   - **Android 8.1–11 (API 27–30):** Legacy Bluetooth permissions (location permission is requested only if you tap *Discover Devices*).
3. Select your paired Windows PC from the **Paired PCs** list (or tap **Discover Devices** to scan).
4. Enter the **6-digit Bluetooth Session Code** currently shown in BOND PAD Companion on Windows.
5. Tap **Connect Bluetooth**.
   - BOND PAD opens an encrypted, authenticated RFCOMM socket (`createRfcommSocketToServiceRecord`) and completes the `BPv1` Level 2 HMAC-SHA256 challenge-response handshake.
   - Return to the virtual Xbox controller screen and play wirelessly!

### Step 4 — Create or Reuse the Single Virtual Xbox Controller
1. In **BOND PAD Companion** on Windows, verify the top header badge shows `INPUT SOURCE: BLUETOOTH (CONNECTED)`.
2. Click **CREATE VIRTUAL CONTROLLER** (if not already attached).
3. Verify live inputs in the Right-Pane Diagnostics, in **TEST CONTROLLER** (Windows OS XInput Readback), or in Chrome/Edge via `windows\gamepad-diagnostics\index.html`.

---

## 3. Switching Safely Between USB and Bluetooth

- BOND PAD maintains **strictly ONE active input transport** and **strictly ONE Virtual Xbox Controller** at a time.
- To switch transports on Windows, click **SWITCH TRANSPORT (USB ↔ BLUETOOTH)**.
- During every switch:
  1. The outgoing transport stops forwarding packets.
  2. BOND PAD immediately submits a **neutral state** to the virtual controller (zeroing sticks/triggers and releasing all buttons).
  3. The target transport assumes control of the **existing** virtual Xbox controller — no duplicate controller is ever created.
- **Auto-Failover** is **disabled by default** so transports never switch silently behind your back. You may optionally enable it via the checkbox in the Active Transport card.

---

## 4. Building Android APK & Windows Companion

### Android Debug APK
```bash
./gradlew :app:assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

### Windows Companion (run on Windows 10/11 with .NET 8 SDK)
```powershell
dotnet test windows\BondPad.sln
dotnet publish windows\BondPad.Desktop\BondPad.Desktop.csproj -c Release -r win-x64 --self-contained false
```
Ensure the matching `ViGEmClient.dll` (`x64`) is placed beside `BondPad.Companion.exe` (or in `native\win-x64\`) if using the optional legacy ViGEmBus backend.
