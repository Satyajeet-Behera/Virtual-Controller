# BOND PAD v1.0 — Security & Safety Audit Summary

This document summarizes the security and safety safeguards verified across the Android app, Windows Companion, communication protocol, and offline browser diagnostic tool in **BOND PAD v1.0**.

---

## 1. Local-Only Communication (No Cloud Relay or Telemetry)
- All controller traffic travels strictly over the direct local **USB Tethering** interface (`rndis0` / `usb0`) or direct OS-paired **Bluetooth Classic RFCOMM** link between your phone and your Windows PC.
- No internet servers, third-party analytics, crash uploaders, or remote relay endpoints exist anywhere in the codebase.

## 2. Session Authentication & Encryption
- **USB Mode:** Uses a temporary, cryptographically generated 6-digit pairing code (`SecureRandom`) with a 2-minute expiration window and a strict invalid-attempt limit. Only one authenticated PC session is allowed at a time; concurrent connections are rejected as busy.
- **Bluetooth Classic Mode:** Requires OS-level encrypted RFCOMM Bluetooth pairing (`createRfcommSocketToServiceRecord` — never insecure RFCOMM) **plus** a Level 2 HMAC-SHA256 challenge-response handshake (`0x0A..0x0C`) verified in constant time (`MessageDigest.isEqual` / `CryptographicOperations.FixedTimeEquals`). Session codes are never sent in plaintext over Bluetooth and are never saved to disk.

## 3. Input & Packet Integrity Validation
- Every `BPv1` frame is validated for magic bytes (`BP`), protocol version (`1`), exact message-type payload length (max 256 bytes), and IEEE 802.3 CRC32 checksum before processing.
- Windows `ControllerStateMapper` rejects unknown button bitmasks and physically contradictory opposing D-pad combinations (`Up + Down` or `Left + Right`).
- All unsafe or out-of-range calibration inputs are clamped cleanly to safe numeric bounds.

## 4. Safe Hardware & Failsafe Controls
- **No Silent Kernel Drivers:** BOND PAD never auto-downloads installers, never silently installs drivers, and never disables Windows Driver Signature Enforcement. Legacy ViGEmBus usage requires manual user installation and explicit consent.
- **Zero Stuck Inputs on Disconnect:** Abrupt USB cable unplug, Bluetooth radio drop, transport switch, session timeout, or clicking **RELEASE ALL CONTROLS** atomically purges pending buffers, resets optional smoothing filters, and submits an immediate neutral controller state.
- **No Sensitive Logging or Hardcoded Secrets:** Codebase scan across `app/src/main` and `windows/` confirmed zero hardcoded credentials, zero pairing-code logging, zero `Log.*` / `Console.Write` secret leaks, and zero `innerHTML` injection in `windows/gamepad-diagnostics/index.html` (DOM constructed exclusively with `createElement` and `textContent`).
