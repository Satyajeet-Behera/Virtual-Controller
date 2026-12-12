package com.example

import com.example.bluetooth.BluetoothProtocolSession
import com.example.input.ControllerState
import com.example.input.XboxButton
import com.example.protocol.BondPadProtocol
import com.example.transport.ControllerTransport
import com.example.transport.TransportAvailability
import com.example.transport.TransportDescriptor
import com.example.transport.TransportManager
import com.example.transport.TransportStatus
import com.example.transport.TransportType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class BluetoothProtocolAndTransportTest {

  private class OneByteChunkInputStream(private val data: ByteArray) : InputStream() {
    private var index = 0
    override fun read(): Int = if (index < data.size) data[index++].toInt() and 0xFF else -1
    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (index >= data.size) return -1
      b[off] = data[index++]
      return 1
    }
  }

  private class RecordingTransport(
    private val type: TransportType,
    var connected: Boolean
  ) : ControllerTransport {
    val receivedStates = mutableListOf<ControllerState>()
    var disconnectCount = 0

    override val descriptor = TransportDescriptor(
      type = type,
      title = type.name,
      subtitle = "Test transport",
      availability = TransportAvailability.READY
    )

    override fun isConnected(): Boolean = connected

    override fun onStateUpdated(state: ControllerState) {
      receivedStates.add(state)
    }

    override fun disconnect(reason: String) {
      disconnectCount++
      connected = false
    }

    override fun getTransportStatus(): TransportStatus = TransportStatus(
      type = type,
      isConnected = connected,
      statusLabel = if (connected) "Connected" else "Disconnected"
    )
  }

  @Test
  fun authFramesRoundTrip_andHmacVerificationRejectsTampering() {
    val sessionId = 0x1122334455667788L
    val nonce = ByteArray(16) { idx -> (idx * 17 + 5).toByte() }
    val code = "482913"

    val challengeFrame = BondPadProtocol.encodeAuthChallenge(1L, sessionId, nonce)
    val decodedChallenge = BondPadProtocol.decodeAuthChallenge(
      BondPadProtocol.readFrame(ByteArrayInputStream(challengeFrame))
    )
    assertEquals(sessionId, decodedChallenge.sessionId)
    assertArrayEquals(nonce, decodedChallenge.challengeNonce)

    val proof = BondPadProtocol.computeAuthProof(code, nonce, sessionId)
    val wrongCodeProof = BondPadProtocol.computeAuthProof("000000", nonce, sessionId)
    val wrongSessionProof = BondPadProtocol.computeAuthProof(code, nonce, sessionId + 1L)
    assertEquals(32, proof.size)
    assertTrue(BondPadProtocol.verifyAuthProofConstantTime(proof, proof.copyOf()))
    assertFalse(BondPadProtocol.verifyAuthProofConstantTime(proof, wrongCodeProof))
    assertFalse(BondPadProtocol.verifyAuthProofConstantTime(proof, wrongSessionProof))

    val responseFrame = BondPadProtocol.encodeAuthResponse(2L, sessionId, proof)
    val decodedResp = BondPadProtocol.decodeAuthResponse(
      BondPadProtocol.readFrame(ByteArrayInputStream(responseFrame))
    )
    assertEquals(sessionId, decodedResp.sessionId)
    assertArrayEquals(proof, decodedResp.hmacProof)

    val resultFrame = BondPadProtocol.encodeAuthResult(3L, BondPadProtocol.PAIR_ACCEPTED, sessionId)
    val decodedResult = BondPadProtocol.decodeAuthResult(
      BondPadProtocol.readFrame(ByteArrayInputStream(resultFrame))
    )
    assertEquals(BondPadProtocol.PAIR_ACCEPTED, decodedResult.result)
    assertEquals(sessionId, decodedResult.sessionId)
  }

  @Test
  fun streamFraming_handlesOneBytePartialReadsAndMultiFrameStream() {
    val f1 = BondPadProtocol.encodeHello(1L, BondPadProtocol.CAPABILITY_PHASE4_BLUETOOTH)
    val f2 = BondPadProtocol.encodeHeartbeat(2L, 0xCAFEBABEL)
    val combined = ByteArrayOutputStream().apply {
      write(f1)
      write(f2)
    }.toByteArray()

    val chunkedStream = OneByteChunkInputStream(combined)
    val d1 = BondPadProtocol.readFrame(chunkedStream)
    val d2 = BondPadProtocol.readFrame(chunkedStream)

    assertEquals(BondPadProtocol.MSG_HELLO, d1.msgType)
    assertEquals(1L, d1.sequence)
    assertEquals(BondPadProtocol.MSG_HEARTBEAT, d2.msgType)
    assertEquals(0xCAFEBABEL, BondPadProtocol.decodeHeartbeatSessionId(d2))
  }

  @Test
  fun streamFraming_rejectsBadCrcAndUnsupportedVersion() {
    val frame = BondPadProtocol.encodeHeartbeat(1L, 1234L)
    val corruptedCrc = frame.copyOf().apply { this[size - 1] = (this[size - 1].toInt() xor 0xFF).toByte() }
    try {
      BondPadProtocol.readFrame(ByteArrayInputStream(corruptedCrc))
      fail("Expected CRC mismatch rejection")
    } catch (_: BondPadProtocol.MalformedPacketException) {
      // Expected
    }

    val badVersion = frame.copyOf().apply { this[2] = 0x09 }
    try {
      BondPadProtocol.readFrame(ByteArrayInputStream(badVersion))
      fail("Expected unsupported version rejection")
    } catch (_: BondPadProtocol.MalformedPacketException) {
      // Expected
    }
  }

  @Test
  fun bluetoothProtocolSession_authenticatesTransmitsInputsAndNeutralizesOnDisconnect() {
    val clientToServerOut = PipedOutputStream()
    val clientToServerIn = PipedInputStream(clientToServerOut, 8192)
    val serverToClientOut = PipedOutputStream()
    val serverToClientIn = PipedInputStream(serverToClientOut, 8192)

    val expectedCode = "739204"
    val sessionId = 0x5544332211009988L
    val nonce = ByteArray(16) { (it + 11).toByte() }

    val receivedControllerStates = mutableListOf<ControllerState>()
    val sawDisconnectFrame = CountDownLatch(1)
    val serverError = AtomicReference<Throwable?>(null)

    val mockServerThread = Thread {
      try {
        val hello = BondPadProtocol.readFrame(clientToServerIn)
        assertEquals(BondPadProtocol.MSG_HELLO, hello.msgType)

        serverToClientOut.write(
          BondPadProtocol.encodeHelloAck(
            sequence = 1L,
            capabilities = BondPadProtocol.CAPABILITY_PHASE4_BLUETOOTH,
            pairingRequired = true,
            status = BondPadProtocol.HELLO_STATUS_READY
          )
        )
        serverToClientOut.write(BondPadProtocol.encodeAuthChallenge(2L, sessionId, nonce))
        serverToClientOut.flush()

        val respFrame = BondPadProtocol.readFrame(clientToServerIn)
        assertEquals(BondPadProtocol.MSG_AUTH_RESPONSE, respFrame.msgType)
        val resp = BondPadProtocol.decodeAuthResponse(respFrame)
        assertEquals(sessionId, resp.sessionId)
        val expectedProof = BondPadProtocol.computeAuthProof(expectedCode, nonce, sessionId)
        assertTrue(BondPadProtocol.verifyAuthProofConstantTime(expectedProof, resp.hmacProof))

        serverToClientOut.write(BondPadProtocol.encodeAuthResult(3L, BondPadProtocol.PAIR_ACCEPTED, sessionId))
        serverToClientOut.flush()

        while (true) {
          val f = BondPadProtocol.readFrame(clientToServerIn)
          when (f.msgType) {
            BondPadProtocol.MSG_CONTROLLER_STATE -> {
              val decoded = BondPadProtocol.decodeControllerSnapshot(f)
              assertEquals(sessionId, decoded.sessionId)
              synchronized(receivedControllerStates) {
                receivedControllerStates.add(decoded.state)
              }
            }
            BondPadProtocol.MSG_HEARTBEAT -> {
              serverToClientOut.write(BondPadProtocol.encodeHeartbeat(99L, sessionId))
              serverToClientOut.flush()
            }
            BondPadProtocol.MSG_DISCONNECT -> {
              sawDisconnectFrame.countDown()
              return@Thread
            }
          }
        }
      } catch (t: Throwable) {
        serverError.set(t)
      }
    }
    mockServerThread.isDaemon = true
    mockServerThread.start()

    val session = BluetoothProtocolSession(
      input = serverToClientIn,
      output = clientToServerOut,
      sessionCode = expectedCode,
      peerName = "DESKTOP-WIN11",
      peerAddress = "AA:BB:CC:DD:EE:FF",
      closeTransport = {
        runCatching { clientToServerOut.close() }
        runCatching { serverToClientIn.close() }
      },
      heartbeatIntervalMs = 200L,
      sessionTimeoutMs = 3_000L,
      minSendIntervalMs = 5L
    )

    val (ok, msg) = session.performHandshake()
    assertTrue("Handshake should succeed: $msg", ok)
    assertTrue(session.isAuthenticated())

    session.startLoops(onMetricsUpdated = {}, onDisconnected = {})

    // Submit simultaneous buttons + analog triggers + dual sticks
    val activeInput = ControllerState(
      buttons = XboxButton.A.bitmask or XboxButton.RB.bitmask or XboxButton.DPAD_UP.bitmask,
      leftStickX = 24575,
      leftStickY = -16384,
      rightStickX = -32768,
      rightStickY = 32767,
      leftTrigger = 128,
      rightTrigger = 255,
      guidePressed = true
    )
    session.submitControllerState(activeInput)

    // Wait briefly for writer thread to transmit active state
    val deadline = System.currentTimeMillis() + 1500L
    var matchedActive = false
    while (System.currentTimeMillis() < deadline && !matchedActive) {
      synchronized(receivedControllerStates) {
        matchedActive = receivedControllerStates.any {
          it.isPressed(XboxButton.A) &&
            it.isPressed(XboxButton.RB) &&
            it.isPressed(XboxButton.DPAD_UP) &&
            it.guidePressed &&
            it.rightTrigger == 255 &&
            it.leftTrigger == 128 &&
            it.leftStickX == 24575.toShort() &&
            it.rightStickY == 32767.toShort()
        }
      }
      if (!matchedActive) Thread.sleep(15L)
    }
    assertTrue("Active simultaneous controller state should be decoded over RFCOMM stream", matchedActive)

    // Graceful disconnect must transmit neutral state before MSG_DISCONNECT
    session.disconnect("Test done", sendDisconnectFrame = true)
    assertTrue("Server should receive MSG_DISCONNECT", sawDisconnectFrame.await(2, TimeUnit.SECONDS))
    assertEquals(null, serverError.get())

    synchronized(receivedControllerStates) {
      assertTrue("At least two frames should be received", receivedControllerStates.size >= 2)
      val lastState = receivedControllerStates.last()
      assertTrue("Final frame before disconnect must be neutral", lastState.isNeutral())
    }
  }

  @Test
  fun bluetoothProtocolSession_rejectsWrongCodeCleanly() {
    val clientToServerOut = PipedOutputStream()
    val clientToServerIn = PipedInputStream(clientToServerOut, 4096)
    val serverToClientOut = PipedOutputStream()
    val serverToClientIn = PipedInputStream(serverToClientOut, 4096)

    val serverThread = Thread {
      BondPadProtocol.readFrame(clientToServerIn)
      serverToClientOut.write(
        BondPadProtocol.encodeHelloAck(
          1L,
          BondPadProtocol.CAPABILITY_PHASE4_BLUETOOTH,
          true,
          BondPadProtocol.HELLO_STATUS_READY
        )
      )
      serverToClientOut.write(BondPadProtocol.encodeAuthChallenge(2L, 777L, ByteArray(16) { 3 }))
      serverToClientOut.flush()
      BondPadProtocol.readFrame(clientToServerIn)
      serverToClientOut.write(BondPadProtocol.encodeAuthResult(3L, BondPadProtocol.PAIR_REJECTED_INVALID_CODE, 0L))
      serverToClientOut.flush()
    }
    serverThread.isDaemon = true
    serverThread.start()

    val session = BluetoothProtocolSession(
      input = serverToClientIn,
      output = clientToServerOut,
      sessionCode = "111111",
      peerName = "PC",
      peerAddress = "00:11:22:33:44:55",
      closeTransport = {
        runCatching { clientToServerOut.close() }
        runCatching { serverToClientIn.close() }
      }
    )

    val (ok, _) = session.performHandshake()
    assertFalse("Wrong session code must be rejected", ok)
    assertFalse(session.isAuthenticated())
  }

  @Test
  fun transportManager_enforcesSingleActiveTransportAndNeutralizesOnSwitch() {
    val usb = RecordingTransport(TransportType.USB, connected = true)
    val bt = RecordingTransport(TransportType.BLUETOOTH, connected = true)
    val manager = TransportManager(usb, bt, initialSelection = TransportType.USB)

    val heldA = ControllerState(buttons = XboxButton.A.bitmask, rightTrigger = 204)
    manager.dispatchState(heldA)
    assertEquals(1, usb.receivedStates.size)
    assertEquals(0, bt.receivedStates.size)

    // Switch to Bluetooth -> USB must receive NEUTRAL before handoff, and never receive future states
    manager.selectTransport(TransportType.BLUETOOTH, disconnectPreviousIfConnected = false)
    assertEquals(2, usb.receivedStates.size)
    assertEquals(ControllerState.NEUTRAL, usb.receivedStates.last())
    assertEquals(TransportType.BLUETOOTH, manager.getSelectedTransportType())

    val heldB = ControllerState(buttons = XboxButton.B.bitmask, leftTrigger = 230)
    manager.dispatchState(heldB)
    assertEquals(2, usb.receivedStates.size) // USB untouched
    assertEquals(1, bt.receivedStates.size)  // Only Bluetooth receives
    assertEquals(heldB, bt.receivedStates.last())
  }
}
