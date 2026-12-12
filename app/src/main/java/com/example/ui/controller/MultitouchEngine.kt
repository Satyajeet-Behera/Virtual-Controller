package com.example.ui.controller

import com.example.input.AnalogProcessor
import com.example.input.ControllerState
import com.example.input.XboxButton
import com.example.settings.ControllerSettings
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Allocation-free per-pointer multitouch engine supporting up to 10 simultaneous fingers.
 *
 * Guarantees:
 * - Each active pointer ID is independently bound to its control target on DOWN.
 * - Moving a stick or trigger finger never affects or releases another finger's button.
 * - Lifting one finger only clears that pointer's slot; other held controls stay active.
 * - ACTION_CANCEL clears every active slot and returns neutral state immediately.
 */
class MultitouchEngine(
  private val geometry: ControllerGeometry
) {
  companion object {
    const val MAX_POINTERS = 10
    private const val INVALID_POINTER = -1
    private const val DPAD_CENTER_DEAD_RATIO = 0.18f
  }

  private val pointerIds = IntArray(MAX_POINTERS) { INVALID_POINTER }
  private val pointerTargets = IntArray(MAX_POINTERS) { ControlTarget.NONE }
  private val pointerX = FloatArray(MAX_POINTERS)
  private val pointerY = FloatArray(MAX_POINTERS)

  // Scratch buffers to avoid per-touch object allocations
  private val stickNormScratch = FloatArray(2)
  private val stickShortScratch = ShortArray(2)

  var settings: ControllerSettings = ControllerSettings()

  // Live logical output snapshot fields
  var buttonsMask: Int = 0
    private set
  var leftStickX: Short = 0
    private set
  var leftStickY: Short = 0
    private set
  var rightStickX: Short = 0
    private set
  var rightStickY: Short = 0
    private set
  var leftTrigger: Int = 0
    private set
  var rightTrigger: Int = 0
    private set
  var guidePressed: Boolean = false
    private set

  // Live visual normalized stick positions (-1..1, +Y up) for immediate rendering
  var visualLeftStickX: Float = 0f
    private set
  var visualLeftStickY: Float = 0f
    private set
  var visualRightStickX: Float = 0f
    private set
  var visualRightStickY: Float = 0f
    private set
  var isLeftStickActive: Boolean = false
    private set
  var isRightStickActive: Boolean = false
    private set
  var isLeftTriggerActive: Boolean = false
    private set
  var isRightTriggerActive: Boolean = false
    private set

  /**
   * Registers a new finger press (ACTION_DOWN or ACTION_POINTER_DOWN).
   * Returns the matched [ControlTarget] constant for haptic trigger feedback.
   */
  fun onPointerDown(pointerId: Int, x: Float, y: Float): Int {
    val target = geometry.hitTest(x, y)
    if (target == ControlTarget.NONE) return ControlTarget.NONE

    // Reuse existing slot if pointerId already present, else pick first free slot
    var slot = findSlot(pointerId)
    if (slot == -1) {
      slot = findFreeSlot()
    }
    if (slot == -1) return ControlTarget.NONE

    pointerIds[slot] = pointerId
    pointerTargets[slot] = target
    pointerX[slot] = x
    pointerY[slot] = y

    recomputeState()
    return target
  }

  /**
   * Updates position for a tracked pointer (called inside ACTION_MOVE for every active pointer).
   * Supports smooth thumb-rolling across ABXY face buttons while keeping sticks, triggers, and D-pad isolated.
   */
  fun onPointerMove(pointerId: Int, x: Float, y: Float) {
    val slot = findSlot(pointerId)
    if (slot == -1) return
    pointerX[slot] = x
    pointerY[slot] = y

    val target = pointerTargets[slot]
    if (isFaceButtonTarget(target)) {
      val rolledTarget = geometry.hitTestFaceButtonCore(x, y)
      if (rolledTarget != ControlTarget.NONE && rolledTarget != target) {
        pointerTargets[slot] = rolledTarget
      }
    }
  }

  /**
   * Call once after updating all moved pointers in an ACTION_MOVE batch.
   * Returns true only when logical controller state or live visual stick/trigger positions changed,
   * eliminating redundant Canvas redraws when holding digital buttons steadily.
   */
  fun commitMoveBatch(): Boolean {
    return recomputeState()
  }

  /**
   * Releases a single lifted finger (ACTION_POINTER_UP or ACTION_UP) without disturbing any
   * other active pointers.
   */
  fun onPointerUp(pointerId: Int) {
    val slot = findSlot(pointerId)
    if (slot != -1) {
      clearSlot(slot)
      recomputeState()
    }
  }

  /**
   * Clears every active pointer immediately (ACTION_CANCEL, focus loss, or user Reset Neutral).
   */
  fun resetAll() {
    for (i in 0 until MAX_POINTERS) {
      clearSlot(i)
    }
    recomputeState()
  }

  fun activePointerCount(): Int {
    var count = 0
    for (i in 0 until MAX_POINTERS) {
      if (pointerIds[i] != INVALID_POINTER) count++
    }
    return count
  }

  fun isButtonPressed(button: XboxButton): Boolean = (buttonsMask and button.bitmask) != 0

  fun snapshot(): ControllerState = ControllerState(
    buttons = buttonsMask,
    leftStickX = leftStickX,
    leftStickY = leftStickY,
    rightStickX = rightStickX,
    rightStickY = rightStickY,
    leftTrigger = leftTrigger,
    rightTrigger = rightTrigger,
    guidePressed = guidePressed
  )

  private fun recomputeState(): Boolean {
    val prevButtons = buttonsMask
    val prevLt = leftTrigger
    val prevRt = rightTrigger
    val prevGuide = guidePressed
    val prevLsX = leftStickX
    val prevLsY = leftStickY
    val prevRsX = rightStickX
    val prevRsY = rightStickY
    val prevVisLsX = visualLeftStickX
    val prevVisLsY = visualLeftStickY
    val prevVisRsX = visualRightStickX
    val prevVisRsY = visualRightStickY
    val prevLtActive = isLeftTriggerActive
    val prevRtActive = isRightTriggerActive

    var mask = 0
    var ltVal = 0
    var rtVal = 0
    var ltActive = false
    var rtActive = false
    var guide = false

    var lsFound = false
    var lsNormX = 0f
    var lsNormY = 0f

    var rsFound = false
    var rsNormX = 0f
    var rsNormY = 0f

    for (i in 0 until MAX_POINTERS) {
      if (pointerIds[i] == INVALID_POINTER) continue
      val target = pointerTargets[i]
      val px = pointerX[i]
      val py = pointerY[i]

      when (target) {
        ControlTarget.BTN_A -> mask = mask or XboxButton.A.bitmask
        ControlTarget.BTN_B -> mask = mask or XboxButton.B.bitmask
        ControlTarget.BTN_X -> mask = mask or XboxButton.X.bitmask
        ControlTarget.BTN_Y -> mask = mask or XboxButton.Y.bitmask
        ControlTarget.LB -> mask = mask or XboxButton.LB.bitmask
        ControlTarget.RB -> mask = mask or XboxButton.RB.bitmask
        ControlTarget.L3 -> mask = mask or XboxButton.L3.bitmask
        ControlTarget.R3 -> mask = mask or XboxButton.R3.bitmask
        ControlTarget.BTN_VIEW -> mask = mask or XboxButton.VIEW.bitmask
        ControlTarget.BTN_MENU -> mask = mask or XboxButton.MENU.bitmask
        ControlTarget.BTN_GUIDE -> guide = true

        ControlTarget.DPAD -> {
          mask = mask or computeDpadMask(px, py)
        }

        ControlTarget.LT -> {
          ltActive = true
          val norm = geometry.computeTriggerNormalized(ControlTarget.LT, px)
          val value = AnalogProcessor.normalizedToTrigger(norm)
          if (value > ltVal) ltVal = value
        }

        ControlTarget.RT -> {
          rtActive = true
          val norm = geometry.computeTriggerNormalized(ControlTarget.RT, px)
          val value = AnalogProcessor.normalizedToTrigger(norm)
          if (value > rtVal) rtVal = value
        }

        ControlTarget.LEFT_STICK -> {
          if (!lsFound) {
            geometry.computeStickNormalized(geometry.leftStick, px, py, stickNormScratch)
            lsNormX = stickNormScratch[0]
            lsNormY = stickNormScratch[1]
            lsFound = true
          }
        }

        ControlTarget.RIGHT_STICK -> {
          if (!rsFound) {
            geometry.computeStickNormalized(geometry.rightStick, px, py, stickNormScratch)
            rsNormX = stickNormScratch[0]
            rsNormY = stickNormScratch[1]
            rsFound = true
          }
        }
      }
    }

    buttonsMask = mask
    leftTrigger = ltVal
    rightTrigger = rtVal
    guidePressed = guide

    isLeftStickActive = lsFound
    isRightStickActive = rsFound
    isLeftTriggerActive = ltActive
    isRightTriggerActive = rtActive

    if (lsFound) {
      visualLeftStickX = lsNormX
      visualLeftStickY = lsNormY
      AnalogProcessor.processStick(
        rawX = lsNormX,
        rawY = lsNormY,
        deadZone = settings.leftDeadZone,
        sensitivity = settings.stickSensitivity,
        outXY = stickShortScratch
      )
      leftStickX = stickShortScratch[0]
      leftStickY = stickShortScratch[1]
    } else {
      visualLeftStickX = 0f
      visualLeftStickY = 0f
      leftStickX = 0
      leftStickY = 0
    }

    if (rsFound) {
      visualRightStickX = rsNormX
      visualRightStickY = rsNormY
      AnalogProcessor.processStick(
        rawX = rsNormX,
        rawY = rsNormY,
        deadZone = settings.rightDeadZone,
        sensitivity = settings.stickSensitivity,
        outXY = stickShortScratch
      )
      rightStickX = stickShortScratch[0]
      rightStickY = stickShortScratch[1]
    } else {
      visualRightStickX = 0f
      visualRightStickY = 0f
      rightStickX = 0
      rightStickY = 0
    }

    return prevButtons != buttonsMask ||
      prevLt != leftTrigger ||
      prevRt != rightTrigger ||
      prevGuide != guidePressed ||
      prevLsX != leftStickX ||
      prevLsY != leftStickY ||
      prevRsX != rightStickX ||
      prevRsY != rightStickY ||
      prevLtActive != isLeftTriggerActive ||
      prevRtActive != isRightTriggerActive ||
      kotlin.math.abs(prevVisLsX - visualLeftStickX) > 0.002f ||
      kotlin.math.abs(prevVisLsY - visualLeftStickY) > 0.002f ||
      kotlin.math.abs(prevVisRsX - visualRightStickX) > 0.002f ||
      kotlin.math.abs(prevVisRsY - visualRightStickY) > 0.002f
  }

  private fun isFaceButtonTarget(target: Int): Boolean {
    return target == ControlTarget.BTN_A ||
      target == ControlTarget.BTN_B ||
      target == ControlTarget.BTN_X ||
      target == ControlTarget.BTN_Y
  }

  /**
   * Evaluates 8-way D-pad directional bitmask (cardinals + all 4 diagonals) from polar angle.
   */
  private fun computeDpadMask(x: Float, y: Float): Int {
    val dx = x - geometry.dpad.cx
    val dy = y - geometry.dpad.cy
    val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
    if (dist < geometry.dpad.radius * DPAD_CENTER_DEAD_RATIO) {
      return 0
    }

    // Angle in degrees where 0° = Right, 90° = Up, 180°/-180° = Left, -90° = Down
    val angleDeg = Math.toDegrees(atan2((-dy).toDouble(), dx.toDouble()))

    return when {
      angleDeg >= -22.5 && angleDeg < 22.5 -> XboxButton.DPAD_RIGHT.bitmask
      angleDeg >= 22.5 && angleDeg < 67.5 -> XboxButton.DPAD_UP.bitmask or XboxButton.DPAD_RIGHT.bitmask
      angleDeg >= 67.5 && angleDeg < 112.5 -> XboxButton.DPAD_UP.bitmask
      angleDeg >= 112.5 && angleDeg < 157.5 -> XboxButton.DPAD_UP.bitmask or XboxButton.DPAD_LEFT.bitmask
      angleDeg >= 157.5 || angleDeg < -157.5 -> XboxButton.DPAD_LEFT.bitmask
      angleDeg >= -157.5 && angleDeg < -112.5 -> XboxButton.DPAD_DOWN.bitmask or XboxButton.DPAD_LEFT.bitmask
      angleDeg >= -112.5 && angleDeg < -67.5 -> XboxButton.DPAD_DOWN.bitmask
      else -> XboxButton.DPAD_DOWN.bitmask or XboxButton.DPAD_RIGHT.bitmask
    }
  }

  private fun findSlot(pointerId: Int): Int {
    for (i in 0 until MAX_POINTERS) {
      if (pointerIds[i] == pointerId) return i
    }
    return -1
  }

  private fun findFreeSlot(): Int {
    for (i in 0 until MAX_POINTERS) {
      if (pointerIds[i] == INVALID_POINTER) return i
    }
    return -1
  }

  private fun clearSlot(slot: Int) {
    pointerIds[slot] = INVALID_POINTER
    pointerTargets[slot] = ControlTarget.NONE
    pointerX[slot] = 0f
    pointerY[slot] = 0f
  }
}
