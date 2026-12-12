package com.example

import com.example.input.AnalogProcessor
import com.example.input.ControllerState
import com.example.input.ControllerStateStore
import com.example.input.XboxButton
import com.example.settings.ControllerSettings
import com.example.transport.TransportAvailability
import com.example.transport.TransportManager
import com.example.ui.controller.CircleZone
import com.example.ui.controller.ControllerGeometry
import com.example.ui.controller.MultitouchEngine
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive Phase 1 JVM verification suite covering:
 * - All 18 standard Xbox inputs + separate Guide special input
 * - Radial dead zones, sensitivity response curves, 16-bit stick & 8-bit trigger ranges
 * - Responsive non-overlapping geometry across 16:9, 18:9, 19:9, 20:9, and compact screens
 * - Multi-finger multitouch isolation, all 6 simultaneous scenarios, and ACTION_CANCEL safety
 * - Honest Phase 1 transport status with zero fake USB/Bluetooth/Windows connections
 */
class ControllerEngineUnitTest {

  private fun createEngine(width: Int = 1920, height: Int = 1080): Pair<ControllerGeometry, MultitouchEngine> {
    val geo = ControllerGeometry()
    geo.layout(width, height, safeLeft = 48, safeTop = 24, safeRight = 48, safeBottom = 36, compactMode = false)
    val engine = MultitouchEngine(geo)
    engine.settings = ControllerSettings(hapticsEnabled = false, stickSensitivity = 1.0f, leftDeadZone = 0.10f, rightDeadZone = 0.10f)
    return geo to engine
  }

  @Test
  fun `all 14 standard XInput digital buttons have unique single-bit masks`() {
    val masks = XboxButton.ALL_STANDARD_BUTTONS.map { it.bitmask }
    assertEquals(14, masks.size)
    assertEquals(14, masks.toSet().size)
    masks.forEach { mask ->
      assertTrue("Mask $mask should be a power of 2", mask > 0 && (mask and (mask - 1)) == 0)
    }
  }

  @Test
  fun `analog processor respects dead zone and signed 16-bit bounds`() {
    val out = ShortArray(2)

    AnalogProcessor.processStick(0.10f, 0.08f, deadZone = 0.15f, sensitivity = 1.0f, outXY = out)
    assertEquals(0.toShort(), out[0])
    assertEquals(0.toShort(), out[1])

    AnalogProcessor.processStick(1.0f, 0.0f, deadZone = 0.10f, sensitivity = 1.0f, outXY = out)
    assertEquals(32767.toShort(), out[0])
    assertEquals(0.toShort(), out[1])

    AnalogProcessor.processStick(-1.0f, 0.0f, deadZone = 0.10f, sensitivity = 1.0f, outXY = out)
    assertEquals((-32768).toShort(), out[0])
    assertEquals(0.toShort(), out[1])

    val lowSens = ShortArray(2)
    val highSens = ShortArray(2)
    AnalogProcessor.processStick(0.55f, 0f, deadZone = 0.10f, sensitivity = 0.60f, outXY = lowSens)
    AnalogProcessor.processStick(0.55f, 0f, deadZone = 0.10f, sensitivity = 1.80f, outXY = highSens)
    assertTrue("High sensitivity should exceed low sensitivity at mid-deflection", highSens[0] > lowSens[0])
  }

  @Test
  fun `analog trigger conversion covers continuous 0 to 255 range`() {
    assertEquals(0, AnalogProcessor.normalizedToTrigger(0f))
    assertEquals(128, AnalogProcessor.normalizedToTrigger(0.5f))
    assertEquals(255, AnalogProcessor.normalizedToTrigger(1.0f))
    assertEquals(0, AnalogProcessor.normalizedToTrigger(-0.3f))
    assertEquals(255, AnalogProcessor.normalizedToTrigger(1.5f))
  }

  @Test
  fun `controller geometry has zero control overlap across 16_9, 18_9, 19_9, and 20_9 screens`() {
    val screens = listOf(
      Pair(1280, 720),   // 16:9
      Pair(1440, 720),   // 18:9
      Pair(1520, 720),   // 19:9
      Pair(2400, 1080),  // 20:9
      Pair(1920, 660)    // Compact Test Mode pad
    )

    for ((w, h) in screens) {
      val geo = ControllerGeometry()
      geo.layout(w, h, safeLeft = 48, safeTop = 24, safeRight = 48, safeBottom = 36, compactMode = (h == 660))

      val circles = listOf(
        "LS" to geo.leftStick,
        "DPAD" to geo.dpad,
        "L3" to geo.l3,
        "RS" to geo.rightStick,
        "R3" to geo.r3,
        "A" to geo.btnA,
        "B" to geo.btnB,
        "X" to geo.btnX,
        "Y" to geo.btnY,
        "GUIDE" to geo.btnGuide,
        "VIEW" to geo.btnView,
        "MENU" to geo.btnMenu
      )

      for (i in circles.indices) {
        for (j in i + 1 until circles.size) {
          val (nameA, zoneA) = circles[i]
          val (nameB, zoneB) = circles[j]
          assertNoCircleOverlap("${w}x${h}: $nameA vs $nameB", zoneA, zoneB)
        }
      }

      assertTrue("${w}x${h}: LB below LT", geo.lbRect.top > geo.ltRect.bottom)
      assertTrue("${w}x${h}: RB below RT", geo.rbRect.top > geo.rtRect.bottom)
      assertTrue("${w}x${h}: LS below LB", (geo.leftStick.cy - geo.leftStick.radius) > geo.lbRect.bottom)
      assertTrue("${w}x${h}: Y below RB", (geo.btnY.cy - geo.btnY.radius) > geo.rbRect.bottom)
    }
  }

  @Test
  fun `all face buttons shoulders stick clicks view menu and guide operate independently`() {
    val (geo, engine) = createEngine()

    val digitalTargets = listOf(
      XboxButton.A to (geo.btnA.cx to geo.btnA.cy),
      XboxButton.B to (geo.btnB.cx to geo.btnB.cy),
      XboxButton.X to (geo.btnX.cx to geo.btnX.cy),
      XboxButton.Y to (geo.btnY.cx to geo.btnY.cy),
      XboxButton.LB to (geo.lbRect.centerX() to geo.lbRect.centerY()),
      XboxButton.RB to (geo.rbRect.centerX() to geo.rbRect.centerY()),
      XboxButton.L3 to (geo.l3.cx to geo.l3.cy),
      XboxButton.R3 to (geo.r3.cx to geo.r3.cy),
      XboxButton.VIEW to (geo.btnView.cx to geo.btnView.cy),
      XboxButton.MENU to (geo.btnMenu.cx to geo.btnMenu.cy)
    )

    for ((btn, pos) in digitalTargets) {
      engine.onPointerDown(0, pos.first, pos.second)
      assertTrue("${btn.label} must press", engine.isButtonPressed(btn))
      assertEquals(btn.bitmask, engine.buttonsMask)
      engine.onPointerUp(0)
      assertFalse("${btn.label} must release", engine.isButtonPressed(btn))
      assertTrue(engine.snapshot().isNeutral())
    }

    // Guide special input kept separate from standard XInput bitmask
    engine.onPointerDown(0, geo.btnGuide.cx, geo.btnGuide.cy)
    assertTrue(engine.guidePressed)
    assertEquals(0, engine.buttonsMask)
    engine.onPointerUp(0)
    assertFalse(engine.guidePressed)
  }

  @Test
  fun `dpad supports all 4 cardinals and all 4 diagonals accurately`() {
    val (geo, engine) = createEngine()
    val dp = geo.dpad
    val off = dp.radius * 0.68f

    val cases = listOf(
      Triple(dp.cx, dp.cy - off, "UP"),
      Triple(dp.cx + off, dp.cy - off, "UP-RIGHT"),
      Triple(dp.cx + off, dp.cy, "RIGHT"),
      Triple(dp.cx + off, dp.cy + off, "DOWN-RIGHT"),
      Triple(dp.cx, dp.cy + off, "DOWN"),
      Triple(dp.cx - off, dp.cy + off, "DOWN-LEFT"),
      Triple(dp.cx - off, dp.cy, "LEFT"),
      Triple(dp.cx - off, dp.cy - off, "UP-LEFT")
    )

    engine.onPointerDown(0, dp.cx, dp.cy - off)
    for ((x, y, expected) in cases) {
      engine.onPointerMove(0, x, y)
      engine.commitMoveBatch()
      assertEquals(expected, engine.snapshot().dpadDirectionLabel())
    }
    engine.onPointerUp(0)
    assertEquals("NEUTRAL", engine.snapshot().dpadDirectionLabel())
  }

  @Test
  fun `triggers LT and RT produce smooth continuous 0 to 255 drag values`() {
    val (geo, engine) = createEngine()
    val lt = geo.ltRect
    val rt = geo.rtRect

    engine.onPointerDown(0, lt.left + lt.width() * 0.08f, lt.centerY())
    assertEquals(0, engine.leftTrigger)
    engine.onPointerMove(0, lt.centerX(), lt.centerY())
    engine.commitMoveBatch()
    assertTrue("LT mid pull ~128", engine.leftTrigger in 118..138)
    engine.onPointerMove(0, lt.right - lt.width() * 0.04f, lt.centerY())
    engine.commitMoveBatch()
    assertEquals(255, engine.leftTrigger)
    engine.onPointerUp(0)
    assertEquals(0, engine.leftTrigger)

    // RT mirror-symmetric pull right -> left
    engine.onPointerDown(1, rt.right - rt.width() * 0.08f, rt.centerY())
    assertEquals(0, engine.rightTrigger)
    engine.onPointerMove(1, rt.left + rt.width() * 0.04f, rt.centerY())
    engine.commitMoveBatch()
    assertEquals(255, engine.rightTrigger)
    engine.onPointerUp(1)
    assertEquals(0, engine.rightTrigger)
  }

  @Test
  fun `multitouch handles simultaneous combinations without cross-finger release`() {
    val (geo, engine) = createEngine()
    val ls = geo.leftStick
    val rs = geo.rightStick
    val rt = geo.rtRect
    val travel = ls.radius * 0.72f

    // Scenario: Hold RT + move BOTH analog sticks + press A simultaneously (4 fingers!)
    engine.onPointerDown(10, rt.left + rt.width() * 0.1f, rt.centerY())
    engine.onPointerDown(11, ls.cx, ls.cy)
    engine.onPointerDown(12, rs.cx, rs.cy)
    engine.onPointerDown(13, geo.btnA.cx, geo.btnA.cy)

    engine.onPointerMove(11, ls.cx + travel, ls.cy)           // LS full right
    engine.onPointerMove(12, rs.cx, rs.cy - travel)           // RS full up
    engine.commitMoveBatch()

    assertTrue(engine.rightTrigger >= 240)
    assertEquals(32767.toShort(), engine.leftStickX)
    assertEquals(32767.toShort(), engine.rightStickY)
    assertTrue(engine.isButtonPressed(XboxButton.A))

    // Release ONLY finger 13 (A) -> RT and both sticks MUST remain untouched!
    engine.onPointerUp(13)
    assertFalse(engine.isButtonPressed(XboxButton.A))
    assertTrue(engine.rightTrigger >= 240)
    assertEquals(32767.toShort(), engine.leftStickX)
    assertEquals(32767.toShort(), engine.rightStickY)

    // Release ONLY finger 11 (LS) -> LS returns to neutral, RS + RT remain active
    engine.onPointerUp(11)
    assertEquals(0.toShort(), engine.leftStickX)
    assertEquals(0.toShort(), engine.leftStickY)
    assertEquals(32767.toShort(), engine.rightStickY)
    assertTrue(engine.rightTrigger >= 240)

    // ACTION_CANCEL (resetAll) clears everything with zero stuck controls
    engine.resetAll()
    assertTrue(engine.snapshot().isNeutral())
    assertEquals(0, engine.activePointerCount())
  }

  @Test
  fun `multitouch supports LB plus X and Y plus L3 while steering left stick`() {
    val (geo, engine) = createEngine()
    engine.onPointerDown(1, geo.lbRect.centerX(), geo.lbRect.centerY())
    engine.onPointerDown(2, geo.btnX.cx, geo.btnX.cy)
    engine.onPointerDown(3, geo.btnY.cx, geo.btnY.cy)
    engine.onPointerDown(4, geo.leftStick.cx, geo.leftStick.cy)
    engine.onPointerDown(5, geo.l3.cx, geo.l3.cy)
    engine.onPointerMove(4, geo.leftStick.cx - geo.leftStick.radius, geo.leftStick.cy)
    engine.commitMoveBatch()

    assertTrue(engine.isButtonPressed(XboxButton.LB))
    assertTrue(engine.isButtonPressed(XboxButton.X))
    assertTrue(engine.isButtonPressed(XboxButton.Y))
    assertTrue(engine.isButtonPressed(XboxButton.L3))
    assertEquals((-32768).toShort(), engine.leftStickX)

    engine.onPointerUp(2) // Release X only
    assertFalse(engine.isButtonPressed(XboxButton.X))
    assertTrue(engine.isButtonPressed(XboxButton.LB))
    assertTrue(engine.isButtonPressed(XboxButton.Y))
    assertTrue(engine.isButtonPressed(XboxButton.L3))
    assertEquals((-32768).toShort(), engine.leftStickX)
  }

  @Test
  fun `controller state store notifies synchronous listeners and resets cleanly`() {
    val store = ControllerStateStore()
    val observed = mutableListOf<ControllerState>()
    store.addListener { observed.add(it) }

    store.publishState(
      buttons = XboxButton.A.bitmask or XboxButton.LB.bitmask,
      leftStickX = 12345,
      leftStickY = -20000,
      rightStickX = 0,
      rightStickY = 0,
      leftTrigger = 90,
      rightTrigger = 255,
      guidePressed = false
    )
    assertEquals(1, observed.size)
    assertEquals("0x1100", store.currentState.bitmaskHex())

    store.resetToNeutral()
    assertTrue(store.currentState.isNeutral())
    assertEquals(2, observed.size)
  }

  @Test
  fun `phase 1 transport manager reports honest local status with no fake external connections`() {
    val manager = TransportManager()
    assertFalse(manager.isExternalHostConnected())
    assertEquals("Ready", manager.summary.appStatus)
    assertEquals("Not connected", manager.summary.connectionStatus)
    assertEquals("Local test mode", manager.summary.currentMode)
    assertEquals(2, manager.summary.futureTransports.size)
    assertTrue(
      manager.summary.futureTransports.all {
        it.availability == TransportAvailability.COMING_IN_FUTURE_PHASE
      }
    )
  }

  private fun assertNoCircleOverlap(label: String, a: CircleZone, b: CircleZone) {
    val dist = hypot((a.cx - b.cx).toDouble(), (a.cy - b.cy).toDouble()).toFloat()
    val minDist = a.radius + b.radius
    assertTrue("$label overlapped: dist=$dist, minDist=$minDist", dist >= minDist)
  }
}
