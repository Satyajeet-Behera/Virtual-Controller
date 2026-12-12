package com.example.bluetooth

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Version-aware Bluetooth Classic runtime permission helper supporting Android 8.1 (API 27)
 * through Android 15+ without requesting unnecessary permissions.
 */
object BluetoothPermissions {

  /**
   * Permissions needed to query paired devices and open a secure RFCOMM socket.
   * - Android 12+ (API 31+): BLUETOOTH_CONNECT (runtime)
   * - Android 8.1..11 (API 27..30): BLUETOOTH (install-time, no runtime prompt needed)
   */
  fun requiredConnectPermissions(): Array<String> {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
      emptyArray()
    }
  }

  /**
   * Permissions needed only when the user explicitly taps Discover Devices.
   * - Android 12+ (API 31+): BLUETOOTH_SCAN + BLUETOOTH_CONNECT
   * - Android 10..11 (API 29..30): ACCESS_FINE_LOCATION (required by Android Classic discovery)
   * - Android 8.1..9 (API 27..28): ACCESS_COARSE_LOCATION
   */
  fun requiredDiscoveryPermissions(): Array<String> {
    return when {
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT
      )
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION
      )
      else -> arrayOf(
        Manifest.permission.ACCESS_COARSE_LOCATION
      )
    }
  }

  fun hasConnectPermission(context: Context): Boolean {
    return requiredConnectPermissions().all { perm ->
      ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }
  }

  fun hasDiscoveryPermission(context: Context): Boolean {
    return requiredDiscoveryPermissions().all { perm ->
      ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }
  }

  fun missingPermissions(context: Context, permissions: Array<String>): Array<String> {
    return permissions.filter { perm ->
      ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
    }.toTypedArray()
  }
}
