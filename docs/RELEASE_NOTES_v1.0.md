# BOND PAD v1.0 — Release Notes

**BOND PAD v1.0** completes all five development phases, uniting the native Android Xbox-style touchscreen controller, wired USB Tethering transport, wireless Bluetooth Classic RFCOMM transport, Windows Virtual Xbox 360 controller backend, real-time latency engineering, independent stick calibration, and production desktop diagnostics.

---

## Highlights in v1.0 (Phase 5 Final Integration)

### Real-Time Latency & Accuracy Engineering
- **Zero Lost Quick Button Taps:** Introduced `RealTimeInputQueue` (Android) and `RealTimeInputBuffer` (Windows) — a bounded 16-slot digital button-transition FIFO ring buffer paired with a single coalesced latest-analog slot. Rapid press-and-release taps are delivered in exact order without waiting for analog pacing, while continuous stick/trigger movement never builds stale lag.
- **Event-Driven Transport Loops:** Replaced Bluetooth 5 ms sleep polling with event-driven `stateSignal.wait/notifyAll` wakeups and elevated writer/submission thread priorities on both Android and Windows.
- **Zero-Per-Frame Allocation Hot Paths:** Reusable 48-byte `BPv1` TX buffer on Android and reusable 2048-byte RX buffer + `RfcommFrameStreamParser` on Windows.
- **Decoupled 30 Hz UI Rendering:** Windows WPF diagnostics poll lock-free telemetry snapshots on a 30 Hz timer so UI visuals never stall controller submission.

### Independent Stick Calibration & Precision
- Independent **Left Stick** and **Right Stick** center calibration, radial dead zone with smooth `[deadZone..1] → [0..1]` boundary rescaling, sensitivity curve (`0.50x–2.00x`) preserving exact diagonal fidelity, independent X/Y inversion, and optional input smoothing (**OFF by default**).
- Settings persist locally in `%LocalAppData%\BondPad\settings.json` (never storing temporary pairing codes).

### Separate USB & Bluetooth Latency Monitoring Dashboard
- Dedicated **Performance** view tracking USB Tethering and Bluetooth Classic independently: Rx packet rate (Hz), virtual update rate (Hz), sequence gaps, parse/mapping/submit µs (avg & max), Windows `Stopwatch` PING/PONG RTT (latest, min, avg, P95, P99, max), RFC 3550 jitter, and reconnection count.
- One-click **Export JSON** and **Export CSV** reports with explicit RTT-vs-one-way methodology notes.

### Complete 7-Section Windows Companion & Browser Diagnostics
- Unified Windows Companion navigation: **Dashboard**, **Connection**, **Virtual Controller**, **Calibration**, **Performance**, **Diagnostics**, and **Settings**, plus a persistent global **RELEASE ALL CONTROLS** safety button.
- Enhanced Android Connection Dialog with 6 live status indicators and an instant **RELEASE ALL CONTROLS (NEUTRAL)** failsafe button.
- Upgraded offline `windows/gamepad-diagnostics/index.html` with a live 12-item Browser Gamepad API verification checklist and reconnect counter.

---

## Verification Summary
- **Android Build & Pure-JVM Tests:** `./gradlew :app:assembleDebug` and `27 / 27` pure-JVM unit & 12,000-frame benchmark tests **PASSED**.
- **Windows Build & Physical Hardware Verification:** Windows xUnit tests (`BondPad.Tests`), `build-windows-release.ps1` packaging, and physical USB/Bluetooth/ViGEmBus gameplay tests are ready to execute on Windows 10/11 (see `docs/PHYSICAL_TESTING_CHECKLIST.md` and `docs/AUTOMATED_TEST_REPORT.md`).
