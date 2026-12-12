using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace BondPad.Protocol;

public enum MessageType : byte
{
    Hello = 0x01,
    HelloAck = 0x02,
    PairRequest = 0x03,
    PairResponse = 0x04,
    ControllerState = 0x05,
    Heartbeat = 0x06,
    Ping = 0x07,
    Pong = 0x08,
    Disconnect = 0x09,
    AuthChallenge = 0x0A,
    AuthResponse = 0x0B,
    AuthResult = 0x0C
}

public enum PairResult : byte
{
    Accepted = 0x00,
    RejectedInvalidCode = 0x01,
    RejectedExpired = 0x02,
    RejectedBusy = 0x03,
    RejectedTooManyAttempts = 0x04,
    RejectedVersionMismatch = 0x05
}

public enum DisconnectReason : byte
{
    Normal = 0x00,
    Timeout = 0x01,
    ProtocolError = 0x02
}

public sealed class MalformedPacketException : IOException
{
    public MalformedPacketException(string message) : base(message) { }
}

public readonly record struct DecodedFrame(
    byte Version,
    MessageType MsgType,
    ushort Flags,
    uint Sequence,
    byte[] Payload);

public readonly record struct HelloAckPayload(
    uint ServerCapabilities,
    bool PairingRequired,
    ushort Status);

public readonly record struct PairResponsePayload(
    PairResult Result,
    ulong SessionId);

public readonly record struct PongPayload(
    ulong SessionId,
    uint PingId);

public readonly record struct AuthChallengePayload(
    ulong SessionId,
    byte[] ChallengeNonce);

public readonly record struct AuthResponsePayload(
    ulong SessionId,
    byte[] HmacProof);

public readonly record struct AuthResultPayload(
    PairResult Result,
    ulong SessionId);

public readonly record struct HelloPayload(
    uint ClientCapabilities);

/// <summary>
/// BOND PAD Binary Protocol v1 (BPv1) encoder &amp; decoder.
/// Matches Android BondPadProtocol.kt byte-for-byte in Little-Endian format across both USB TCP and Bluetooth RFCOMM.
/// </summary>
public static class BondPadCodec
{
    public const byte Magic0 = 0x42; // 'B'
    public const byte Magic1 = 0x50; // 'P'
    public const byte ProtocolVersion = 1;
    public const int DefaultPort = 39421;

    /// <summary>Standard Bluetooth Serial Port Profile (SPP) UUID shared by Android client and Windows RFCOMM server.</summary>
    public static readonly Guid BluetoothSppUuid = Guid.Parse("00001101-0000-1000-8000-00805F9B34FB");

    public const int HeaderSize = 12;
    public const int TrailerSize = 4;
    public const int MaxPayloadSize = 256;

    public const int PayloadHello = 4;
    public const int PayloadHelloAck = 8;
    public const int PayloadPairRequest = 6;
    public const int PayloadPairResponse = 10;
    public const int PayloadControllerState = 32;
    public const int PayloadHeartbeat = 8;
    public const int PayloadPing = 16;
    public const int PayloadPong = 16;
    public const int PayloadDisconnect = 9;
    public const int PayloadAuthChallenge = 24;
    public const int PayloadAuthResponse = 40;
    public const int PayloadAuthResult = 10;

    public const uint CapabilityPhase2Diagnostics = 0x00000001u;
    public const uint CapabilityPhase4Bluetooth = 0x00000002u;
    public const ushort HelloStatusReady = 0x0000;
    public const ushort HelloStatusBusy = 0x0001;
    public const byte SpecialFlagGuide = 0x01;

    public static byte[] EncodeHello(uint sequence, uint capabilities = CapabilityPhase2Diagnostics)
    {
        var frame = new byte[HeaderSize + PayloadHello + TrailerSize];
        WriteHeader(frame, MessageType.Hello, PayloadHello, 0, sequence);
        BinaryPrimitives.WriteUInt32LittleEndian(frame.AsSpan(HeaderSize, 4), capabilities);
        WriteCrc(frame, HeaderSize + PayloadHello);
        return frame;
    }

    public static byte[] EncodeHelloAck(uint sequence, uint capabilities, bool pairingRequired, ushort status)
    {
        var frame = new byte[HeaderSize + PayloadHelloAck + TrailerSize];
        WriteHeader(frame, MessageType.HelloAck, PayloadHelloAck, 0, sequence);
        BinaryPrimitives.WriteUInt32LittleEndian(frame.AsSpan(HeaderSize + 0, 4), capabilities);
        BinaryPrimitives.WriteUInt16LittleEndian(frame.AsSpan(HeaderSize + 4, 2), (ushort)(pairingRequired ? 1 : 0));
        BinaryPrimitives.WriteUInt16LittleEndian(frame.AsSpan(HeaderSize + 6, 2), status);
        WriteCrc(frame, HeaderSize + PayloadHelloAck);
        return frame;
    }

    public static byte[] EncodePairRequest(uint sequence, string sixDigitCode)
    {
        if (string.IsNullOrEmpty(sixDigitCode) || sixDigitCode.Length != 6 || !sixDigitCode.All(char.IsAsciiDigit))
        {
            throw new ArgumentException("Pairing code must be exactly 6 ASCII digits.", nameof(sixDigitCode));
        }

        var frame = new byte[HeaderSize + PayloadPairRequest + TrailerSize];
        WriteHeader(frame, MessageType.PairRequest, PayloadPairRequest, 0, sequence);
        for (int i = 0; i < 6; i++)
        {
            frame[HeaderSize + i] = (byte)sixDigitCode[i];
        }
        WriteCrc(frame, HeaderSize + PayloadPairRequest);
        return frame;
    }

    public static byte[] EncodePairResponse(uint sequence, PairResult result, ulong sessionId)
    {
        var frame = new byte[HeaderSize + PayloadPairResponse + TrailerSize];
        WriteHeader(frame, MessageType.PairResponse, PayloadPairResponse, 0, sequence);
        frame[HeaderSize + 0] = (byte)result;
        frame[HeaderSize + 1] = 0;
        BinaryPrimitives.WriteUInt64LittleEndian(frame.AsSpan(HeaderSize + 2, 8), sessionId);
        WriteCrc(frame, HeaderSize + PayloadPairResponse);
        return frame;
    }

    public static byte[] EncodeControllerState(ControllerSnapshot snapshot)
    {
        var frame = new byte[HeaderSize + PayloadControllerState + TrailerSize];
        WriteHeader(frame, MessageType.ControllerState, PayloadControllerState, 0, snapshot.Sequence);
        var p = frame.AsSpan(HeaderSize, PayloadControllerState);
        BinaryPrimitives.WriteUInt64LittleEndian(p.Slice(0, 8), snapshot.SessionId);
        BinaryPrimitives.WriteUInt64LittleEndian(p.Slice(8, 8), snapshot.MonotonicTimestampUs);
        BinaryPrimitives.WriteUInt16LittleEndian(p.Slice(16, 2), (ushort)snapshot.Buttons);
        BinaryPrimitives.WriteInt16LittleEndian(p.Slice(18, 2), snapshot.LeftStickX);
        BinaryPrimitives.WriteInt16LittleEndian(p.Slice(20, 2), snapshot.LeftStickY);
        BinaryPrimitives.WriteInt16LittleEndian(p.Slice(22, 2), snapshot.RightStickX);
        BinaryPrimitives.WriteInt16LittleEndian(p.Slice(24, 2), snapshot.RightStickY);
        p[26] = snapshot.LeftTrigger;
        p[27] = snapshot.RightTrigger;
        p[28] = snapshot.GuidePressed ? SpecialFlagGuide : (byte)0;
        p[29] = 0;
        p[30] = 0;
        p[31] = 0;
        WriteCrc(frame, HeaderSize + PayloadControllerState);
        return frame;
    }

    public static byte[] EncodeHeartbeat(uint sequence, ulong sessionId)
    {
        var frame = new byte[HeaderSize + PayloadHeartbeat + TrailerSize];
        WriteHeader(frame, MessageType.Heartbeat, PayloadHeartbeat, 0, sequence);
        BinaryPrimitives.WriteUInt64LittleEndian(frame.AsSpan(HeaderSize, 8), sessionId);
        WriteCrc(frame, HeaderSize + PayloadHeartbeat);
        return frame;
    }

    public static byte[] EncodePing(uint sequence, ulong sessionId, uint pingId)
    {
        var frame = new byte[HeaderSize + PayloadPing + TrailerSize];
        WriteHeader(frame, MessageType.Ping, PayloadPing, 0, sequence);
        BinaryPrimitives.WriteUInt64LittleEndian(frame.AsSpan(HeaderSize + 0, 8), sessionId);
        BinaryPrimitives.WriteUInt32LittleEndian(frame.AsSpan(HeaderSize + 8, 4), pingId);
        BinaryPrimitives.WriteUInt32LittleEndian(frame.AsSpan(HeaderSize + 12, 4), 0u);
        WriteCrc(frame, HeaderSize + PayloadPing);
        return frame;
    }

    public static byte[] EncodePong(uint sequence, ulong sessionId, uint pingId)
    {
        var frame = new byte[HeaderSize + PayloadPong + TrailerSize];
        WriteHeader(frame, MessageType.Pong, PayloadPong, 0, sequence);
        BinaryPrimitives.WriteUInt64LittleEndian(frame.AsSpan(HeaderSize + 0, 8), sessionId);
        BinaryPrimitives.WriteUInt32LittleEndian(frame.AsSpan(HeaderSize + 8, 4), pingId);
        BinaryPrimitives.WriteUInt32LittleEndian(frame.AsSpan(HeaderSize + 12, 4), 0u);
        WriteCrc(frame, HeaderSize + PayloadPong);
        return frame;
    }

    public static byte[] EncodeDisconnect(uint sequence, ulong sessionId, DisconnectReason reason = DisconnectReason.Normal)
    {
        var frame = new byte[HeaderSize + PayloadDisconnect + TrailerSize];
        WriteHeader(frame, MessageType.Disconnect, PayloadDisconnect, 0, sequence);
        BinaryPrimitives.WriteUInt64LittleEndian(frame.AsSpan(HeaderSize + 0, 8), sessionId);
        frame[HeaderSize + 8] = (byte)reason;
        WriteCrc(frame, HeaderSize + PayloadDisconnect);
        return frame;
    }

    /// <summary>
    /// Computes the 32-byte HMAC-SHA256 proof binding temporary session code, 16-byte challenge nonce,
    /// session ID, and protocol version. Matches Android BondPadProtocol.computeAuthProof byte-for-byte.
    /// </summary>
    public static byte[] ComputeAuthProof(
        string sessionCode,
        ReadOnlySpan<byte> challengeNonce,
        ulong sessionId,
        byte protocolVersion = ProtocolVersion)
    {
        if (challengeNonce.Length != 16)
            throw new ArgumentException("Challenge nonce must be 16 bytes.", nameof(challengeNonce));

        byte[] keyBytes = Encoding.UTF8.GetBytes($"BPv1-BT:{sessionCode}");
        byte[] message = new byte[16 + 8 + 1];
        challengeNonce.CopyTo(message.AsSpan(0, 16));
        BinaryPrimitives.WriteUInt64LittleEndian(message.AsSpan(16, 8), sessionId);
        message[24] = protocolVersion;

        return HMACSHA256.HashData(keyBytes, message);
    }

    public static bool VerifyAuthProofConstantTime(ReadOnlySpan<byte> expected, ReadOnlySpan<byte> actual) =>
        expected.Length == 32 && actual.Length == 32 && CryptographicOperations.FixedTimeEquals(expected, actual);

    public static byte[] EncodeAuthChallenge(uint sequence, ulong sessionId, ReadOnlySpan<byte> challengeNonce)
    {
        if (challengeNonce.Length != 16)
            throw new ArgumentException("Challenge nonce must be 16 bytes.", nameof(challengeNonce));

        var frame = new byte[HeaderSize + PayloadAuthChallenge + TrailerSize];
        WriteHeader(frame, MessageType.AuthChallenge, PayloadAuthChallenge, 0, sequence);
        BinaryPrimitives.WriteUInt64LittleEndian(frame.AsSpan(HeaderSize + 0, 8), sessionId);
        challengeNonce.CopyTo(frame.AsSpan(HeaderSize + 8, 16));
        WriteCrc(frame, HeaderSize + PayloadAuthChallenge);
        return frame;
    }

    public static byte[] EncodeAuthResponse(uint sequence, ulong sessionId, ReadOnlySpan<byte> hmacProof)
    {
        if (hmacProof.Length != 32)
            throw new ArgumentException("HMAC proof must be 32 bytes.", nameof(hmacProof));

        var frame = new byte[HeaderSize + PayloadAuthResponse + TrailerSize];
        WriteHeader(frame, MessageType.AuthResponse, PayloadAuthResponse, 0, sequence);
        BinaryPrimitives.WriteUInt64LittleEndian(frame.AsSpan(HeaderSize + 0, 8), sessionId);
        hmacProof.CopyTo(frame.AsSpan(HeaderSize + 8, 32));
        WriteCrc(frame, HeaderSize + PayloadAuthResponse);
        return frame;
    }

    public static byte[] EncodeAuthResult(uint sequence, PairResult result, ulong sessionId)
    {
        var frame = new byte[HeaderSize + PayloadAuthResult + TrailerSize];
        WriteHeader(frame, MessageType.AuthResult, PayloadAuthResult, 0, sequence);
        frame[HeaderSize + 0] = (byte)result;
        frame[HeaderSize + 1] = 0;
        BinaryPrimitives.WriteUInt64LittleEndian(frame.AsSpan(HeaderSize + 2, 8), sessionId);
        WriteCrc(frame, HeaderSize + PayloadAuthResult);
        return frame;
    }

    public static async Task<DecodedFrame?> ReadFrameAsync(Stream stream, CancellationToken ct)
    {
        var header = new byte[HeaderSize];
        if (!await ReadExactAsync(stream, header, ct).ConfigureAwait(false))
        {
            return null; // Clean EOF
        }

        if (header[0] != Magic0 || header[1] != Magic1)
        {
            throw new MalformedPacketException("Invalid frame magic header.");
        }

        byte version = header[2];
        if (version != ProtocolVersion)
        {
            throw new MalformedPacketException($"Unsupported protocol version: {version}.");
        }

        byte rawMsgType = header[3];
        if (!Enum.IsDefined(typeof(MessageType), rawMsgType))
        {
            throw new MalformedPacketException($"Unknown message type: 0x{rawMsgType:X2}.");
        }
        var msgType = (MessageType)rawMsgType;

        ushort payloadLen = BinaryPrimitives.ReadUInt16LittleEndian(header.AsSpan(4, 2));
        ushort flags = BinaryPrimitives.ReadUInt16LittleEndian(header.AsSpan(6, 2));
        uint sequence = BinaryPrimitives.ReadUInt32LittleEndian(header.AsSpan(8, 4));

        if (payloadLen > MaxPayloadSize)
        {
            throw new MalformedPacketException($"Payload length {payloadLen} exceeds max {MaxPayloadSize}.");
        }

        int expectedLen = ExpectedPayloadLength(msgType);
        if (payloadLen != expectedLen)
        {
            throw new MalformedPacketException(
                $"Unexpected payload length {payloadLen} for {msgType} (expected {expectedLen}).");
        }

        var payload = payloadLen > 0 ? new byte[payloadLen] : Array.Empty<byte>();
        if (payloadLen > 0 && !await ReadExactAsync(stream, payload, ct).ConfigureAwait(false))
        {
            throw new EndOfStreamException("Connection closed mid-payload.");
        }

        var trailer = new byte[TrailerSize];
        if (!await ReadExactAsync(stream, trailer, ct).ConfigureAwait(false))
        {
            throw new EndOfStreamException("Connection closed before CRC trailer.");
        }

        uint receivedCrc = BinaryPrimitives.ReadUInt32LittleEndian(trailer);
        uint computedCrc = Crc32.Compute(header, payload);
        if (receivedCrc != computedCrc)
        {
            throw new MalformedPacketException($"CRC32 mismatch on {msgType} seq={sequence}.");
        }

        return new DecodedFrame(version, msgType, flags, sequence, payload);
    }

    public static HelloAckPayload DecodeHelloAck(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.HelloAck || frame.Payload.Length != PayloadHelloAck)
            throw new MalformedPacketException("Invalid HELLO_ACK frame.");

        var p = frame.Payload.AsSpan();
        return new HelloAckPayload(
            ServerCapabilities: BinaryPrimitives.ReadUInt32LittleEndian(p.Slice(0, 4)),
            PairingRequired: BinaryPrimitives.ReadUInt16LittleEndian(p.Slice(4, 2)) != 0,
            Status: BinaryPrimitives.ReadUInt16LittleEndian(p.Slice(6, 2)));
    }

    public static PairResponsePayload DecodePairResponse(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.PairResponse || frame.Payload.Length != PayloadPairResponse)
            throw new MalformedPacketException("Invalid PAIR_RESPONSE frame.");

        var p = frame.Payload.AsSpan();
        byte rawResult = p[0];
        var result = Enum.IsDefined(typeof(PairResult), rawResult)
            ? (PairResult)rawResult
            : PairResult.RejectedInvalidCode;
        ulong sessionId = BinaryPrimitives.ReadUInt64LittleEndian(p.Slice(2, 8));
        return new PairResponsePayload(result, sessionId);
    }

    public static ControllerSnapshot DecodeControllerState(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.ControllerState || frame.Payload.Length != PayloadControllerState)
            throw new MalformedPacketException("Invalid CONTROLLER_STATE frame.");

        var p = frame.Payload.AsSpan();
        return new ControllerSnapshot(
            Sequence: frame.Sequence,
            SessionId: BinaryPrimitives.ReadUInt64LittleEndian(p.Slice(0, 8)),
            MonotonicTimestampUs: BinaryPrimitives.ReadUInt64LittleEndian(p.Slice(8, 8)),
            Buttons: (XboxButtons)BinaryPrimitives.ReadUInt16LittleEndian(p.Slice(16, 2)),
            LeftStickX: BinaryPrimitives.ReadInt16LittleEndian(p.Slice(18, 2)),
            LeftStickY: BinaryPrimitives.ReadInt16LittleEndian(p.Slice(20, 2)),
            RightStickX: BinaryPrimitives.ReadInt16LittleEndian(p.Slice(22, 2)),
            RightStickY: BinaryPrimitives.ReadInt16LittleEndian(p.Slice(24, 2)),
            LeftTrigger: p[26],
            RightTrigger: p[27],
            GuidePressed: (p[28] & SpecialFlagGuide) != 0);
    }

    public static PongPayload DecodePong(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.Pong || frame.Payload.Length != PayloadPong)
            throw new MalformedPacketException("Invalid PONG frame.");

        var p = frame.Payload.AsSpan();
        return new PongPayload(
            SessionId: BinaryPrimitives.ReadUInt64LittleEndian(p.Slice(0, 8)),
            PingId: BinaryPrimitives.ReadUInt32LittleEndian(p.Slice(8, 4)));
    }

    public static HelloPayload DecodeHello(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.Hello || frame.Payload.Length != PayloadHello)
            throw new MalformedPacketException("Invalid HELLO frame.");
        return new HelloPayload(BinaryPrimitives.ReadUInt32LittleEndian(frame.Payload.AsSpan(0, 4)));
    }

    public static AuthChallengePayload DecodeAuthChallenge(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.AuthChallenge || frame.Payload.Length != PayloadAuthChallenge)
            throw new MalformedPacketException("Invalid AUTH_CHALLENGE frame.");
        var p = frame.Payload.AsSpan();
        return new AuthChallengePayload(
            SessionId: BinaryPrimitives.ReadUInt64LittleEndian(p.Slice(0, 8)),
            ChallengeNonce: p.Slice(8, 16).ToArray());
    }

    public static AuthResponsePayload DecodeAuthResponse(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.AuthResponse || frame.Payload.Length != PayloadAuthResponse)
            throw new MalformedPacketException("Invalid AUTH_RESPONSE frame.");
        var p = frame.Payload.AsSpan();
        return new AuthResponsePayload(
            SessionId: BinaryPrimitives.ReadUInt64LittleEndian(p.Slice(0, 8)),
            HmacProof: p.Slice(8, 32).ToArray());
    }

    public static AuthResultPayload DecodeAuthResult(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.AuthResult || frame.Payload.Length != PayloadAuthResult)
            throw new MalformedPacketException("Invalid AUTH_RESULT frame.");
        var p = frame.Payload.AsSpan();
        byte raw = p[0];
        var res = Enum.IsDefined(typeof(PairResult), raw) ? (PairResult)raw : PairResult.RejectedInvalidCode;
        return new AuthResultPayload(res, BinaryPrimitives.ReadUInt64LittleEndian(p.Slice(2, 8)));
    }

    public static ulong DecodeHeartbeatSessionId(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.Heartbeat || frame.Payload.Length != PayloadHeartbeat)
            throw new MalformedPacketException("Invalid HEARTBEAT frame.");
        return BinaryPrimitives.ReadUInt64LittleEndian(frame.Payload.AsSpan(0, 8));
    }

    public static (ulong SessionId, uint PingId) DecodePing(DecodedFrame frame)
    {
        if (frame.MsgType != MessageType.Ping || frame.Payload.Length != PayloadPing)
            throw new MalformedPacketException("Invalid PING frame.");
        var p = frame.Payload.AsSpan();
        return (BinaryPrimitives.ReadUInt64LittleEndian(p.Slice(0, 8)), BinaryPrimitives.ReadUInt32LittleEndian(p.Slice(8, 4)));
    }

    public static int ExpectedPayloadLength(MessageType type) => type switch
    {
        MessageType.Hello => PayloadHello,
        MessageType.HelloAck => PayloadHelloAck,
        MessageType.PairRequest => PayloadPairRequest,
        MessageType.PairResponse => PayloadPairResponse,
        MessageType.ControllerState => PayloadControllerState,
        MessageType.Heartbeat => PayloadHeartbeat,
        MessageType.Ping => PayloadPing,
        MessageType.Pong => PayloadPong,
        MessageType.Disconnect => PayloadDisconnect,
        MessageType.AuthChallenge => PayloadAuthChallenge,
        MessageType.AuthResponse => PayloadAuthResponse,
        MessageType.AuthResult => PayloadAuthResult,
        _ => -1
    };

    private static void WriteHeader(byte[] buf, MessageType msgType, ushort payloadLen, ushort flags, uint sequence)
    {
        buf[0] = Magic0;
        buf[1] = Magic1;
        buf[2] = ProtocolVersion;
        buf[3] = (byte)msgType;
        BinaryPrimitives.WriteUInt16LittleEndian(buf.AsSpan(4, 2), payloadLen);
        BinaryPrimitives.WriteUInt16LittleEndian(buf.AsSpan(6, 2), flags);
        BinaryPrimitives.WriteUInt32LittleEndian(buf.AsSpan(8, 4), sequence);
    }

    private static void WriteCrc(byte[] buf, int dataLength)
    {
        uint crc = Crc32.Compute(buf.AsSpan(0, dataLength));
        BinaryPrimitives.WriteUInt32LittleEndian(buf.AsSpan(dataLength, 4), crc);
    }

    private static async Task<bool> ReadExactAsync(Stream stream, byte[] buffer, CancellationToken ct)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset, buffer.Length - offset), ct).ConfigureAwait(false);
            if (read == 0)
            {
                return offset == 0 ? false : throw new EndOfStreamException("Unexpected EOF mid-frame.");
            }
            offset += read;
        }
        return true;
    }
}
