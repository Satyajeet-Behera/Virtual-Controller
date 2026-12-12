package com.example.usb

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
 * Lightweight Foreground Service keeping the active Phase 2 USB TCP session alive while the
 * user switches between BOND PAD screens or briefly interacts with Android settings.
 */
class UsbSessionService : Service() {

  companion object {
    const val CHANNEL_ID = "bond_pad_usb_session"
    const val NOTIFICATION_ID = 39421
    const val ACTION_START = "com.example.usb.ACTION_START"
    const val ACTION_STOP = "com.example.usb.ACTION_STOP"
    const val EXTRA_INTERFACE_NAME = "extra_interface_name"
    const val EXTRA_BIND_IP = "extra_bind_ip"
    const val EXTRA_PORT = "extra_port"
    const val EXTRA_WILDCARD = "extra_wildcard"

    fun start(
      context: Context,
      interfaceName: String,
      bindIp: String,
      port: Int,
      wildcardFallback: Boolean
    ) {
      val intent = Intent(context, UsbSessionService::class.java).apply {
        action = ACTION_START
        putExtra(EXTRA_INTERFACE_NAME, interfaceName)
        putExtra(EXTRA_BIND_IP, bindIp)
        putExtra(EXTRA_PORT, port)
        putExtra(EXTRA_WILDCARD, wildcardFallback)
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    }

    fun stop(context: Context) {
      val intent = Intent(context, UsbSessionService::class.java).apply {
        action = ACTION_STOP
      }
      context.startService(intent)
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        BondPadContainer.usbServerEngine.stopSession("USB session stopped by user")
        stopForegroundCompat()
        stopSelf()
        return START_NOT_STICKY
      }

      ACTION_START -> {
        createNotificationChannel()
        val iface = intent.getStringExtra(EXTRA_INTERFACE_NAME) ?: "usb0"
        val ip = intent.getStringExtra(EXTRA_BIND_IP) ?: "0.0.0.0"
        val port = intent.getIntExtra(EXTRA_PORT, 39421)
        val wildcard = intent.getBooleanExtra(EXTRA_WILDCARD, false)

        val notification = buildNotification("Listening on $ip:$port ($iface)")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
          )
        } else {
          startForeground(NOTIFICATION_ID, notification)
        }

        val started = BondPadContainer.usbServerEngine.startSession(
          bindInterfaceName = iface,
          bindIpAddress = ip,
          port = port,
          isWildcardFallback = wildcard
        )
        if (!started) {
          stopForegroundCompat()
          stopSelf()
        }
      }
    }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    BondPadContainer.usbServerEngine.stopSession("USB session service stopped")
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
        getString(R.string.usb_notification_channel_name),
        NotificationManager.IMPORTANCE_LOW
      ).apply {
        description = getString(R.string.usb_notification_channel_desc)
      }
      manager?.createNotificationChannel(channel)
    }
  }

  private fun buildNotification(contentText: String): Notification {
    val openIntent = Intent(this, UsbConnectionActivity::class.java).apply {
      flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val openPending = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)

    val stopIntent = Intent(this, UsbSessionService::class.java).apply {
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
      .setSmallIcon(R.drawable.ic_usb)
      .setContentTitle(getString(R.string.usb_notification_title))
      .setContentText(contentText)
      .setOngoing(true)
      .setContentIntent(openPending)
      .addAction(
        Notification.Action.Builder(
          null,
          getString(R.string.btn_stop_usb_session),
          stopPending
        ).build()
      )
      .build()
  }
}
