# BOND PAD v1.0 — Physical Hardware Testing Checklist

Use this checklist on a real Android 8.1+ smartphone and Windows 10/11 PC to validate physical USB, Bluetooth, Virtual Xbox 360 output, browser compatibility, gameplay feel, and long-duration stability.

---

## 1. Wired USB Mode Verification
- [ ] Connect phone via USB data cable and enable Android **USB Tethering**.
- [ ] Start USB session on Android; confirm USB tethering interface (`rndis0` / `usb0`) is selected (never Wi-Fi) and a 6-digit pairing code appears.
- [ ] Enter the 6-digit code in Windows Companion **Connection → USB**; verify **Connected**.
- [ ] Verify wrong pairing code is rejected cleanly.
- [ ] Unplug USB cable while holding `A` + `RT` + Left Stick: confirm Windows immediately resets all inputs to neutral with zero stuck buttons or drift.
- [ ] Replug USB cable, reconnect, and verify smooth recovery without restarting Windows Companion.

---

## 2. Wireless Bluetooth Classic Verification
- [ ] Pair Android phone and Windows PC once via Windows & Android OS Bluetooth Settings.
- [ ] Click **Start Bluetooth Listener** in Windows Companion; confirm temporary 6-digit Bluetooth session code appears.
- [ ] In Android **Bluetooth Connection**, select paired PC and enter the 6-digit code; confirm authenticated connection.
- [ ] Verify wrong session code is rejected cleanly.
- [ ] Switch active transport between **USB** and **Bluetooth** in Windows Companion: confirm only **one** virtual controller exists, inputs neutralize during switch, and USB + Bluetooth never conflict simultaneously.
- [ ] Toggle phone Bluetooth OFF while holding `LT` + `X`: confirm Windows immediately resets virtual controller to neutral.

---

## 3. Windows Virtual Controller & Browser Gamepad API Verification
- [ ] Open Windows **Virtual Controller** tab, acknowledge ViGEmBus legacy notice (after manual driver install), and click **Create Virtual Controller**.
- [ ] Open `joy.cpl` (*Set up USB game controllers*): verify **Controller (XBOX 360 For Windows)** appears and responds to all buttons, triggers, D-pad, and dual sticks.
- [ ] Click **Open Browser Gamepad Test** (`windows/gamepad-diagnostics/index.html`) in Chrome and/or Edge, press `A`, and confirm all **12 Phase 5 Checklist items** turn **VERIFIED**:
  - [ ] Gamepad Connected
  - [ ] Standard W3C Mapping (`mapping === "standard"`)
  - [ ] Face Buttons (A / B / X / Y)
  - [ ] Bumpers (LB & RB)
  - [ ] Analog LT Continuous (`0.05..0.95` and `>= 0.90`)
  - [ ] Analog RT Continuous (`0.05..0.95` and `>= 0.90`)
  - [ ] D-Pad 4-Way Cardinal (Up, Down, Left, Right)
  - [ ] D-Pad Diagonal Combo
  - [ ] Left Stick Full Range + Diagonal
  - [ ] Right Stick Full Range + Diagonal
  - [ ] View & Menu Buttons
  - [ ] Simultaneous Multi-Input + Clean Release
- [ ] Click **RELEASE ALL CONTROLS** in Windows Companion and Android Connection Dialog: verify all axes/triggers/buttons return instantly to zero.

---

## 4. Stick Calibration & Gameplay Verification
- [ ] Open **Calibration** tab: verify **Calibrate Center**, **Radial Dead Zone**, **Sensitivity Curve**, **Invert X/Y**, and **Optional Smoothing (OFF by default)** respond immediately and persist after restarting `BondPad.Desktop.exe`.
- [ ] Rapid-tap `A`, `B`, `X`, `Y` quickly: confirm every tap registers without dropped presses or missed releases.
- [ ] Test simultaneous gameplay combos (e.g., Left Stick move + Right Stick aim + LT aim + RT fire + Jump `A`).
- [ ] Test in at least one native PC game (XInput) and one browser-based cloud gaming session (Chrome/Edge).

---

## 5. Long-Duration Stability & Performance Runs (Separate USB & Bluetooth)
Run at least 30 minutes continuously on each transport and export logs via **Performance → Export JSON / CSV**:

| Check | Wired USB (30 min) | Wireless Bluetooth (30 min) |
| :--- | :---: | :---: |
| Zero app crashes or freezes (Android & Windows) | [ ] | [ ] |
| Zero stuck buttons, triggers, or stick drift | [ ] | [ ] |
| Stable RAM usage (Android 3 GB phone & Windows) | [ ] | [ ] |
| Recorded RTT Min / Avg / P95 / P99 / Max (ms) | _[Export]_ | _[Export]_ |
| Recorded Sequence Gaps / Reconnects | _[Export]_ | _[Export]_ |
| Phone battery & thermals acceptable | [ ] | [ ] |
