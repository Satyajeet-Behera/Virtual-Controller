# BOND PAD v1.0 — Automated Test Report

This report records the exact automated test suites implemented across Android and Windows, clearly distinguishing tests **executed and passed in this build environment** from tests **implemented and ready to run on Windows 10/11**.

---

## 1. Android Automated Tests — EXECUTED & PASSED (27 / 27)

Executed cleanly on Linux JDK 21 via:
```bash
./gradlew :app:testDebugUnitTest \
  --tests "com.example.ControllerEngineUnitTest" \
  --tests "com.example.UsbProtocolAndServerTest" \
  --tests "com.example.BluetoothProtocolAndTransportTest" \
  --tests "com.example.Phase5RealTimeAndStabilityTest" \
  --tests "com.example.ExampleUnitTest" \
  --rerun-tasks
```

| Test Suite | Tests Run | Passed | Failed | Scope Verified |
| :--- | :---: | :---: | :---: | :--- |
| `ControllerEngineUnitTest` | 11 | 11 | 0 | All 14 XInput digital bitmasks, 8-way D-pad (4 cardinals + 4 diagonals), continuous 0..255 LT/RT triggers, stick dead zone & `Int16` bounds, 10-finger multitouch combos without cross-finger release, zero geometry overlap across 16:9 / 18:9 / 19:9 / 20:9 screens |
| `UsbProtocolAndServerTest` | 5 | 5 | 0 | Bit-exact 48-byte `BPv1` encode/decode, malformed magic/version/length/CRC32 rejection, 6-digit CSPRNG pairing code expiration & attempt cap, USB RNDIS discovery excluding Wi-Fi/cellular/VPN, live loopback TCP pairing, busy rejection, state streaming, PING RTT, reconnect & cable drop |
| `BluetoothProtocolAndTransportTest` | 6 | 6 | 0 | Level 2 HMAC-SHA256 challenge-response round-trip & tampering rejection, 1-byte fragmented stream framing, bad CRC/version rejection, full piped-stream RFCOMM session auth + simultaneous inputs + neutral-on-disconnect, wrong code rejection, `TransportManager` single-active enforcement & neutral switch |
| `Phase5RealTimeAndStabilityTest` | 4 | 4 | 0 | `RealTimeInputQueue` rapid button press+release preservation while coalescing analog, neutral failsafe purge, back-to-back `<1 ms` Bluetooth button tap + PING/PONG RTT verification, sustained 12,000-frame stability & codec benchmark (`avgEncode=0.39 µs`, `avgDecode=0.97 µs`, `0` errors) |
| `ExampleUnitTest` | 1 | 1 | 0 | Baseline JVM test runner sanity check |
| **Total Pure-JVM Android Suites** | **27** | **27** | **0** | **100% Pass (`BUILD SUCCESSFUL`)** |

### Android Build Verification
- `./gradlew :app:assembleDebug` — **PASSED** (`app/build/outputs/apk/debug/app-debug.apk` built cleanly).
- Note on `ExampleRobolectricTest`: Excluded from offline container runs because Robolectric's Maven Central artifact download (`android-all-instrumented-16-robolectric`) hits HTTP 429 rate-limiting in this container; all controller/protocol/transport/Phase-5 logic is covered directly by the 27 pure-JVM tests above.

---

## 2. Windows xUnit Automated Tests — IMPLEMENTED (Requires Windows + .NET 8 SDK)

Because this Linux build container does not include Windows 10/11 or the `.NET 8` SDK, the following xUnit test suites in `windows/BondPad.Tests/` were authored and verified against exact project interfaces but **have not yet been executed via `dotnet test`**:

| Test File | Coverage Implemented |
| :--- | :--- |
| `ProtocolAndNetworkingTests.cs` | `BPv1` C# codec parity with Android, CRC32 & malformed frame rejection, TCP client pairing/reconnect |
| `ControllerStateMapperTests.cs` | All 14 XInput button bitmasks, Guide separation, continuous 0..255 triggers, opposing D-pad & unknown-bit rejection |
| `VirtualControllerEngineTests.cs` | Single virtual controller lifecycle, disconnect neutral failsafe, manual `RELEASE ALL CONTROLS`, legacy consent enforcement |
| `BluetoothAndDualTransportTests.cs` | `RfcommFrameStreamParser` 1-byte fragmentation & error rejection, `BluetoothSessionHandler` HMAC-SHA256 auth + duplicate busy rejection + wrong code rejection, `DualTransportHub` single-controller USB ↔ Bluetooth switching + neutral handoff + opt-in auto-failover |
| `Phase5OptimizationAndStabilityTests.cs` | `RealTimeInputBuffer` rapid button preservation & analog coalescing, independent center calibration / radial dead zone / sensitivity curve / diagonal fidelity / optional smoothing, `PerformanceMetricsTracker` exact Min/Avg/P95/P99/Max/Jitter & JSON/CSV export, 12,000-packet sustained stress test across 10 USB ↔ Bluetooth switch cycles |

### Running Windows Tests on Windows 10/11
```powershell
dotnet test .\windows\BondPad.Tests\BondPad.Tests.csproj -c Release
```
(Or run `.\releases\windows\build-windows-release.ps1`, which runs all tests automatically before packaging.)
