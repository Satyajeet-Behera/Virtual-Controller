package com.example.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ControllerSettings(
  val hapticsEnabled: Boolean = DEFAULT_HAPTICS,
  val stickSensitivity: Float = DEFAULT_SENSITIVITY,
  val leftDeadZone: Float = DEFAULT_DEAD_ZONE,
  val rightDeadZone: Float = DEFAULT_DEAD_ZONE,
  val bluetoothAutoReconnect: Boolean = false
) {
  companion object {
    const val DEFAULT_HAPTICS = true
    const val DEFAULT_SENSITIVITY = 1.0f
    const val MIN_SENSITIVITY = 0.5f
    const val MAX_SENSITIVITY = 2.0f

    const val DEFAULT_DEAD_ZONE = 0.10f
    const val MIN_DEAD_ZONE = 0.0f
    const val MAX_DEAD_ZONE = 0.35f
  }
}

class SettingsRepository(context: Context) {

  private val prefs: SharedPreferences =
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  private val _settings = MutableStateFlow(loadFromPrefs())
  val settings: StateFlow<ControllerSettings> = _settings.asStateFlow()

  val current: ControllerSettings
    get() = _settings.value

  private fun loadFromPrefs(): ControllerSettings {
    return ControllerSettings(
      hapticsEnabled = prefs.getBoolean(KEY_HAPTICS, ControllerSettings.DEFAULT_HAPTICS),
      stickSensitivity = prefs.getFloat(KEY_SENSITIVITY, ControllerSettings.DEFAULT_SENSITIVITY)
        .coerceIn(ControllerSettings.MIN_SENSITIVITY, ControllerSettings.MAX_SENSITIVITY),
      leftDeadZone = prefs.getFloat(KEY_LEFT_DZ, ControllerSettings.DEFAULT_DEAD_ZONE)
        .coerceIn(ControllerSettings.MIN_DEAD_ZONE, ControllerSettings.MAX_DEAD_ZONE),
      rightDeadZone = prefs.getFloat(KEY_RIGHT_DZ, ControllerSettings.DEFAULT_DEAD_ZONE)
        .coerceIn(ControllerSettings.MIN_DEAD_ZONE, ControllerSettings.MAX_DEAD_ZONE),
      bluetoothAutoReconnect = prefs.getBoolean(KEY_BT_AUTO_RECONNECT, false)
    )
  }

  fun setHapticsEnabled(enabled: Boolean) {
    prefs.edit().putBoolean(KEY_HAPTICS, enabled).apply()
    _settings.value = _settings.value.copy(hapticsEnabled = enabled)
  }

  fun setStickSensitivity(value: Float) {
    val clamped = value.coerceIn(
      ControllerSettings.MIN_SENSITIVITY,
      ControllerSettings.MAX_SENSITIVITY
    )
    prefs.edit().putFloat(KEY_SENSITIVITY, clamped).apply()
    _settings.value = _settings.value.copy(stickSensitivity = clamped)
  }

  fun setLeftDeadZone(value: Float) {
    val clamped = value.coerceIn(
      ControllerSettings.MIN_DEAD_ZONE,
      ControllerSettings.MAX_DEAD_ZONE
    )
    prefs.edit().putFloat(KEY_LEFT_DZ, clamped).apply()
    _settings.value = _settings.value.copy(leftDeadZone = clamped)
  }

  fun setRightDeadZone(value: Float) {
    val clamped = value.coerceIn(
      ControllerSettings.MIN_DEAD_ZONE,
      ControllerSettings.MAX_DEAD_ZONE
    )
    prefs.edit().putFloat(KEY_RIGHT_DZ, clamped).apply()
    _settings.value = _settings.value.copy(rightDeadZone = clamped)
  }

  fun setBluetoothAutoReconnect(enabled: Boolean) {
    prefs.edit().putBoolean(KEY_BT_AUTO_RECONNECT, enabled).apply()
    _settings.value = _settings.value.copy(bluetoothAutoReconnect = enabled)
  }

  fun resetDefaults() {
    prefs.edit().clear().apply()
    _settings.value = ControllerSettings()
  }

  companion object {
    private const val PREFS_NAME = "bond_pad_settings"
    private const val KEY_HAPTICS = "haptics_enabled"
    private const val KEY_SENSITIVITY = "stick_sensitivity"
    private const val KEY_LEFT_DZ = "left_dead_zone"
    private const val KEY_RIGHT_DZ = "right_dead_zone"
    private const val KEY_BT_AUTO_RECONNECT = "bt_auto_reconnect"
  }
}
