package com.example.usb

import com.example.input.ControllerState
import com.example.transport.ControllerTransport
import com.example.transport.TransportAvailability
import com.example.transport.TransportDescriptor
import com.example.transport.TransportStatus
import com.example.transport.TransportType

/**
 * Phase 2 USB TCP implementation of [ControllerTransport], extended cleanly for Phase 4 dual-transport switching.
 */
class UsbControllerTransport(
  private val serverEngine: UsbServerEngine
) : ControllerTransport {

  override val descriptor = TransportDescriptor(
    type = TransportType.USB,
    title = "USB Connection",
    subtitle = "Wired TCP over USB tethering",
    availability = TransportAvailability.READY
  )

  override fun isConnected(): Boolean = serverEngine.isConnected()

  override fun onStateUpdated(state: ControllerState) {
    serverEngine.onControllerStateUpdated(state)
  }

  override fun disconnect(reason: String) {
    serverEngine.stopSession(reason)
  }

  override fun getTransportStatus(): TransportStatus {
    val s = serverEngine.snapshot.value
    return TransportStatus(
      type = TransportType.USB,
      isConnected = s.serverState == UsbServerState.CONNECTED,
      statusLabel = when (s.serverState) {
        UsbServerState.CONNECTED -> "Connected (${s.companionAddress})"
        UsbServerState.LISTENING, UsbServerState.AWAITING_PAIRING -> "Listening (${s.bindIpAddress}:${s.port})"
        UsbServerState.ERROR -> "Error"
        UsbServerState.STOPPED -> "Disconnected"
      },
      peerName = if (s.serverState == UsbServerState.CONNECTED) "Windows Companion (USB)" else "",
      peerAddress = s.companionAddress,
      connectionDurationSec = s.sessionDurationSeconds,
      txRateHz = 0.0,
      reconnecting = false
    )
  }
}
