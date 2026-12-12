package com.example

import android.content.Context
import com.example.bluetooth.BluetoothControllerTransport
import com.example.bluetooth.BluetoothRfcommEngine
import com.example.input.ControllerStateStore
import com.example.settings.SettingsRepository
import com.example.transport.TransportManager
import com.example.transport.TransportType
import com.example.usb.UsbControllerTransport
import com.example.usb.UsbServerEngine

/**
 * Lightweight application service container with zero DI framework overhead.
 * Wires Phase 1 ControllerStateStore into both Phase 2 UsbControllerTransport and
 * Phase 4 BluetoothControllerTransport through a single-active-source TransportManager.
 */
object BondPadContainer {

  val stateStore: ControllerStateStore = ControllerStateStore()
  val usbServerEngine: UsbServerEngine = UsbServerEngine()
  val bluetoothEngine: BluetoothRfcommEngine = BluetoothRfcommEngine()

  val usbTransport: UsbControllerTransport = UsbControllerTransport(usbServerEngine)
  val bluetoothTransport: BluetoothControllerTransport = BluetoothControllerTransport(bluetoothEngine)

  val transportManager: TransportManager = TransportManager(
    usbTransport = usbTransport,
    bluetoothTransport = bluetoothTransport,
    initialSelection = TransportType.USB
  )

  @Volatile
  private var settingsRepo: SettingsRepository? = null

  init {
    bluetoothEngine.setStateChangeCallback {
      transportManager.refreshStatus()
    }
    stateStore.addListener { state ->
      transportManager.dispatchState(state)
    }
  }

  fun settingsRepository(context: Context): SettingsRepository {
    return settingsRepo ?: synchronized(this) {
      settingsRepo ?: SettingsRepository(context).also { settingsRepo = it }
    }
  }
}
