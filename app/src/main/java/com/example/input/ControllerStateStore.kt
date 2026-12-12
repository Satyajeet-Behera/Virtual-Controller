package com.example.input

import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Clean, transport-agnostic listener interface for future USB, Bluetooth,
 * and Windows host modules as well as local UI diagnostics.
 */
fun interface ControllerStateListener {
  fun onControllerStateChanged(state: ControllerState)
}

/**
 * Centralized controller input hub.
 *
 * Exposes live controller snapshots via both [stateFlow] (for UI observers) and
 * lightweight synchronous [ControllerStateListener] callbacks (for low-latency Phase 2 transports).
 */
class ControllerStateStore {

  private val _stateFlow = MutableStateFlow(ControllerState.NEUTRAL)
  val stateFlow: StateFlow<ControllerState> = _stateFlow.asStateFlow()

  private val listeners = CopyOnWriteArraySet<ControllerStateListener>()

  val currentState: ControllerState
    get() = _stateFlow.value

  fun publishState(
    buttons: Int,
    leftStickX: Short,
    leftStickY: Short,
    rightStickX: Short,
    rightStickY: Short,
    leftTrigger: Int,
    rightTrigger: Int,
    guidePressed: Boolean
  ) {
    val prev = _stateFlow.value
    val clampedLt = leftTrigger.coerceIn(AnalogProcessor.TRIGGER_MIN, AnalogProcessor.TRIGGER_MAX)
    val clampedRt = rightTrigger.coerceIn(AnalogProcessor.TRIGGER_MIN, AnalogProcessor.TRIGGER_MAX)

    if (prev.buttons == buttons &&
      prev.leftStickX == leftStickX &&
      prev.leftStickY == leftStickY &&
      prev.rightStickX == rightStickX &&
      prev.rightStickY == rightStickY &&
      prev.leftTrigger == clampedLt &&
      prev.rightTrigger == clampedRt &&
      prev.guidePressed == guidePressed
    ) {
      return
    }

    val next = ControllerState(
      buttons = buttons,
      leftStickX = leftStickX,
      leftStickY = leftStickY,
      rightStickX = rightStickX,
      rightStickY = rightStickY,
      leftTrigger = clampedLt,
      rightTrigger = clampedRt,
      guidePressed = guidePressed
    )
    _stateFlow.value = next
    for (listener in listeners) {
      listener.onControllerStateChanged(next)
    }
  }

  fun resetToNeutral() {
    if (_stateFlow.value.isNeutral()) return
    _stateFlow.value = ControllerState.NEUTRAL
    for (listener in listeners) {
      listener.onControllerStateChanged(ControllerState.NEUTRAL)
    }
  }

  fun addListener(listener: ControllerStateListener) {
    listeners.add(listener)
  }

  fun removeListener(listener: ControllerStateListener) {
    listeners.remove(listener)
  }
}
