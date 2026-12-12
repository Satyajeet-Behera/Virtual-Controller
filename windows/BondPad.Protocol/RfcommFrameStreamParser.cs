using System.Buffers.Binary;

namespace BondPad.Protocol;

/// <summary>
/// Incremental byte-stream framing parser for RFCOMM and TCP streams.
///
/// Explicitly handles arbitrary stream chunking:
/// - Partial frames (even 1 byte per read)
/// - Multiple complete frames concatenated inside a single read
/// - Delayed reads across buffer boundaries
/// - Strict validation of magic bytes, protocol version, message type, payload length, and IEEE 802.3 CRC32.
/// </summary>
public sealed class RfcommFrameStreamParser
{
    private readonly List<byte> _buffer = new(512);
    private const int MaxBufferBytes = 4096;

    public int BufferedByteCount => _buffer.Count;

    public void Reset() => _buffer.Clear();

    /// <summary>
    /// Appends an incoming byte chunk from RFCOMM/TCP and yields zero, one, or many fully validated frames.
    /// Throws MalformedPacketException immediately on protocol error so the caller can close the session safely.
    /// </summary>
    public List<DecodedFrame> Feed(ReadOnlySpan<byte> chunk)
    {
        if (chunk.Length == 0) return [];

        if (_buffer.Count + chunk.Length > MaxBufferBytes)
        {
            _buffer.Clear();
            throw new MalformedPacketException($"Stream buffer exceeded {MaxBufferBytes} bytes without valid frame boundary.");
        }

        for (int i = 0; i < chunk.Length; i++)
        {
            _buffer.Add(chunk[i]);
        }

        var frames = new List<DecodedFrame>();
        while (_buffer.Count >= BondPadCodec.HeaderSize)
        {
            if (_buffer[0] != BondPadCodec.Magic0 || _buffer[1] != BondPadCodec.Magic1)
            {
                _buffer.Clear();
                throw new MalformedPacketException("Invalid BPv1 frame magic header in RFCOMM stream.");
            }

            byte version = _buffer[2];
            if (version != BondPadCodec.ProtocolVersion)
            {
                _buffer.Clear();
                throw new MalformedPacketException($"Unsupported protocol version: {version} (expected {BondPadCodec.ProtocolVersion}).");
            }

            byte rawMsgType = _buffer[3];
            if (!Enum.IsDefined(typeof(MessageType), rawMsgType))
            {
                _buffer.Clear();
                throw new MalformedPacketException($"Unknown message type: 0x{rawMsgType:X2}.");
            }
            var msgType = (MessageType)rawMsgType;

            Span<byte> hdr = stackalloc byte[BondPadCodec.HeaderSize];
            for (int i = 0; i < BondPadCodec.HeaderSize; i++) hdr[i] = _buffer[i];

            ushort payloadLen = BinaryPrimitives.ReadUInt16LittleEndian(hdr.Slice(4, 2));
            ushort flags = BinaryPrimitives.ReadUInt16LittleEndian(hdr.Slice(6, 2));
            uint sequence = BinaryPrimitives.ReadUInt32LittleEndian(hdr.Slice(8, 4));

            if (payloadLen > BondPadCodec.MaxPayloadSize)
            {
                _buffer.Clear();
                throw new MalformedPacketException($"Payload length {payloadLen} exceeds maximum {BondPadCodec.MaxPayloadSize}.");
            }

            int expectedLen = BondPadCodec.ExpectedPayloadLength(msgType);
            if (payloadLen != expectedLen)
            {
                _buffer.Clear();
                throw new MalformedPacketException($"Invalid payload length {payloadLen} for {msgType} (expected {expectedLen}).");
            }

            int totalFrameSize = BondPadCodec.HeaderSize + payloadLen + BondPadCodec.TrailerSize;
            if (_buffer.Count < totalFrameSize)
            {
                // Incomplete frame — wait for more stream bytes.
                break;
            }

            var fullFrame = new byte[totalFrameSize];
            _buffer.CopyTo(0, fullFrame, 0, totalFrameSize);
            _buffer.RemoveRange(0, totalFrameSize);

            int crcOffset = BondPadCodec.HeaderSize + payloadLen;
            uint receivedCrc = BinaryPrimitives.ReadUInt32LittleEndian(fullFrame.AsSpan(crcOffset, 4));
            uint computedCrc = Crc32.Compute(fullFrame.AsSpan(0, crcOffset));
            if (receivedCrc != computedCrc)
            {
                throw new MalformedPacketException($"CRC32 mismatch on {msgType} seq={sequence}.");
            }

            var payload = payloadLen > 0
                ? fullFrame.AsSpan(BondPadCodec.HeaderSize, payloadLen).ToArray()
                : Array.Empty<byte>();

            frames.Add(new DecodedFrame(version, msgType, flags, sequence, payload));
        }

        return frames;
    }
}
