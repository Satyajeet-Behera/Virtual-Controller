package com.example.transport

import com.example.input.ControllerState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class TransportType {
  LOCAL_TEST,
  USB,
  BLUETOOTH
}

enum class TransportAvailability {
  ACTIVE_LOCAL,
  READY,
  COMING_IN_FUTURE_PHASE
}

data class TransportDescriptor(
  val type: TransportType,
  val title: String,
  val subtitle: String,
  val availability: TransportAvailability
)

data class TransportStatus(
  val type: TransportType,
  val isConnected: Boolean,
  val statusLabel: String,
  val peerName: String = "",
  val peerAddress: String = "",
  val connectionDurationSec: Long = 0L,
  val txRateHz: Double = 0.0,
  val reconnecting: Boolean = false
)

/**
 * Modular transport contract shared across USB TCP (Phase 2) and Bluetooth Classic RFCOMM (Phase 4).
 * Provides unified lifecycle, status, and controller-state dispatch without duplicating input mapping.
 */
interface ControllerTransport {
  val descriptor: TransportDescriptor
  fun isConnected(): Boolean
  fun onStateUpdated(state: ControllerState)
  fun sendControllerState(state: ControllerState) = onStateUpdated(state)
  fun disconnect(reason: String = "Disconnected by user") {}
  fun getTransportStatus(): TransportStatus = TransportStatus(
    type = descriptor.type,
    isConnected = isConnected(),
    statusLabel = if (isConnected()) "Connected" else "Disconnected"
  )
  fun dispose() {
    disconnect("Disposed")
  }
}

/**
 * Phase 1 local-only diagnostic transport. Does not open sockets, USB endpoints,
 * or Bluetooth adapters.
 */
class LocalTestTransport : ControllerTransport {
  override val descriptor = TransportDescriptor(
    type = TransportType.LOCAL_TEST,
    title = "Local Test Mode",
    subtitle = "On-device touchscreen input engine active",
    availability = TransportAvailability.ACTIVE_LOCAL
  )

  override fun isConnected(): Boolean = false

  override fun onStateUpdated(state: ControllerState) {
    // Operates locally without external host transmission.
  }
}

data class ConnectionSummary(
  val appStatus: String,
  val connectionStatus: String,
  val currentMode: String,
  val futureTransports: List<TransportDescriptor>
)

data class TransportSelectionSnapshot(
  val selectedTransport: TransportType,
  val activeStatus: TransportStatus,
  val usbStatus: TransportStatus,
  val bluetoothStatus: TransportStatus
)

/**
 * Coordinates USB and Bluetooth transports on Android with strict single-active-source enforcement.
 *
 * Switching transports safely:
 * 1. Sends a neutral controller state to the previous transport if it was connected.
 * 2. Stops dispatching controller updates to the previous transport.
 * 3. Updates the selected transport so only ONE transport receives controller inputs at a time.
 */
class TransportManager(
  private val usbTransport: ControllerTransport = LocalTestTransport(),
  private val bluetoothTransport: ControllerTransport = LocalTestTransport(),
  initialSelection: TransportType = TransportType.USB
) {
  private val lock = Any()

  @Volatile
  private var selectedType: TransportType = initialSelection

  private val _selection = MutableStateFlow(buildSnapshot())
  val selection: StateFlow<TransportSelectionSnapshot> = _selection.asStateFlow()

  val summary: ConnectionSummary
    get() {
      val active = transportFor(selectedType)
      val usbReady = usbTransport !is LocalTestTransport
      val btReady = bluetoothTransport !is LocalTestTransport
      val future = if (!usbReady && !btReady) {
        listOf(
          TransportDescriptor(
            type = TransportType.USB,
            title = "USB Tethering (TCP)",
            subtitle = "Wired PC transport",
            availability = TransportAvailability.COMING_IN_FUTURE_PHASE
          ),
          TransportDescriptor(
            type = TransportType.BLUETOOTH,
            title = "Bluetooth Classic (RFCOMM)",
            subtitle = "Wireless PC transport",
            availability = TransportAvailability.COMING_IN_FUTURE_PHASE
          )
        )
      } else {
        listOf(usbTransport.descriptor, bluetoothTransport.descriptor)
      }
      return ConnectionSummary(
        appStatus = "Ready",
        connectionStatus = if (active.isConnected()) "Connected" else "Not connected",
        currentMode = when {
          !usbReady && !btReady -> "Local test mode"
          selectedType == TransportType.BLUETOOTH -> "Bluetooth Classic (RFCOMM)"
          selectedType == TransportType.USB -> "USB Tethering (TCP)"
          else -> "Local test mode"
        },
        futureTransports = future
      )
    }

  fun getSelectedTransportType(): TransportType = selectedType

  fun selectTransport(
    target: TransportType,
    disconnectPreviousIfConnected: Boolean = false
  ) {
    synchronized(lock) {
      if (selectedType == target) {
        _selection.value = buildSnapshot()
        return
      }

      val previous = transportFor(selectedType)
      if (previous.isConnected()) {
        // Guarantee neutral controls before ceasing transmission on the outgoing transport.
        previous.sendControllerState(ControllerState.NEUTRAL)
        if (disconnectPreviousIfConnected) {
          previous.disconnect("Switched transport to $target")
        }
      }

      selectedType = target
      _selection.value = buildSnapshot()
    }
  }

  fun refreshStatus() {
    _selection.value = buildSnapshot()
  }

  fun dispatchState(state: ControllerState) {
    // Strictly single active transport — never send simultaneously to both USB and Bluetooth.
    transportFor(selectedType).sendControllerState(state)
  }

  fun releaseAllControlsOnActive() {
    transportFor(selectedType).sendControllerState(ControllerState.NEUTRAL)
  }

  fun isExternalHostConnected(): Boolean = transportFor(selectedType).isConnected()

  fun activeTransport(): ControllerTransport = transportFor(selectedType)

  private fun transportFor(type: TransportType): ControllerTransport = when (type) {
    TransportType.USB -> usbTransport
    TransportType.BLUETOOTH -> bluetoothTransport
    TransportType.LOCAL_TEST -> LocalTestTransport()
  }

  private fun buildSnapshot(): TransportSelectionSnapshot {
    val usbStat = usbTransport.getTransportStatus()
    val btStat = bluetoothTransport.getTransportStatus()
    val activeStat = when (selectedType) {
      TransportType.USB -> usbStat
      TransportType.BLUETOOTH -> btStat
      TransportType.LOCAL_TEST -> TransportStatus(TransportType.LOCAL_TEST, false, "Local test mode")
    }
    return TransportSelectionSnapshot(
      selectedTransport = selectedType,
      activeStatus = activeStat,
      usbStatus = usbStat,
      bluetoothStatus = btStat
    )
  }
}
