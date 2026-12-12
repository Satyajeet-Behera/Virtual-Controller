package com.example.ui.controller

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import java.util.concurrent.Executors

/**
 * Zero-UI-stall tactile feedback helper for controller buttons, sticks, and triggers.
 *
 * Pre-allocates [VibrationEffect] instances and executes Vibrator Binder IPC off the
 * main touch thread so rapid button presses never stall [XboxControllerView.onTouchEvent].
 */
class HapticEngine(context: Context) {

  private val vibrator: Vibrator? = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
      manager?.defaultVibrator
    } else {
      @Suppress("DEPRECATION")
      context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
  }.getOrNull()

  private val hasHardwareVibrator: Boolean = runCatching { vibrator?.hasVibrator() == true }.getOrDefault(false)

  private val heavyEffect: VibrationEffect? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
    VibrationEffect.createOneShot(14L, 110)
  } else null

  private val standardEffect: VibrationEffect? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
    VibrationEffect.createOneShot(8L, 65)
  } else null

  private val lightEffect: VibrationEffect? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
    VibrationEffect.createOneShot(5L, 42)
  } else null

  @Volatile
  var enabled: Boolean = true

  fun triggerButtonPress(view: View, heavy: Boolean = false) {
    if (!enabled) return
    val vib = vibrator
    val effect = if (heavy) heavyEffect else standardEffect
    if (vib != null && hasHardwareVibrator && effect != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      hapticExecutor.execute {
        runCatching { vib.vibrate(effect) }
      }
      return
    }
    view.performHapticFeedback(
      HapticFeedbackConstants.VIRTUAL_KEY,
      HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
    )
  }

  fun triggerLightTick(view: View) {
    if (!enabled) return
    val vib = vibrator
    val effect = lightEffect
    if (vib != null && hasHardwareVibrator && effect != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      hapticExecutor.execute {
        runCatching { vib.vibrate(effect) }
      }
      return
    }
    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
  }

  companion object {
    private val hapticExecutor = Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "BondPad-Haptics").apply { isDaemon = true }
    }
  }
}
