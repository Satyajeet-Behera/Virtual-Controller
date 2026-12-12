# BOND PAD v1.0 — Performance & Latency Engineering Report

> **Engineering Honesty Notice:** True zero-millisecond latency is physically impossible across touch digitizers, OS input stacks, USB/Bluetooth radios, kernel drivers, and displays. BOND PAD v1.0 focuses on eliminating *unnecessary software latency* (polling sleeps, stale queues, redundant allocations, UI-thread contention) while keeping every metric strictly measured and transparent.

---

## 1. Phase 5 Latency Optimizations Implemented

### Android Controller Path
1. **Hybrid Real-Time Input Queue (`RealTimeInputQueue`):**
   - Digital button transitions (presses and releases) are queued in a bounded 16-slot pre-allocated FIFO ring buffer and transmitted immediately without waiting for analog pacing intervals.
   - Pure analog stick/trigger updates coalesce into a single latest-analog slot so stale movement never accumulates lag.
2. **Event-Driven Writer Threads (`UsbServerEngine` & `BluetoothProtocolSession`):**
   - Replaced fixed 5 ms sleep polling in Bluetooth RFCOMM with `stateSignal.wait/notifyAll`, eliminating 0–5 ms of artificial polling jitter and reducing idle CPU wakeups on Android 8.1 / 3 GB RAM phones.
   - Elevated dedicated transport writer threads (`Thread.MAX_PRIORITY - 1`) and enabled `TCP_NODELAY` on USB TCP sockets.
   - Allocation-free 48-byte `BPv1` snapshot encoding (`encodeControllerStateInto`) into a reused buffer.

### Windows Companion Path
1. **Reusable Zero-Per-Frame Receive Buffer (`BondPadClient`):**
   - Replaced per-frame header/payload `byte[]` allocations with a single reusable 2048-byte buffer fed into `RfcommFrameStreamParser`, recording exact parse time in microseconds.
2. **Dedicated High-Priority Virtual Gamepad Worker (`VirtualControllerEngine` + `RealTimeInputBuffer`):**
   - Runs backend submission on a dedicated `ThreadPriority.AboveNormal` thread completely decoupled from WPF UI rendering.
   - Preserves rapid button transitions in a bounded 16-slot FIFO buffer while coalescing analog-only snapshots.
3. **Decoupled 30 Hz UI Rendering (`MainWindow`):**
   - Network and virtual gamepad callbacks never call `Dispatcher.BeginInvoke` per packet; the WPF dashboard polls lock-free snapshots on a 30 Hz `DispatcherTimer`.
4. **Separate Per-Transport Latency Monitoring (`PerformanceMetricsTracker`):**
   - Tracks USB and Bluetooth independently using fixed-memory 512-sample ring buffers (Rx rate Hz, virtual update rate Hz, sequence gaps, parse/mapping/submit µs avg & max, RTT latest/min/avg/P95/P99/max, RFC 3550 jitter, reconnect count) with JSON and CSV export.

---

## 2. Measurement Methodology

- **Network Round-Trip Time (RTT):** Measured strictly on the Windows `Stopwatch` high-resolution clock around `BPv1` `PING` → `PONG` frames (sent every 1,000 ms on both USB and Bluetooth).
- **Clock Isolation Guarantee:** Unsynchronized Android and Windows wall clocks are **never** subtracted.
- **RTT vs. One-Way Input Latency:** Reported RTT measures bidirectional transport round-trip time and is explicitly distinguished in the UI and exported JSON/CSV logs from end-to-end touchscreen-to-display one-way input latency.

---

## 3. Verified Measurements in This Build Environment (Android JVM)

Executed via `./gradlew :app:testDebugUnitTest --tests "com.example.Phase5RealTimeAndStabilityTest"` on Linux JDK 21 (pure JVM sustained benchmark simulating 100 seconds at 120 Hz = **12,000 consecutive controller frames** with dual sticks, analog triggers, and 1,200 rapid button transitions):

| Metric | Measured Value (Android JVM) | Notes |
| :--- | :--- | :--- |
| Total Frames Processed | `12,000` frames | Simulated 100 s @ 120 Hz |
| Total Elapsed Wall Time | `27.26 ms` | Includes queue, CRC32 encode, stream read, CRC32 decode, & equality check |
| Average BPv1 Encode Time | `0.39 µs` / frame | Allocation-free 48-byte buffer + IEEE CRC32 |
| Average BPv1 Decode Time | `0.97 µs` / frame | Full header + payload length + CRC32 validation |
| Worst-Case Single Frame Codec Spike | `471.08 µs` (< 0.5 ms) | Includes JVM GC/JIT jitter across 12,000 frames |
| Button Transitions Preserved | `1,200 / 1,200` (`100%`) | `0` overflow drops, `0` malformed frames, `0` sequence errors |

---

## 4. Physical Hardware Benchmark Sheet (Requires Real Windows PC + Android Phone)

> **Status:** **Not yet measured** in this Linux build container (no physical Android phone, USB RNDIS cable, Bluetooth Classic radio, or Windows 10/11 PC with ViGEmBus is attached). Run the built-in **Performance** tab in `BondPad.Desktop.exe` on physical hardware and export JSON/CSV to populate the table below:

| Metric | Wired USB Tethering (Target / To Measure) | Wireless Bluetooth Classic (Target / To Measure) |
| :--- | :--- | :--- |
| Phone Model / Android Version | _[Fill on physical test]_ | _[Fill on physical test]_ |
| PC Model / Windows Version / BT Adapter | _[Fill on physical test]_ | _[Fill on physical test]_ |
| Active Rx Packet Rate (Hz) | _[Measure via Performance tab]_ | _[Measure via Performance tab]_ |
| Virtual Controller Update Rate (Hz) | _[Measure via Performance tab]_ | _[Measure via Performance tab]_ |
| Windows Parse / Map / Submit Avg (µs) | _[Measure via Performance tab]_ | _[Measure via Performance tab]_ |
| PING/PONG RTT Min / Avg / P95 / P99 / Max (ms) | _[Measure via Performance tab]_ | _[Measure via Performance tab]_ |
| RTT Jitter (ms) | _[Measure via Performance tab]_ | _[Measure via Performance tab]_ |
| Sequence Gaps (30-min session) | _[Measure via Performance tab]_ | _[Measure via Performance tab]_ |
| Reconnections / Stuck Inputs | _[Measure via Performance tab]_ | _[Measure via Performance tab]_ |
