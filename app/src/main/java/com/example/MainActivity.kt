package com.example

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.bluetooth.BluetoothConnectionActivity
import com.example.bluetooth.BluetoothConnectionState
import com.example.bluetooth.BluetoothSessionSnapshot
import com.example.transport.TransportType
import com.example.ui.controller.XboxControllerView
import com.example.ui.settings.SettingsActivity
import com.example.ui.testmode.TestModeActivity
import com.example.usb.UsbConnectionActivity
import com.example.usb.UsbServerState
import com.example.usb.UsbSessionSnapshot
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

  private lateinit var controllerView: XboxControllerView
  private lateinit var topCenterDock: View
  private lateinit var tvConnectionPill: TextView
  private var connectionDialog: Dialog? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    configureDarkSystemBars()
    setContentView(R.layout.activity_main)

    controllerView = findViewById(R.id.xbox_controller_view)
    topCenterDock = findViewById(R.id.top_center_dock)
    tvConnectionPill = findViewById(R.id.tv_connection_pill)
    val btnConnectionStatus = findViewById<View>(R.id.btn_connection_status)
    val btnOpenTestMode = findViewById<View>(R.id.btn_open_test_mode)
    val btnOpenSettings = findViewById<ImageButton>(R.id.btn_open_settings)

    controllerView.attachStateStore(BondPadContainer.stateStore)

    applySafeAreaInsets()
    observeSettingsAndTransportStatus()

    btnConnectionStatus.setOnClickListener { showConnectionStatusDialog() }
    btnOpenTestMode.setOnClickListener {
      controllerView.resetAllInputs()
      startActivity(Intent(this, TestModeActivity::class.java))
    }
    btnOpenSettings.setOnClickListener {
      controllerView.resetAllInputs()
      startActivity(Intent(this, SettingsActivity::class.java))
    }
  }

  override fun onPause() {
    super.onPause()
    controllerView.resetAllInputs()
  }

  override fun onDestroy() {
    connectionDialog?.dismiss()
    connectionDialog = null
    super.onDestroy()
  }

  private fun configureDarkSystemBars() {
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    controller.isAppearanceLightStatusBars = false
    controller.isAppearanceLightNavigationBars = false
  }

  private fun applySafeAreaInsets() {
    val root = findViewById<View>(R.id.root_controller_container)
    val baseDockTopMargin = (8 * resources.displayMetrics.density).toInt()

    ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
      val safe = windowInsets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      controllerView.updateSafeInsets(safe.left, safe.top, safe.right, safe.bottom)
      topCenterDock.updateLayoutParams<ViewGroup.MarginLayoutParams> {
        topMargin = safe.top + baseDockTopMargin
      }
      windowInsets
    }
  }

  private fun observeSettingsAndTransportStatus() {
    val repo = BondPadContainer.settingsRepository(this)
    controllerView.applySettings(repo.current)
    BondPadContainer.bluetoothEngine.setAutoReconnectEnabled(repo.current.bluetoothAutoReconnect)

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch {
          repo.settings.collect { updated ->
            controllerView.applySettings(updated)
            BondPadContainer.bluetoothEngine.setAutoReconnectEnabled(updated.bluetoothAutoReconnect)
          }
        }
        launch {
          BondPadContainer.usbServerEngine.snapshot.collect { usbSnap ->
            updateTopPill(usbSnap, BondPadContainer.bluetoothEngine.snapshot.value)
          }
        }
        launch {
          BondPadContainer.bluetoothEngine.snapshot.collect { btSnap ->
            updateTopPill(BondPadContainer.usbServerEngine.snapshot.value, btSnap)
          }
        }
        launch {
          BondPadContainer.transportManager.selection.collect {
            updateTopPill(
              BondPadContainer.usbServerEngine.snapshot.value,
              BondPadContainer.bluetoothEngine.snapshot.value
            )
          }
        }
      }
    }
  }

  private fun updateTopPill(usbSnap: UsbSessionSnapshot, btSnap: BluetoothSessionSnapshot) {
    val selected = BondPadContainer.transportManager.getSelectedTransportType()

    if (selected == TransportType.BLUETOOTH) {
      when (btSnap.state) {
        BluetoothConnectionState.CONNECTED -> {
          val pcName = btSnap.selectedDevice?.name ?: "Windows PC"
          tvConnectionPill.text = "BT CONNECTED  •  $pcName"
          tvConnectionPill.setTextColor(ContextCompat.getColor(this, R.color.xbox_green_bright))
        }

        BluetoothConnectionState.RECONNECTING -> {
          tvConnectionPill.text = "BT RECONNECTING (${btSnap.reconnectAttempts}/3)"
          tvConnectionPill.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }

        BluetoothConnectionState.CONNECTING, BluetoothConnectionState.HANDSHAKING -> {
          tvConnectionPill.text = "BT CONNECTING..."
          tvConnectionPill.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }

        else -> {
          tvConnectionPill.text = "BLUETOOTH  •  NOT CONNECTED"
          tvConnectionPill.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
      }
      return
    }

    when (usbSnap.serverState) {
      UsbServerState.CONNECTED -> {
        tvConnectionPill.text = "USB CONNECTED  •  ${usbSnap.companionAddress}"
        tvConnectionPill.setTextColor(ContextCompat.getColor(this, R.color.xbox_green_bright))
      }

      UsbServerState.LISTENING, UsbServerState.AWAITING_PAIRING -> {
        tvConnectionPill.text = "USB LISTENING  •  CODE ${usbSnap.pairingCode}"
        tvConnectionPill.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
      }

      else -> {
        tvConnectionPill.text = getString(R.string.status_bar_summary)
        tvConnectionPill.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
      }
    }
  }

  private fun showConnectionStatusDialog() {
    connectionDialog?.dismiss()
    val usbSnap = BondPadContainer.usbServerEngine.snapshot.value
    val btSnap = BondPadContainer.bluetoothEngine.snapshot.value
    val selected = BondPadContainer.transportManager.getSelectedTransportType()

    val dialog = Dialog(this).apply {
      requestWindowFeature(Window.FEATURE_NO_TITLE)
      setContentView(R.layout.dialog_connection)
      window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

      findViewById<TextView>(R.id.tv_dialog_app_status).text = selected.name

      val (connStatus, modeText, peerText) = if (selected == TransportType.BLUETOOTH) {
        val durationSec = if (btSnap.state == BluetoothConnectionState.CONNECTED && btSnap.connectedSinceMs > 0L) {
          ((System.currentTimeMillis() - btSnap.connectedSinceMs) / 1000L).coerceAtLeast(0L)
        } else 0L
        val durStr = "%02d:%02d".format(durationSec / 60L, durationSec % 60L)
        val recStr = if (btSnap.state == BluetoothConnectionState.RECONNECTING) {
          "Attempt ${btSnap.reconnectAttempts}/3"
        } else if (btSnap.autoReconnectEnabled) "Auto-On" else "Manual"
        Triple(
          when (btSnap.state) {
            BluetoothConnectionState.CONNECTED -> "Connected (RFCOMM)"
            BluetoothConnectionState.CONNECTING, BluetoothConnectionState.HANDSHAKING -> "Authenticating..."
            BluetoothConnectionState.RECONNECTING -> "Reconnecting..."
            else -> getString(R.string.value_connection_not_connected)
          },
          if (btSnap.state == BluetoothConnectionState.CONNECTED) "Bluetooth Classic" else "Bluetooth Idle",
          "Windows Device: ${btSnap.selectedDevice?.name ?: "None"}  •  Duration: $durStr  •  Reconnect: $recStr"
        )
      } else {
        val usbDur = "%02d:%02d".format(usbSnap.sessionDurationSeconds / 60L, usbSnap.sessionDurationSeconds % 60L)
        Triple(
          when (usbSnap.serverState) {
            UsbServerState.CONNECTED -> "Connected (${usbSnap.companionAddress})"
            UsbServerState.LISTENING, UsbServerState.AWAITING_PAIRING -> "Listening (${usbSnap.bindIpAddress}:${usbSnap.port})"
            else -> getString(R.string.value_connection_not_connected)
          },
          when (usbSnap.serverState) {
            UsbServerState.CONNECTED -> "USB Companion Link"
            UsbServerState.LISTENING, UsbServerState.AWAITING_PAIRING -> "USB Pairing Ready"
            else -> getString(R.string.value_mode_local_test)
          },
          "Windows Device: ${usbSnap.companionAddress.ifBlank { "None" }}  •  Duration: $usbDur  •  Packets: ${usbSnap.packetsTransmitted}"
        )
      }

      findViewById<TextView>(R.id.tv_dialog_connection_status).text = connStatus
      findViewById<TextView>(R.id.tv_dialog_current_mode).text = modeText
      findViewById<TextView>(R.id.tv_dialog_peer_summary).text = peerText

      val usbSummaryLabel = when (usbSnap.serverState) {
        UsbServerState.CONNECTED -> "Connected (${usbSnap.companionAddress})"
        UsbServerState.LISTENING, UsbServerState.AWAITING_PAIRING -> "Listening (${usbSnap.bindIpAddress})"
        else -> "Stopped"
      }
      val btSummaryLabel = when (btSnap.state) {
        BluetoothConnectionState.CONNECTED -> "Connected (${btSnap.selectedDevice?.name ?: "PC"})"
        BluetoothConnectionState.RECONNECTING -> "Reconnecting (${btSnap.reconnectAttempts}/3)"
        BluetoothConnectionState.CONNECTING, BluetoothConnectionState.HANDSHAKING -> "Authenticating"
        else -> "Disconnected"
      }
      findViewById<TextView>(R.id.tv_dialog_transport_breakdown).text =
        "USB: $usbSummaryLabel  •  Bluetooth: $btSummaryLabel"

      val txActiveText = when {
        selected == TransportType.USB && usbSnap.serverState == UsbServerState.CONNECTED ->
          "TX: Active (${usbSnap.packetsTransmitted} pkts)"
        selected == TransportType.BLUETOOTH && btSnap.state == BluetoothConnectionState.CONNECTED ->
          "TX: Active (%.1f Hz, %d pkts)".format(btSnap.txRateHz, btSnap.txPackets)
        else -> "TX: Idle (local controller active)"
      }
      findViewById<TextView>(R.id.tv_dialog_virtual_and_tx).text =
        "Virtual Xbox: Managed on Windows Companion  •  $txActiveText"

      findViewById<View>(R.id.btn_dialog_release_all).setOnClickListener {
        controllerView.resetAllInputs()
        BondPadContainer.transportManager.releaseAllControlsOnActive()
        dismiss()
      }

      findViewById<View>(R.id.card_transport_usb).setOnClickListener {
        dismiss()
        controllerView.resetAllInputs()
        startActivity(Intent(this@MainActivity, UsbConnectionActivity::class.java))
      }

      findViewById<View>(R.id.card_transport_bluetooth).setOnClickListener {
        dismiss()
        controllerView.resetAllInputs()
        startActivity(Intent(this@MainActivity, BluetoothConnectionActivity::class.java))
      }

      findViewById<View>(R.id.btn_close_connection_dialog).setOnClickListener { dismiss() }
    }
    dialog.show()
    val maxWidth = (resources.displayMetrics.widthPixels * 0.80f).toInt()
      .coerceAtMost((660 * resources.displayMetrics.density).toInt())
    dialog.window?.setLayout(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
    connectionDialog = dialog
  }
}
