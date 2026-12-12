package com.example.bluetooth

import com.example.input.ControllerState
import com.example.transport.ControllerTransport
import com.example.transport.TransportAvailability
import com.example.transport.TransportDescriptor
import com.example.transport.TransportStatus
import com.example.transport.TransportType

/**
 * Phase 4 Bluetooth Classic RFCOMM implementation of [ControllerTransport].
 * Shares the exact same [ControllerState] and BPv1 binary protocol as [com.example.usb.UsbControllerTransport].
 */
class BluetoothControllerTransport(
  private val rfcommEngine: BluetoothRfcommEngine
) : ControllerTransport {

  override val descriptor = TransportDescriptor(
    type = TransportType.BLUETOOTH,
    title = "Bluetooth Connection",
    subtitle = "Wireless Bluetooth Classic RFCOMM (SPP)",
    availability = TransportAvailability.READY
  )

  override fun isConnected(): Boolean = rfcommEngine.isConnected()

  override fun onStateUpdated(state: ControllerState) {
    rfcommEngine.onControllerStateUpdated(state)
  }

  override fun disconnect(reason: String) {
    rfcommEngine.disconnect(reason, allowAutoReconnect = false)
  }

  override fun getTransportStatus(): TransportStatus {
    val s = rfcommEngine.snapshot.value
    val durationSec = if (s.state == BluetoothConnectionState.CONNECTED && s.connectedSinceMs > 0L) {
      ((System.currentTimeMillis() - s.connectedSinceMs) / 1000L).coerceAtLeast(0L)
    } else {
      0L
    }
    return TransportStatus(
      type = TransportType.BLUETOOTH,
      isConnected = s.state == BluetoothConnectionState.CONNECTED,
      statusLabel = when (s.state) {
        BluetoothConnectionState.CONNECTED -> "Connected (${s.selectedDevice?.name ?: "Windows PC"})"
        BluetoothConnectionState.CONNECTING -> "Connecting RFCOMM..."
        BluetoothConnectionState.HANDSHAKING -> "Authenticating..."
        BluetoothConnectionState.RECONNECTING -> "Reconnecting (${s.reconnectAttempts}/3)..."
        BluetoothConnectionState.ADAPTER_DISABLED -> "Bluetooth disabled"
        BluetoothConnectionState.PERMISSION_REQUIRED -> "Permission required"
        BluetoothConnectionState.UNAVAILABLE -> "Bluetooth unavailable"
        BluetoothConnectionState.ERROR -> "Error"
        BluetoothConnectionState.DISCONNECTED -> "Disconnected"
      },
      peerName = s.selectedDevice?.name.orEmpty(),
      peerAddress = s.selectedDevice?.address.orEmpty(),
      connectionDurationSec = durationSec,
      txRateHz = s.txRateHz,
      reconnecting = s.state == BluetoothConnectionState.RECONNECTING
    )
  }

  override fun dispose() {
    rfcommEngine.dispose()
  }
}
