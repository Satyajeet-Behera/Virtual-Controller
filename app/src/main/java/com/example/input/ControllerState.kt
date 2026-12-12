package com.example.input

/**
 * Transport-agnostic snapshot of the entire Xbox controller state.
 *
 * Axis ranges follow signed 16-bit XInput conventions:
 * - [leftStickX], [rightStickX]: -32768 (full left) to 32767 (full right), 0 neutral.
 * - [leftStickY], [rightStickY]: -32768 (full down) to 32767 (full up), 0 neutral.
 * - [leftTrigger], [rightTrigger]: 0 (released) to 255 (fully pulled).
 * - [buttons]: 16-bit XInput bitmask defined by [XboxButton].
 * - [guidePressed]: Special Guide input kept separate from standard XInput button bits.
 */
data class ControllerState(
  val buttons: Int = 0,
  val leftStickX: Short = 0,
  val leftStickY: Short = 0,
  val rightStickX: Short = 0,
  val rightStickY: Short = 0,
  val leftTrigger: Int = 0,
  val rightTrigger: Int = 0,
  val guidePressed: Boolean = false
) {
  fun isPressed(button: XboxButton): Boolean = (buttons and button.bitmask) != 0

  fun dpadDirectionLabel(): String {
    val up = isPressed(XboxButton.DPAD_UP)
    val down = isPressed(XboxButton.DPAD_DOWN)
    val left = isPressed(XboxButton.DPAD_LEFT)
    val right = isPressed(XboxButton.DPAD_RIGHT)
    return when {
      up && left -> "UP-LEFT"
      up && right -> "UP-RIGHT"
      down && left -> "DOWN-LEFT"
      down && right -> "DOWN-RIGHT"
      up -> "UP"
      down -> "DOWN"
      left -> "LEFT"
      right -> "RIGHT"
      else -> "NEUTRAL"
    }
  }

  fun isNeutral(): Boolean =
    buttons == 0 &&
      leftStickX == 0.toShort() &&
      leftStickY == 0.toShort() &&
      rightStickX == 0.toShort() &&
      rightStickY == 0.toShort() &&
      leftTrigger == 0 &&
      rightTrigger == 0 &&
      !guidePressed

  fun bitmaskHex(): String = String.format("0x%04X", buttons and 0xFFFF)

  companion object {
    val NEUTRAL = ControllerState()
  }
}
