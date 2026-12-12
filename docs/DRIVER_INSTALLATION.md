# BOND PAD — Virtual Gamepad Driver Installation & Removal Guide (Windows)

> **Security Policy:** BOND PAD **never** silently downloads or installs kernel drivers, **never** bypasses Windows UAC, and **never** disables Driver Signature Enforcement or enables Test-Signing Mode.

---

## 1. Prerequisites

- Windows 10 (64-bit) or Windows 11 (64-bit / ARM64)
- Windows Administrator privileges (required once to install or remove the kernel bus driver)
- .NET 8 Desktop Runtime (`net8.0-windows`) or Visual Studio 2022 / .NET 8 SDK to build `windows/BondPad.sln`

---

## 2. Installing the Optional Legacy ViGEmBus Driver (Manual)

1. Open the official archived ViGEmBus releases page in your browser:
   **https://github.com/nefarius/ViGEmBus/releases**
2. Download the official signed installer (the final release is **ViGEmBus v1.22.0**, e.g., `ViGEmBus_1.22.0_x64_x86_arm64.exe`).
3. Run the installer and approve the standard Windows UAC administrator prompt.
4. Complete the wizard. If Windows requests a restart, reboot your PC before continuing.

---

## 3. Placing `ViGEmClient.dll` Beside `BondPad.Companion.exe`

`BondPad.VirtualGamepad` communicates with ViGEmBus through the official user-mode C library **`ViGEmClient.dll`** (from https://github.com/nefarius/ViGEmClient) using dynamic `NativeLibrary.TryLoad` loading so missing or mismatched DLLs are reported safely.

1. Obtain or build `ViGEmClient.dll` matching your `BondPad.Companion.exe` CPU architecture (typically **`x64`** on 64-bit Windows, or **`arm64`** on Windows on ARM).
2. Place `ViGEmClient.dll` in one of these locations:
   - Directly beside `BondPad.Companion.exe` (e.g., `windows\BondPad.Desktop\bin\Release\net8.0-windows\ViGEmClient.dll`), **or**
   - Inside `native\win-x64\ViGEmClient.dll` (or `native\win-arm64\ViGEmClient.dll`) relative to `BondPad.Companion.exe`.
3. Launch **BOND PAD Companion** -> click **DRIVER DETAILS** -> click **Recheck Compatibility**.
4. Confirm:
   - **Installation Status:** `Installed`
   - **ViGEmClient.dll Status:** `Loaded (...)`
5. Read the legacy ViGEmBus notice and check **"I understand ViGEmBus is an archived legacy backend and explicitly approve enabling it for BOND PAD."**

---

## 4. Verifying Installation in Windows

1. Open **Device Manager** (`devmgmt.msc`) -> expand **System devices**.
   - Confirm **Nefarius Virtual Gamepad Emulation Bus** is present with no yellow warning icon.
2. In **BOND PAD Companion**, click **CREATE VIRTUAL CONTROLLER**.
3. Check **Device Manager** -> expand **Xbox 360 Peripherals**:
   - Confirm **Xbox 360 Controller for Windows** appears (and disappears cleanly when you click **DISCONNECT VIRTUAL CONTROLLER**).
4. Press `Win + R`, run **`joy.cpl`** (Game Controllers):
   - Confirm **Controller (Xbox 360 For Windows)** appears with status **OK**.
   - Click **Properties** -> **Test** tab and press buttons, triggers, D-pad, and sticks on your Android phone to verify live OS-level movement.

---

## 5. Clean Uninstallation

To completely remove the driver at any time:
1. Click **DISCONNECT VIRTUAL CONTROLLER** in BOND PAD Companion and close the app.
2. Open **Windows Settings** -> **Apps** -> **Installed apps** (or Control Panel -> Programs and Features).
3. Select **Nefarius Virtual Gamepad Emulation Bus** -> click **Uninstall** and approve UAC.
4. Optionally delete `ViGEmClient.dll` from the BOND PAD Companion folder.
5. Reboot Windows if prompted.
