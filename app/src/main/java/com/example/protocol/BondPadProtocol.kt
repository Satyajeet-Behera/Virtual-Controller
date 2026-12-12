package com.example.protocol

import com.example.input.ControllerState
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * BOND PAD Binary Communication Protocol v1 (BPv1).
 *
 * All multi-byte integers are Little-Endian.
 *
 * Frame layout:
 *  - Bytes 0..1:  Magic ASCII 'B' (0x42), 'P' (0x50)
 *  - Byte  2:     Protocol version (0x01)
 *  - Byte  3:     Message type (0x01..0x09)
 *  - Bytes 4..5:  Payload length uint16 (0..256)
 *  - Bytes 6..7:  Flags uint16 (0x0000)
 *  - Bytes 8..11: Sequence number uint32
 *  - Bytes 12..(12+len-1): Payload
 *  - Last 4 bytes: IEEE 802.3 CRC32 over Header + Payload
 */
object BondPadProtocol {

  const val MAGIC_0: Byte = 0x42 // 'B'
  const val MAGIC_1: Byte = 0x50 // 'P'
  const val PROTOCOL_VERSION: Int = 1
  const val DEFAULT_PORT: Int = 39421

  /** Standard Bluetooth Serial Port Profile (SPP) UUID shared by Android client and Windows RFCOMM server. */
  val BLUETOOTH_SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

  const val HEADER_SIZE: Int = 12
  const val TRAILER_SIZE: Int = 4
  const val MAX_PAYLOAD_SIZE: Int = 256

  // Message Types (Phase 2: 0x01..0x09 unchanged; Phase 4 Bluetooth challenge-auth: 0x0A..0x0C)
  const val MSG_HELLO: Int = 0x01
  const val MSG_HELLO_ACK: Int = 0x02
  const val MSG_PAIR_REQUEST: Int = 0x03
  const val MSG_PAIR_RESPONSE: Int = 0x04
  const val MSG_CONTROLLER_STATE: Int = 0x05
  const val MSG_HEARTBEAT: Int = 0x06
  const val MSG_PING: Int = 0x07
  const val MSG_PONG: Int = 0x08
  const val MSG_DISCONNECT: Int = 0x09
  const val MSG_AUTH_CHALLENGE: Int = 0x0A
  const val MSG_AUTH_RESPONSE: Int = 0x0B
  const val MSG_AUTH_RESULT: Int = 0x0C

  // Fixed Payload Sizes
  const val PAYLOAD_HELLO: Int = 4
  const val PAYLOAD_HELLO_ACK: Int = 8
  const val PAYLOAD_PAIR_REQUEST: Int = 6
  const val PAYLOAD_PAIR_RESPONSE: Int = 10
  const val PAYLOAD_CONTROLLER_STATE: Int = 32
  const val PAYLOAD_HEARTBEAT: Int = 8
  const val PAYLOAD_PING: Int = 16
  const val PAYLOAD_PONG: Int = 16
  const val PAYLOAD_DISCONNECT: Int = 9
  const val PAYLOAD_AUTH_CHALLENGE: Int = 24 // uint64 sessionId + 16-byte random challenge nonce
  const val PAYLOAD_AUTH_RESPONSE: Int = 40  // uint64 sessionId + 32-byte HMAC-SHA256 proof
  const val PAYLOAD_AUTH_RESULT: Int = 10    // uint8 result + uint8 reserved + uint64 sessionId

  const val CONTROLLER_STATE_FRAME_SIZE: Int = HEADER_SIZE + PAYLOAD_CONTROLLER_STATE + TRAILER_SIZE // 48 bytes

  // Capabilities
  const val CAPABILITY_PHASE2_DIAGNOSTICS: Int = 0x00000001
  const val CAPABILITY_PHASE4_BLUETOOTH: Int = 0x00000002

  // HELLO_ACK Status
  const val HELLO_STATUS_READY: Int = 0x0000
  const val HELLO_STATUS_BUSY: Int = 0x0001

  // PAIR_RESPONSE / AUTH_RESULT Results
  const val PAIR_ACCEPTED: Int = 0x00
  const val PAIR_REJECTED_INVALID_CODE: Int = 0x01
  const val PAIR_REJECTED_EXPIRED: Int = 0x02
  const val PAIR_REJECTED_BUSY: Int = 0x03
  const val PAIR_REJECTED_TOO_MANY_ATTEMPTS: Int = 0x04
  const val AUTH_REJECTED_VERSION_MISMATCH: Int = 0x05

  // DISCONNECT Reasons
  const val DISCONNECT_NORMAL: Int = 0x00
  const val DISCONNECT_TIMEOUT: Int = 0x01
  const val DISCONNECT_PROTOCOL_ERROR: Int = 0x02

  // Special Flags inside CONTROLLER_STATE
  const val SPECIAL_FLAG_GUIDE: Int = 0x01

  class MalformedPacketException(message: String) : IOException(message)

  data class DecodedFrame(
    val version: Int,
    val msgType: Int,
    val flags: Int,
    val sequence: Long,
    val payload: ByteArray
  ) {
    override fun equals(other: Any?): Boolean {
      if (this === other) return true
      if (other !is DecodedFrame) return false
      return version == other.version &&
        msgType == other.msgType &&
        flags == other.flags &&
        sequence == other.sequence &&
        payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
      var result = version
      result = 31 * result + msgType
      result = 31 * result + flags
      result = 31 * result + sequence.hashCode()
      result = 31 * result + payload.contentHashCode()
      return result
    }
  }

  data class DecodedControllerSnapshot(
    val sequence: Long,
    val sessionId: Long,
    val monotonicTimestampUs: Long,
    val state: ControllerState
  )

  /**
   * Allocation-free encoder for the 120 Hz CONTROLLER_STATE packet.
   * Writes exactly 48 bytes into [outBuffer] (must be >= 48 bytes) using [crc32].
   */
  fun encodeControllerStateInto(
    outBuffer: ByteArray,
    crc32: CRC32,
    sequence: Long,
    sessionId: Long,
    monotonicTimestampUs: Long,
    state: ControllerState
  ): Int {
    require(outBuffer.size >= CONTROLLER_STATE_FRAME_SIZE) { "Buffer too small" }

    writeHeader(outBuffer, MSG_CONTROLLER_STATE, PAYLOAD_CONTROLLER_STATE, 0, sequence)

    val p = HEADER_SIZE
    putUInt64LE(outBuffer, p + 0, sessionId)
    putUInt64LE(outBuffer, p + 8, monotonicTimestampUs)
    putUInt16LE(outBuffer, p + 16, state.buttons and 0xFFFF)
    putInt16LE(outBuffer, p + 18, state.leftStickX)
    putInt16LE(outBuffer, p + 20, state.leftStickY)
    putInt16LE(outBuffer, p + 22, state.rightStickX)
    putInt16LE(outBuffer, p + 24, state.rightStickY)
    outBuffer[p + 26] = (state.leftTrigger.coerceIn(0, 255) and 0xFF).toByte()
    outBuffer[p + 27] = (state.rightTrigger.coerceIn(0, 255) and 0xFF).toByte()
    outBuffer[p + 28] = (if (state.guidePressed) SPECIAL_FLAG_GUIDE else 0).toByte()
    outBuffer[p + 29] = 0
    outBuffer[p + 30] = 0
    outBuffer[p + 31] = 0

    appendCrc32(outBuffer, HEADER_SIZE + PAYLOAD_CONTROLLER_STATE, crc32)
    return CONTROLLER_STATE_FRAME_SIZE
  }

  fun encodeHello(sequence: Long, capabilities: Int = CAPABILITY_PHASE2_DIAGNOSTICS): ByteArray {
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_HELLO + TRAILER_SIZE)
    writeHeader(frame, MSG_HELLO, PAYLOAD_HELLO, 0, sequence)
    putUInt32LE(frame, HEADER_SIZE, capabilities.toLong())
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_HELLO, CRC32())
    return frame
  }

  fun encodeHelloAck(
    sequence: Long,
    capabilities: Int = CAPABILITY_PHASE2_DIAGNOSTICS,
    pairingRequired: Boolean = true,
    status: Int = HELLO_STATUS_READY
  ): ByteArray {
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_HELLO_ACK + TRAILER_SIZE)
    writeHeader(frame, MSG_HELLO_ACK, PAYLOAD_HELLO_ACK, 0, sequence)
    putUInt32LE(frame, HEADER_SIZE + 0, capabilities.toLong())
    putUInt16LE(frame, HEADER_SIZE + 4, if (pairingRequired) 1 else 0)
    putUInt16LE(frame, HEADER_SIZE + 6, status)
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_HELLO_ACK, CRC32())
    return frame
  }

  fun encodePairRequest(sequence: Long, sixDigitCode: String): ByteArray {
    require(sixDigitCode.length == 6 && sixDigitCode.all { it in '0'..'9' }) {
      "Pairing code must be 6 ASCII digits"
    }
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_PAIR_REQUEST + TRAILER_SIZE)
    writeHeader(frame, MSG_PAIR_REQUEST, PAYLOAD_PAIR_REQUEST, 0, sequence)
    for (i in 0 until 6) {
      frame[HEADER_SIZE + i] = sixDigitCode[i].code.toByte()
    }
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_PAIR_REQUEST, CRC32())
    return frame
  }

  fun encodePairResponse(sequence: Long, result: Int, sessionId: Long): ByteArray {
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_PAIR_RESPONSE + TRAILER_SIZE)
    writeHeader(frame, MSG_PAIR_RESPONSE, PAYLOAD_PAIR_RESPONSE, 0, sequence)
    frame[HEADER_SIZE + 0] = (result and 0xFF).toByte()
    frame[HEADER_SIZE + 1] = 0
    putUInt64LE(frame, HEADER_SIZE + 2, sessionId)
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_PAIR_RESPONSE, CRC32())
    return frame
  }

  fun encodeHeartbeat(sequence: Long, sessionId: Long): ByteArray {
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_HEARTBEAT + TRAILER_SIZE)
    writeHeader(frame, MSG_HEARTBEAT, PAYLOAD_HEARTBEAT, 0, sequence)
    putUInt64LE(frame, HEADER_SIZE, sessionId)
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_HEARTBEAT, CRC32())
    return frame
  }

  fun encodePing(sequence: Long, sessionId: Long, pingId: Int): ByteArray {
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_PING + TRAILER_SIZE)
    writeHeader(frame, MSG_PING, PAYLOAD_PING, 0, sequence)
    putUInt64LE(frame, HEADER_SIZE + 0, sessionId)
    putUInt32LE(frame, HEADER_SIZE + 8, pingId.toLong())
    putUInt32LE(frame, HEADER_SIZE + 12, 0L)
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_PING, CRC32())
    return frame
  }

  fun encodePong(sequence: Long, sessionId: Long, pingId: Int): ByteArray {
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_PONG + TRAILER_SIZE)
    writeHeader(frame, MSG_PONG, PAYLOAD_PONG, 0, sequence)
    putUInt64LE(frame, HEADER_SIZE + 0, sessionId)
    putUInt32LE(frame, HEADER_SIZE + 8, pingId.toLong())
    putUInt32LE(frame, HEADER_SIZE + 12, 0L)
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_PONG, CRC32())
    return frame
  }

  fun encodeDisconnect(sequence: Long, sessionId: Long, reason: Int = DISCONNECT_NORMAL): ByteArray {
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_DISCONNECT + TRAILER_SIZE)
    writeHeader(frame, MSG_DISCONNECT, PAYLOAD_DISCONNECT, 0, sequence)
    putUInt64LE(frame, HEADER_SIZE + 0, sessionId)
    frame[HEADER_SIZE + 8] = (reason and 0xFF).toByte()
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_DISCONNECT, CRC32())
    return frame
  }

  /**
   * Computes the 32-byte HMAC-SHA256 session authentication proof binding the temporary 6-digit
   * session code, 16-byte server challenge nonce, server session ID, and protocol version.
   * Never transmits the session code in plaintext over RFCOMM.
   */
  fun computeAuthProof(
    sessionCode: String,
    challengeNonce: ByteArray,
    sessionId: Long,
    protocolVersion: Int = PROTOCOL_VERSION
  ): ByteArray {
    require(challengeNonce.size == 16) { "Challenge nonce must be 16 bytes" }
    val keyBytes = "BPv1-BT:$sessionCode".toByteArray(Charsets.UTF_8)
    val message = ByteArray(16 + 8 + 1)
    System.arraycopy(challengeNonce, 0, message, 0, 16)
    putUInt64LE(message, 16, sessionId)
    message[24] = (protocolVersion and 0xFF).toByte()

    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
    return mac.doFinal(message)
  }

  fun verifyAuthProofConstantTime(expected: ByteArray, actual: ByteArray): Boolean {
    return expected.size == 32 && actual.size == 32 && MessageDigest.isEqual(expected, actual)
  }

  fun encodeAuthChallenge(sequence: Long, sessionId: Long, challengeNonce: ByteArray): ByteArray {
    require(challengeNonce.size == 16) { "Challenge nonce must be 16 bytes" }
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_AUTH_CHALLENGE + TRAILER_SIZE)
    writeHeader(frame, MSG_AUTH_CHALLENGE, PAYLOAD_AUTH_CHALLENGE, 0, sequence)
    putUInt64LE(frame, HEADER_SIZE + 0, sessionId)
    System.arraycopy(challengeNonce, 0, frame, HEADER_SIZE + 8, 16)
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_AUTH_CHALLENGE, CRC32())
    return frame
  }

  fun encodeAuthResponse(sequence: Long, sessionId: Long, hmacProof: ByteArray): ByteArray {
    require(hmacProof.size == 32) { "HMAC proof must be 32 bytes" }
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_AUTH_RESPONSE + TRAILER_SIZE)
    writeHeader(frame, MSG_AUTH_RESPONSE, PAYLOAD_AUTH_RESPONSE, 0, sequence)
    putUInt64LE(frame, HEADER_SIZE + 0, sessionId)
    System.arraycopy(hmacProof, 0, frame, HEADER_SIZE + 8, 32)
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_AUTH_RESPONSE, CRC32())
    return frame
  }

  fun encodeAuthResult(sequence: Long, result: Int, sessionId: Long): ByteArray {
    val frame = ByteArray(HEADER_SIZE + PAYLOAD_AUTH_RESULT + TRAILER_SIZE)
    writeHeader(frame, MSG_AUTH_RESULT, PAYLOAD_AUTH_RESULT, 0, sequence)
    frame[HEADER_SIZE + 0] = (result and 0xFF).toByte()
    frame[HEADER_SIZE + 1] = 0
    putUInt64LE(frame, HEADER_SIZE + 2, sessionId)
    appendCrc32(frame, HEADER_SIZE + PAYLOAD_AUTH_RESULT, CRC32())
    return frame
  }

  /**
   * Reads and strictly validates one complete frame from [input].
   * Throws [EOFException] on clean stream end and [MalformedPacketException] on invalid magic,
   * unsupported version, unexpected payload length, or CRC32 mismatch.
   */
  @Throws(IOException::class)
  fun readFrame(input: InputStream): DecodedFrame {
    val header = ByteArray(HEADER_SIZE)
    readFully(input, header, 0, HEADER_SIZE)

    if (header[0] != MAGIC_0 || header[1] != MAGIC_1) {
      throw MalformedPacketException("Invalid frame magic header")
    }
    val version = header[2].toInt() and 0xFF
    if (version != PROTOCOL_VERSION) {
      throw MalformedPacketException("Unsupported protocol version: $version")
    }
    val msgType = header[3].toInt() and 0xFF
    val payloadLen = getUInt16LE(header, 4)
    val flags = getUInt16LE(header, 6)
    val sequence = getUInt32LE(header, 8)

    if (payloadLen > MAX_PAYLOAD_SIZE) {
      throw MalformedPacketException("Payload length $payloadLen exceeds maximum $MAX_PAYLOAD_SIZE")
    }
    val expectedLen = expectedPayloadLength(msgType)
    if (expectedLen == -1) {
      throw MalformedPacketException("Unknown message type: $msgType")
    }
    if (payloadLen != expectedLen) {
      throw MalformedPacketException(
        "Unexpected payload length $payloadLen for msgType=$msgType (expected $expectedLen)"
      )
    }

    val payload = ByteArray(payloadLen)
    if (payloadLen > 0) {
      readFully(input, payload, 0, payloadLen)
    }

    val trailer = ByteArray(TRAILER_SIZE)
    readFully(input, trailer, 0, TRAILER_SIZE)
    val receivedCrc = getUInt32LE(trailer, 0)

    val crc = CRC32()
    crc.update(header, 0, HEADER_SIZE)
    if (payloadLen > 0) {
      crc.update(payload, 0, payloadLen)
    }
    if (crc.value != receivedCrc) {
      throw MalformedPacketException("CRC32 mismatch on msgType=$msgType seq=$sequence")
    }

    return DecodedFrame(version, msgType, flags, sequence, payload)
  }

  fun decodeControllerSnapshot(frame: DecodedFrame): DecodedControllerSnapshot {
    if (frame.msgType != MSG_CONTROLLER_STATE || frame.payload.size != PAYLOAD_CONTROLLER_STATE) {
      throw MalformedPacketException("Frame is not a valid CONTROLLER_STATE packet")
    }
    val p = frame.payload
    val sessionId = getUInt64LE(p, 0)
    val timestampUs = getUInt64LE(p, 8)
    val buttons = getUInt16LE(p, 16)
    val lx = getInt16LE(p, 18)
    val ly = getInt16LE(p, 20)
    val rx = getInt16LE(p, 22)
    val ry = getInt16LE(p, 24)
    val lt = p[26].toInt() and 0xFF
    val rt = p[27].toInt() and 0xFF
    val special = p[28].toInt() and 0xFF
    val guidePressed = (special and SPECIAL_FLAG_GUIDE) != 0

    return DecodedControllerSnapshot(
      sequence = frame.sequence,
      sessionId = sessionId,
      monotonicTimestampUs = timestampUs,
      state = ControllerState(
        buttons = buttons,
        leftStickX = lx,
        leftStickY = ly,
        rightStickX = rx,
        rightStickY = ry,
        leftTrigger = lt,
        rightTrigger = rt,
        guidePressed = guidePressed
      )
    )
  }

  fun decodePairCodeAscii(frame: DecodedFrame): ByteArray {
    if (frame.msgType != MSG_PAIR_REQUEST || frame.payload.size != PAYLOAD_PAIR_REQUEST) {
      throw MalformedPacketException("Frame is not a valid PAIR_REQUEST packet")
    }
    return frame.payload.copyOf()
  }

  data class AuthChallengePayload(val sessionId: Long, val challengeNonce: ByteArray)
  data class AuthResponsePayload(val sessionId: Long, val hmacProof: ByteArray)
  data class AuthResultPayload(val result: Int, val sessionId: Long)
  data class HelloAckPayload(val serverCapabilities: Int, val pairingRequired: Boolean, val status: Int)

  fun decodeHelloAck(frame: DecodedFrame): HelloAckPayload {
    if (frame.msgType != MSG_HELLO_ACK || frame.payload.size != PAYLOAD_HELLO_ACK) {
      throw MalformedPacketException("Frame is not a valid HELLO_ACK packet")
    }
    val p = frame.payload
    return HelloAckPayload(
      serverCapabilities = getUInt32LE(p, 0).toInt(),
      pairingRequired = getUInt16LE(p, 4) != 0,
      status = getUInt16LE(p, 6)
    )
  }

  fun decodeAuthChallenge(frame: DecodedFrame): AuthChallengePayload {
    if (frame.msgType != MSG_AUTH_CHALLENGE || frame.payload.size != PAYLOAD_AUTH_CHALLENGE) {
      throw MalformedPacketException("Frame is not a valid AUTH_CHALLENGE packet")
    }
    return AuthChallengePayload(
      sessionId = getUInt64LE(frame.payload, 0),
      challengeNonce = frame.payload.copyOfRange(8, 24)
    )
  }

  fun decodeAuthResponse(frame: DecodedFrame): AuthResponsePayload {
    if (frame.msgType != MSG_AUTH_RESPONSE || frame.payload.size != PAYLOAD_AUTH_RESPONSE) {
      throw MalformedPacketException("Frame is not a valid AUTH_RESPONSE packet")
    }
    return AuthResponsePayload(
      sessionId = getUInt64LE(frame.payload, 0),
      hmacProof = frame.payload.copyOfRange(8, 40)
    )
  }

  fun decodeAuthResult(frame: DecodedFrame): AuthResultPayload {
    if (frame.msgType != MSG_AUTH_RESULT || frame.payload.size != PAYLOAD_AUTH_RESULT) {
      throw MalformedPacketException("Frame is not a valid AUTH_RESULT packet")
    }
    return AuthResultPayload(
      result = frame.payload[0].toInt() and 0xFF,
      sessionId = getUInt64LE(frame.payload, 2)
    )
  }

  fun decodePingSessionId(frame: DecodedFrame): Long = getUInt64LE(frame.payload, 0)
  fun decodePingId(frame: DecodedFrame): Int = getUInt32LE(frame.payload, 8).toInt()
  fun decodeHeartbeatSessionId(frame: DecodedFrame): Long = getUInt64LE(frame.payload, 0)
  fun decodeDisconnectSessionId(frame: DecodedFrame): Long = getUInt64LE(frame.payload, 0)

  fun expectedPayloadLength(msgType: Int): Int = when (msgType) {
    MSG_HELLO -> PAYLOAD_HELLO
    MSG_HELLO_ACK -> PAYLOAD_HELLO_ACK
    MSG_PAIR_REQUEST -> PAYLOAD_PAIR_REQUEST
    MSG_PAIR_RESPONSE -> PAYLOAD_PAIR_RESPONSE
    MSG_CONTROLLER_STATE -> PAYLOAD_CONTROLLER_STATE
    MSG_HEARTBEAT -> PAYLOAD_HEARTBEAT
    MSG_PING -> PAYLOAD_PING
    MSG_PONG -> PAYLOAD_PONG
    MSG_DISCONNECT -> PAYLOAD_DISCONNECT
    MSG_AUTH_CHALLENGE -> PAYLOAD_AUTH_CHALLENGE
    MSG_AUTH_RESPONSE -> PAYLOAD_AUTH_RESPONSE
    MSG_AUTH_RESULT -> PAYLOAD_AUTH_RESULT
    else -> -1
  }

  private fun writeHeader(buf: ByteArray, msgType: Int, payloadLen: Int, flags: Int, sequence: Long) {
    buf[0] = MAGIC_0
    buf[1] = MAGIC_1
    buf[2] = PROTOCOL_VERSION.toByte()
    buf[3] = (msgType and 0xFF).toByte()
    putUInt16LE(buf, 4, payloadLen)
    putUInt16LE(buf, 6, flags)
    putUInt32LE(buf, 8, sequence)
  }

  private fun appendCrc32(buf: ByteArray, dataLength: Int, crc32: CRC32) {
    crc32.reset()
    crc32.update(buf, 0, dataLength)
    putUInt32LE(buf, dataLength, crc32.value)
  }

  private fun readFully(input: InputStream, dst: ByteArray, offset: Int, length: Int) {
    var total = 0
    while (total < length) {
      val read = input.read(dst, offset + total, length - total)
      if (read < 0) throw EOFException("Stream closed while reading frame")
      total += read
    }
  }

  fun putUInt16LE(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = (value and 0xFF).toByte()
    buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
  }

  fun putInt16LE(buf: ByteArray, offset: Int, value: Short) {
    putUInt16LE(buf, offset, value.toInt() and 0xFFFF)
  }

  fun putUInt32LE(buf: ByteArray, offset: Int, value: Long) {
    buf[offset] = (value and 0xFFL).toByte()
    buf[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
    buf[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
    buf[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
  }

  fun putUInt64LE(buf: ByteArray, offset: Int, value: Long) {
    for (i in 0 until 8) {
      buf[offset + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
    }
  }

  fun getUInt16LE(buf: ByteArray, offset: Int): Int {
    return (buf[offset].toInt() and 0xFF) or
      ((buf[offset + 1].toInt() and 0xFF) shl 8)
  }

  fun getInt16LE(buf: ByteArray, offset: Int): Short {
    return getUInt16LE(buf, offset).toShort()
  }

  fun getUInt32LE(buf: ByteArray, offset: Int): Long {
    return (buf[offset].toLong() and 0xFFL) or
      ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
      ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
      ((buf[offset + 3].toLong() and 0xFFL) shl 24)
  }

  fun getUInt64LE(buf: ByteArray, offset: Int): Long {
    var v = 0L
    for (i in 0 until 8) {
      v = v or ((buf[offset + i].toLong() and 0xFFL) shl (i * 8))
    }
    return v
  }
}
