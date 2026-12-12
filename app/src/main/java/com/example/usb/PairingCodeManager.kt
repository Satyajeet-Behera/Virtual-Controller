package com.example.usb

import java.security.MessageDigest
import java.security.SecureRandom

enum class PairingVerificationResult {
  ACCEPTED,
  INVALID_CODE,
  EXPIRED,
  TOO_MANY_ATTEMPTS
}

/**
 * Cryptographically secure temporary 6-digit pairing manager.
 *
 * - Generates codes using [SecureRandom].
 * - Expires after 2 minutes (120,000 ms).
 * - Rotates on every new session or manual refresh.
 * - Uses constant-time byte comparison and enforces a failed-attempt limit.
 */
class PairingCodeManager(
  private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
  companion object {
    const val EXPIRATION_MS: Long = 120_000L
    const val MAX_FAILED_ATTEMPTS: Int = 5
  }

  private val random = SecureRandom()

  @Volatile
  private var currentCodeBytes: ByteArray = ByteArray(0)

  @Volatile
  var currentCodeDisplay: String = ""
    private set

  @Volatile
  var expiresAtMs: Long = 0L
    private set

  @Volatile
  private var failedAttempts: Int = 0

  @Synchronized
  fun rotateCode(): String {
    val num = random.nextInt(1_000_000)
    val code = String.format("%06d", num)
    currentCodeDisplay = code
    currentCodeBytes = code.toByteArray(Charsets.US_ASCII)
    expiresAtMs = clockMs() + EXPIRATION_MS
    failedAttempts = 0
    return code
  }

  @Synchronized
  fun clear() {
    currentCodeBytes.fill(0)
    currentCodeBytes = ByteArray(0)
    currentCodeDisplay = ""
    expiresAtMs = 0L
    failedAttempts = 0
  }

  fun remainingSeconds(): Int {
    val rem = expiresAtMs - clockMs()
    return if (rem <= 0L) 0 else ((rem + 999L) / 1000L).toInt()
  }

  @Synchronized
  fun verify(candidateAscii: ByteArray): PairingVerificationResult {
    if (currentCodeBytes.size != 6) return PairingVerificationResult.EXPIRED
    if (clockMs() > expiresAtMs) return PairingVerificationResult.EXPIRED
    if (failedAttempts >= MAX_FAILED_ATTEMPTS) return PairingVerificationResult.TOO_MANY_ATTEMPTS

    val matched = candidateAscii.size == 6 && MessageDigest.isEqual(currentCodeBytes, candidateAscii)
    return if (matched) {
      failedAttempts = 0
      PairingVerificationResult.ACCEPTED
    } else {
      failedAttempts++
      if (failedAttempts >= MAX_FAILED_ATTEMPTS) {
        PairingVerificationResult.TOO_MANY_ATTEMPTS
      } else {
        PairingVerificationResult.INVALID_CODE
      }
    }
  }

  fun generateSessionId(): Long {
    var id: Long
    do {
      id = random.nextLong()
    } while (id == 0L)
    return id
  }
}
