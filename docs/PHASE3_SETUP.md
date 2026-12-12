# BOND PAD — Phase 3 End-to-End Setup & Verification Guide

This guide walks through building the Windows companion, connecting your Android phone over USB tethering, activating the Virtual Xbox 360 Controller, and verifying it in Windows (`joy.cpl`, XInput) and Chrome/Edge (`navigator.getGamepads()`).

---

## 1. Build & Test the Windows Solution (.NET 8 on Windows)

Open **PowerShell** in the repository root on Windows 10/11:

```powershell
# Run all Protocol, Networking, Mapper, and Virtual Controller Engine tests
dotnet test windows\BondPad.sln

# Build the Windows WPF Companion (x64)
dotnet build windows\BondPad.Desktop\BondPad.Desktop.csproj -c Release -r win-x64

# Launch the companion
.\windows\BondPad.Desktop\bin\Release\net8.0-windows\win-x64\BondPad.Companion.exe
```

*(Ensure the matching `x64` `ViGEmClient.dll` is placed beside `BondPad.Companion.exe` as documented in `docs/DRIVER_INSTALLATION.md`.)*

---

## 2. End-to-End Connection Flow

1. **Android Setup (Phases 1 & 2):**
   - Connect Android to Windows using a data-capable USB cable.
   - Enable **USB Tethering** in Android Settings.
   - Open **BOND PAD** on Android -> tap **USB** -> tap **Start USB Session** and note the **6-digit pairing code**.
2. **Windows Companion Pairing:**
   - Launch **BOND PAD Companion** on Windows.
   - Click **Find Phone**, enter the 6-digit code, and click **Connect**.
   - Verify live packets are arriving in the right-hand Diagnostics panel.
3. **Activate Virtual Xbox 360 Controller (Phase 3):**
   - Click **DRIVER DETAILS**, verify ViGEmBus + `ViGEmClient.dll` are detected, and check the explicit legacy ViGEmBus approval box.
   - Return to the main window and click **CREATE VIRTUAL CONTROLLER**.
   - Confirm the top header badge turns green: `VIRTUAL CONTROLLER: CONNECTED (XINPUT SLOT 1)`.
4. **Verify 3-Stage Pipeline (Android USB vs Virtual Submitted vs OS XInput):**
   - Click **TEST CONTROLLER** in BOND PAD Companion.
   - Confirm all three columns match live when moving sticks, pulling LT/RT smoothly (`0..255`), and pressing A/B/X/Y, LB/RB, L3/R3, View, Menu, and all 8 D-pad directions.
   - Adjust Windows-side Left/Right radial dead zones or axis inversion overrides if desired.

---

## 3. Verifying in Chrome / Edge (`navigator.getGamepads()`) & Xbox Cloud Gaming

Browsers require a user button press on the controller before exposing it to `navigator.getGamepads()`.

1. Open the included diagnostic page in **Google Chrome** or **Microsoft Edge**:
   - Either click **Open Browser Gamepad Diagnostic Page** inside **TEST CONTROLLER**, **or**
   - Serve it locally on loopback HTTP (recommended for strict browser security contexts):
     ```powershell
     python -m http.server 8765 --bind 127.0.0.1 --directory windows\gamepad-diagnostics
     ```
     Then open **http://127.0.0.1:8765/** in Chrome or Edge.
2. Press **A** on the BOND PAD Android screen.
3. Verify on the diagnostic page:
   - **Connected:** `true`
   - **Standard Mapping:** `standard` (green `MAPPING: STANDARD (XBOX COMPATIBLE)` badge)
   - **Buttons `[0..15]`:** A, B, X, Y, LB, RB, LT, RT, View, Menu, L3, R3, D-Up, D-Down, D-Left, D-Right all respond accurately.
   - **Analog Triggers `[6]` & `[7]`:** Smooth continuous values from `0.000` through `0.25`, `0.50`, `0.75`, to `1.000`.
   - **Analog Sticks (`axes[0..3]`):** Smooth 360-degree movement from `-1.000` to `+1.000` with clean return to `0.000`.
   - **Simultaneous Inputs:** Hold Left Stick + Right Trigger + A together and verify all stay active simultaneously.
4. **Xbox Cloud Gaming (`xbox.com/play`):**
   - With the virtual Xbox 360 controller connected and verified as `mapping: "standard"` in Chrome/Edge, open `https://www.xbox.com/play` — Xbox Cloud Gaming reads the standard browser Gamepad API directly without any keyboard/mouse hacks.

---

## 4. Safety & Disconnection Verification

- **Emergency Neutral:** Click **RELEASE ALL CONTROLS** at any time to immediately neutralize all buttons, triggers, and sticks.
- **Cable Unplug / Session Stop:** Unplug the USB cable or tap **Stop USB Session** on Android while holding a button and stick; verify the virtual controller immediately snaps to neutral (`0x0000`, triggers `0`, sticks `0, 0`) in `joy.cpl` and the browser diagnostic page.
- **Clean Reconnect:** Reconnect Android via USB; verify BOND PAD reuses the single existing virtual controller rather than spawning duplicate Xbox controllers.
