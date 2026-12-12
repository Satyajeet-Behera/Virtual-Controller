# BOND PAD — Phase 2 & Phase 3 Troubleshooting Guide

## 1. "No USB tethering interface detected" on Android
- **Check USB cable:** Many thin charging cables omit USB data lines. Try a known data-capable cable and plug directly into a PC motherboard USB port.
- **Enable USB tethering in Android Settings:** Android disables USB tethering every time the cable is unplugged. Tap **Tethering Settings** in BOND PAD and re-enable **USB tethering**, then return and tap **Refresh**.
- **Non-standard OEM interface name:** Some OEMs name the USB tether interface unusually. Use the interface dropdown if listed, or confirm the explicit **Bind All IPv4 (Paired)** fallback (6-digit pairing authentication remains enforced).

## 2. Windows "Find Phone" Does Not Detect the Adapter
- Open **Device Manager → Network adapters** on Windows and verify an adapter such as *Remote NDIS based Internet Sharing Device*, *USB Ethernet/RNDIS Gadget*, or *Android USB Ethernet* is present without a warning icon.
- Wait 3–5 seconds after enabling USB tethering on Android for Windows DHCP to assign an IPv4 address and default gateway.
- **Manual IPv4 fallback:** Read the exact **Phone IPv4** shown on Android's USB Connection screen, type it into the **Phone IPv4 Address** box on Windows, enter the 6-digit pairing code, and click **Connect**.

## 3. Connection Times Out or Is Refused
- Confirm **Start USB Session** is active on Android and both apps use the exact same port (default `39421`).
- **Windows Defender Firewall:** Because Windows initiates an outbound TCP connection to the phone gateway, standard Windows Firewall usually permits it automatically without administrator rights. If third-party security software blocks local private networks, allow outbound TCP on port `39421` for `BondPad.Companion.exe`.
- **Single-session limit:** Android only allows one paired PC at a time. If Windows reports *"Server busy"*, tap **Stop USB Session** and **Start USB Session** on Android.

## 4. Pairing Code Rejected or Expired
- Pairing codes expire automatically after **2 minutes** and lock after **5 incorrect attempts**.
- Tap **Rotate Code** on Android to generate a fresh 6-digit code and retry on Windows.

## 5. USB Cable Unplugged Mid-Session
- Both Android and Windows automatically detect socket closure, heartbeat timeout (`4 seconds`), and network adapter disappearance.
- Windows immediately resets both the live diagnostic indicators **and** the active Virtual Xbox 360 Controller to **neutral** so no stuck button, trigger, or stick position remains.
- To resume: reconnect the USB cable, re-enable USB tethering on Android, start the session, and click **Reconnect** (with the new pairing code) on Windows — BOND PAD reuses the single existing virtual controller without creating duplicates.

## 6. Understanding Measured RTT
- The displayed **Measured RTT (ms)** is computed strictly on Windows using `Stopwatch` ticks around `PING` → `PONG` frames.
- It measures round-trip TCP network latency over the USB link and is **not** a claim of exact one-way touchscreen-to-game input latency.

---

## 7. Phase 3 — "ViGEmClient.dll not found" or Architecture Mismatch
- `BondPad.Companion.exe` requires the **matching CPU architecture** build of `ViGEmClient.dll` (`x64` for 64-bit Windows, `arm64` for Windows on ARM).
- Place `ViGEmClient.dll` beside `BondPad.Companion.exe` (or in `native\win-x64\ViGEmClient.dll`), then open **DRIVER DETAILS → Recheck Compatibility**.

## 8. Phase 3 — "VIGEM_ERROR_BUS_NOT_FOUND" or "Needs Windows Restart"
- Confirm you installed the official signed **ViGEmBus** kernel driver (`https://github.com/nefarius/ViGEmBus/releases`) with Windows administrator approval.
- Open **Device Manager → System devices** and verify **Nefarius Virtual Gamepad Emulation Bus** is listed and enabled.
- If Windows has a pending driver restart, reboot Windows and click **Recheck Compatibility**.

## 9. Phase 3 — "Explicit User Consent Required"
- Because ViGEmBus is an archived/discontinued legacy driver, BOND PAD blocks virtual controller creation until you open **DRIVER DETAILS** and explicitly check the approval box acknowledging its legacy status.

## 10. Phase 3 — Chrome / Edge Does Not Detect the Controller
- Ensure the top header badge in BOND PAD Companion says `VIRTUAL CONTROLLER: CONNECTED` (not `Disconnected` or `Unavailable`).
- Open **TEST CONTROLLER** in BOND PAD Companion and confirm the third column (**WINDOWS OS XINPUT READBACK**) moves live when you touch your phone.
- In Chrome or Edge, **press a button (e.g., A) on BOND PAD while the browser tab has focus** — browsers intentionally hide `navigator.getGamepads()` until a user gesture occurs.
- If opening `index.html` via `file://` is restricted by browser policy, serve it over loopback HTTP (`python -m http.server 8765 --bind 127.0.0.1 --directory windows\gamepad-diagnostics`) and open `http://127.0.0.1:8765/`.

## 11. Phase 3 — Xbox Guide Button Not Shown in `joy.cpl` or Browser
- Windows reserves the Xbox Guide button for **Xbox Game Bar**, and standard `XInputGetState` / W3C Gamepad API implementations frequently suppress button `[16]`.
- BOND PAD tracks Guide separately in diagnostics and offers an optional **Forward Guide to XUSB 0x0400** toggle inside **TEST CONTROLLER**, but OS/browser exposure depends on Windows Game Bar settings.

---

## 12. Phase 4 — Windows Shows "No Bluetooth Adapter" or "Bluetooth is OFF"
- Open **Windows Settings → Bluetooth & devices** and confirm Bluetooth is toggled **ON**.
- Check **Device Manager → Bluetooth** to verify a working Bluetooth Classic (BR/EDR) radio driver is present (BLE-only dongles without Bluetooth Classic SPP support cannot host RFCOMM).
- Click **CONNECT STATUS** in BOND PAD Companion to re-inspect the adapter state.

## 13. Phase 4 — Android Cannot Connect Over RFCOMM ("Service Discovery Failed" / "Connection Refused")
- Ensure **START BLUETOOTH SERVICE** is active in BOND PAD Companion on Windows and **Advertising (SPP)** shows `Active (00001101-0000-1000-8000-00805F9B34FB)`.
- Confirm the Android phone is **paired in Windows Bluetooth Settings** (Level 1 security). BOND PAD intentionally refuses unencrypted/insecure RFCOMM fallback.
- If another app or virtual COM port on Windows holds the SPP service exclusively, close that application and restart the BOND PAD Bluetooth service.

## 14. Phase 4 — Bluetooth Session Code Rejected or Locked Out
- The 6-digit Bluetooth session code displayed on Windows rotates every **2 minutes** and locks after **5 failed attempts**.
- Click **ROTATE CODE** in BOND PAD Companion, enter the new 6-digit code on Android, and tap **Connect Bluetooth** again.

## 15. Phase 4 — Android Discovery Doesn't List the PC (Android 8.1–11 vs Android 12+)
- **Android 12+ (API 31+):** Grant Nearby Devices (`BLUETOOTH_CONNECT` and `BLUETOOTH_SCAN`). Location permission is not required (`neverForLocation`).
- **Android 8.1–11 (API 27–30):** Android requires Location permission and system Location enabled to perform classic Bluetooth discovery. Alternatively, pair the PC in Android System Settings first and select it directly from **Paired PCs** without running discovery.

## 16. Phase 4 — Bluetooth Connected But Virtual Xbox Controller Not Moving
- Check the top **INPUT SOURCE** badge in BOND PAD Companion. If it says `INPUT SOURCE: USB`, click **SWITCH TRANSPORT (USB ↔ BLUETOOTH)** so Bluetooth becomes the single active input source.
- Confirm the **VIRTUAL CONTROLLER** badge says `CONNECTED` (click **CREATE VIRTUAL CONTROLLER** if disconnected).

## 17. Phase 4 — Wireless Dropout or High Jitter
- Move the phone closer to the PC Bluetooth antenna and away from USB 3.0 hubs (which can cause 2.4 GHz interference).
- If Bluetooth drops, BOND PAD immediately submits a **neutral failsafe state** to the virtual controller so no buttons or sticks stay stuck. Enable **Auto-Reconnect** on Android (retries up to 3 times) or click **Reconnect** when back in range.


