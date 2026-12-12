package com.example.usb

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.BondPadContainer
import com.example.R
import com.example.bluetooth.BluetoothSessionService
import com.example.protocol.BondPadProtocol
import com.example.transport.TransportType
import kotlinx.coroutines.launch

/**
 * Android USB Tethering & TCP Server configuration and monitoring screen (Phase 2).
 */
class UsbConnectionActivity : ComponentActivity() {

  private lateinit var tvStatusBanner: TextView
  private lateinit var tvPairingCodeDigits: TextView
  private lateinit var tvPairingExpiry: TextView
  private lateinit var tvTelemetryGrid: TextView
  private lateinit var btnToggleSession: TextView
  private lateinit var btnRotateCode: TextView
  private lateinit var spinnerInterface: Spinner
  private lateinit var etPort: EditText

  private var discoveredCandidates: List<NetworkInterfaceCandidate> = emptyList()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    val windowController = WindowCompat.getInsetsController(window, window.decorView)
    windowController.isAppearanceLightStatusBars = false
    windowController.isAppearanceLightNavigationBars = false

    setContentView(R.layout.activity_usb_connection)

    bindViews()
    applySafeAreaInsets()
    refreshNetworkInterfaces()
    wireActions()
    observeUsbSnapshot()
  }

  override fun onResume() {
    super.onResume()
    refreshNetworkInterfaces()
  }

  private fun bindViews() {
    tvStatusBanner = findViewById(R.id.tv_usb_status_banner)
    tvPairingCodeDigits = findViewById(R.id.tv_pairing_code_digits)
    tvPairingExpiry = findViewById(R.id.tv_pairing_expiry)
    tvTelemetryGrid = findViewById(R.id.tv_usb_telemetry_grid)
    btnToggleSession = findViewById(R.id.btn_toggle_usb_session)
    btnRotateCode = findViewById(R.id.btn_rotate_code)
    spinnerInterface = findViewById(R.id.spinner_usb_interface)
    etPort = findViewById(R.id.et_server_port)
  }

  private fun applySafeAreaInsets() {
    val root = findViewById<View>(R.id.root_usb_connection)
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
      val safe = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
      insets
    }
  }

  private fun wireActions() {
    findViewById<ImageButton>(R.id.btn_usb_back).setOnClickListener { finish() }

    findViewById<View>(R.id.btn_open_tether_settings).setOnClickListener {
      openAndroidTetheringSettings()
    }

    findViewById<View>(R.id.btn_refresh_interfaces).setOnClickListener {
      refreshNetworkInterfaces()
      Toast.makeText(this, R.string.toast_interfaces_refreshed, Toast.LENGTH_SHORT).show()
    }

    btnRotateCode.setOnClickListener {
      val rotated = BondPadContainer.usbServerEngine.rotatePairingCode()
      if (rotated == null) {
        Toast.makeText(this, R.string.toast_start_session_first, Toast.LENGTH_SHORT).show()
      }
    }

    btnToggleSession.setOnClickListener {
      val currentState = BondPadContainer.usbServerEngine.snapshot.value.serverState
      if (currentState == UsbServerState.STOPPED || currentState == UsbServerState.ERROR) {
        initiateStartSession()
      } else {
        UsbSessionService.stop(this)
      }
    }
  }

  private fun refreshNetworkInterfaces() {
    discoveredCandidates = UsbNetworkDiscovery.discoverCandidates()
    val labels = if (discoveredCandidates.isEmpty()) {
      listOf(getString(R.string.no_usb_interface_detected))
    } else {
      discoveredCandidates.map { it.summaryLabel() }
    }

    val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
      setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    }
    spinnerInterface.adapter = adapter
    renderSnapshot(BondPadContainer.usbServerEngine.snapshot.value)
  }

  private fun initiateStartSession() {
    val portText = etPort.text.toString().trim()
    val port = portText.toIntOrNull()
    if (port == null || port !in 1024..65535) {
      Toast.makeText(this, R.string.toast_invalid_port, Toast.LENGTH_SHORT).show()
      return
    }

    refreshNetworkInterfaces()
    if (discoveredCandidates.isNotEmpty()) {
      BluetoothSessionService.stop(this)
      BondPadContainer.transportManager.selectTransport(TransportType.USB, disconnectPreviousIfConnected = true)
      val selectedIndex = spinnerInterface.selectedItemPosition
        .coerceIn(0, discoveredCandidates.lastIndex)
      val candidate = discoveredCandidates[selectedIndex]
      UsbSessionService.start(
        context = this,
        interfaceName = candidate.interfaceName,
        bindIp = candidate.ipv4Address,
        port = port,
        wildcardFallback = false
      )
      return
    }

    // Explicit user confirmation required before listening on 0.0.0.0 fallback.
    AlertDialog.Builder(this)
      .setTitle(R.string.dialog_wildcard_title)
      .setMessage(R.string.dialog_wildcard_message)
      .setPositiveButton(R.string.btn_confirm_wildcard) { _, _ ->
        BluetoothSessionService.stop(this)
        BondPadContainer.transportManager.selectTransport(TransportType.USB, disconnectPreviousIfConnected = true)
        UsbSessionService.start(
          context = this,
          interfaceName = "all-ipv4 (fallback)",
          bindIp = "0.0.0.0",
          port = port,
          wildcardFallback = true
        )
      }
      .setNegativeButton(R.string.btn_open_tether_settings) { _, _ ->
        openAndroidTetheringSettings()
      }
      .setNeutralButton(android.R.string.cancel, null)
      .show()
  }

  private fun openAndroidTetheringSettings() {
    val candidates = listOf(
      Intent("android.settings.TETHER_SETTINGS"),
      Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
      Intent(Settings.ACTION_WIRELESS_SETTINGS),
      Intent(Settings.ACTION_SETTINGS)
    )
    for (intent in candidates) {
      if (runCatching { startActivity(intent) }.isSuccess) {
        return
      }
    }
    Toast.makeText(this, R.string.toast_tether_settings_unavailable, Toast.LENGTH_LONG).show()
  }

  private fun observeUsbSnapshot() {
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        BondPadContainer.usbServerEngine.snapshot.collect { snap ->
          renderSnapshot(snap)
        }
      }
    }
  }

  private fun renderSnapshot(snap: UsbSessionSnapshot) {
    val active = snap.serverState != UsbServerState.STOPPED && snap.serverState != UsbServerState.ERROR
    val bestUsb = UsbNetworkDiscovery.bestUsbCandidate(discoveredCandidates)

    tvStatusBanner.text = snap.statusMessage

    if (active && snap.pairingCode.length == 6) {
      tvPairingCodeDigits.text = "${snap.pairingCode.substring(0, 3)} ${snap.pairingCode.substring(3, 6)}"
      tvPairingExpiry.text = if (snap.serverState == UsbServerState.CONNECTED) {
        getString(R.string.pairing_authenticated_session)
      } else if (snap.pairingSecondsRemaining > 0) {
        getString(R.string.pairing_expires_in_fmt, snap.pairingSecondsRemaining)
      } else {
        getString(R.string.pairing_code_expired)
      }
    } else {
      tvPairingCodeDigits.text = "--- ---"
      tvPairingExpiry.text = getString(R.string.pairing_code_inactive)
    }

    btnToggleSession.text = getString(
      if (active) R.string.btn_stop_usb_session else R.string.btn_start_usb_session
    )
    btnToggleSession.setBackgroundResource(
      if (active) R.drawable.bg_button_reset else R.drawable.bg_button_accent
    )
    btnToggleSession.setTextColor(
      ContextCompat.getColor(
        this,
        if (active) R.color.danger_text else R.color.xbox_green_bright
      )
    )
    etPort.isEnabled = !active
    spinnerInterface.isEnabled = !active

    val usbStatus = when {
      snap.serverState == UsbServerState.CONNECTED -> "Connected (Active USB TCP)"
      bestUsb != null -> "USB Tethering Adapter Detected"
      else -> "Not Detected — Enable USB Tethering"
    }
    val tetherStatus = if (bestUsb != null) {
      "Active (${bestUsb.interfaceName})"
    } else if (snap.isWildcardFallback && active) {
      "Fallback Mode (All IPv4)"
    } else {
      "Inactive"
    }
    val ifaceName = if (active) snap.interfaceName else (bestUsb?.interfaceName ?: "None")
    val phoneIp = if (active) snap.bindIpAddress else (bestUsb?.ipv4Address ?: "Not assigned")
    val tcpStatus = when (snap.serverState) {
      UsbServerState.STOPPED -> "Stopped"
      UsbServerState.LISTENING -> "Listening on port ${snap.port}"
      UsbServerState.AWAITING_PAIRING -> "Handshake in progress (port ${snap.port})"
      UsbServerState.CONNECTED -> "Streaming ~120 Hz (port ${snap.port})"
      UsbServerState.ERROR -> "Error"
    }
    val companionStatus = if (snap.serverState == UsbServerState.CONNECTED) {
      "Connected (${snap.companionAddress})"
    } else {
      snap.companionAddress
    }

    val mins = snap.sessionDurationSeconds / 60
    val secs = snap.sessionDurationSeconds % 60
    val durationFormatted = String.format("%02d:%02d", mins, secs)

    tvTelemetryGrid.text = buildString {
      appendLine("USB Status:        $usbStatus")
      appendLine("Tethering Status:  $tetherStatus")
      appendLine("Phone Interface:   $ifaceName")
      appendLine("Phone IPv4:        $phoneIp")
      appendLine("TCP Server:        $tcpStatus")
      appendLine("Windows Companion: $companionStatus")
      appendLine("Pairing Status:    ${snap.pairingStatus}")
      appendLine("Packets Sent:      ${snap.packetsTransmitted}")
      append("Session Duration:  $durationFormatted")
    }
  }
}
