package com.example.input

/**
 * Centralized standard XInput-compatible digital button bitmask definitions.
 *
 * Note: The Xbox Guide button is intentionally NOT included in this bitmask.
 * It is represented separately via [ControllerState.guidePressed] because
 * standard XInput reports treat Guide as a special vendor-level control.
 */
enum class XboxButton(val bitmask: Int, val label: String) {
  DPAD_UP(0x0001, "UP"),
  DPAD_DOWN(0x0002, "DOWN"),
  DPAD_LEFT(0x0004, "LEFT"),
  DPAD_RIGHT(0x0008, "RIGHT"),
  MENU(0x0010, "MENU"),
  VIEW(0x0020, "VIEW"),
  L3(0x0040, "L3"),
  R3(0x0080, "R3"),
  LB(0x0100, "LB"),
  RB(0x0200, "RB"),
  A(0x1000, "A"),
  B(0x2000, "B"),
  X(0x4000, "X"),
  Y(0x8000, "Y");

  companion object {
    const val DPAD_MASK: Int = 0x000F

    val ALL_STANDARD_BUTTONS: List<XboxButton> = entries
  }
}
