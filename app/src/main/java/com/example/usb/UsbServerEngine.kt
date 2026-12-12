package com.example.usb

import android.os.SystemClock
import com.example.input.ControllerState
import com.example.input.RealTimeInputQueue
import com.example.protocol.BondPadProtocol
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class UsbServerState {
  STOPPED,
  LISTENING,
  AWAITING_PAIRING,
  CONNECTED,
  ERROR
}

data class UsbSessionSnapshot(
  val serverState: UsbServerState = UsbServerState.STOPPED,
  val usbTetheringDetected: Boolean = false,
  val interfaceName: String = "None",
  val bindIpAddress: String = "—",
  val port: Int = BondPadProtocol.DEFAULT_PORT,
  val isWildcardFallback: Boolean = false,
  val companionAddress: String = "Not connected",
  val pairingStatus: String = "Not started",
  val pairingCode: String = "",
  val pairingSecondsRemaining: Int = 0,
  val sessionId: Long = 0L,
  val packetsTransmitted: Long = 0L,
  val sessionDurationSeconds: Long = 0L,
  val statusMessage: String = "Ready to start USB session"
)

/**
 * Local Android TCP server for BOND PAD Phase 2 USB communication.
 *
 * Design highlights:
 * - Binds strictly to the discovered/selected USB tethering IPv4 interface (wildcard requires
 *   explicit user opt-in and retains full 6-digit pairing authentication).
 * - Enforces single active Windows companion session with 2-minute expiring 6-digit code.
 * - Uses TCP_NODELAY and a single controlled writer thread targeting ~120 Hz controller updates
 *   with zero stale queue buildup and pre-allocated 48-byte snapshot buffer.
 * - Echoes PING->PONG immediately for Windows-side Stopwatch RTT measurement.
 * - Monitors heartbeat timeout and USB tethering interface disappearance for instant cleanup.
 */
class UsbServerEngine(
  private val pairingManager: PairingCodeManager = PairingCodeManager(),
  private val monotonicMicrosProvider: () -> Long = {
    runCatching { SystemClock.elapsedRealtimeNanos() / 1_000L }
      .getOrElse { System.nanoTime() / 1_000L }
  },
  private val wallClockMsProvider: () -> Long = { System.currentTimeMillis() },
  private val interfacePresenceChecker: (String, String) -> Boolean = { iface, ip ->
    UsbNetworkDiscovery.isInterfaceStillActive(iface, ip)
  }
) {
  companion object {
    const val TARGET_UPDATE_INTERVAL_MS: Long = 8L // ~125 Hz target (~120 updates/sec)
    const val IDLE_REFRESH_INTERVAL_MS: Long = 250L
    const val HEARTBEAT_INTERVAL_MS: Long = 1_000L
    const val SESSION_TIMEOUT_MS: Long = 4_000L
    const val HANDSHAKE_TIMEOUT_MS: Int = 10_000
    const val INTERFACE_CHECK_INTERVAL_MS: Long = 1_500L
  }

  private val _snapshot = MutableStateFlow(UsbSessionSnapshot())
  val snapshot: StateFlow<UsbSessionSnapshot> = _snapshot.asStateFlow()

  private val running = AtomicBoolean(false)
  private val inputQueue = RealTimeInputQueue(transitionCapacity = 16)
  private val stateSignal = Object()

  private val txSequence = AtomicLong(0L)
  private val packetsSent = AtomicLong(0L)

  @Volatile private var serverSocket: ServerSocket? = null
  @Volatile private var activeClientSocket: Socket? = null
  @Volatile private var activeSessionId: Long = 0L
  @Volatile private var activeClientIp: String = ""
  @Volatile private var connectedSinceMs: Long = 0L
  @Volatile private var lastClientActivityMs: Long = 0L

  @Volatile private var acceptThread: Thread? = null
  @Volatile private var writerThread: Thread? = null
  @Volatile private var monitorThread: Thread? = null

  private val writeLock = Any()
  @Volatile private var activeOutputStream: OutputStream? = null

  /**
   * Called from the touchscreen input path (`ControllerStateStore`) on every input update.
   * Non-blocking on the UI thread: preserves all quick button press/release transitions in
   * [RealTimeInputQueue] while coalescing analog movement without stale backlog.
   */
  fun onControllerStateUpdated(state: ControllerState) {
    inputQueue.offer(state)
    if (activeSessionId != 0L) {
      synchronized(stateSignal) {
        stateSignal.notifyAll()
      }
    }
  }

  @Synchronized
  fun startSession(
    bindInterfaceName: String,
    bindIpAddress: String,
    port: Int = BondPadProtocol.DEFAULT_PORT,
    isWildcardFallback: Boolean = false
  ): Boolean {
    if (running.get()) {
      stopSession("Restarting USB session")
    }

    val safePort = port.coerceIn(1024, 65535)
    val bindAddr = runCatching { InetAddress.getByName(bindIpAddress) }.getOrNull()
    if (bindAddr == null) {
      _snapshot.value = _snapshot.value.copy(
        serverState = UsbServerState.ERROR,
        statusMessage = "Invalid IPv4 bind address: $bindIpAddress"
      )
      return false
    }

    val server = try {
      ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(bindAddr, safePort))
        soTimeout = 1_000
      }
    } catch (e: IOException) {
      _snapshot.value = _snapshot.value.copy(
        serverState = UsbServerState.ERROR,
        statusMessage = "Failed to bind $bindIpAddress:$safePort (${e.message})"
      )
      return false
    }

    serverSocket = server
    running.set(true)
    txSequence.set(0L)
    packetsSent.set(0L)
    activeSessionId = 0L
    activeClientIp = ""
    connectedSinceMs = 0L

    val code = pairingManager.rotateCode()

    _snapshot.value = UsbSessionSnapshot(
      serverState = UsbServerState.LISTENING,
      usbTetheringDetected = !isWildcardFallback,
      interfaceName = bindInterfaceName,
      bindIpAddress = bindIpAddress,
      port = server.localPort,
      isWildcardFallback = isWildcardFallback,
      companionAddress = "Not connected",
      pairingStatus = "Waiting for Windows companion",
      pairingCode = code,
      pairingSecondsRemaining = pairingManager.remainingSeconds(),
      sessionId = 0L,
      packetsTransmitted = 0L,
      sessionDurationSeconds = 0L,
      statusMessage = "TCP server listening on $bindIpAddress:${server.localPort}"
    )

    acceptThread = Thread({ runAcceptLoop(server) }, "BondPad-UsbAccept").apply {
      isDaemon = true
      start()
    }

    monitorThread = Thread(
      { runMonitorLoop(bindInterfaceName, bindIpAddress, isWildcardFallback) },
      "BondPad-UsbMonitor"
    ).apply {
      isDaemon = true
      start()
    }

    return true
  }

  @Synchronized
  fun rotatePairingCode(): String? {
    if (!running.get()) return null
    val code = pairingManager.rotateCode()
    _snapshot.value = _snapshot.value.copy(
      pairingCode = code,
      pairingSecondsRemaining = pairingManager.remainingSeconds(),
      pairingStatus = if (activeSessionId != 0L) "Paired" else "New pairing code ready"
    )
    return code
  }

  @Synchronized
  fun stopSession(reasonMessage: String = "USB session stopped") {
    running.set(false)
    sendDisconnectBestEffort(BondPadProtocol.DISCONNECT_NORMAL)
    closeActiveClient(updateState = false, reason = reasonMessage)
    runCatching { serverSocket?.close() }
    serverSocket = null
    pairingManager.clear()

    synchronized(stateSignal) {
      stateSignal.notifyAll()
    }

    acceptThread = null
    writerThread = null
    monitorThread = null

    _snapshot.value = _snapshot.value.copy(
      serverState = UsbServerState.STOPPED,
      companionAddress = "Not connected",
      pairingStatus = "Not started",
      pairingCode = "",
      pairingSecondsRemaining = 0,
      sessionId = 0L,
      sessionDurationSeconds = 0L,
      statusMessage = reasonMessage
    )
  }

  fun isConnected(): Boolean = running.get() && activeSessionId != 0L

  private fun runAcceptLoop(server: ServerSocket) {
    while (running.get() && !server.isClosed) {
      val client = try {
        server.accept()
      } catch (_: SocketTimeoutException) {
        continue
      } catch (_: IOException) {
        break
      }

      handleIncomingSocket(client)
    }
  }

  private fun handleIncomingSocket(socket: Socket) {
    val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
    try {
      socket.tcpNoDelay = true
      socket.soTimeout = HANDSHAKE_TIMEOUT_MS
    } catch (_: IOException) {
      runCatching { socket.close() }
      return
    }

    // Enforce single active authenticated PC session
    if (activeSessionId != 0L) {
      rejectBusyConnection(socket)
      return
    }

    // Handle handshake & session on dedicated client reader thread so accept loop
    // can immediately reject concurrent secondary connections cleanly.
    val reader = Thread({ runClientSession(socket, remoteIp) }, "BondPad-UsbClient")
    reader.isDaemon = true
    reader.start()
  }

  private fun rejectBusyConnection(socket: Socket) {
    val rejectThread = Thread({
      try {
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val first = BondPadProtocol.readFrame(input)
        if (first.msgType == BondPadProtocol.MSG_HELLO) {
          val ack = BondPadProtocol.encodeHelloAck(
            sequence = 0L,
            pairingRequired = true,
            status = BondPadProtocol.HELLO_STATUS_BUSY
          )
          output.write(ack)
          output.flush()
        }
      } catch (_: IOException) {
      } finally {
        runCatching { socket.close() }
      }
    }, "BondPad-RejectBusy")
    rejectThread.isDaemon = true
    rejectThread.start()
  }

  private fun runClientSession(socket: Socket, remoteIp: String) {
    try {
      val input = BufferedInputStream(socket.getInputStream(), 2048)
      val output = socket.getOutputStream()

      // Step 1: Expect HELLO
      val hello = BondPadProtocol.readFrame(input)
      if (hello.msgType != BondPadProtocol.MSG_HELLO) {
        socket.close()
        return
      }

      if (activeSessionId != 0L) {
        output.write(
          BondPadProtocol.encodeHelloAck(
            sequence = nextSeq(),
            pairingRequired = true,
            status = BondPadProtocol.HELLO_STATUS_BUSY
          )
        )
        output.flush()
        socket.close()
        return
      }

      output.write(
        BondPadProtocol.encodeHelloAck(
          sequence = nextSeq(),
          pairingRequired = true,
          status = BondPadProtocol.HELLO_STATUS_READY
        )
      )
      output.flush()

      _snapshot.value = _snapshot.value.copy(
        serverState = UsbServerState.AWAITING_PAIRING,
        companionAddress = remoteIp,
        pairingStatus = "PC discovered ($remoteIp) — awaiting pairing code",
        statusMessage = "Enter pairing code on Windows companion"
      )

      // Step 2: Expect PAIR_REQUEST (or disconnect if Windows was just probing discovery)
      val pairFrame = BondPadProtocol.readFrame(input)
      if (pairFrame.msgType == BondPadProtocol.MSG_DISCONNECT) {
        restoreListeningState("Windows discovery probe completed")
        return
      }
      if (pairFrame.msgType != BondPadProtocol.MSG_PAIR_REQUEST) {
        restoreListeningState("Closed unauthenticated connection from $remoteIp")
        return
      }

      val candidateCode = BondPadProtocol.decodePairCodeAscii(pairFrame)
      val verification = pairingManager.verify(candidateCode)
      candidateCode.fill(0)

      if (verification != PairingVerificationResult.ACCEPTED) {
        val codeResult = when (verification) {
          PairingVerificationResult.EXPIRED -> BondPadProtocol.PAIR_REJECTED_EXPIRED
          PairingVerificationResult.TOO_MANY_ATTEMPTS -> BondPadProtocol.PAIR_REJECTED_TOO_MANY_ATTEMPTS
          else -> BondPadProtocol.PAIR_REJECTED_INVALID_CODE
        }
        output.write(BondPadProtocol.encodePairResponse(nextSeq(), codeResult, 0L))
        output.flush()
        val msg = when (verification) {
          PairingVerificationResult.EXPIRED -> "Pairing code expired — rotate code and retry"
          PairingVerificationResult.TOO_MANY_ATTEMPTS -> "Too many invalid pairing attempts — rotate code"
          else -> "Rejected invalid pairing code from $remoteIp"
        }
        restoreListeningState(msg)
        return
      }

      // Pairing accepted — establish authenticated session
      val newSessionId = pairingManager.generateSessionId()
      synchronized(this) {
        if (!running.get() || activeSessionId != 0L) {
          output.write(
            BondPadProtocol.encodePairResponse(nextSeq(), BondPadProtocol.PAIR_REJECTED_BUSY, 0L)
          )
          output.flush()
          return
        }
        activeClientSocket = socket
        activeOutputStream = output
        activeSessionId = newSessionId
        activeClientIp = remoteIp
        connectedSinceMs = wallClockMsProvider()
        lastClientActivityMs = connectedSinceMs
        packetsSent.set(0L)
        inputQueue.markLatestPending()
      }

      socket.soTimeout = 1_500
      writeFrameSynchronized(
        BondPadProtocol.encodePairResponse(nextSeq(), BondPadProtocol.PAIR_ACCEPTED, newSessionId)
      )

      _snapshot.value = _snapshot.value.copy(
        serverState = UsbServerState.CONNECTED,
        companionAddress = remoteIp,
        pairingStatus = "Paired (Session 0x${java.lang.Long.toHexString(newSessionId).uppercase().takeLast(6)})",
        sessionId = newSessionId,
        packetsTransmitted = 0L,
        sessionDurationSeconds = 0L,
        statusMessage = "Transmitting controller state to $remoteIp"
      )

      // Launch dedicated single-writer transmission thread (~120 Hz analog + instant button transitions)
      writerThread = Thread({ runWriterLoop(newSessionId) }, "BondPad-UsbWriter").apply {
        isDaemon = true
        priority = (Thread.MAX_PRIORITY - 1).coerceAtLeast(Thread.NORM_PRIORITY)
        start()
      }

      // Step 3: Read control messages (HEARTBEAT, PING, DISCONNECT)
      while (running.get() && activeSessionId == newSessionId) {
        val frame = try {
          BondPadProtocol.readFrame(input)
        } catch (_: SocketTimeoutException) {
          val elapsed = wallClockMsProvider() - lastClientActivityMs
          if (elapsed > SESSION_TIMEOUT_MS) {
            closeActiveClient(updateState = true, reason = "Windows companion timed out")
            return
          }
          continue
        }

        lastClientActivityMs = wallClockMsProvider()

        when (frame.msgType) {
          BondPadProtocol.MSG_HEARTBEAT -> {
            val sid = BondPadProtocol.decodeHeartbeatSessionId(frame)
            if (sid != newSessionId) {
              closeActiveClient(updateState = true, reason = "Session ID mismatch on heartbeat")
              return
            }
          }

          BondPadProtocol.MSG_PING -> {
            val sid = BondPadProtocol.decodePingSessionId(frame)
            if (sid != newSessionId) {
              closeActiveClient(updateState = true, reason = "Session ID mismatch on ping")
              return
            }
            val pingId = BondPadProtocol.decodePingId(frame)
            writeFrameSynchronized(BondPadProtocol.encodePong(nextSeq(), newSessionId, pingId))
          }

          BondPadProtocol.MSG_DISCONNECT -> {
            closeActiveClient(updateState = true, reason = "Windows companion disconnected")
            return
          }

          else -> {
            closeActiveClient(updateState = true, reason = "Unexpected message type ${frame.msgType}")
            return
          }
        }
      }
    } catch (_: EOFException) {
      if (activeSessionId != 0L) {
        closeActiveClient(updateState = true, reason = "Windows companion closed connection")
      } else {
        restoreListeningState("Waiting for Windows companion")
      }
    } catch (e: BondPadProtocol.MalformedPacketException) {
      if (activeSessionId != 0L) {
        closeActiveClient(updateState = true, reason = "Malformed packet rejected: ${e.message}")
      } else {
        restoreListeningState("Rejected malformed packet from $remoteIp")
      }
    } catch (_: IOException) {
      if (activeSessionId != 0L) {
        closeActiveClient(updateState = true, reason = "USB connection lost")
      } else if (running.get()) {
        restoreListeningState("Waiting for Windows companion")
      }
    } finally {
      runCatching { socket.close() }
    }
  }

  private fun runWriterLoop(sessionId: Long) {
    val txBuffer = ByteArray(BondPadProtocol.CONTROLLER_STATE_FRAME_SIZE)
    val crc32 = CRC32()
    var lastAnalogSentMs = 0L
    var lastAnyStateSentMs = 0L
    var lastHeartbeatSentMs = wallClockMsProvider()

    while (running.get() && activeSessionId == sessionId) {
      val now = wallClockMsProvider()
      val analogReady = (lastAnalogSentMs == 0L) || (now - lastAnalogSentMs >= TARGET_UPDATE_INTERVAL_MS)
      val nextItem = inputQueue.pollNext(allowAnalogNow = analogReady)

      val stateToSend: ControllerState? = when {
        nextItem != null -> nextItem.state
        now - lastAnyStateSentMs >= IDLE_REFRESH_INTERVAL_MS -> inputQueue.peekLatest()
        else -> null
      }

      if (stateToSend != null) {
        val seq = nextSeq()
        val len = BondPadProtocol.encodeControllerStateInto(
          outBuffer = txBuffer,
          crc32 = crc32,
          sequence = seq,
          sessionId = sessionId,
          monotonicTimestampUs = monotonicMicrosProvider(),
          state = stateToSend
        )
        if (!writeRawSynchronized(txBuffer, len)) {
          closeActiveClient(updateState = true, reason = "USB write failed — connection lost")
          return
        }
        lastAnyStateSentMs = now
        if (nextItem == null || !nextItem.isButtonTransition) {
          lastAnalogSentMs = now
        }
        packetsSent.incrementAndGet()
        // If another button transition is queued right behind this one, drain immediately with zero wait.
        if (inputQueue.hasPendingTransition()) {
          continue
        }
      }

      if (now - lastHeartbeatSentMs >= HEARTBEAT_INTERVAL_MS) {
        val hb = BondPadProtocol.encodeHeartbeat(nextSeq(), sessionId)
        if (!writeFrameSynchronized(hb)) {
          closeActiveClient(updateState = true, reason = "Heartbeat write failed — connection lost")
          return
        }
        lastHeartbeatSentMs = now
      }

      // Event-driven wait: wakes immediately on new touch input, paces analog-only updates cleanly,
      // and sleeps up to IDLE_REFRESH_INTERVAL_MS when idle to save battery on Android 8.1 devices.
      synchronized(stateSignal) {
        if (!inputQueue.hasPendingTransition() && running.get() && activeSessionId == sessionId) {
          val waitMs = if (inputQueue.hasAnyPending()) {
            (TARGET_UPDATE_INTERVAL_MS - (wallClockMsProvider() - lastAnalogSentMs)).coerceIn(1L, TARGET_UPDATE_INTERVAL_MS)
          } else {
            val toIdle = IDLE_REFRESH_INTERVAL_MS - (wallClockMsProvider() - lastAnyStateSentMs)
            val toHb = HEARTBEAT_INTERVAL_MS - (wallClockMsProvider() - lastHeartbeatSentMs)
            minOf(toIdle, toHb).coerceIn(10L, IDLE_REFRESH_INTERVAL_MS)
          }
          runCatching { stateSignal.wait(waitMs) }
        }
      }
    }
  }

  private fun runMonitorLoop(interfaceName: String, bindIp: String, isWildcard: Boolean) {
    var lastInterfaceCheckMs = wallClockMsProvider()

    while (running.get()) {
      try {
        Thread.sleep(500L)
      } catch (_: InterruptedException) {
        break
      }
      if (!running.get()) break

      val now = wallClockMsProvider()

      // Check for USB cable unplug / tethering interface disappearance
      if (!isWildcard && now - lastInterfaceCheckMs >= INTERFACE_CHECK_INTERVAL_MS) {
        lastInterfaceCheckMs = now
        if (!interfacePresenceChecker(interfaceName, bindIp)) {
          stopSession("USB tethering interface ($interfaceName) disconnected")
          return
        }
      }

      val isPaired = activeSessionId != 0L
      val durationSec = if (isPaired && connectedSinceMs > 0L) {
        ((now - connectedSinceMs) / 1000L).coerceAtLeast(0L)
      } else {
        0L
      }

      val remSec = pairingManager.remainingSeconds()
      val current = _snapshot.value
      val pairingText = when {
        isPaired -> current.pairingStatus
        remSec <= 0 -> "Pairing code expired — tap Rotate Code"
        else -> current.pairingStatus
      }

      _snapshot.value = current.copy(
        pairingSecondsRemaining = remSec,
        pairingStatus = pairingText,
        packetsTransmitted = packetsSent.get(),
        sessionDurationSeconds = durationSec
      )
    }
  }

  private fun writeFrameSynchronized(bytes: ByteArray): Boolean {
    return writeRawSynchronized(bytes, bytes.size)
  }

  private fun writeRawSynchronized(bytes: ByteArray, length: Int): Boolean {
    synchronized(writeLock) {
      val out = activeOutputStream ?: return false
      return try {
        out.write(bytes, 0, length)
        out.flush()
        true
      } catch (_: IOException) {
        false
      }
    }
  }

  private fun sendDisconnectBestEffort(reason: Int) {
    val sid = activeSessionId
    if (sid != 0L) {
      runCatching {
        // Transmit a neutral snapshot before DISCONNECT so Windows never observes stuck inputs.
        val neutralBuf = ByteArray(BondPadProtocol.CONTROLLER_STATE_FRAME_SIZE)
        val len = BondPadProtocol.encodeControllerStateInto(
          outBuffer = neutralBuf,
          crc32 = CRC32(),
          sequence = nextSeq(),
          sessionId = sid,
          monotonicTimestampUs = monotonicMicrosProvider(),
          state = ControllerState.NEUTRAL
        )
        writeRawSynchronized(neutralBuf, len)
        writeFrameSynchronized(BondPadProtocol.encodeDisconnect(nextSeq(), sid, reason))
      }
    }
  }

  private fun closeActiveClient(updateState: Boolean, reason: String) {
    synchronized(this) {
      activeSessionId = 0L
      activeClientIp = ""
      connectedSinceMs = 0L
      synchronized(writeLock) {
        activeOutputStream = null
      }
      runCatching { activeClientSocket?.close() }
      activeClientSocket = null
    }

    synchronized(stateSignal) {
      stateSignal.notifyAll()
    }

    if (updateState && running.get()) {
      // Rotate pairing code cleanly for secure reconnection
      val freshCode = pairingManager.rotateCode()
      _snapshot.value = _snapshot.value.copy(
        serverState = UsbServerState.LISTENING,
        companionAddress = "Not connected",
        pairingStatus = "Disconnected — ready for reconnect",
        pairingCode = freshCode,
        pairingSecondsRemaining = pairingManager.remainingSeconds(),
        sessionId = 0L,
        sessionDurationSeconds = 0L,
        statusMessage = reason
      )
    }
  }

  private fun restoreListeningState(message: String) {
    if (!running.get() || activeSessionId != 0L) return
    _snapshot.value = _snapshot.value.copy(
      serverState = UsbServerState.LISTENING,
      companionAddress = "Not connected",
      pairingStatus = message,
      statusMessage = message
    )
  }

  private fun nextSeq(): Long = txSequence.incrementAndGet()
}
