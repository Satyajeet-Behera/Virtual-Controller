package com.example.bluetooth

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.BondPadContainer
import com.example.R
import com.example.protocol.BondPadProtocol
import com.example.transport.TransportType
import com.example.usb.UsbConnectionActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Android Bluetooth Classic RFCOMM connection management screen (Phase 4).
 *
 * Allows enabling Bluetooth via OS dialog, requesting API-version-appropriate permissions,
 * selecting paired Windows PCs, optionally discovering nearby PCs (auto-stopping discovery on select),
 * authenticating with Windows' rotating 6-digit BPv1 challenge code, and safely switching transports.
 */
class BluetoothConnectionActivity : ComponentActivity() {

  private lateinit var tvStatusBanner: TextView
  private lateinit var tvAdapterBadge: TextView
  private lateinit var containerDevices: LinearLayout
  private lateinit var tvNoDevices: TextView
  private lateinit var tvSelectedPc: TextView
  private lateinit var etSessionCode: EditText
  private lateinit var tvTelemetry: TextView
  private lateinit var btnEnableBt: TextView
  private lateinit var btnGrantPerms: TextView
  private lateinit var btnDiscover: TextView
  private lateinit var btnConnect: TextView
  private lateinit var btnReconnect: TextView
  private lateinit var btnDisconnect: TextView
  private lateinit var chkAutoReconnect: CheckBox

  private var pendingDiscoveryAfterPermission = false

  private val permissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestMultiplePermissions()
  ) {
    BondPadContainer.bluetoothEngine.refreshAdapterAndPairedDevices(this)
    if (pendingDiscoveryAfterPermission) {
      pendingDiscoveryAfterPermission = false
      if (BluetoothPermissions.hasDiscoveryPermission(this)) {
        BondPadContainer.bluetoothEngine.startDiscovery(this)
      } else {
        Toast.makeText(this, getString(R.string.toast_bt_discovery_perm_denied), Toast.LENGTH_SHORT).show()
      }
    }
  }

  private val enableBluetoothLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult()
  ) {
    BondPadContainer.bluetoothEngine.refreshAdapterAndPairedDevices(this)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    WindowCompat.getInsetsController(window, window.decorView).apply {
      isAppearanceLightStatusBars = false
      isAppearanceLightNavigationBars = false
    }
    setContentView(R.layout.activity_bluetooth_connection)

    val root = findViewById<View>(R.id.root_bluetooth_connection)
    val basePad = (14 * resources.displayMetrics.density).toInt()
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
      val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
      v.setPadding(safe.left + basePad, safe.top + basePad, safe.right + basePad, safe.bottom + basePad)
      insets
    }

    tvStatusBanner = findViewById(R.id.tv_bt_status_banner)
    tvAdapterBadge = findViewById(R.id.tv_bt_adapter_badge)
    containerDevices = findViewById(R.id.container_bt_devices)
    tvNoDevices = findViewById(R.id.tv_bt_no_devices)
    tvSelectedPc = findViewById(R.id.tv_bt_selected_pc)
    etSessionCode = findViewById(R.id.et_bt_session_code)
    tvTelemetry = findViewById(R.id.tv_bt_telemetry)
    btnEnableBt = findViewById(R.id.btn_bt_enable)
    btnGrantPerms = findViewById(R.id.btn_bt_grant_perms)
    btnDiscover = findViewById(R.id.btn_bt_discover)
    btnConnect = findViewById(R.id.btn_bt_connect)
    btnReconnect = findViewById(R.id.btn_bt_reconnect)
    btnDisconnect = findViewById(R.id.btn_bt_disconnect)
    chkAutoReconnect = findViewById(R.id.chk_bt_auto_reconnect)

    findViewById<ImageButton>(R.id.btn_bt_back).setOnClickListener { finish() }

    findViewById<View>(R.id.btn_switch_to_usb).setOnClickListener {
      BondPadContainer.bluetoothEngine.stopDiscovery(this)
      BondPadContainer.transportManager.selectTransport(TransportType.USB, disconnectPreviousIfConnected = false)
      startActivity(Intent(this, UsbConnectionActivity::class.java))
      finish()
    }

    findViewById<View>(R.id.btn_open_bt_settings).setOnClickListener {
      try {
        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
      } catch (_: Exception) {
        Toast.makeText(this, getString(R.string.toast_bt_settings_unavailable), Toast.LENGTH_LONG).show()
      }
    }

    findViewById<View>(R.id.btn_bt_refresh_paired).setOnClickListener {
      BondPadContainer.bluetoothEngine.refreshAdapterAndPairedDevices(this)
    }

    btnEnableBt.setOnClickListener {
      val missing = BluetoothPermissions.missingPermissions(this, BluetoothPermissions.requiredConnectPermissions())
      if (missing.isNotEmpty()) {
        permissionLauncher.launch(missing)
      } else {
        try {
          enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: SecurityException) {
          Toast.makeText(this, getString(R.string.toast_bt_perm_required), Toast.LENGTH_SHORT).show()
        }
      }
    }

    btnGrantPerms.setOnClickListener {
      val missing = BluetoothPermissions.missingPermissions(this, BluetoothPermissions.requiredConnectPermissions())
      if (missing.isEmpty()) {
        Toast.makeText(this, getString(R.string.toast_bt_perms_granted), Toast.LENGTH_SHORT).show()
        BondPadContainer.bluetoothEngine.refreshAdapterAndPairedDevices(this)
      } else {
        permissionLauncher.launch(missing)
      }
    }

    btnDiscover.setOnClickListener {
      val snap = BondPadContainer.bluetoothEngine.snapshot.value
      if (snap.isDiscovering) {
        BondPadContainer.bluetoothEngine.stopDiscovery(this)
        return@setOnClickListener
      }
      val missing = BluetoothPermissions.missingPermissions(this, BluetoothPermissions.requiredDiscoveryPermissions())
      if (missing.isNotEmpty()) {
        pendingDiscoveryAfterPermission = true
        permissionLauncher.launch(missing)
      } else {
        BondPadContainer.bluetoothEngine.startDiscovery(this)
      }
    }

    btnConnect.setOnClickListener {
      val peer = BondPadContainer.bluetoothEngine.snapshot.value.selectedDevice
      if (peer == null) {
        Toast.makeText(this, getString(R.string.toast_bt_select_pc_first), Toast.LENGTH_SHORT).show()
        return@setOnClickListener
      }
      val code = etSessionCode.text?.toString()?.trim().orEmpty()
      // Safely switch Android active transport to BLUETOOTH before connecting (never dual-active).
      BondPadContainer.transportManager.selectTransport(TransportType.BLUETOOTH, disconnectPreviousIfConnected = true)
      BondPadContainer.bluetoothEngine.connect(this, peer, code)
    }

    btnReconnect.setOnClickListener {
      val code = etSessionCode.text?.toString()?.trim().orEmpty()
      BondPadContainer.transportManager.selectTransport(TransportType.BLUETOOTH, disconnectPreviousIfConnected = true)
      BondPadContainer.bluetoothEngine.reconnect(this, code.ifBlank { null })
    }

    btnDisconnect.setOnClickListener {
      BluetoothSessionService.stop(this)
      BondPadContainer.bluetoothEngine.disconnect("Disconnected by user", allowAutoReconnect = false)
    }

    val settingsRepo = BondPadContainer.settingsRepository(this)
    chkAutoReconnect.isChecked = settingsRepo.current.bluetoothAutoReconnect
    BondPadContainer.bluetoothEngine.setAutoReconnectEnabled(settingsRepo.current.bluetoothAutoReconnect)
    chkAutoReconnect.setOnCheckedChangeListener { _, checked ->
      settingsRepo.setBluetoothAutoReconnect(checked)
      BondPadContainer.bluetoothEngine.setAutoReconnectEnabled(checked)
    }

    BondPadContainer.bluetoothEngine.attachContext(this)

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch {
          BondPadContainer.bluetoothEngine.snapshot.collect { snap ->
            renderSnapshot(snap)
          }
        }
        launch {
          while (true) {
            delay(1_000L)
            val s = BondPadContainer.bluetoothEngine.snapshot.value
            if (s.state == BluetoothConnectionState.CONNECTED) {
              renderTelemetry(s)
            }
          }
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    BondPadContainer.bluetoothEngine.refreshAdapterAndPairedDevices(this)
  }

  override fun onPause() {
    super.onPause()
    // Stop scanning when leaving screen to protect battery life.
    BondPadContainer.bluetoothEngine.stopDiscovery(this)
  }

  private fun renderSnapshot(snap: BluetoothSessionSnapshot) {
    tvStatusBanner.text = snap.statusMessage
    tvStatusBanner.setTextColor(
      ContextCompat.getColor(
        this,
        when (snap.state) {
          BluetoothConnectionState.CONNECTED -> R.color.xbox_green_bright
          BluetoothConnectionState.ERROR, BluetoothConnectionState.UNAVAILABLE -> R.color.text_primary
          else -> R.color.text_secondary
        }
      )
    )

    tvAdapterBadge.text = when {
      !snap.hardwareSupported -> "NO BT HARDWARE"
      !snap.adapterEnabled -> "BLUETOOTH OFF"
      !snap.hasConnectPermission -> "PERMISSION NEEDED"
      snap.state == BluetoothConnectionState.CONNECTED -> "RFCOMM CONNECTED"
      snap.isDiscovering -> "SCANNING..."
      else -> "ADAPTER READY"
    }
    tvAdapterBadge.setTextColor(
      ContextCompat.getColor(
        this,
        if (snap.state == BluetoothConnectionState.CONNECTED || (snap.adapterEnabled && snap.hasConnectPermission)) {
          R.color.xbox_green_bright
        } else {
          R.color.text_secondary
        }
      )
    )

    btnEnableBt.isEnabled = snap.hardwareSupported && !snap.adapterEnabled
    btnEnableBt.alpha = if (btnEnableBt.isEnabled) 1f else 0.45f
    btnGrantPerms.visibility = if (snap.hasConnectPermission) View.GONE else View.VISIBLE
    btnDiscover.text = if (snap.isDiscovering) getString(R.string.btn_stop_discovery) else getString(R.string.btn_discover_devices)

    val connected = snap.state == BluetoothConnectionState.CONNECTED
    btnDisconnect.isEnabled = connected || snap.state == BluetoothConnectionState.RECONNECTING
    btnDisconnect.alpha = if (btnDisconnect.isEnabled) 1f else 0.45f

    // Start foreground service ONLY while a real authenticated Bluetooth session is active.
    if (connected) {
      BluetoothSessionService.start(this, snap.selectedDevice?.name ?: "Windows PC")
    } else if (snap.state == BluetoothConnectionState.DISCONNECTED || snap.state == BluetoothConnectionState.ADAPTER_DISABLED) {
      BluetoothSessionService.stop(this)
    }

    tvSelectedPc.text = snap.selectedDevice?.let {
      val badge = if (it.isPaired) "PAIRED" else "NOT PAIRED"
      "SELECTED PC: ${it.name} (${it.address}) [$badge]"
    } ?: "SELECTED PC: None"

    renderDeviceList(snap)
    renderTelemetry(snap)
  }

  private fun renderDeviceList(snap: BluetoothSessionSnapshot) {
    containerDevices.removeAllViews()
    val allDevices = (snap.pairedDevices + snap.discoveredDevices.filter { d ->
      snap.pairedDevices.none { p -> p.address == d.address }
    })

    if (allDevices.isEmpty()) {
      tvNoDevices.visibility = View.VISIBLE
      return
    }
    tvNoDevices.visibility = View.GONE

    val padH = (12 * resources.displayMetrics.density).toInt()
    val padV = (10 * resources.displayMetrics.density).toInt()
    val marginB = (6 * resources.displayMetrics.density).toInt()

    allDevices.forEach { peer ->
      val isSelected = snap.selectedDevice?.address == peer.address
      val row = TextView(this).apply {
        val roleTag = when {
          peer.isPaired && peer.isLikelyComputer -> "PAIRED PC"
          peer.isPaired -> "PAIRED"
          else -> "UNPAIRED"
        }
        val rssiPart = peer.rssiDbm?.let { "  •  ${it} dBm" }.orEmpty()
        text = "${peer.name}\n${peer.address}  •  $roleTag$rssiPart"
        textSize = 11f
        setPadding(padH, padV, padH, padV)
        setTextColor(
          ContextCompat.getColor(
            this@BluetoothConnectionActivity,
            if (isSelected) R.color.xbox_green_bright else R.color.text_primary
          )
        )
        setBackgroundResource(if (isSelected) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
        isClickable = true
        isFocusable = true
        setOnClickListener {
          BondPadContainer.bluetoothEngine.selectDevice(this@BluetoothConnectionActivity, peer)
        }
      }
      val lp = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = marginB }
      containerDevices.addView(row, lp)
    }
  }

  private fun renderTelemetry(snap: BluetoothSessionSnapshot) {
    val durationSec = if (snap.state == BluetoothConnectionState.CONNECTED && snap.connectedSinceMs > 0L) {
      ((System.currentTimeMillis() - snap.connectedSinceMs) / 1000L).coerceAtLeast(0L)
    } else {
      0L
    }
    val mm = durationSec / 60L
    val ss = durationSec % 60L
    val activeTransport = BondPadContainer.transportManager.getSelectedTransportType().name
    val signalInfo = snap.selectedDevice?.rssiDbm?.let { "$it dBm (last discovery)" } ?: "N/A (RFCOMM active)"

    tvTelemetry.text = buildString {
      appendLine("Active Transport:  $activeTransport")
      appendLine("BT Session State:  ${snap.state.name}")
      appendLine("SPP Service UUID:  ${BondPadProtocol.BLUETOOTH_SPP_UUID}")
      appendLine("RFCOMM Security:   Encrypted + Authenticated")
      appendLine("Session ID:        ${snap.sessionIdHex}")
      appendLine("Duration:          %02d:%02d".format(mm, ss))
      appendLine("TX Packet Rate:    %.1f Hz".format(snap.txRateHz))
      appendLine("Total TX Packets:  ${snap.txPackets}")
      appendLine("Latest Sequence:   ${snap.lastSequence}")
      appendLine("Signal / RSSI:     $signalInfo")
      append("Auto-Reconnect:    ${if (snap.autoReconnectEnabled) "Enabled" else "Off"}")
    }
  }
}
