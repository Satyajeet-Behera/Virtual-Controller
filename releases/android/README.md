# BOND PAD v1.0 — Android Release Package Guide

## Verified Build Output (This Environment)
- **Debug Installable APK:** `app/build/outputs/apk/debug/app-debug.apk`
- **Package Name (`applicationId`):** `com.aistudio.bondpad.xvkqrm`
- **Version:** `1.0` (`versionCode = 1`)
- **Minimum Supported Android:** Android 8.1 (API 27) and newer (`minSdk = 24` in Gradle for full compatibility with Android 8.1+ devices with 3 GB RAM)
- **Automated Verification:** 27 / 27 pure-JVM Android tests passed (`ControllerEngineUnitTest`, `UsbProtocolAndServerTest`, `BluetoothProtocolAndTransportTest`, `Phase5RealTimeAndStabilityTest`, `ExampleUnitTest`) and `./gradlew :app:assembleDebug` succeeded.

## Installing on an Android 8.1+ Smartphone
1. Copy `app/build/outputs/apk/debug/app-debug.apk` to your Android smartphone (or install via Android Studio / `adb install -r app/build/outputs/apk/debug/app-debug.apk`).
2. On the phone, allow installation from your file manager or USB debugging source when prompted.
3. Launch **BOND PAD** (landscape orientation).
4. Grant Bluetooth permission only when opening Bluetooth mode on Android 12+ (`BLUETOOTH_CONNECT`). USB mode does not require Bluetooth permissions.

## Building a Signed Production Release APK
For distribution outside local testing, build a signed release APK on your development machine using your own keystore:
```bash
./gradlew :app:assembleRelease
```
The signed release APK is emitted to:
`app/build/outputs/apk/release/app-release.apk`

## Clean Uninstallation
Uninstall **BOND PAD** from Android **Settings → Apps → BOND PAD → Uninstall**. All local SharedPreferences settings are removed automatically by Android on uninstall, and no background services remain.
