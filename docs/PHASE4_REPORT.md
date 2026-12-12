# BOND PAD — Phase 4 Implementation & Verification Report

## 1. Scope Completed

Phase 4 adds **Bluetooth Classic (RFCOMM / SPP)** wireless connectivity and **unified dual-transport switching (USB ↔ Bluetooth)** to BOND PAD while preserving all Phase 1 (Android Xbox touchscreen controller), Phase 2 (USB Tethering TCP), and Phase 3 (Windows Virtual Xbox 360 Controller) functionality without creating duplicate virtual controllers.

### Shared Protocol (`BPv1` Backward-Compatible Extension)
- `app/src/main/java/com/example/protocol/BondPadProtocol.kt` & `windows/BondPad.Protocol/BondPadCodec.cs`:
  - Preserved Phase 2 message types `0x01`–`0x09` and the 48-byte `0x05 CONTROLLER_STATE` packet byte-for-byte.
  - Added SPP UUID constant `00001101-0000-1000-8000-00805F9B34FB` and capability bit `CAPABILITY_PHASE4_BLUETOOTH (0x00000002)`.
  - Added Level 2 Bluetooth challenge-response frames: `0x0A AUTH_CHALLENGE`, `0x0B AUTH_RESPONSE`, `0x0C AUTH_RESULT` using `HMAC-SHA256` with constant-time verification.
- `windows/BondPad.Protocol/RfcommFrameStreamParser.cs`: Incremental stream parser supporting 1-byte partial reads, concatenated multi-frame reads, version checks, payload-length checks, and IEEE 802.3 CRC32 verification.

### Android Application (Kotlin, API 27+)
- `app/src/main/AndroidManifest.xml` & `app/src/main/java/com/example/bluetooth/BluetoothPermissions.kt`: Version-aware Bluetooth permissions (API 27–30 legacy permissions vs API 31+ `BLUETOOTH_CONNECT` / `BLUETOOTH_SCAN` with `neverForLocation`) and `connectedDevice` foreground service declaration.
- `app/src/main/java/com/example/bluetooth/BluetoothProtocolSession.kt`: Pure-JVM RFCOMM client session performing Level 2 HMAC handshake, ~100 Hz latest-state coalescing transmission, heartbeat monitoring, timeout handling, and neutral-before-disconnect safety.
- `app/src/main/java/com/example/bluetooth/BluetoothRfcommEngine.kt`: Native Bluetooth Classic engine using strictly secure `createRfcommSocketToServiceRecord(BLUETOOTH_SPP_UUID)` (zero insecure fallback), paired device listing, discovery with immediate `cancelDiscovery()` before connecting, `ACTION_STATE_CHANGED` adapter monitoring, and optional bounded auto-reconnect (max 3 attempts).
- `app/src/main/java/com/example/bluetooth/BluetoothControllerTransport.kt` & `BluetoothSessionService.kt`: Unified `ControllerTransport` implementation and lightweight foreground service active only during an authenticated Bluetooth session.
- `app/src/main/java/com/example/transport/ConnectionTransport.kt`: Upgraded `TransportManager` enforcing a single active transport (`USB` or `BLUETOOTH`) and sending a neutral state before switching.
- `app/src/main/java/com/example/bluetooth/BluetoothConnectionActivity.kt` & `activity_bluetooth_connection.xml`: Matte-obsidian Bluetooth Connection screen with USB/Bluetooth selector, permission & enable prompts, paired/discovered list, 6-digit Windows code input, Connect/Reconnect/Disconnect, auto-reconnect toggle, live metrics, and pairing instructions.

### Windows Companion Application (C# / .NET 8 WPF + WinRT RFCOMM)
- `windows/BondPad.Networking/IControllerTransport.cs`, `UsbControllerTransport.cs`, `BluetoothSessionCodeManager.cs`, `BluetoothSessionHandler.cs`, `DualTransportHub.cs`:
  - Unified `IControllerTransport` abstraction for USB and Bluetooth.
  - Rotating 6-digit temporary Bluetooth session code (2-minute TTL, 5-attempt lockout, constant-time HMAC verification).
  - Single-active-session enforcement (`HELLO_STATUS_BUSY` rejection for concurrent duplicates) and heartbeat timeout cleanup.
  - `DualTransportHub` enforcing strictly one active input source feeding the shared `ControllerStateMapper` and single `VirtualControllerEngine`, neutralizing controls on every switch or drop, with opt-in auto-failover disabled by default.
- `windows/BondPad.Bluetooth/WindowsBluetoothRfcommServer.cs`: Native Windows 10/11 WinRT `RfcommServiceProvider` (`RfcommServiceId.SerialPort`) + `StreamSocketListener` with mandatory `SocketProtectionLevel.BluetoothEncryptionWithAuthentication` (no `PlainSocket` downgrade) and `BluetoothAdapter` / `Radio` hardware inspection.
- `windows/BondPad.VirtualGamepad/VirtualControllerEngine.cs`: Wired to `DualTransportHub` while preserving existing Phase 3 `BondPadClient` constructor compatibility.
- `windows/BondPad.Desktop/MainWindow.xaml` & `MainWindow.xaml.cs`: Added Active Transport & Switching panel and Bluetooth Classic RFCOMM panel (Start/Stop Service, Connect Status, Disconnect, Rotate Code, Switch Transport, Auto-Failover opt-in, live telemetry) while keeping all Phase 2 USB and Phase 3 Virtual Controller features intact.

---

## 2. Verification Status (Honest Separation)

### Executed & Verified in This Build Environment (Linux + Android SDK/Gradle)
- Android Gradle build (`compile_applet` and `./gradlew :app:assembleDebug`).
- Android pure-JVM unit tests (`ControllerEngineUnitTest`, `UsbProtocolAndServerTest`, `BluetoothProtocolAndTransportTest`, `ExampleUnitTest`) covering:
  - `BPv1` Bluetooth auth frames & HMAC-SHA256 verification
  - 1-byte chunked partial RFCOMM reads, multi-frame reads, bad CRC32, version mismatch
  - Full `BluetoothProtocolSession` handshake, wrong-code rejection, simultaneous input transmission, and neutral-state transmission on disconnect
  - `TransportManager` single-active-transport enforcement and neutral switch handoff.

### Implemented & Ready — Requires Windows 10/11 PC & Real Bluetooth Hardware to Execute
Because this build container runs Linux without a Windows desktop runtime, `.NET 8` Windows SDK, or physical Bluetooth radios, the following items are implemented in source/tests and must be verified on a real Windows 10/11 machine paired with an Android 8.1+ phone:
1. Building & running the Windows xUnit test suite (`dotnet test windows\BondPad.sln`, including `BluetoothAndDualTransportTests.cs`).
2. Publishing `BondPad.Desktop` (`dotnet publish windows\BondPad.Desktop\BondPad.Desktop.csproj -c Release -r win-x64`).
3. Live physical Bluetooth Classic pairing, RFCOMM SPP advertising & connection between Android and Windows, wireless XInput verification in `joy.cpl` / Chrome / Edge, and physical USB ↔ Bluetooth switching tests.
