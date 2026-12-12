package com.example

import com.example.bluetooth.BluetoothProtocolSession
import com.example.input.ControllerState
import com.example.input.RealTimeInputQueue
import com.example.input.XboxButton
import com.example.protocol.BondPadProtocol
import com.example.settings.ControllerSettings
import com.example.ui.controller.ControlTarget
import com.example.ui.controller.ControllerGeometry
import com.example.ui.controller.MultitouchEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class Phase5RealTimeAndStabilityTest {

  @Test
  fun realTimeInputQueue_preservesRapidButtonPressAndReleaseWhileCoalescingAnalog() {
    val queue = RealTimeInputQueue(transitionCapacity = 16)

    // 1. Coalesce 50 pure analog updates into a single latest state (zero stale analog backlog)
    for (i in 1..50) {
      val analogOnly = ControllerState(
        leftStickX = (i * 600).toShort(),
        rightTrigger = (i * 5).coerceAtMost(255)
      )
      assertFalse(queue.offer(analogOnly))
    }
    assertTrue("Analog updates should coalesce", queue.coalescedAnalogCount == 49L)

    // 2. Rapid A press -> immediate release -> B press -> release within <1ms before any poll
    val pressA = ControllerState(buttons = XboxButton.A.bitmask, leftStickX = 30000, rightTrigger = 250)
    val releaseA = ControllerState(buttons = 0, leftStickX = 30000, rightTrigger = 250)
    val pressB = ControllerState(buttons = XboxButton.B.bitmask, leftStickX = 30000, rightTrigger = 250)
    val releaseB = ControllerState(buttons = 0, leftStickX = 30000, rightTrigger = 250)

    assertTrue(queue.offer(pressA))
    assertTrue(queue.offer(releaseA))
    assertTrue(queue.offer(pressB))
    assertTrue(queue.offer(releaseB))

    // Even when allowAnalogNow=false (pacing window not yet elapsed), ALL 4 button transitions must drain immediately in FIFO order!
    val d1 = queue.pollNext(allowAnalogNow = false)
    val d2 = queue.pollNext(allowAnalogNow = false)
    val d3 = queue.pollNext(allowAnalogNow = false)
    val d4 = queue.pollNext(allowAnalogNow = false)
    val d5 = queue.pollNext(allowAnalogNow = false)

    assertNotNull(d1)
    assertNotNull(d2)
    assertNotNull(d3)
    assertNotNull(d4)
    assertNull(d5)

    assertTrue(d1!!.isButtonTransition && d1.state.isPressed(XboxButton.A))
    assertTrue(d2!!.isButtonTransition && d2.state.buttons == 0)
    assertTrue(d3!!.isButtonTransition && d3.state.isPressed(XboxButton.B))
    assertTrue(d4!!.isButtonTransition && d4.state.buttons == 0)
  }

  @Test
  fun realTimeInputQueue_resetToNeutralPurgesStaleTransitions() {
    val queue = RealTimeInputQueue(transitionCapacity = 16)
    queue.offer(ControllerState(buttons = XboxButton.X.bitmask))
    queue.offer(ControllerState(buttons = XboxButton.Y.bitmask))
    queue.offer(ControllerState(buttons = XboxButton.LB.bitmask, leftTrigger = 200))

    queue.resetToNeutral()

    val first = queue.pollNext(allowAnalogNow = false)
    assertNotNull(first)
    assertTrue(first!!.isButtonTransition)
    assertTrue("Failsafe reset must immediately yield NEUTRAL", first.state.isNeutral())
    assertNull("All stale transitions prior to reset must be purged", queue.pollNext(allowAnalogNow = true))
  }

  @Test
  fun bluetoothProtocolSession_deliversBackToBackRapidTapPressAndReleaseWithoutLoss() {
    val clientToServerOut = PipedOutputStream()
    val clientToServerIn = PipedInputStream(clientToServerOut, 16384)
    val serverToClientOut = PipedOutputStream()
    val serverToClientIn = PipedInputStream(serverToClientOut, 16384)

    val code = "615243"
    val sessionId = 0x0A0B0C0D11223344L
    val nonce = ByteArray(16) { (it * 7 + 3).toByte() }

    val receivedButtons = mutableListOf<Int>()
    val sawTapSequence = CountDownLatch(1)
    val sawPong = CountDownLatch(1)

    val serverThread = Thread {
      try {
        val hello = BondPadProtocol.readFrame(clientToServerIn)
        assertEquals(BondPadProtocol.MSG_HELLO, hello.msgType)
        serverToClientOut.write(
          BondPadProtocol.encodeHelloAck(
            1L,
            BondPadProtocol.CAPABILITY_PHASE4_BLUETOOTH,
            true,
            BondPadProtocol.HELLO_STATUS_READY
          )
        )
        serverToClientOut.write(BondPadProtocol.encodeAuthChallenge(2L, sessionId, nonce))
        serverToClientOut.flush()

        val authResp = BondPadProtocol.readFrame(clientToServerIn)
        val parsedResp = BondPadProtocol.decodeAuthResponse(authResp)
        assertTrue(
          BondPadProtocol.verifyAuthProofConstantTime(
            BondPadProtocol.computeAuthProof(code, nonce, sessionId),
            parsedResp.hmacProof
          )
        )
        serverToClientOut.write(BondPadProtocol.encodeAuthResult(3L, BondPadProtocol.PAIR_ACCEPTED, sessionId))
        // Immediately test PING -> PONG RTT round-trip support over Bluetooth
        serverToClientOut.write(BondPadProtocol.encodePing(4L, sessionId, 4242))
        serverToClientOut.flush()

        while (true) {
          val frame = BondPadProtocol.readFrame(clientToServerIn)
          when (frame.msgType) {
            BondPadProtocol.MSG_PONG -> {
              if (BondPadProtocol.decodePingId(frame) == 4242) {
                sawPong.countDown()
              }
            }
            BondPadProtocol.MSG_CONTROLLER_STATE -> {
              val decoded = BondPadProtocol.decodeControllerSnapshot(frame)
              synchronized(receivedButtons) {
                receivedButtons.add(decoded.state.buttons)
                // Verify we observed A pressed followed by A released
                val idxA = receivedButtons.indexOf(XboxButton.A.bitmask)
                if (idxA >= 0 && receivedButtons.subList(idxA + 1, receivedButtons.size).contains(0)) {
                  sawTapSequence.countDown()
                }
              }
            }
            BondPadProtocol.MSG_DISCONNECT -> return@Thread
          }
        }
      } catch (_: Throwable) {
      }
    }
    serverThread.isDaemon = true
    serverThread.start()

    val session = BluetoothProtocolSession(
      input = serverToClientIn,
      output = clientToServerOut,
      sessionCode = code,
      peerName = "WIN11-TEST",
      peerAddress = "AA:BB:CC:DD:EE:FF",
      closeTransport = {
        runCatching { clientToServerOut.close() }
        runCatching { serverToClientIn.close() }
      },
      heartbeatIntervalMs = 250L,
      sessionTimeoutMs = 3_000L,
      minSendIntervalMs = 15L // Even with 15ms analog pacing, rapid <1ms button press+release MUST BOTH arrive!
    )

    val (ok, msg) = session.performHandshake()
    assertTrue("Handshake must succeed: $msg", ok)
    session.startLoops(onMetricsUpdated = {}, onDisconnected = {})

    // Fire A press and immediate A release back-to-back within microseconds
    session.submitControllerState(ControllerState(buttons = XboxButton.A.bitmask))
    session.submitControllerState(ControllerState.NEUTRAL)

    assertTrue("Bluetooth PING->PONG RTT round-trip must succeed", sawPong.await(2, TimeUnit.SECONDS))
    assertTrue(
      "Both rapid press and release frames must arrive without being overwritten",
      sawTapSequence.await(2, TimeUnit.SECONDS)
    )

    session.disconnect("Done", sendDisconnectFrame = true)
  }

  @Test
  fun sustainedStabilityAndLatencyBenchmark_12000FramesZeroErrorsBoundedMemory() {
    val totalFrames = 12_000 // Equivalent to 100 seconds at 120 Hz
    val queue = RealTimeInputQueue(transitionCapacity = 16)
    val sessionId = 0x778899AABBCCDDEEL

    val frameBuffer = ByteArray(BondPadProtocol.CONTROLLER_STATE_FRAME_SIZE)
    val crc32 = CRC32()

    // Warm up JIT for stable timing measurements
    for (w in 1..1000) {
      val s = ControllerState(buttons = if (w % 2 == 0) XboxButton.A.bitmask else 0, leftStickX = 12345)
      BondPadProtocol.encodeControllerStateInto(frameBuffer, crc32, w.toLong(), sessionId, w * 8333L, s)
      BondPadProtocol.decodeControllerSnapshot(BondPadProtocol.readFrame(ByteArrayInputStream(frameBuffer)))
    }

    var totalEncodeNs = 0L
    var totalDecodeNs = 0L
    var maxRoundTripNs = 0L
    var sequence = 1L

    val startAllNs = System.nanoTime()
    for (i in 0 until totalFrames) {
      val angle = i * 0.05
      val lx = (cos(angle) * 32767.0).roundToInt().toShort()
      val ly = (sin(angle) * 32767.0).roundToInt().toShort()
      val rx = (sin(angle * 0.7) * 32767.0).roundToInt().toShort()
      val ry = (cos(angle * 0.7) * 32767.0).roundToInt().toShort()
      val lt = (i % 256)
      val rt = (255 - (i % 256))
      val buttons = when (i % 60) {
        0 -> XboxButton.A.bitmask
        1 -> 0
        20 -> XboxButton.X.bitmask or XboxButton.RB.bitmask
        21 -> 0
        40 -> XboxButton.DPAD_UP.bitmask or XboxButton.DPAD_RIGHT.bitmask
        41 -> 0
        else -> 0
      }

      val state = ControllerState(
        buttons = buttons,
        leftStickX = lx,
        leftStickY = ly,
        rightStickX = rx,
        rightStickY = ry,
        leftTrigger = lt,
        rightTrigger = rt,
        guidePressed = false
      )

      queue.offer(state)
      val item = queue.pollNext(allowAnalogNow = true)
      assertNotNull(item)

      val t0 = System.nanoTime()
      BondPadProtocol.encodeControllerStateInto(frameBuffer, crc32, sequence, sessionId, i * 8333L, item!!.state)
      val t1 = System.nanoTime()
      val frame = BondPadProtocol.readFrame(ByteArrayInputStream(frameBuffer))
      val decoded = BondPadProtocol.decodeControllerSnapshot(frame)
      val t2 = System.nanoTime()

      totalEncodeNs += (t1 - t0)
      totalDecodeNs += (t2 - t1)
      val iterNs = t2 - t0
      if (iterNs > maxRoundTripNs) maxRoundTripNs = iterNs

      assertEquals(sequence, decoded.sequence)
      assertEquals(sessionId, decoded.sessionId)
      assertEquals(state, decoded.state)
      sequence++
    }
    val totalMs = (System.nanoTime() - startAllNs) / 1_000_000.0
    val avgEncodeUs = (totalEncodeNs.toDouble() / totalFrames) / 1000.0
    val avgDecodeUs = (totalDecodeNs.toDouble() / totalFrames) / 1000.0
    val maxCodecUs = maxRoundTripNs / 1000.0

    assertEquals(0L, queue.overflowDroppedTransitions)
    assertTrue("Total 12,000-frame benchmark should finish well under 10 seconds (was ${totalMs}ms)", totalMs < 10_000.0)
    assertTrue("Average encode time should be < 500 us (was ${avgEncodeUs} us)", avgEncodeUs < 500.0)
    assertTrue("Average decode time should be < 500 us (was ${avgDecodeUs} us)", avgDecodeUs < 500.0)

    println(
      "PHASE5_JVM_BENCHMARK frames=$totalFrames totalMs=${"%.2f".format(totalMs)} " +
        "avgEncodeUs=${"%.2f".format(avgEncodeUs)} avgDecodeUs=${"%.2f".format(avgDecodeUs)} " +
        "maxCodecUs=${"%.2f".format(maxCodecUs)} preservedTransitions=${queue.preservedTransitionsCount}"
    )
  }

  @Test
  fun everyXboxControllerKeyAndAxisRegistersAccuratelyAndReleasesToNeutral() {
    val geo = ControllerGeometry()
    geo.layout(2400, 1080, safeLeft = 64, safeTop = 24, safeRight = 64, safeBottom = 36, compactMode = false)
    val engine = MultitouchEngine(geo).apply {
      settings = ControllerSettings(hapticsEnabled = false, stickSensitivity = 1.0f, leftDeadZone = 0.08f, rightDeadZone = 0.08f)
    }

    // 1. All 10 dedicated digital buttons
    val buttons = listOf(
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
    for ((btn, xy) in buttons) {
      engine.onPointerDown(0, xy.first, xy.second)
      assertTrue("${btn.label} must press immediately", engine.isButtonPressed(btn))
      assertEquals(btn.bitmask, engine.buttonsMask)
      engine.onPointerUp(0)
      assertTrue("${btn.label} must return cleanly to neutral", engine.snapshot().isNeutral())
    }

    // 2. Xbox Guide button
    engine.onPointerDown(0, geo.btnGuide.cx, geo.btnGuide.cy)
    assertTrue("Guide button must register", engine.guidePressed)
    engine.onPointerUp(0)
    assertFalse("Guide button must release", engine.guidePressed)

    // 3. All 4 D-pad cardinals + 4 diagonals
    val dpadOff = geo.dpad.radius * 0.70f
    val dpadDirections = listOf(
      Triple(geo.dpad.cx, geo.dpad.cy - dpadOff, XboxButton.DPAD_UP.bitmask),
      Triple(geo.dpad.cx + dpadOff, geo.dpad.cy - dpadOff, XboxButton.DPAD_UP.bitmask or XboxButton.DPAD_RIGHT.bitmask),
      Triple(geo.dpad.cx + dpadOff, geo.dpad.cy, XboxButton.DPAD_RIGHT.bitmask),
      Triple(geo.dpad.cx + dpadOff, geo.dpad.cy + dpadOff, XboxButton.DPAD_DOWN.bitmask or XboxButton.DPAD_RIGHT.bitmask),
      Triple(geo.dpad.cx, geo.dpad.cy + dpadOff, XboxButton.DPAD_DOWN.bitmask),
      Triple(geo.dpad.cx - dpadOff, geo.dpad.cy + dpadOff, XboxButton.DPAD_DOWN.bitmask or XboxButton.DPAD_LEFT.bitmask),
      Triple(geo.dpad.cx - dpadOff, geo.dpad.cy, XboxButton.DPAD_LEFT.bitmask),
      Triple(geo.dpad.cx - dpadOff, geo.dpad.cy - dpadOff, XboxButton.DPAD_UP.bitmask or XboxButton.DPAD_LEFT.bitmask)
    )
    for ((x, y, expectedMask) in dpadDirections) {
      engine.onPointerDown(0, x, y)
      assertEquals(expectedMask, engine.buttonsMask)
      engine.onPointerUp(0)
      assertTrue(engine.snapshot().isNeutral())
    }

    // 4. Left & Right analog sticks across all 4 cardinals
    val lsTravel = geo.leftStick.radius * 0.78f
    engine.onPointerDown(0, geo.leftStick.cx, geo.leftStick.cy)
    engine.onPointerMove(0, geo.leftStick.cx + lsTravel, geo.leftStick.cy)
    assertTrue(engine.commitMoveBatch())
    assertEquals(32767.toShort(), engine.leftStickX)
    engine.onPointerMove(0, geo.leftStick.cx - lsTravel, geo.leftStick.cy)
    assertTrue(engine.commitMoveBatch())
    assertEquals((-32768).toShort(), engine.leftStickX)
    engine.onPointerMove(0, geo.leftStick.cx, geo.leftStick.cy - lsTravel)
    assertTrue(engine.commitMoveBatch())
    assertEquals(32767.toShort(), engine.leftStickY)
    engine.onPointerMove(0, geo.leftStick.cx, geo.leftStick.cy + lsTravel)
    assertTrue(engine.commitMoveBatch())
    assertEquals((-32768).toShort(), engine.leftStickY)
    engine.onPointerUp(0)
    assertTrue(engine.snapshot().isNeutral())

    val rsTravel = geo.rightStick.radius * 0.78f
    engine.onPointerDown(1, geo.rightStick.cx, geo.rightStick.cy)
    engine.onPointerMove(1, geo.rightStick.cx + rsTravel, geo.rightStick.cy)
    assertTrue(engine.commitMoveBatch())
    assertEquals(32767.toShort(), engine.rightStickX)
    engine.onPointerMove(1, geo.rightStick.cx, geo.rightStick.cy + rsTravel)
    assertTrue(engine.commitMoveBatch())
    assertEquals((-32768).toShort(), engine.rightStickY)
    engine.onPointerUp(1)
    assertTrue(engine.snapshot().isNeutral())

    // 5. LT & RT full 0..255 pull + release
    engine.onPointerDown(2, geo.ltRect.right - geo.ltRect.width() * 0.04f, geo.ltRect.centerY())
    engine.onPointerDown(3, geo.rtRect.left + geo.rtRect.width() * 0.04f, geo.rtRect.centerY())
    assertEquals(255, engine.leftTrigger)
    assertEquals(255, engine.rightTrigger)
    engine.onPointerUp(2)
    engine.onPointerUp(3)
    assertTrue(engine.snapshot().isNeutral())
  }

  @Test
  fun abxyThumbRollTransitionsCleanlyAndStationaryHoldSkipsRedundantMoveRedraws() {
    val geo = ControllerGeometry()
    geo.layout(1920, 1080, safeLeft = 48, safeTop = 24, safeRight = 48, safeBottom = 36, compactMode = false)
    val engine = MultitouchEngine(geo)

    // Press A, then micro-jitter on A: commitMoveBatch() must return false (no redundant redraw/transmit!)
    assertEquals(ControlTarget.BTN_A, engine.onPointerDown(0, geo.btnA.cx, geo.btnA.cy))
    assertTrue(engine.isButtonPressed(XboxButton.A))
    engine.onPointerMove(0, geo.btnA.cx + 2f, geo.btnA.cy - 2f)
    assertFalse("Stationary micro-jitter on held button must not trigger redraws", engine.commitMoveBatch())

    // Roll thumb smoothly from A -> B -> Y -> X without lifting
    engine.onPointerMove(0, geo.btnB.cx, geo.btnB.cy)
    assertTrue("Rolling onto B must report state change", engine.commitMoveBatch())
    assertFalse(engine.isButtonPressed(XboxButton.A))
    assertTrue(engine.isButtonPressed(XboxButton.B))

    engine.onPointerMove(0, geo.btnY.cx, geo.btnY.cy)
    assertTrue("Rolling onto Y must report state change", engine.commitMoveBatch())
    assertFalse(engine.isButtonPressed(XboxButton.B))
    assertTrue(engine.isButtonPressed(XboxButton.Y))

    engine.onPointerMove(0, geo.btnX.cx, geo.btnX.cy)
    assertTrue("Rolling onto X must report state change", engine.commitMoveBatch())
    assertFalse(engine.isButtonPressed(XboxButton.Y))
    assertTrue(engine.isButtonPressed(XboxButton.X))

    engine.onPointerUp(0)
    assertTrue(engine.snapshot().isNeutral())
  }

  @Test
  fun shoulderBoundarySeparationPreventsLtLbMisHitsAndTracksTriggerZeroDrag() {
    val geo = ControllerGeometry()
    geo.layout(1920, 1080, safeLeft = 48, safeTop = 24, safeRight = 48, safeBottom = 36, compactMode = false)
    val engine = MultitouchEngine(geo)

    // Touching the very top edge of LB and RB must strictly hit LB and RB, never LT or RT
    assertEquals(ControlTarget.LB, geo.hitTest(geo.lbRect.centerX(), geo.lbRect.top + 1f))
    assertEquals(ControlTarget.RB, geo.hitTest(geo.rbRect.centerX(), geo.rbRect.top + 1f))
    // Touching the very bottom edge of LT and RT must strictly hit LT and RT, never LB or RB
    assertEquals(ControlTarget.LT, geo.hitTest(geo.ltRect.centerX(), geo.ltRect.bottom - 1f))
    assertEquals(ControlTarget.RT, geo.hitTest(geo.rtRect.centerX(), geo.rtRect.bottom - 1f))

    // Dragging LT from 255 back down to 0 while keeping finger pressed must keep isLeftTriggerActive = true
    engine.onPointerDown(0, geo.ltRect.right - geo.ltRect.width() * 0.04f, geo.ltRect.centerY())
    assertEquals(255, engine.leftTrigger)
    assertTrue(engine.isLeftTriggerActive)
    engine.onPointerMove(0, geo.ltRect.left + geo.ltRect.width() * 0.04f, geo.ltRect.centerY())
    assertTrue(engine.commitMoveBatch())
    assertEquals(0, engine.leftTrigger)
    assertTrue("Active flag must stay true until finger lifts so visual gauge tracks back to 0 immediately", engine.isLeftTriggerActive)
    engine.onPointerUp(0)
    assertFalse(engine.isLeftTriggerActive)
  }
}
