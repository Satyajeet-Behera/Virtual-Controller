package com.example

import com.example.input.ControllerState
import com.example.input.XboxButton
import com.example.protocol.BondPadProtocol
import com.example.usb.PairingCodeManager
import com.example.usb.PairingVerificationResult
import com.example.usb.UsbControllerTransport
import com.example.usb.UsbNetworkDiscovery
import com.example.usb.UsbServerEngine
import com.example.usb.UsbServerState
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automated Phase 2 Android JVM test suite covering:
 * - BPv1 binary protocol encoding/decoding & IEEE 802.3 CRC32 verification
 * - Malformed packet & unsupported protocol version rejection
 * - Cryptographic 6-digit pairing manager (expiry, wrong code rejection, attempt cap, rotation)
 * - USB tethering interface discovery heuristics (RNDIS/USB ranked, Wi-Fi/cellular excluded)
 * - Live loopback TCP server integration (HELLO, pairing rejection & acceptance, single-session
 *   busy enforcement, real ControllerState streaming, PING/PONG echo, interface drop, reconnect)
 */
class UsbProtocolAndServerTest {

  @Test
  fun `BPv1 controller state frame encodes and decodes bit-exact 48-byte snapshot`() {
    val state = ControllerState(
      buttons = XboxButton.A.bitmask or
        XboxButton.LB.bitmask or
        XboxButton.DPAD_UP.bitmask or
        XboxButton.DPAD_RIGHT.bitmask or
        XboxButton.L3.bitmask,
      leftStickX = 32767,
      leftStickY = -32768,
      rightStickX = -14250,
      rightStickY = 19800,
      leftTrigger = 177,
      rightTrigger = 255,
      guidePressed = true
    )

    val buf = ByteArray(BondPadProtocol.CONTROLLER_STATE_FRAME_SIZE)
    val len = BondPadProtocol.encodeControllerStateInto(
      outBuffer = buf,
      crc32 = CRC32(),
      sequence = 42L,
      sessionId = 0x1122334455667788L,
      monotonicTimestampUs = 9876543210L,
      state = state
    )
    assertEquals(48, len)

    val frame = BondPadProtocol.readFrame(ByteArrayInputStream(buf))
    assertEquals(BondPadProtocol.PROTOCOL_VERSION, frame.version)
    assertEquals(BondPadProtocol.MSG_CONTROLLER_STATE, frame.msgType)
    assertEquals(42L, frame.sequence)

    val decoded = BondPadProtocol.decodeControllerSnapshot(frame)
    assertEquals(0x1122334455667788L, decoded.sessionId)
    assertEquals(9876543210L, decoded.monotonicTimestampUs)
    assertEquals(state, decoded.state)
    assertEquals("UP-RIGHT", decoded.state.dpadDirectionLabel())
    assertTrue(decoded.state.guidePressed)
  }

  @Test
  fun `protocol rejects bad magic, unsupported version, bad length, and corrupted CRC`() {
    val valid = BondPadProtocol.encodeHello(1L)

    // 1. Bad magic
    val badMagic = valid.copyOf().also { it[0] = 0x00 }
    assertThrowsMalformed { BondPadProtocol.readFrame(ByteArrayInputStream(badMagic)) }

    // 2. Unsupported version
    val badVer = valid.copyOf().also { it[2] = 0x02 }
    assertThrowsMalformed { BondPadProtocol.readFrame(ByteArrayInputStream(badVer)) }

    // 3. Corrupted CRC
    val badCrc = valid.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
    assertThrowsMalformed { BondPadProtocol.readFrame(ByteArrayInputStream(badCrc)) }

    // 4. Unexpected payload length
    val badLen = valid.copyOf().also { it[4] = 99 }
    assertThrowsMalformed { BondPadProtocol.readFrame(ByteArrayInputStream(badLen)) }
  }

  @Test
  fun `pairing code manager enforces 6 digits, 2 minute expiration, and attempt cap`() {
    var nowMs = 1_000_000L
    val manager = PairingCodeManager(clockMs = { nowMs })

    val code = manager.rotateCode()
    assertEquals(6, code.length)
    assertTrue(code.all { it in '0'..'9' })
    assertEquals(120, manager.remainingSeconds())

    // Wrong code rejected
    val wrong = if (code == "000000") "111111" else "000000"
    assertEquals(
      PairingVerificationResult.INVALID_CODE,
      manager.verify(wrong.toByteArray(Charsets.US_ASCII))
    )

    // Valid code accepted before expiration
    assertEquals(
      PairingVerificationResult.ACCEPTED,
      manager.verify(code.toByteArray(Charsets.US_ASCII))
    )

    // Expire after 2 minutes
    nowMs += PairingCodeManager.EXPIRATION_MS + 1L
    assertEquals(
      PairingVerificationResult.EXPIRED,
      manager.verify(code.toByteArray(Charsets.US_ASCII))
    )

    // Rotate fresh code and verify lockout after 5 wrong tries
    val rotated = manager.rotateCode()
    val wrong2 = if (rotated == "999999") "888888" else "999999"
    repeat(4) {
      assertEquals(
        PairingVerificationResult.INVALID_CODE,
        manager.verify(wrong2.toByteArray(Charsets.US_ASCII))
      )
    }
    assertEquals(
      PairingVerificationResult.TOO_MANY_ATTEMPTS,
      manager.verify(wrong2.toByteArray(Charsets.US_ASCII))
    )
  }

  @Test
  fun `usb network discovery ranks USB RNDIS interfaces and excludes Wi-Fi and cellular`() {
    val rndis = UsbNetworkDiscovery.evaluateInterface("rndis0", "rndis0", "192.168.42.129")
    assertNotNull(rndis)
    assertTrue(rndis!!.isLikelyUsbTether)
    assertTrue(rndis.confidenceScore >= 90)

    val usb0 = UsbNetworkDiscovery.evaluateInterface("usb0", "usb0", "192.168.44.1")
    assertNotNull(usb0)
    assertTrue(usb0!!.isLikelyUsbTether)

    // Wi-Fi must never be used as USB fallback
    assertNull(UsbNetworkDiscovery.evaluateInterface("wlan0", "wlan0", "192.168.1.42"))
    // Cellular and VPN excluded
    assertNull(UsbNetworkDiscovery.evaluateInterface("rmnet_data0", "rmnet_data0", "10.12.34.56"))
    assertNull(UsbNetworkDiscovery.evaluateInterface("tun0", "tun0", "10.8.0.2"))
  }

  @Test
  fun `live loopback TCP server verifies pairing, busy rejection, state streaming, ping RTT, reconnect, and cable drop`() {
    val interfaceUp = AtomicBoolean(true)
    val engine = UsbServerEngine(
      interfacePresenceChecker = { _, _ -> interfaceUp.get() }
    )
    val transport = UsbControllerTransport(engine)

    try {
      // Pick an available local ephemeral port to avoid host port collisions in CI/containers
      val testPort = java.net.ServerSocket(0).use { it.localPort }
      val started = engine.startSession(
        bindInterfaceName = "rndis0",
        bindIpAddress = "127.0.0.1",
        port = testPort,
        isWildcardFallback = false
      )
      assertTrue("USB server failed to bind 127.0.0.1:$testPort: ${engine.snapshot.value.statusMessage}", started)

      val snap1 = engine.snapshot.value
      assertEquals(UsbServerState.LISTENING, snap1.serverState)
      val validCode = snap1.pairingCode
      assertEquals(6, validCode.length)

      // 1. Incorrect pairing code MUST be rejected
      Socket("127.0.0.1", testPort).use { badSock ->
        badSock.tcpNoDelay = true
        badSock.soTimeout = 3000
        val out = badSock.getOutputStream()
        val inp = BufferedInputStream(badSock.getInputStream())

        out.write(BondPadProtocol.encodeHello(1L))
        out.flush()
        val ack = BondPadProtocol.readFrame(inp)
        assertEquals(BondPadProtocol.MSG_HELLO_ACK, ack.msgType)

        val wrongCode = if (validCode == "123456") "654321" else "123456"
        out.write(BondPadProtocol.encodePairRequest(2L, wrongCode))
        out.flush()
        val resp = BondPadProtocol.readFrame(inp)
        assertEquals(BondPadProtocol.MSG_PAIR_RESPONSE, resp.msgType)
        assertEquals(BondPadProtocol.PAIR_REJECTED_INVALID_CODE, resp.payload[0].toInt() and 0xFF)
      }
      assertFalse(transport.isConnected())

      // 2. Valid pairing code MUST establish persistent TCP session
      Socket("127.0.0.1", testPort).use { clientSock ->
        clientSock.tcpNoDelay = true
        clientSock.soTimeout = 3000
        val out = clientSock.getOutputStream()
        val inp = BufferedInputStream(clientSock.getInputStream())

        out.write(BondPadProtocol.encodeHello(1L))
        out.flush()
        assertEquals(BondPadProtocol.MSG_HELLO_ACK, BondPadProtocol.readFrame(inp).msgType)

        out.write(BondPadProtocol.encodePairRequest(2L, validCode))
        out.flush()
        val pairResp = BondPadProtocol.readFrame(inp)
        assertEquals(BondPadProtocol.MSG_PAIR_RESPONSE, pairResp.msgType)
        assertEquals(BondPadProtocol.PAIR_ACCEPTED, pairResp.payload[0].toInt() and 0xFF)
        val sessionId = BondPadProtocol.getUInt64LE(pairResp.payload, 2)
        assertTrue(sessionId != 0L)
        assertTrue(transport.isConnected())

        // 3. Concurrent second PC connection MUST be rejected with BUSY
        Socket("127.0.0.1", testPort).use { secondSock ->
          secondSock.soTimeout = 3000
          secondSock.getOutputStream().write(BondPadProtocol.encodeHello(1L))
          secondSock.getOutputStream().flush()
          val busyAck = BondPadProtocol.readFrame(BufferedInputStream(secondSock.getInputStream()))
          assertEquals(BondPadProtocol.MSG_HELLO_ACK, busyAck.msgType)
          assertEquals(BondPadProtocol.HELLO_STATUS_BUSY, BondPadProtocol.getUInt16LE(busyAck.payload, 6))
        }

        // 4. Push simultaneous multi-input ControllerState and verify exact reception
        val pressedState = ControllerState(
          buttons = XboxButton.A.bitmask or XboxButton.Y.bitmask or XboxButton.DPAD_DOWN.bitmask or XboxButton.DPAD_LEFT.bitmask,
          leftStickX = 28000,
          leftStickY = -19000,
          rightStickX = -32768,
          rightStickY = 32767,
          leftTrigger = 140,
          rightTrigger = 255,
          guidePressed = true
        )
        transport.onStateUpdated(pressedState)

        var matchedPressed = false
        var lastSeq = 0L
        for (attempt in 0 until 20) {
          val f = BondPadProtocol.readFrame(inp)
          if (f.msgType == BondPadProtocol.MSG_CONTROLLER_STATE) {
            assertTrue("Sequence must strictly increase", f.sequence > lastSeq)
            lastSeq = f.sequence
            val decoded = BondPadProtocol.decodeControllerSnapshot(f)
            if (decoded.state == pressedState) {
              matchedPressed = true
              break
            }
          }
        }
        assertTrue("Windows client must receive exact simultaneous controller snapshot", matchedPressed)

        // 5. Verify PING -> PONG echo for Windows Stopwatch RTT
        val pingId = 777
        out.write(BondPadProtocol.encodePing(3L, sessionId, pingId))
        out.flush()
        var receivedPong = false
        for (attempt in 0 until 25) {
          val f = BondPadProtocol.readFrame(inp)
          if (f.msgType == BondPadProtocol.MSG_PONG) {
            assertEquals(sessionId, BondPadProtocol.decodePingSessionId(f))
            assertEquals(pingId, BondPadProtocol.decodePingId(f))
            receivedPong = true
            break
          }
        }
        assertTrue("Server must echo PONG with matching pingId", receivedPong)

        // 6. Clean disconnect rotates pairing code and keeps server ready for reconnection
        out.write(BondPadProtocol.encodeDisconnect(4L, sessionId, BondPadProtocol.DISCONNECT_NORMAL))
        out.flush()
      }

      // Wait briefly for server to transition back to LISTENING with a rotated pairing code
      var readyForReconnect = false
      for (i in 0 until 30) {
        if (engine.snapshot.value.serverState == UsbServerState.LISTENING && !transport.isConnected()) {
          readyForReconnect = true
          break
        }
        Thread.sleep(50)
      }
      assertTrue("Server should return cleanly to LISTENING for reconnection", readyForReconnect)

      // 7. Reconnect using the rotated pairing code
      val rotatedCode = engine.snapshot.value.pairingCode
      Socket("127.0.0.1", testPort).use { reconnectSock ->
        reconnectSock.soTimeout = 3000
        val out = reconnectSock.getOutputStream()
        val inp = BufferedInputStream(reconnectSock.getInputStream())
        out.write(BondPadProtocol.encodeHello(1L))
        out.flush()
        BondPadProtocol.readFrame(inp)
        out.write(BondPadProtocol.encodePairRequest(2L, rotatedCode))
        out.flush()
        val resp = BondPadProtocol.readFrame(inp)
        assertEquals(BondPadProtocol.PAIR_ACCEPTED, resp.payload[0].toInt() and 0xFF)
      }

      // 8. Simulate USB cable unplug (interface disappearance) -> server stops automatically
      interfaceUp.set(false)
      var stoppedOnUnplug = false
      for (i in 0 until 45) {
        if (engine.snapshot.value.serverState == UsbServerState.STOPPED) {
          stoppedOnUnplug = true
          break
        }
        Thread.sleep(100)
      }
      assertTrue("Server must detect USB interface disappearance and stop cleanly", stoppedOnUnplug)
    } finally {
      engine.stopSession()
    }
  }

  private fun assertThrowsMalformed(block: () -> Unit) {
    var threw = false
    try {
      block()
    } catch (_: BondPadProtocol.MalformedPacketException) {
      threw = true
    }
    assertTrue("Expected MalformedPacketException", threw)
  }
}
