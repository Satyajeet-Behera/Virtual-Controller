package com.example.bluetooth

import com.example.input.ControllerState
import com.example.input.RealTimeInputQueue
import com.example.protocol.BondPadProtocol
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

/**
 * Pure-JVM, transport-stream-agnostic BOND PAD Bluetooth Classic RFCOMM client session.
 *
 * Performs Level 2 BPv1 application session authentication over any bidirectional stream
 * (real Android BluetoothSocket streams in production, or piped/mock streams in unit tests):
 *  1. Client -> Server: HELLO (protocol v1 + Phase 4 Bluetooth capability)
 *  2. Server -> Client: HELLO_ACK (status READY, rejects BUSY / unsupported version)
 *  3. Server -> Client: AUTH_CHALLENGE (serverSessionId + 16-byte CSPRNG challenge nonce)
 *  4. Client -> Server: AUTH_RESPONSE (serverSessionId + 32-byte HMAC-SHA256 proof)
 *  5. Server -> Client: AUTH_RESULT (Accepted + confirmed sessionId)
 *
 * Once authenticated:
 *  - Runs a single-writer latest-state coalescing transmission loop (~90-100 Hz on changes,
 *    with heartbeat maintenance and no unbounded input queue).
 *  - Runs an asynchronous reader loop responding to PING with PONG, tracking server heartbeats,
 *    and immediately detecting connection loss or heartbeat timeout.
 */
class BluetoothProtocolSession(
  private val input: InputStream,
  private val output: OutputStream,
  private val sessionCode: String,
  private val peerName: String,
  private val peerAddress: String,
  private val closeTransport: () -> Unit,
  private val heartbeatIntervalMs: Long = 1_000L,
  private val sessionTimeoutMs: Long = 5_000L,
  private val minSendIntervalMs: Long = 10L // ~100 Hz practical ceiling for Bluetooth Classic RFCOMM
) {

  data class Metrics(
    val authenticated: Boolean,
    val sessionId: Long,
    val txPackets: Long,
    val txRateHz: Double,
    val rxHeartbeats: Long,
    val lastSequence: Long,
    val connectedSinceMs: Long
  )

  private val writeLock = Any()
  private val stateSignal = Object()
  private val running = AtomicBoolean(false)
  private val authenticated = AtomicBoolean(false)

  private val inputQueue = RealTimeInputQueue(transitionCapacity = 16)
  private val txSequence = AtomicLong(0L)
  private val txPackets = AtomicLong(0L)
  private val rxHeartbeats = AtomicLong(0L)
  private val lastRxMonotonicMs = AtomicLong(0L)

  @Volatile
  private var sessionId: Long = 0L

  @Volatile
  private var connectedSinceMs: Long = 0L

  @Volatile
  private var measuredTxRateHz: Double = 0.0

  private var readerThread: Thread? = null
  private var writerThread: Thread? = null

  fun isAuthenticated(): Boolean = running.get() && authenticated.get() && sessionId != 0L

  fun currentMetrics(): Metrics = Metrics(
    authenticated = isAuthenticated(),
    sessionId = sessionId,
    txPackets = txPackets.get(),
    txRateHz = measuredTxRateHz,
    rxHeartbeats = rxHeartbeats.get(),
    lastSequence = txSequence.get(),
    connectedSinceMs = connectedSinceMs
  )

  fun submitControllerState(state: ControllerState) {
    inputQueue.offer(state)
    if (running.get()) {
      synchronized(stateSignal) {
        stateSignal.notifyAll()
      }
    }
  }

  /**
   * Executes the strict BPv1 Level 2 challenge-response handshake synchronously on a background thread.
   * Returns Pair(success, humanMessage).
   */
  fun performHandshake(): Pair<Boolean, String> {
    if (sessionCode.length != 6 || !sessionCode.all { it in '0'..'9' }) {
      return false to "Enter the 6-digit Bluetooth session code shown in BOND PAD Companion on Windows."
    }

    return try {
      val caps = BondPadProtocol.CAPABILITY_PHASE2_DIAGNOSTICS or BondPadProtocol.CAPABILITY_PHASE4_BLUETOOTH
      writeFrameLocked(BondPadProtocol.encodeHello(nextSeq(), caps))

      val ackFrame = BondPadProtocol.readFrame(input)
      if (ackFrame.msgType != BondPadProtocol.MSG_HELLO_ACK) {
        return false to "Remote device is not a valid BOND PAD Bluetooth server (unexpected msgType=${ackFrame.msgType})."
      }
      val ack = BondPadProtocol.decodeHelloAck(ackFrame)
      if (ack.status == BondPadProtocol.HELLO_STATUS_BUSY) {
        return false to "Windows companion already has an active Bluetooth controller session."
      }

      val challengeFrame = BondPadProtocol.readFrame(input)
      if (challengeFrame.msgType != BondPadProtocol.MSG_AUTH_CHALLENGE) {
        return false to "Expected AUTH_CHALLENGE from Windows companion."
      }
      val challenge = BondPadProtocol.decodeAuthChallenge(challengeFrame)
      if (challenge.sessionId == 0L) {
        return false to "Server provided an invalid zero session ID."
      }

      val proof = BondPadProtocol.computeAuthProof(
        sessionCode = sessionCode,
        challengeNonce = challenge.challengeNonce,
        sessionId = challenge.sessionId,
        protocolVersion = BondPadProtocol.PROTOCOL_VERSION
      )
      writeFrameLocked(BondPadProtocol.encodeAuthResponse(nextSeq(), challenge.sessionId, proof))

      val resultFrame = BondPadProtocol.readFrame(input)
      if (resultFrame.msgType != BondPadProtocol.MSG_AUTH_RESULT) {
        return false to "Expected AUTH_RESULT from Windows companion."
      }
      val authResult = BondPadProtocol.decodeAuthResult(resultFrame)
      if (authResult.result != BondPadProtocol.PAIR_ACCEPTED || authResult.sessionId == 0L) {
        val reason = when (authResult.result) {
          BondPadProtocol.PAIR_REJECTED_EXPIRED -> "Windows Bluetooth session code expired. Click Rotate Code on Windows."
          BondPadProtocol.PAIR_REJECTED_BUSY -> "Windows companion is busy with another controller session."
          BondPadProtocol.PAIR_REJECTED_TOO_MANY_ATTEMPTS -> "Too many incorrect attempts. Rotate Bluetooth code on Windows."
          BondPadProtocol.AUTH_REJECTED_VERSION_MISMATCH -> "Protocol version mismatch with Windows companion."
          else -> "Session authentication rejected — verify the 6-digit code shown on Windows."
        }
        return false to reason
      }

      sessionId = authResult.sessionId
      connectedSinceMs = System.currentTimeMillis()
      lastRxMonotonicMs.set(System.nanoTime() / 1_000_000L)
      authenticated.set(true)
      running.set(true)
      inputQueue.markLatestPending()

      true to "Authenticated Bluetooth session with $peerName ($peerAddress)"
    } catch (e: BondPadProtocol.MalformedPacketException) {
      false to "Protocol error during Bluetooth handshake: ${e.message}"
    } catch (e: EOFException) {
      false to "Windows closed the Bluetooth connection during handshake."
    } catch (e: IOException) {
      false to "Bluetooth I/O failure during handshake: ${e.message}"
    }
  }

  /**
   * Starts the reader and writer threads after [performHandshake] succeeds.
   */
  fun startLoops(
    onMetricsUpdated: (Metrics) -> Unit,
    onDisconnected: (String) -> Unit
  ) {
    if (!isAuthenticated()) return

    readerThread = Thread({
      runReaderLoop(onDisconnected)
    }, "BondPad-BT-Rx").apply {
      isDaemon = true
      start()
    }

    writerThread = Thread({
      runWriterLoop(onMetricsUpdated, onDisconnected)
    }, "BondPad-BT-Tx").apply {
      isDaemon = true
      priority = (Thread.MAX_PRIORITY - 1).coerceAtLeast(Thread.NORM_PRIORITY)
      start()
    }
  }

  fun disconnect(reason: String, sendDisconnectFrame: Boolean = true) {
    val wasRunning = running.getAndSet(false)
    val sid = sessionId
    if (wasRunning && authenticated.get() && sid != 0L && sendDisconnectFrame) {
      try {
        // Send neutral state before disconnect so Windows immediately sees released controls even before EOF.
        val crc = CRC32()
        val buf = ByteArray(BondPadProtocol.CONTROLLER_STATE_FRAME_SIZE)
        val len = BondPadProtocol.encodeControllerStateInto(
          outBuffer = buf,
          crc32 = crc,
          sequence = nextSeq(),
          sessionId = sid,
          monotonicTimestampUs = System.nanoTime() / 1_000L,
          state = ControllerState.NEUTRAL
        )
        synchronized(writeLock) {
          output.write(buf, 0, len)
          output.write(BondPadProtocol.encodeDisconnect(nextSeq(), sid, BondPadProtocol.DISCONNECT_NORMAL))
          output.flush()
        }
      } catch (_: Throwable) {
        // Best-effort graceful disconnect
      }
    }

    authenticated.set(false)
    sessionId = 0L
    measuredTxRateHz = 0.0
    synchronized(stateSignal) {
      stateSignal.notifyAll()
    }
    try {
      closeTransport()
    } catch (_: Throwable) {
    }
  }

  private fun runReaderLoop(onDisconnected: (String) -> Unit) {
    try {
      while (running.get()) {
        val frame = BondPadProtocol.readFrame(input)
        lastRxMonotonicMs.set(System.nanoTime() / 1_000_000L)

        when (frame.msgType) {
          BondPadProtocol.MSG_HEARTBEAT -> {
            if (BondPadProtocol.decodeHeartbeatSessionId(frame) == sessionId) {
              rxHeartbeats.incrementAndGet()
            }
          }

          BondPadProtocol.MSG_PING -> {
            val sid = BondPadProtocol.decodePingSessionId(frame)
            val pingId = BondPadProtocol.decodePingId(frame)
            if (sid == sessionId) {
              writeFrameLocked(BondPadProtocol.encodePong(nextSeq(), sid, pingId))
            }
          }

          BondPadProtocol.MSG_DISCONNECT -> {
            val sid = BondPadProtocol.decodeDisconnectSessionId(frame)
            if (sid == sessionId || sid == 0L) {
              if (running.getAndSet(false)) {
                authenticated.set(false)
                sessionId = 0L
                closeTransport()
                onDisconnected("Windows companion ended the Bluetooth session.")
              }
              return
            }
          }

          else -> {
            // Ignore unexpected informational frames unless protocol-corrupt (which throws above).
          }
        }
      }
    } catch (e: BondPadProtocol.MalformedPacketException) {
      if (running.getAndSet(false)) {
        authenticated.set(false)
        sessionId = 0L
        closeTransport()
        onDisconnected("Bluetooth protocol error: ${e.message}")
      }
    } catch (_: EOFException) {
      if (running.getAndSet(false)) {
        authenticated.set(false)
        sessionId = 0L
        closeTransport()
        onDisconnected("Bluetooth connection closed by Windows.")
      }
    } catch (e: IOException) {
      if (running.getAndSet(false)) {
        authenticated.set(false)
        sessionId = 0L
        closeTransport()
        onDisconnected("Bluetooth link lost (${e.message ?: "socket closed"}). ")
      }
    }
  }

  private fun runWriterLoop(
    onMetricsUpdated: (Metrics) -> Unit,
    onDisconnected: (String) -> Unit
  ) {
    val txBuf = ByteArray(BondPadProtocol.CONTROLLER_STATE_FRAME_SIZE)
    val crc32 = CRC32()
    var lastAnalogSentMs = 0L
    var lastAnyStateSentMs = 0L
    var lastHeartbeatSentMs = System.nanoTime() / 1_000_000L
    var rateWindowStartMs = lastHeartbeatSentMs
    var rateWindowCount = 0L
    val idleRefreshMs = 150L

    try {
      while (running.get()) {
        val nowMs = System.nanoTime() / 1_000_000L
        val sid = sessionId
        if (sid == 0L) break

        // Detect Windows heartbeat silence timeout
        if (nowMs - lastRxMonotonicMs.get() > sessionTimeoutMs) {
          if (running.getAndSet(false)) {
            authenticated.set(false)
            sessionId = 0L
            closeTransport()
            onDisconnected("Bluetooth connection timed out (no heartbeat from Windows).")
          }
          return
        }

        val analogReady = (lastAnalogSentMs == 0L) || (nowMs - lastAnalogSentMs >= minSendIntervalMs)
        val nextItem = inputQueue.pollNext(allowAnalogNow = analogReady)
        val snapshot: ControllerState? = when {
          nextItem != null -> nextItem.state
          nowMs - lastAnyStateSentMs >= idleRefreshMs -> inputQueue.peekLatest()
          else -> null
        }

        if (snapshot != null) {
          val len = BondPadProtocol.encodeControllerStateInto(
            outBuffer = txBuf,
            crc32 = crc32,
            sequence = nextSeq(),
            sessionId = sid,
            monotonicTimestampUs = System.nanoTime() / 1_000L,
            state = snapshot
          )
          synchronized(writeLock) {
            output.write(txBuf, 0, len)
            output.flush()
          }
          txPackets.incrementAndGet()
          rateWindowCount++
          lastAnyStateSentMs = nowMs
          if (nextItem == null || !nextItem.isButtonTransition) {
            lastAnalogSentMs = nowMs
          }
          if (inputQueue.hasPendingTransition()) {
            continue
          }
        }

        if (nowMs - lastHeartbeatSentMs >= heartbeatIntervalMs) {
          writeFrameLocked(BondPadProtocol.encodeHeartbeat(nextSeq(), sid))
          lastHeartbeatSentMs = nowMs
        }

        val windowElapsed = nowMs - rateWindowStartMs
        if (windowElapsed >= 500L) {
          measuredTxRateHz = (rateWindowCount * 1000.0) / windowElapsed.toDouble()
          rateWindowCount = 0L
          rateWindowStartMs = nowMs
          onMetricsUpdated(currentMetrics())
        }

        // Event-driven wait: wakes immediately on touch input instead of sleeping 5ms every cycle.
        synchronized(stateSignal) {
          if (!inputQueue.hasPendingTransition() && running.get()) {
            val curMs = System.nanoTime() / 1_000_000L
            val waitMs = if (inputQueue.hasAnyPending()) {
              (minSendIntervalMs - (curMs - lastAnalogSentMs)).coerceIn(1L, minSendIntervalMs)
            } else {
              val toIdle = idleRefreshMs - (curMs - lastAnyStateSentMs)
              val toHb = heartbeatIntervalMs - (curMs - lastHeartbeatSentMs)
              minOf(toIdle, toHb, 200L).coerceIn(5L, 200L)
            }
            stateSignal.wait(waitMs)
          }
        }
      }
    } catch (_: InterruptedException) {
      // Shutdown
    } catch (e: IOException) {
      if (running.getAndSet(false)) {
        authenticated.set(false)
        sessionId = 0L
        closeTransport()
        onDisconnected("Bluetooth write failed (${e.message ?: "disconnected"}). ")
      }
    }
  }

  private fun writeFrameLocked(frame: ByteArray) {
    synchronized(writeLock) {
      output.write(frame)
      output.flush()
    }
  }

  private fun nextSeq(): Long = txSequence.incrementAndGet()
}
