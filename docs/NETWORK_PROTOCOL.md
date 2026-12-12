# BOND PAD Binary Network Protocol (`BPv1`)

Version: **1**  
Transport: **Persistent TCP over USB Tethering (RNDIS / NCM)**  
Default Port: **39421** (configurable `1024–65535`)  
Socket Options: **`TCP_NODELAY = true`** on both Android and Windows  
Byte Order: **Little-Endian** for all multi-byte integers

---

## 1. Frame Structure

Every message transmitted in either direction uses the following binary framing:

| Offset | Size (bytes) | Type | Field | Description |
|---:|---:|---|---|---|
| 0 | 2 | `uint8[2]` | `magic` | Fixed ASCII `'B'` (`0x42`), `'P'` (`0x50`) |
| 2 | 1 | `uint8` | `version` | Protocol version (`0x01`) |
| 3 | 1 | `uint8` | `msgType` | Message type identifier (`0x01`–`0x09`) |
| 4 | 2 | `uint16` | `payloadLen` | Payload length in bytes (`0`–`256`, exact per `msgType`) |
| 6 | 2 | `uint16` | `flags` | Reserved bitflags (`0x0000` in v1) |
| 8 | 4 | `uint32` | `sequence` | Monotonically increasing sender sequence number |
| 12 | `payloadLen` | `uint8[]` | `payload` | Fixed-layout message payload |
| `12 + payloadLen` | 4 | `uint32` | `crc32` | IEEE 802.3 CRC32 (poly `0xEDB88320`) over bytes `0..(12 + payloadLen - 1)` |

Total frame length = `16 + payloadLen` bytes.

### Validation & Malformed Packet Rejection
Receivers MUST validate and immediately reject (close connection) on any of:
- Invalid magic bytes (`!= 0x42, 0x50`)
- Unsupported protocol version (`!= 0x01`)
- Unknown `msgType`
- `payloadLen > 256` or `payloadLen != expectedLength(msgType)`
- CRC32 mismatch
- Unexpected `sessionId` on authenticated session messages

---

## 2. Message Types

### `0x01` — `HELLO` (Windows → Android, `payloadLen = 4`)
| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| 0 | 4 | `uint32` | `clientCapabilities` | `0x00000001` = Phase 2 Diagnostics |

### `0x02` — `HELLO_ACK` (Android → Windows, `payloadLen = 8`)
| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| 0 | 4 | `uint32` | `serverCapabilities` | `0x00000001` = Phase 2 USB Controller Server |
| 4 | 2 | `uint16` | `pairingRequired` | `0x0001` (always required) |
| 6 | 2 | `uint16` | `status` | `0x0000` = Ready, `0x0001` = Busy (another PC paired) |

### `0x03` — `PAIR_REQUEST` (Windows → Android, `payloadLen = 6`)
| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| 0 | 6 | `uint8[6]` | `pairingCodeAscii` | Six ASCII digits `'0'`–`'9'` |

### `0x04` — `PAIR_RESPONSE` (Android → Windows, `payloadLen = 10`)
| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| 0 | 1 | `uint8` | `result` | `0x00`=Accepted, `0x01`=Invalid Code, `0x02`=Expired, `0x03`=Busy, `0x04`=Too Many Attempts |
| 1 | 1 | `uint8` | `reserved` | `0x00` |
| 2 | 8 | `uint64` | `sessionId` | Cryptographically random 64-bit session ID (`0` if rejected) |

### `0x05` — `CONTROLLER_STATE` (Android → Windows, `payloadLen = 32`, total frame = **48 bytes**)
| Offset | Size | Type | Field | Range / Description |
|---:|---:|---|---|---|
| 0 | 8 | `uint64` | `sessionId` | Authenticated session ID |
| 8 | 8 | `uint64` | `monotonicTimestampUs` | Android `elapsedRealtimeNanos / 1000` (informational only; never compared against Windows clock) |
| 16 | 2 | `uint16` | `buttonsBitmask` | Standard XInput bitmask (see Section 3) |
| 18 | 2 | `int16` | `leftStickX` | `-32768` (left) to `32767` (right) |
| 20 | 2 | `int16` | `leftStickY` | `-32768` (down) to `32767` (up) |
| 22 | 2 | `int16` | `rightStickX` | `-32768` (left) to `32767` (right) |
| 24 | 2 | `int16` | `rightStickY` | `-32768` (down) to `32767` (up) |
| 26 | 1 | `uint8` | `leftTrigger` | `0` (released) to `255` (full pull) |
| 27 | 1 | `uint8` | `rightTrigger` | `0` (released) to `255` (full pull) |
| 28 | 1 | `uint8` | `specialFlags` | Bit `0` (`0x01`) = `guidePressed` (kept separate from standard XInput bitmask) |
| 29 | 3 | `uint8[3]` | `reserved` | `0x00, 0x00, 0x00` |

### `0x06` — `HEARTBEAT` (Bidirectional, `payloadLen = 8`)
| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| 0 | 8 | `uint64` | `sessionId` | Authenticated session ID |

Sent every `1000 ms`. Session times out if no valid packet arrives for `4000 ms`.

### `0x07` — `PING` (Windows → Android, `payloadLen = 16`)
| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| 0 | 8 | `uint64` | `sessionId` | Authenticated session ID |
| 8 | 4 | `uint32` | `pingId` | Client-generated request ID paired with local Windows `Stopwatch` tick |
| 12 | 4 | `uint32` | `reserved` | `0x00000000` |

### `0x08` — `PONG` (Android → Windows, `payloadLen = 16`)
| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| 0 | 8 | `uint64` | `sessionId` | Authenticated session ID |
| 8 | 4 | `uint32` | `pingId` | Echoed verbatim from `PING` |
| 12 | 4 | `uint32` | `reserved` | `0x00000000` |

Windows calculates round-trip time strictly on its own clock:
`rttMs = (Stopwatch.GetTimestamp() - sentTicks) * 1000.0 / Stopwatch.Frequency`.
RTT measures network round-trip ping and is NOT claimed to be exact one-way input latency.

### `0x09` — `DISCONNECT` (Bidirectional, `payloadLen = 9`)
| Offset | Size | Type | Field | Description |
|---:|---:|---|---|---|
| 0 | 8 | `uint64` | `sessionId` | Active session ID (`0` when closing a discovery probe) |
| 8 | 1 | `uint8` | `reason` | `0x00`=Normal, `0x01`=Timeout, `0x02`=Protocol Error |

---

## 3. Standard Button Bitmask (`buttonsBitmask`)

Matches Phase 1 (`XboxButton.kt`) and Windows (`XboxButtons.cs`) identically:

| Bitmask | Control |
|---|---|
| `0x0001` | D-Pad Up |
| `0x0002` | D-Pad Down |
| `0x0004` | D-Pad Left |
| `0x0008` | D-Pad Right |
| `0x0010` | Menu (Start) |
| `0x0020` | View (Back) |
| `0x0040` | L3 (Left Stick Click) |
| `0x0080` | R3 (Right Stick Click) |
| `0x0100` | LB |
| `0x0200` | RB |
| `0x1000` | A |
| `0x2000` | B |
| `0x4000` | X |
| `0x8000` | Y |

*Xbox Guide is intentionally transmitted in `specialFlags` bit 0 (`0x01`) rather than inside `buttonsBitmask`.*

---

## 4. Phase 4 Extension — Bluetooth Classic RFCOMM Transport

Phase 4 carries the **exact same `BPv1` binary framing and `0x05 CONTROLLER_STATE` payload** over a **Bluetooth Classic RFCOMM (SPP)** stream while remaining 100% backward-compatible with Phase 2 USB TCP.

- **Service Profile:** Serial Port Profile (SPP)
- **Standard RFCOMM UUID:** `00001101-0000-1000-8000-00805F9B34FB`
- **Role Assignment:** Windows Companion = RFCOMM Server (`RfcommServiceProvider` + `StreamSocketListener` with `SocketProtectionLevel.BluetoothEncryptionWithAuthentication`); Android = RFCOMM Client (`createRfcommSocketToServiceRecord`). Insecure RFCOMM fallback is prohibited.
- **Capability Bit:** `CAPABILITY_PHASE4_BLUETOOTH = 0x00000002`
- **RFCOMM Stream Framing:** Because RFCOMM is a byte stream, receivers buffer incremental reads (`RfcommFrameStreamParser`) and handle partial reads (down to 1 byte) and concatenated multi-frame reads identically across both platforms.

### Level 2 Bluetooth Challenge-Response Handshake

In addition to OS-level Bluetooth pairing & encryption (Level 1), BOND PAD enforces a Level 2 application session handshake before accepting controller input:

1. **Android → Windows:** `0x01 HELLO` (`capabilities = 0x00000003`)
2. **Windows → Android:** `0x02 HELLO_ACK` (`status = 0x0000 READY`, or `0x0001 BUSY` if another phone is already connected)
3. **Windows → Android:** `0x0A AUTH_CHALLENGE` (`payloadLen = 24`)
   - Offset `0..7`: `uint64 sessionId` (CSPRNG non-zero candidate session ID)
   - Offset `8..23`: `uint8[16] challengeNonce` (CSPRNG 128-bit nonce)
4. **Android → Windows:** `0x0B AUTH_RESPONSE` (`payloadLen = 40`)
   - Offset `0..7`: `uint64 sessionId` (echoed candidate session ID)
   - Offset `8..39`: `uint8[32] hmacProof`:
     ```text
     HMAC-SHA256(
       key = UTF8("BPv1-BT:" + sixDigitSessionCode),
       msg = challengeNonce[16] || LittleEndian64(sessionId) || uint8(0x01)
     )
     ```
5. **Windows → Android:** `0x0C AUTH_RESULT` (`payloadLen = 10`)
   - Offset `0`: `uint8 result` (`0x00`=Accepted, `0x01`=Invalid Code, `0x02`=Expired, `0x03`=Busy, `0x04`=Too Many Attempts, `0x05`=Version Mismatch)
   - Offset `1`: `uint8 reserved` (`0x00`)
   - Offset `2..9`: `uint64 sessionId` (confirmed session ID, or `0` on rejection)

### Disconnect & Neutral Failsafe
- On manual disconnect, Android transmits a final `CONTROLLER_STATE` neutral frame followed by `0x09 DISCONNECT`.
- On RFCOMM drop, heartbeat timeout (`5000 ms`), or USB ↔ Bluetooth transport switching, Windows immediately submits a neutral state to the single Virtual Xbox Controller so no control ever sticks.

