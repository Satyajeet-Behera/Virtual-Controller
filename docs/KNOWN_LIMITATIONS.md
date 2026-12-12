# BOND PAD v1.0 — Known Limitations & Scope Boundaries

BOND PAD v1.0 is engineered for clarity, safety, and honest reporting. The following physical, platform, and environment limitations apply:

1. **Physical Latency Floor:**
   - True zero-millisecond latency is physically impossible. Even after eliminating polling sleeps and stale queues in software, real-world latency still includes touchscreen digitizer scan rate, Android OS touch dispatch, USB RNDIS or Bluetooth Classic radio framing, Windows driver scheduling, game frame time, and display refresh.
   - **Wired USB Tethering** is always recommended over Bluetooth Classic for competitive or latency-sensitive gameplay.

2. **Bluetooth Classic Throughput & Jitter Characteristics:**
   - Bluetooth Classic RFCOMM operates over shared 2.4 GHz wireless spectrum and typically exhibits higher round-trip latency and higher jitter than wired USB Tethering, especially in congested RF environments or when Bluetooth audio headsets share the same PC radio.

3. **ViGEmBus Legacy Driver Status:**
   - Virtual Xbox 360 emulation currently relies on the official signed **ViGEmBus** kernel driver, which is maintained in legacy/archived status upstream.
   - BOND PAD never silently downloads, bundles, or installs kernel drivers and never disables Windows Driver Signature Enforcement. Users must install ViGEmBus manually and explicitly acknowledge the legacy notice. A pluggable `IVirtualGamepadBackend` / `VhfFutureBackend` abstraction is already in place for future Microsoft Virtual HID Framework (VHF) migration.

4. **Xbox Guide Button (`[16]`) Reservation:**
   - Windows Xbox Game Bar and browsers (Chrome/Edge) frequently intercept or suppress the Xbox Guide button. Guide forwarding is explicitly isolated from the 14 standard XInput buttons and can be toggled in the Windows Companion.

5. **Cloud Gaming Service Compatibility:**
   - Exposing a standard XInput / W3C `"standard"` gamepad satisfies the browser Gamepad API requirement used by services like Xbox Cloud Gaming, but individual cloud services may enforce their own browser versions, window focus requirements, regional availability, or anti-cheat/controller policies outside BOND PAD's control.

6. **Environment Verification Boundary (Linux Build Container):**
   - Android compilation (`./gradlew :app:assembleDebug`) and 27/27 pure-JVM Android tests were verified directly in this build environment.
   - Windows `.NET 8` compilation, `dotnet test`, physical USB RNDIS tethering, physical Bluetooth Classic pairing, `ViGEmBus` virtual device creation, `joy.cpl`, and live cloud gaming sessions **require a real Windows 10/11 PC and physical Android device**.
   - `ExampleRobolectricTest` was skipped in offline container runs due to Maven Central HTTP 429 rate-limiting on Robolectric's Android framework JAR download.
