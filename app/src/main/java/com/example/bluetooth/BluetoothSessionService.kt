package com.example.bluetooth

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.example.BondPadContainer
import com.example.R

/**
 * Lightweight Foreground Service used ONLY while an active Bluetooth Classic RFCOMM
 * controller session is running, displaying a persistent notification with a Stop action.
 */
class BluetoothSessionService : Service() {

  companion object {
    const val CHANNEL_ID = "bond_pad_bt_session"
    const val NOTIFICATION_ID = 39422
    const val ACTION_START = "com.example.bluetooth.ACTION_START"
    const val ACTION_STOP = "com.example.bluetooth.ACTION_STOP"
    const val EXTRA_PEER_NAME = "extra_peer_name"

    fun start(context: Context, peerName: String) {
      val intent = Intent(context, BluetoothSessionService::class.java).apply {
        action = ACTION_START
        putExtra(EXTRA_PEER_NAME, peerName)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    }

    fun stop(context: Context) {
      val intent = Intent(context, BluetoothSessionService::class.java).apply {
        action = ACTION_STOP
      }
      try {
        context.startService(intent)
      } catch (_: IllegalStateException) {
        BondPadContainer.bluetoothEngine.disconnect("Bluetooth session stopped")
      }
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        BondPadContainer.bluetoothEngine.disconnect("Bluetooth session stopped by user")
        stopForegroundCompat()
        stopSelf()
        return START_NOT_STICKY
      }

      ACTION_START -> {
        createNotificationChannel()
        val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: "Windows PC"
        val notification = buildNotification("Connected wirelessly to $peerName (RFCOMM)")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
          )
        } else {
          startForeground(NOTIFICATION_ID, notification)
        }
      }
    }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    BondPadContainer.bluetoothEngine.disconnect("Bluetooth service stopped")
    super.onDestroy()
  }

  private fun stopForegroundCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } else {
      @Suppress("DEPRECATION")
      stopForeground(true)
    }
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(NotificationManager::class.java)
      val channel = NotificationChannel(
        CHANNEL_ID,
        getString(R.string.bt_notification_channel_name),
        NotificationManager.IMPORTANCE_LOW
      ).apply {
        description = getString(R.string.bt_notification_channel_desc)
      }
      manager?.createNotificationChannel(channel)
    }
  }

  private fun buildNotification(contentText: String): Notification {
    val openIntent = Intent(this, BluetoothConnectionActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val openPending = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)

    val stopIntent = Intent(this, BluetoothSessionService::class.java).apply {
      action = ACTION_STOP
    }
    val stopPending = PendingIntent.getService(this, 1, stopIntent, pendingFlags)

    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Notification.Builder(this, CHANNEL_ID)
    } else {
      @Suppress("DEPRECATION")
      Notification.Builder(this)
    }

    return builder
      .setSmallIcon(R.drawable.ic_bluetooth)
      .setContentTitle(getString(R.string.bt_notification_title))
      .setContentText(contentText)
      .setOngoing(true)
      .setContentIntent(openPending)
      .addAction(
        Notification.Action.Builder(
          null,
          getString(R.string.btn_bt_disconnect),
          stopPending
        ).build()
      )
      .build()
  }
}
