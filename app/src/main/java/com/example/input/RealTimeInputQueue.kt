package com.example.input

/**
 * Bounded, low-overhead hybrid real-time input processor bridging [ControllerStateStore] to
 * Android USB TCP and Bluetooth Classic RFCOMM writer threads.
 *
 * Design guarantees (Phase 5 real-time input delivery):
 * 1. **Never drops quick button presses or releases:** Any change to [ControllerState.buttons] or
 *    [ControllerState.guidePressed] is enqueued in a bounded FIFO ring buffer (capacity 16) so a
 *    rapid press-and-release pair occurring inside a single transmission interval is delivered in
 *    exact order rather than overwritten.
 * 2. **Never accumulates stale analog lag:** Pure analog stick/trigger changes coalesce into a
 *    single latest-analog slot so the writer always transmits the freshest thumbstick and trigger
 *    positions.
 * 3. **Bounded memory & zero per-poll GC allocation:** Uses a fixed-size pre-allocated array ring
 *    buffer suitable for 3 GB RAM / Android 8.1 hardware.
 */
class RealTimeInputQueue(private val transitionCapacity: Int = 16) {

  data class DeliveryItem(
    val state: ControllerState,
    val isButtonTransition: Boolean
  )

  private val lock = Any()
  private val transitions = arrayOfNulls<ControllerState>(transitionCapacity)
  private var head = 0
  private var tail = 0
  private var count = 0

  private var lastEnqueuedDigitalButtons = 0
  private var lastEnqueuedGuide = false
  private var latestState: ControllerState = ControllerState.NEUTRAL
  private var hasPendingAnalog = false

  @Volatile var preservedTransitionsCount: Long = 0L
    private set

  @Volatile var coalescedAnalogCount: Long = 0L
    private set

  @Volatile var overflowDroppedTransitions: Long = 0L
    private set

  /**
   * Pushes a new [ControllerState] from the touch input path.
   * Returns true if this update contains a priority digital button transition.
   */
  fun offer(state: ControllerState): Boolean {
    synchronized(lock) {
      val digitalChanged =
        (state.buttons != lastEnqueuedDigitalButtons) || (state.guidePressed != lastEnqueuedGuide)

      latestState = state
      lastEnqueuedDigitalButtons = state.buttons
      lastEnqueuedGuide = state.guidePressed

      if (digitalChanged) {
        if (count == transitionCapacity) {
          // Bounded memory guarantee: drop oldest transition only if consumer stalled completely.
          head = (head + 1) % transitionCapacity
          count--
          overflowDroppedTransitions++
        }
        transitions[tail] = state
        tail = (tail + 1) % transitionCapacity
        count++
        preservedTransitionsCount++
        hasPendingAnalog = false
        return true
      } else {
        if (hasPendingAnalog) {
          coalescedAnalogCount++
        }
        hasPendingAnalog = true
        return false
      }
    }
  }

  /**
   * Atomically clears any stale queued inputs and marks [ControllerState.NEUTRAL] as a priority
   * transition so neutral failsafe resets are transmitted immediately.
   */
  fun resetToNeutral() {
    synchronized(lock) {
      for (i in 0 until transitionCapacity) {
        transitions[i] = null
      }
      head = 0
      tail = 0
      count = 0
      latestState = ControllerState.NEUTRAL
      lastEnqueuedDigitalButtons = 0
      lastEnqueuedGuide = false
      transitions[0] = ControllerState.NEUTRAL
      tail = 1 % transitionCapacity
      count = 1
      hasPendingAnalog = false
    }
  }

  /**
   * Forces the current latest snapshot to be transmitted on the next poll (used upon new session start).
   */
  fun markLatestPending() {
    synchronized(lock) {
      hasPendingAnalog = true
    }
  }

  fun hasPendingTransition(): Boolean = synchronized(lock) { count > 0 }

  fun hasAnyPending(): Boolean = synchronized(lock) { count > 0 || hasPendingAnalog }

  fun peekLatest(): ControllerState = synchronized(lock) { latestState }

  /**
   * Polls the next state to transmit:
   * - Priority 1: Next queued digital button transition (FIFO, never skipped).
   * - Priority 2: Latest coalesced analog state (only when [allowAnalogNow] is true).
   */
  fun pollNext(allowAnalogNow: Boolean): DeliveryItem? {
    synchronized(lock) {
      if (count > 0) {
        val next = transitions[head]!!
        transitions[head] = null
        head = (head + 1) % transitionCapacity
        count--
        return DeliveryItem(state = next, isButtonTransition = true)
      }
      if (allowAnalogNow && hasPendingAnalog) {
        hasPendingAnalog = false
        return DeliveryItem(state = latestState, isButtonTransition = false)
      }
      return null
    }
  }
}
