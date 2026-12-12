# BOND PAD — Windows Virtual Gamepad Driver Assessment (Phase 3)

This document evaluates the current Windows virtual gamepad driver options for making Windows recognize **BOND PAD** as a genuine OS-level Xbox-compatible controller visible to Device Manager, `joy.cpl`, XInput, and browser Gamepad APIs (`navigator.getGamepads()`).

---

## 1. Evaluated Options

| Option | Status | Signing / Security | XInput & Browser Gamepad API (`mapping: "standard"`) | Phase 3 Decision |
|---|---|---|---|---|
| **ViGEmBus** (`https://github.com/nefarius/ViGEmBus`) | **Archived / Discontinued** (last official signed release v1.22.0, Nov 2023) | Official release binaries carry valid Authenticode/WHQL attestation signatures; installs via standard Windows UAC admin installer without disabling Driver Signature Enforcement. | **Yes — Native XUSB/XInput Xbox 360 emulation.** Exposed as *Xbox 360 Controller for Windows* in Device Manager, `joy.cpl`, `XInputGetState`, and Chrome/Edge `navigator.getGamepads()` (`mapping: "standard"`). | **Selected as Legacy Optional Backend** behind `IVirtualGamepadBackend` with explicit user consent and manual admin installation. |
| **Microsoft Virtual HID Framework (VHF)** | Active official Microsoft Windows driver framework | Requires authoring a custom KMDF HID source driver + EV code-signing certificate + Microsoft Hardware Dev Center WHQL attestation signing. | Emulates HID gamepads natively; exposing standard XInput requires an Xbox-compatible HID/XUSB device implementation. | **Included as Future Backend Placeholder (`VhfFutureBackend`)** so BOND PAD can adopt a first-party signed KMDF driver in a later phase without refactoring Phases 1–3. |
| **Nefarius VirtualPad / Commercial Successor** | Active commercial enterprise successor to ViGEm | Commercial/paid licensing; not open-source redistributable. | Full virtual controller support under commercial license. | Not bundled in open Phase 3; compatible with `IVirtualGamepadBackend` if licensed later. |
| **vJoy** | Legacy DirectInput virtual joystick driver | Does **not** natively expose XInput without extra third-party wrappers (e.g., x360ce). | DirectInput only; inconsistent `"standard"` mapping for Xbox Cloud Gaming in Chrome/Edge. | **Rejected** for Xbox-compatible virtual controller emulation. |
| **Keyboard / Mouse Emulation** (`SendInput`) | Built-in Win32 API | No driver needed. | **No** — does not register a Windows gamepad or expose `navigator.getGamepads()`. | **Explicitly Prohibited** for BOND PAD. |

---

## 2. Why `IVirtualGamepadBackend` Abstraction Is Mandatory

Because **ViGEmBus** is archived and discontinued:
1. BOND PAD **never** couples its Android touchscreen engine, Phase 2 `BPv1` USB protocol, `ControllerStateMapper`, or WPF diagnostics directly to ViGEm APIs.
2. Every virtual controller operation flows through `BondPad.VirtualGamepad.IVirtualGamepadBackend`:
   - `Initialize()`
   - `CheckAvailability()`
   - `Connect()`
   - `CreateController()`
   - `UpdateControllerState(MappedControllerState)`
   - `ResetControllerState()`
   - `DisconnectController()`
   - `GetBackendStatus()`
   - `Dispose()`
3. `ViGEmVirtualGamepadBackend` is clearly labeled as a **Legacy Optional Backend**, requires **explicit user consent**, checks both the **ViGEmBus kernel driver** and **`ViGEmClient.dll` native library architecture**, and never silently downloads or installs drivers.

---

## 3. Honest Limitations & Guide Button Behavior

- **ViGEmBus End-of-Life:** Future Windows kernel updates could eventually break ViGEmBus v1.22.0. When that occurs, only a new `IVirtualGamepadBackend` implementation (such as a signed Microsoft VHF KMDF driver) needs to be plugged in.
- **Xbox Guide Button (`0x0400`):** While `XUSB_REPORT` defines bit `0x0400` for Guide (and BOND PAD lets the user optionally forward it in Calibration settings), standard Windows `XInputGetState`, `joy.cpl`, and browser Gamepad APIs frequently reserve or suppress Guide for Windows Xbox Game Bar. BOND PAD therefore keeps Guide separate from the 14 standard XInput buttons and documents this limitation explicitly.
- **Windows-Only Kernel Execution:** Building and verifying live Device Manager, `joy.cpl`, `XInputGetState`, and Chrome/Edge `navigator.getGamepads()` behavior requires a real Windows 10/11 machine with administrator privileges to install ViGEmBus.
