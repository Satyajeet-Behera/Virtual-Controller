package com.example.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.example.input.ControllerState
import com.example.protocol.BondPadProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class BluetoothConnectionState {
  UNAVAILABLE,
  ADAPTER_DISABLED,
  PERMISSION_REQUIRED,
  DISCONNECTED,
  CONNECTING,
  HANDSHAKING,
  CONNECTED,
  RECONNECTING,
  ERROR
}

data class BluetoothPeerDevice(
  val name: String,
  val address: String,
  val isPaired: Boolean,
  val isLikelyComputer: Boolean,
  val rssiDbm: Int? = null
)

data class BluetoothSessionSnapshot(
  val hardwareSupported: Boolean = false,
  val adapterEnabled: Boolean = false,
  val hasConnectPermission: Boolean = false,
  val hasDiscoveryPermission: Boolean = false,
  val isDiscovering: Boolean = false,
  val state: BluetoothConnectionState = BluetoothConnectionState.DISCONNECTED,
  val pairedDevices: List<BluetoothPeerDevice> = emptyList(),
  val discoveredDevices: List<BluetoothPeerDevice> = emptyList(),
  val selectedDevice: BluetoothPeerDevice? = null,
  val statusMessage: String = "Select a paired Windows PC and enter the 6-digit Bluetooth code from BOND PAD Companion.",
  val sessionIdHex: String = "—",
  val txPackets: Long = 0L,
  val txRateHz: Double = 0.0,
  val lastSequence: Long = 0L,
  val connectedSinceMs: Long = 0L,
  val autoReconnectEnabled: Boolean = false,
  val reconnectAttempts: Int = 0
)

/**
 * Android Bluetooth Classic RFCOMM client engine (API 27 through Android 15+).
 *
 * Security & battery rules:
 * - Uses strictly secure RFCOMM sockets ([BluetoothDevice.createRfcommSocketToServiceRecord])
 *   matching SPP UUID 00001101-0000-1000-8000-00805F9B34FB — NEVER falls back to insecure RFCOMM.
 * - Never enables Bluetooth silently or bypasses OS pairing dialogs.
 * - Immediately cancels Bluetooth discovery when a device is selected or connection starts.
 * - Cleans up receivers, sockets, and sessions cleanly on disconnect or when OS Bluetooth turns off.
 */
class BluetoothRfcommEngine {

  private val executor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "BondPad-BT-Control").apply { isDaemon = true }
  }
  private val connectInFlight = AtomicBoolean(false)

  private val _snapshot = MutableStateFlow(BluetoothSessionSnapshot())
  val snapshot: StateFlow<BluetoothSessionSnapshot> = _snapshot.asStateFlow()

  @Volatile
  private var appContext: Context? = null

  @Volatile
  private var activeSocket: BluetoothSocket? = null

  @Volatile
  private var activeSession: BluetoothProtocolSession? = null

  @Volatile
  private var lastSessionCode: String = ""

  @Volatile
  private var receiverRegistered: Boolean = false

  @Volatile
  private var stateChangeCallback: (() -> Unit)? = null

  private val btReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      when (intent.action) {
        BluetoothAdapter.ACTION_STATE_CHANGED -> {
          val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
          if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
            disconnect("Bluetooth was turned off in Android settings.", allowAutoReconnect = false)
            refreshAdapterAndPairedDevices(context)
          } else if (state == BluetoothAdapter.STATE_ON) {
            refreshAdapterAndPairedDevices(context)
          }
        }

        BluetoothDevice.ACTION_FOUND -> {
          val device = getParcelableDevice(intent) ?: return
          val rssiRaw = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
          val rssi = if (rssiRaw == Short.MIN_VALUE) null else rssiRaw.toInt()
          onDiscoveredDevice(context, device, rssi)
        }

        BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
          updateSnapshot { it.copy(isDiscovering = false) }
        }
      }
    }
  }

  fun setStateChangeCallback(callback: () -> Unit) {
    stateChangeCallback = callback
  }

  fun attachContext(context: Context) {
    val appCtx = context.applicationContext
    appContext = appCtx
    registerReceiverIfNeeded(appCtx)
    refreshAdapterAndPairedDevices(appCtx)
  }

  fun isConnected(): Boolean = activeSession?.isAuthenticated() == true

  fun onControllerStateUpdated(state: ControllerState) {
    activeSession?.submitControllerState(state)
  }

  fun setAutoReconnectEnabled(enabled: Boolean) {
    updateSnapshot { it.copy(autoReconnectEnabled = enabled) }
  }

  @SuppressLint("MissingPermission")
  fun refreshAdapterAndPairedDevices(context: Context) {
    val appCtx = context.applicationContext
    appContext = appCtx
    registerReceiverIfNeeded(appCtx)

    val adapter = getBluetoothAdapter(appCtx)
    if (adapter == null) {
      updateSnapshot {
        it.copy(
          hardwareSupported = false,
          adapterEnabled = false,
          state = BluetoothConnectionState.UNAVAILABLE,
          statusMessage = "Bluetooth Classic hardware is not available on this device."
        )
      }
      return
    }

    val hasConnect = BluetoothPermissions.hasConnectPermission(appCtx)
    val hasDiscovery = BluetoothPermissions.hasDiscoveryPermission(appCtx)
    val enabled = try {
      adapter.isEnabled
    } catch (_: SecurityException) {
      false
    }

    if (!enabled) {
      updateSnapshot {
        it.copy(
          hardwareSupported = true,
          adapterEnabled = false,
          hasConnectPermission = hasConnect,
          hasDiscoveryPermission = hasDiscovery,
          pairedDevices = emptyList(),
          state = BluetoothConnectionState.ADAPTER_DISABLED,
          statusMessage = "Bluetooth is turned off. Tap Enable Bluetooth to open the Android Bluetooth prompt."
        )
      }
      return
    }

    if (!hasConnect) {
      updateSnapshot {
        it.copy(
          hardwareSupported = true,
          adapterEnabled = true,
          hasConnectPermission = false,
          hasDiscoveryPermission = hasDiscovery,
          pairedDevices = emptyList(),
          state = BluetoothConnectionState.PERMISSION_REQUIRED,
          statusMessage = "Bluetooth permission is required to view paired Windows PCs and connect."
        )
      }
      return
    }

    val paired = try {
      adapter.bondedDevices.orEmpty().map { dev ->
        BluetoothPeerDevice(
          name = dev.name?.takeIf { it.isNotBlank() } ?: "Unnamed Bluetooth Device",
          address = dev.address ?: "Unknown",
          isPaired = true,
          isLikelyComputer = isComputerDevice(dev)
        )
      }.sortedWith(compareByDescending<BluetoothPeerDevice> { it.isLikelyComputer }.thenBy { it.name })
    } catch (_: SecurityException) {
      emptyList()
    }

    updateSnapshot { cur ->
      val preservedSelection = cur.selectedDevice?.let { sel ->
        paired.firstOrNull { it.address == sel.address } ?: sel
      } ?: paired.firstOrNull { it.isLikelyComputer } ?: paired.firstOrNull()

      val nextState = if (isConnected()) {
        BluetoothConnectionState.CONNECTED
      } else if (cur.state == BluetoothConnectionState.CONNECTING ||
        cur.state == BluetoothConnectionState.HANDSHAKING ||
        cur.state == BluetoothConnectionState.RECONNECTING
      ) {
        cur.state
      } else {
        BluetoothConnectionState.DISCONNECTED
      }

      cur.copy(
        hardwareSupported = true,
        adapterEnabled = true,
        hasConnectPermission = true,
        hasDiscoveryPermission = hasDiscovery,
        pairedDevices = paired,
        selectedDevice = preservedSelection,
        state = nextState,
        statusMessage = if (isConnected()) {
          cur.statusMessage
        } else if (paired.isEmpty()) {
          "No paired Bluetooth devices found. Pair your Windows PC in Android Bluetooth settings first."
        } else {
          "Select your paired Windows PC, enter the 6-digit Bluetooth code from Windows, and tap Connect."
        }
      )
    }
  }

  @SuppressLint("MissingPermission")
  fun selectDevice(context: Context, peer: BluetoothPeerDevice) {
    // Battery optimization: immediately stop discovery once user selects a device.
    stopDiscovery(context)
    updateSnapshot {
      it.copy(
        selectedDevice = peer,
        statusMessage = if (peer.isPaired) {
          "Selected paired PC: ${peer.name} (${peer.address})"
        } else {
          "Selected ${peer.name} (${peer.address}) — pair this PC in Android Bluetooth settings before connecting."
        }
      )
    }
  }

  @SuppressLint("MissingPermission")
  fun startDiscovery(context: Context): Boolean {
    val appCtx = context.applicationContext
    registerReceiverIfNeeded(appCtx)
    val adapter = getBluetoothAdapter(appCtx) ?: return false
    if (!adapter.isEnabled || !BluetoothPermissions.hasDiscoveryPermission(appCtx)) {
      refreshAdapterAndPairedDevices(appCtx)
      return false
    }

    return try {
      if (adapter.isDiscovering) {
        adapter.cancelDiscovery()
      }
      val started = adapter.startDiscovery()
      updateSnapshot {
        it.copy(
          isDiscovering = started,
          discoveredDevices = emptyList(),
          statusMessage = if (started) {
            "Scanning nearby Bluetooth Classic devices... Tap a Windows PC to stop scanning."
          } else {
            "Could not start Bluetooth discovery."
          }
        )
      }
      started
    } catch (_: SecurityException) {
      false
    }
  }

  @SuppressLint("MissingPermission")
  fun stopDiscovery(context: Context) {
    val adapter = getBluetoothAdapter(context.applicationContext) ?: return
    if (!BluetoothPermissions.hasDiscoveryPermission(context.applicationContext)) return
    try {
      if (adapter.isDiscovering) {
        adapter.cancelDiscovery()
      }
    } catch (_: SecurityException) {
    }
    updateSnapshot { it.copy(isDiscovering = false) }
  }

  @SuppressLint("MissingPermission")
  fun connect(context: Context, peer: BluetoothPeerDevice, sessionCode: String) {
    val appCtx = context.applicationContext
    appContext = appCtx
    registerReceiverIfNeeded(appCtx)
    stopDiscovery(appCtx)

    if (!BluetoothPermissions.hasConnectPermission(appCtx)) {
      updateSnapshot {
        it.copy(
          state = BluetoothConnectionState.PERMISSION_REQUIRED,
          statusMessage = "Grant Bluetooth Connect permission first."
        )
      }
      return
    }

    val adapter = getBluetoothAdapter(appCtx)
    if (adapter == null || !adapter.isEnabled) {
      updateSnapshot {
        it.copy(
          state = BluetoothConnectionState.ADAPTER_DISABLED,
          statusMessage = "Enable Bluetooth before connecting."
        )
      }
      return
    }

    if (!peer.isPaired) {
      updateSnapshot {
        it.copy(
          state = BluetoothConnectionState.ERROR,
          statusMessage = "Level 1 security requires OS Bluetooth pairing first. Pair '${peer.name}' in Android Bluetooth settings."
        )
      }
      return
    }

    if (sessionCode.length != 6 || !sessionCode.all { it in '0'..'9' }) {
      updateSnapshot {
        it.copy(
          state = BluetoothConnectionState.ERROR,
          statusMessage = "Enter the 6-digit Bluetooth session code shown in BOND PAD Companion on Windows."
        )
      }
      return
    }

    if (!connectInFlight.compareAndSet(false, true)) {
      return
    }

    lastSessionCode = sessionCode
    executor.execute {
      try {
        disconnectInternal("Replacing previous Bluetooth connection", sendDisconnect = true)

        updateSnapshot {
          it.copy(
            selectedDevice = peer,
            state = BluetoothConnectionState.CONNECTING,
            statusMessage = "Opening secure RFCOMM socket to ${peer.name}..."
          )
        }

        val remoteDevice = adapter.getRemoteDevice(peer.address)
        if (remoteDevice.bondState != BluetoothDevice.BOND_BONDED) {
          updateSnapshot {
            it.copy(
              state = BluetoothConnectionState.ERROR,
              statusMessage = "${peer.name} is not bonded/paired at the OS level. Pair in Android Bluetooth settings first."
            )
          }
          return@execute
        }

        // STRICTLY SECURE RFCOMM — never fall back to createInsecureRfcommSocketToServiceRecord.
        val socket = remoteDevice.createRfcommSocketToServiceRecord(BondPadProtocol.BLUETOOTH_SPP_UUID)
        activeSocket = socket
        socket.connect()

        updateSnapshot {
          it.copy(
            state = BluetoothConnectionState.HANDSHAKING,
            statusMessage = "RFCOMM connected — verifying BOND PAD BPv1 session challenge..."
          )
        }

        val session = BluetoothProtocolSession(
          input = socket.inputStream,
          output = socket.outputStream,
          sessionCode = sessionCode,
          peerName = peer.name,
          peerAddress = peer.address,
          closeTransport = {
            try {
              socket.close()
            } catch (_: IOException) {
            }
          }
        )

        val (ok, message) = session.performHandshake()
        if (!ok) {
          try {
            socket.close()
          } catch (_: IOException) {
          }
          activeSocket = null
          updateSnapshot {
            it.copy(
              state = BluetoothConnectionState.ERROR,
              statusMessage = message
            )
          }
          return@execute
        }

        activeSession = session
        val metrics = session.currentMetrics()
        updateSnapshot {
          it.copy(
            state = BluetoothConnectionState.CONNECTED,
            statusMessage = message,
            sessionIdHex = "0x%06X".format(metrics.sessionId and 0xFFFFFFL),
            connectedSinceMs = metrics.connectedSinceMs,
            reconnectAttempts = 0
          )
        }

        session.startLoops(
          onMetricsUpdated = { m ->
            updateSnapshot { cur ->
              if (cur.state != BluetoothConnectionState.CONNECTED) cur
              else cur.copy(
                txPackets = m.txPackets,
                txRateHz = m.txRateHz,
                lastSequence = m.lastSequence
              )
            }
          },
          onDisconnected = { reason ->
            handleUnexpectedSessionLoss(reason)
          }
        )
      } catch (se: SecurityException) {
        updateSnapshot {
          it.copy(
            state = BluetoothConnectionState.PERMISSION_REQUIRED,
            statusMessage = "Bluetooth permission denied: ${se.message}"
          )
        }
      } catch (ioe: IOException) {
        try {
          activeSocket?.close()
        } catch (_: IOException) {
        }
        activeSocket = null
        updateSnapshot {
          it.copy(
            state = BluetoothConnectionState.ERROR,
            statusMessage = "Could not connect to ${peer.name} over RFCOMM. Ensure 'START BLUETOOTH SERVICE' is active on Windows (${ioe.message})."
          )
        }
      } finally {
        connectInFlight.set(false)
      }
    }
  }

  fun reconnect(context: Context, sessionCodeOverride: String? = null) {
    val cur = _snapshot.value
    val peer = cur.selectedDevice ?: return
    val code = sessionCodeOverride?.takeIf { it.isNotBlank() } ?: lastSessionCode
    connect(context, peer, code)
  }

  fun disconnect(reason: String = "Disconnected by user", allowAutoReconnect: Boolean = false) {
    executor.execute {
      disconnectInternal(reason, sendDisconnect = true)
      updateSnapshot {
        it.copy(
          state = if (it.adapterEnabled) BluetoothConnectionState.DISCONNECTED else BluetoothConnectionState.ADAPTER_DISABLED,
          statusMessage = reason,
          sessionIdHex = "—",
          txRateHz = 0.0,
          connectedSinceMs = 0L,
          reconnectAttempts = if (allowAutoReconnect) it.reconnectAttempts else 0
        )
      }
    }
  }

  fun dispose() {
    disconnect("Bluetooth transport disposed", allowAutoReconnect = false)
    val ctx = appContext
    if (ctx != null && receiverRegistered) {
      try {
        ctx.unregisterReceiver(btReceiver)
      } catch (_: IllegalArgumentException) {
      }
      receiverRegistered = false
    }
  }

  private fun handleUnexpectedSessionLoss(reason: String) {
    activeSession = null
    activeSocket = null

    val snap = _snapshot.value
    val shouldAutoReconnect = snap.autoReconnectEnabled &&
      snap.adapterEnabled &&
      snap.selectedDevice != null &&
      lastSessionCode.length == 6 &&
      snap.reconnectAttempts < 3

    if (shouldAutoReconnect) {
      val nextAttempt = snap.reconnectAttempts + 1
      updateSnapshot {
        it.copy(
          state = BluetoothConnectionState.RECONNECTING,
          statusMessage = "$reason Auto-reconnecting (attempt $nextAttempt/3)...",
          sessionIdHex = "—",
          txRateHz = 0.0,
          connectedSinceMs = 0L,
          reconnectAttempts = nextAttempt
        )
      }
      val ctx = appContext
      val peer = snap.selectedDevice
      if (ctx != null && peer != null) {
        executor.execute {
          try {
            Thread.sleep(1_500L)
          } catch (_: InterruptedException) {
            return@execute
          }
          if (_snapshot.value.state == BluetoothConnectionState.RECONNECTING) {
            connect(ctx, peer, lastSessionCode)
          }
        }
      }
    } else {
      updateSnapshot {
        it.copy(
          state = BluetoothConnectionState.DISCONNECTED,
          statusMessage = reason,
          sessionIdHex = "—",
          txRateHz = 0.0,
          connectedSinceMs = 0L
        )
      }
    }
  }

  private fun disconnectInternal(reason: String, sendDisconnect: Boolean) {
    val session = activeSession
    activeSession = null
    session?.disconnect(reason, sendDisconnectFrame = sendDisconnect)

    val socket = activeSocket
    activeSocket = null
    try {
      socket?.close()
    } catch (_: IOException) {
    }
  }

  @SuppressLint("MissingPermission")
  private fun onDiscoveredDevice(context: Context, device: BluetoothDevice, rssi: Int?) {
    if (!BluetoothPermissions.hasConnectPermission(context)) return
    val address = device.address ?: return
    val name = try {
      device.name?.takeIf { it.isNotBlank() } ?: "Bluetooth Device ($address)"
    } catch (_: SecurityException) {
      "Bluetooth Device ($address)"
    }
    val paired = try {
      device.bondState == BluetoothDevice.BOND_BONDED
    } catch (_: SecurityException) {
      false
    }
    val peer = BluetoothPeerDevice(
      name = name,
      address = address,
      isPaired = paired,
      isLikelyComputer = isComputerDevice(device),
      rssiDbm = rssi
    )

    updateSnapshot { cur ->
      val updated = cur.discoveredDevices.filterNot { it.address == address } + peer
      cur.copy(discoveredDevices = updated.sortedByDescending { it.isLikelyComputer })
    }
  }

  @SuppressLint("MissingPermission")
  private fun isComputerDevice(device: BluetoothDevice): Boolean {
    return try {
      device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER
    } catch (_: SecurityException) {
      false
    }
  }

  private fun registerReceiverIfNeeded(context: Context) {
    if (receiverRegistered) return
    val filter = IntentFilter().apply {
      addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
      addAction(BluetoothDevice.ACTION_FOUND)
      addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      context.registerReceiver(btReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
      @Suppress("UnspecifiedRegisterReceiverFlag")
      context.registerReceiver(btReceiver, filter)
    }
    receiverRegistered = true
  }

  private fun getBluetoothAdapter(context: Context): BluetoothAdapter? {
    val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    return manager?.adapter
  }

  @Suppress("DEPRECATION")
  private fun getParcelableDevice(intent: Intent): BluetoothDevice? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    } else {
      intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
    }
  }

  private fun updateSnapshot(transform: (BluetoothSessionSnapshot) -> BluetoothSessionSnapshot) {
    _snapshot.value = transform(_snapshot.value)
    stateChangeCallback?.invoke()
  }
}
