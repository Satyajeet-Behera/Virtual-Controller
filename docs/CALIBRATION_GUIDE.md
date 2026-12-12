# BOND PAD v1.0 — Analog Stick Calibration & Precision Guide

BOND PAD v1.0 provides independent calibration and response tuning for the **Left Stick** and **Right Stick** inside the Windows Companion **Calibration** section, while keeping Android touchscreen processing clean and predictable.

---

## 1. Where Calibration Lives
Open **BOND PAD Windows Companion → Calibration**. All changes apply in real time to both USB and Bluetooth inputs without restarting the virtual controller, and are automatically saved to `%LocalAppData%\BondPad\settings.json`.

---

## 2. Independent Calibration Controls (Left & Right Sticks)

| Setting | Range | Default | Purpose |
| :--- | :--- | :--- | :--- |
| **Center Calibration** | `-0.35` to `+0.35` per axis | `0.000, 0.000` | Captures any slight resting offset when the stick is released and rescales remaining travel so full deflection still reaches `±1.0`. |
| **Radial Dead Zone** | `0%` to `45%` | `0%` (Android already applies touch dead zone) | Ignores small unintended micro-drifts near center using a circular (radial) boundary rather than harsh square axis clipping. Smoothly rescales `[deadZone..1.0] → [0.0..1.0]` so there is **no sudden jump** when crossing the boundary. |
| **Sensitivity Curve** | `0.50x` to `2.00x` | `1.00x` (Linear) | Shapes mid-range response along the stick's radial magnitude while preserving exact diagonal angles and full `100%` outer reach:<br>• `< 1.00x`: gentler micro-aim near center (useful for FPS right stick)<br>• `1.00x`: strict linear 1:1 response<br>• `> 1.00x`: snappier mid-range ramp |
| **Invert X / Invert Y** | On / Off | Off | Independently flips horizontal or vertical output per stick. |
| **Optional Input Smoothing** | Off / On (`α = 0.15..1.00`) | **OFF** | Exponential low-pass filter for noisy touchscreens. **Strictly OFF by default** so zero artificial lag is added. Automatically resets on disconnect or **RELEASE ALL CONTROLS**. |

---

## 3. Recommended Calibration Procedure

1. Connect Android via USB or Bluetooth and open **Calibration** in the Windows Companion.
2. Keep both thumbs off the sticks and click **Calibrate Left Center** and **Calibrate Right Center** (only needed if the live preview dot is not centered).
3. Move each stick slowly in a full 360° circle and across all four diagonals:
   - Verify the outer ring reaches smooth circular bounds (no flattened corners or premature clamping).
   - Verify diagonals move smoothly without snapping to horizontal/vertical axes.
4. For shooters / camera control on a touchscreen, try:
   - **Left Stick:** Dead Zone `0%–5%`, Sensitivity `1.00x`, Smoothing `OFF`
   - **Right Stick:** Dead Zone `0%–5%`, Sensitivity `0.75x–0.90x`, Smoothing `OFF` (or enable mild smoothing only if your phone's digitizer introduces jitter)
5. To return to exact 1:1 defaults at any time, click **Reset Defaults**.

---

## 4. Analog Triggers (LT & RT) & Quick Buttons
- **LT & RT** always transmit continuous 8-bit analog values (`0..255`), mapped directly to XInput `0..255` and W3C Gamepad API `0.000..1.000` without binary on/off conversion.
- **Digital Buttons (A, B, X, Y, LB, RB, D-Pad, L3, R3, View, Menu)** bypass analog pacing and smoothing completely: both Android (`RealTimeInputQueue`) and Windows (`RealTimeInputBuffer`) preserve rapid press-and-release transitions in a bounded 16-slot FIFO ring buffer so quick taps are never dropped.
