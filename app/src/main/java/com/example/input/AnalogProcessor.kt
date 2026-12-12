package com.example.input

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure, allocation-free math utilities for analog stick dead zones,
 * sensitivity response curves, and XInput 16-bit axis / 8-bit trigger scaling.
 */
object AnalogProcessor {

  const val AXIS_MIN: Int = -32768
  const val AXIS_MAX: Int = 32767
  const val TRIGGER_MIN: Int = 0
  const val TRIGGER_MAX: Int = 255

  /**
   * Processes raw normalized stick deflections ([rawX], [rawY] in -1f..1f, where +Y is up)
   * applying a radial [deadZone] (0f..0.45f) with smooth rescaling and [sensitivity] (0.5f..2.0f).
   *
   * Writes the resulting signed 16-bit XInput values into [outXY] (`outXY[0] = x`, `outXY[1] = y`)
   * to avoid per-event object allocation on the touch hot path.
   */
  fun processStick(
    rawX: Float,
    rawY: Float,
    deadZone: Float,
    sensitivity: Float,
    outXY: ShortArray
  ) {
    val clampedDeadZone = deadZone.coerceIn(0f, 0.45f)
    val clampedSensitivity = sensitivity.coerceIn(0.5f, 2.0f)

    var magnitude = hypot(rawX.toDouble(), rawY.toDouble()).toFloat()
    if (magnitude <= clampedDeadZone || magnitude <= 0.0001f) {
      outXY[0] = 0
      outXY[1] = 0
      return
    }

    val dirX = rawX / magnitude
    val dirY = rawY / magnitude

    if (magnitude > 1f) {
      magnitude = 1f
    }

    // Smoothly rescale from [deadZone..1.0] -> [0.0..1.0]
    val rescaled = ((magnitude - clampedDeadZone) / (1f - clampedDeadZone)).coerceIn(0f, 1f)

    // Apply sensitivity exponent/gain cleanly:
    // sensitivity == 1.0 -> linear
    // sensitivity > 1.0 -> faster ramp (higher responsiveness near center)
    // sensitivity < 1.0 -> finer precision near center
    val curved = rescaled.toDouble().pow(1.0 / clampedSensitivity.toDouble()).toFloat()
      .coerceIn(0f, 1f)

    val finalX = (dirX * curved).coerceIn(-1f, 1f)
    val finalY = (dirY * curved).coerceIn(-1f, 1f)

    outXY[0] = normalizedToSigned16(finalX)
    outXY[1] = normalizedToSigned16(finalY)
  }

  /**
   * Converts a normalized axis value in [-1f, 1f] to signed 16-bit XInput range [-32768, 32767].
   */
  fun normalizedToSigned16(value: Float): Short {
    val clamped = value.coerceIn(-1f, 1f)
    if (abs(clamped) < 0.0001f) return 0
    val scaled = if (clamped >= 0f) {
      (clamped * AXIS_MAX).roundToInt()
    } else {
      (clamped * 32768f).roundToInt()
    }
    return scaled.coerceIn(AXIS_MIN, AXIS_MAX).toShort()
  }

  /**
   * Converts a normalized trigger pull in [0f, 1f] to an unsigned 8-bit integer [0, 255].
   */
  fun normalizedToTrigger(value: Float): Int {
    val clamped = value.coerceIn(0f, 1f)
    return (clamped * TRIGGER_MAX).roundToInt().coerceIn(TRIGGER_MIN, TRIGGER_MAX)
  }

  /**
   * Converts a signed 16-bit axis value back to [-1f, 1f] for visual display.
   */
  fun signed16ToNormalized(value: Short): Float {
    return if (value >= 0) {
      value.toFloat() / AXIS_MAX.toFloat()
    } else {
      value.toFloat() / 32768f
    }.coerceIn(-1f, 1f)
  }
}
