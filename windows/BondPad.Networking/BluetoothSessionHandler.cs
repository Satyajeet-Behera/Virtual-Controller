using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Security.Cryptography;
using BondPad.Protocol;

namespace BondPad.Networking;

public sealed record BluetoothServerTelemetry(
    bool AdapterAvailable,
    bool AdapterEnabled,
    string AdapterName,
    bool ServiceRunning,
    bool IsAdvertising,
    bool ClientConnected,
    string PeerName,
    string PeerAddress,
    string PairingVerificationNote,
    string SessionCode,
    int SessionCodeSecondsRemaining,
    TimeSpan ConnectionDuration,
    long ReceivedPacketCount,
    double PacketRateHz,
    uint LatestSequence,
    long SequenceErrors,
    long InvalidPackets,
    string ProtocolValidationStatus,
    string StatusMessage);

/// <summary>
/// Pure .NET 8 BPv1 Bluetooth RFCOMM session host operating over any bidirectional Stream
/// (WinRT StreamSocket streams in production, or piped/mock streams in automated tests).
///
/// Enforces:
/// - Strictly ONE authenticated active controller session (rejects concurrent connections as BUSY).
/// - Incremental RfcommFrameStreamParser handling partial reads, multi-frame reads, bad CRC, and version mismatch.
/// - Level 2 BPv1 challenge-response authentication (HELLO -> HELLO_ACK -> AUTH_CHALLENGE -> AUTH_RESPONSE -> AUTH_RESULT).
/// - Heartbeat maintenance, Windows-clock PING/PONG RTT measurement, connection timeout, and immediate neutral disconnect notification.
/// </summary>
public sealed class BluetoothSessionHandler : IAsyncDisposable
{
    private const int HeartbeatIntervalMs = 1000;
    private const int PingIntervalMs = 1000;

    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private readonly ConcurrentDictionary<uint, long> _pendingPings = new();
    private readonly BluetoothSessionCodeManager _codeManager;
    private readonly int _sessionTimeoutMs;
    private readonly int _handshakeTimeoutMs;

    private Stream? _activeReadStream;
    private Stream? _activeWriteStream;
    private Action? _activeCloseAction;
    private CancellationTokenSource? _sessionCts;
    private Task? _sessionTask;

    private ulong _sessionId;
    private uint _txSeq;
    private uint _pingCounter;
    private bool _hasConnectedOnce;
    private string _peerName = "—";
    private string _peerAddress = "—";
    private string _pairingNote = "Requires Windows OS Bluetooth pairing + BPv1 session code";
    private DateTimeOffset? _connectedAtUtc;
    private long _lastRxTicks;

    private long _receivedPackets;
    private long _sequenceErrors;
    private long _invalidPackets;
    private uint _latestSequence;
    private bool _hasReceivedControllerPacket;
    private long _rateWindowStartTicks = Stopwatch.GetTimestamp();
    private long _rateWindowPackets;
    private double _currentRateHz;
    private string _statusMessage = "Bluetooth service stopped";
    private int _activeSessionFlag; // 0 = idle, 1 = active/handshaking

    public PerformanceMetricsTracker PerformanceTracker { get; } =
        new(TransportKind.Bluetooth, "Bluetooth Classic (RFCOMM)");

    public event Action<ControllerSnapshot>? ControllerPacketDecoded;
    public event Action<string>? SessionDisconnected;
    public event Action? StateChanged;

    public BluetoothSessionCodeManager CodeManager => _codeManager;
    public bool HasActiveSession => Volatile.Read(ref _activeSessionFlag) == 1 && _sessionId != 0;

    public BluetoothSessionHandler(
        BluetoothSessionCodeManager? codeManager = null,
        int sessionTimeoutMs = 5000,
        int handshakeTimeoutMs = 6000)
    {
        _codeManager = codeManager ?? new BluetoothSessionCodeManager();
        _sessionTimeoutMs = sessionTimeoutMs;
        _handshakeTimeoutMs = handshakeTimeoutMs;
    }

    public string RotateSessionCode()
    {
        string code = _codeManager.RotateCode();
        StateChanged?.Invoke();
        return code;
    }

    /// <summary>
    /// Accepts an incoming RFCOMM client stream pair, authenticates via Level 2 BPv1 challenge-response,
    /// and runs the receive/heartbeat loops until disconnect or timeout.
    /// Rejects duplicate concurrent connections cleanly with HELLO_STATUS_BUSY.
    /// </summary>
    public async Task<(bool Accepted, string Message)> AcceptConnectionAsync(
        Stream readStream,
        Stream writeStream,
        string peerName,
        string peerAddress,
        string pairingVerificationNote,
        Action closeUnderlyingTransport,
        CancellationToken serverCt = default)
    {
        // Enforce single active session — reject duplicate concurrent peers politely.
        if (Interlocked.CompareExchange(ref _activeSessionFlag, 1, 0) != 0)
        {
            try
            {
                using var busyCts = CancellationTokenSource.CreateLinkedTokenSource(serverCt);
                busyCts.CancelAfter(1500);
                var parser = new RfcommFrameStreamParser();
                var hello = await ReadNextFrameAsync(readStream, parser, busyCts.Token).ConfigureAwait(false);
                if (hello is not null)
                {
                    uint caps = BondPadCodec.CapabilityPhase2Diagnostics | BondPadCodec.CapabilityPhase4Bluetooth;
                    await writeStream.WriteAsync(
                        BondPadCodec.EncodeHelloAck(NextSeq(), caps, pairingRequired: true, status: BondPadCodec.HelloStatusBusy),
                        busyCts.Token).ConfigureAwait(false);
                    await writeStream.FlushAsync(busyCts.Token).ConfigureAwait(false);
                }
            }
            catch { /* Best-effort busy rejection */ }
            finally
            {
                try { closeUnderlyingTransport(); } catch { }
            }
            return (false, "Rejected duplicate Bluetooth connection (another controller session is already active).");
        }

        var parserInstance = new RfcommFrameStreamParser();
        try
        {
            using var hsCts = CancellationTokenSource.CreateLinkedTokenSource(serverCt);
            hsCts.CancelAfter(_handshakeTimeoutMs);

            _statusMessage = $"Bluetooth handshake with {peerName}...";
            StateChanged?.Invoke();

            // 1. Expect HELLO
            DecodedFrame? helloFrame;
            try
            {
                helloFrame = await ReadNextFrameAsync(readStream, parserInstance, hsCts.Token).ConfigureAwait(false);
            }
            catch (MalformedPacketException ex)
            {
                Interlocked.Increment(ref _invalidPackets);
                return await RejectHandshakeAsync($"Protocol error during HELLO: {ex.Message}", closeUnderlyingTransport).ConfigureAwait(false);
            }

            if (helloFrame is null || helloFrame.Value.MsgType != MessageType.Hello)
            {
                Interlocked.Increment(ref _invalidPackets);
                return await RejectHandshakeAsync("Expected BPv1 HELLO frame from Bluetooth peer.", closeUnderlyingTransport).ConfigureAwait(false);
            }

            // 2. Send HELLO_ACK + AUTH_CHALLENGE (random 64-bit sessionId + 16-byte nonce)
            uint serverCaps = BondPadCodec.CapabilityPhase2Diagnostics | BondPadCodec.CapabilityPhase4Bluetooth;
            await WriteRawAsync(writeStream, BondPadCodec.EncodeHelloAck(NextSeq(), serverCaps, true, BondPadCodec.HelloStatusReady), hsCts.Token).ConfigureAwait(false);

            ulong candidateSessionId = GenerateNonZeroSessionId();
            byte[] challengeNonce = RandomNumberGenerator.GetBytes(16);
            await WriteRawAsync(writeStream, BondPadCodec.EncodeAuthChallenge(NextSeq(), candidateSessionId, challengeNonce), hsCts.Token).ConfigureAwait(false);

            // 3. Expect AUTH_RESPONSE
            DecodedFrame? authRespFrame;
            try
            {
                authRespFrame = await ReadNextFrameAsync(readStream, parserInstance, hsCts.Token).ConfigureAwait(false);
            }
            catch (MalformedPacketException ex)
            {
                Interlocked.Increment(ref _invalidPackets);
                return await RejectHandshakeAsync($"Malformed AUTH_RESPONSE: {ex.Message}", closeUnderlyingTransport).ConfigureAwait(false);
            }

            if (authRespFrame is null || authRespFrame.Value.MsgType != MessageType.AuthResponse)
            {
                Interlocked.Increment(ref _invalidPackets);
                return await RejectHandshakeAsync("Expected AUTH_RESPONSE frame during Bluetooth authentication.", closeUnderlyingTransport).ConfigureAwait(false);
            }

            var authResp = BondPadCodec.DecodeAuthResponse(authRespFrame.Value);
            if (authResp.SessionId != candidateSessionId)
            {
                await WriteRawAsync(writeStream, BondPadCodec.EncodeAuthResult(NextSeq(), PairResult.RejectedInvalidCode, 0), hsCts.Token).ConfigureAwait(false);
                return await RejectHandshakeAsync("Bluetooth session ID mismatch during authentication.", closeUnderlyingTransport).ConfigureAwait(false);
            }

            var (valid, result) = _codeManager.VerifyChallengeProof(challengeNonce, candidateSessionId, authResp.HmacProof);
            if (!valid)
            {
                await WriteRawAsync(writeStream, BondPadCodec.EncodeAuthResult(NextSeq(), result, 0), hsCts.Token).ConfigureAwait(false);
                return await RejectHandshakeAsync($"Bluetooth authentication rejected ({result}).", closeUnderlyingTransport).ConfigureAwait(false);
            }

            // 4. Send AUTH_RESULT (Accepted) and activate authenticated session!
            await WriteRawAsync(writeStream, BondPadCodec.EncodeAuthResult(NextSeq(), PairResult.Accepted, candidateSessionId), hsCts.Token).ConfigureAwait(false);

            _activeReadStream = readStream;
            _activeWriteStream = writeStream;
            _activeCloseAction = closeUnderlyingTransport;
            _sessionId = candidateSessionId;
            _peerName = string.IsNullOrWhiteSpace(peerName) ? "Android Phone" : peerName;
            _peerAddress = string.IsNullOrWhiteSpace(peerAddress) ? "Paired RFCOMM" : peerAddress;
            _pairingNote = pairingVerificationNote;
            _connectedAtUtc = DateTimeOffset.UtcNow;
            _lastRxTicks = Stopwatch.GetTimestamp();
            _receivedPackets = 0;
            _sequenceErrors = 0;
            _invalidPackets = 0;
            _latestSequence = 0;
            _hasReceivedControllerPacket = false;
            _rateWindowStartTicks = Stopwatch.GetTimestamp();
            _rateWindowPackets = 0;
            _currentRateHz = 0;
            if (_hasConnectedOnce)
            {
                PerformanceTracker.RecordReconnection();
            }
            _hasConnectedOnce = true;
            _pendingPings.Clear();
            _statusMessage = $"Bluetooth RFCOMM connected & authenticated: {_peerName}";

            _sessionCts = CancellationTokenSource.CreateLinkedTokenSource(serverCt);
            var token = _sessionCts.Token;
            _sessionTask = Task.Run(() => RunAuthenticatedSessionAsync(readStream, parserInstance, token), token);
            StateChanged?.Invoke();

            return (true, _statusMessage);
        }
        catch (Exception ex)
        {
            return await RejectHandshakeAsync($"Bluetooth handshake failed: {ex.Message}", closeUnderlyingTransport).ConfigureAwait(false);
        }
    }

    public async Task DisconnectActiveSessionAsync(string reason = "Disconnected by user")
    {
        var cts = _sessionCts;
        _sessionCts = null;

        ulong sid = _sessionId;
        var writeStream = _activeWriteStream;
        if (sid != 0 && writeStream is not null)
        {
            try
            {
                using var byeCts = new CancellationTokenSource(300);
                await SendFrameAsync(BondPadCodec.EncodeDisconnect(NextSeq(), sid, DisconnectReason.Normal), byeCts.Token).ConfigureAwait(false);
            }
            catch { /* Best-effort graceful close */ }
        }

        if (cts is not null)
        {
            try { await cts.CancelAsync().ConfigureAwait(false); } catch { }
            cts.Dispose();
        }

        CleanupSession(reason, fireDisconnectEvent: true);

        if (_sessionTask is not null)
        {
            try { await Task.WhenAny(_sessionTask, Task.Delay(400)).ConfigureAwait(false); } catch { }
            _sessionTask = null;
        }
    }

    public BluetoothServerTelemetry BuildTelemetry(
        bool adapterAvailable,
        bool adapterEnabled,
        string adapterName,
        bool serviceRunning,
        bool isAdvertising,
        string? statusOverride = null)
    {
        bool connected = HasActiveSession;
        var duration = connected && _connectedAtUtc.HasValue
            ? DateTimeOffset.UtcNow - _connectedAtUtc.Value
            : TimeSpan.Zero;

        long seqErr = Interlocked.Read(ref _sequenceErrors);
        long inv = Interlocked.Read(ref _invalidPackets);
        string validation = inv == 0 && seqErr == 0
            ? (connected ? "BPv1 Authenticated & Clean" : "BPv1 Ready")
            : $"Warnings (SeqErr: {seqErr}, Invalid: {inv})";

        return new BluetoothServerTelemetry(
            AdapterAvailable: adapterAvailable,
            AdapterEnabled: adapterEnabled,
            AdapterName: adapterName,
            ServiceRunning: serviceRunning,
            IsAdvertising: isAdvertising,
            ClientConnected: connected,
            PeerName: connected ? _peerName : "—",
            PeerAddress: connected ? _peerAddress : "—",
            PairingVerificationNote: _pairingNote,
            SessionCode: _codeManager.CurrentCode,
            SessionCodeSecondsRemaining: _codeManager.SecondsRemaining,
            ConnectionDuration: duration,
            ReceivedPacketCount: Interlocked.Read(ref _receivedPackets),
            PacketRateHz: connected ? _currentRateHz : 0.0,
            LatestSequence: _latestSequence,
            SequenceErrors: seqErr,
            InvalidPackets: inv,
            ProtocolValidationStatus: validation,
            StatusMessage: statusOverride ?? _statusMessage);
    }

    private async Task RunAuthenticatedSessionAsync(Stream readStream, RfcommFrameStreamParser parser, CancellationToken ct)
    {
        var heartbeatTask = Task.Run(() => RunHeartbeatAndTimeoutLoopAsync(ct), ct);
        try
        {
            var chunkBuffer = new byte[512];
            while (!ct.IsCancellationRequested)
            {
                int bytesRead = await readStream.ReadAsync(chunkBuffer.AsMemory(0, chunkBuffer.Length), ct).ConfigureAwait(false);
                if (bytesRead <= 0)
                {
                    CleanupSession("Android closed the Bluetooth RFCOMM connection.", fireDisconnectEvent: true);
                    return;
                }

                long parseStartTicks = Stopwatch.GetTimestamp();
                Interlocked.Exchange(ref _lastRxTicks, parseStartTicks);

                List<DecodedFrame> frames;
                try
                {
                    frames = parser.Feed(chunkBuffer.AsSpan(0, bytesRead));
                }
                catch (MalformedPacketException ex)
                {
                    Interlocked.Increment(ref _invalidPackets);
                    CleanupSession($"Malformed Bluetooth frame rejected ({ex.Message}).", fireDisconnectEvent: true);
                    return;
                }

                double parseUs = (Stopwatch.GetTimestamp() - parseStartTicks) * 1_000_000.0 / Stopwatch.Frequency;
                if (frames.Count > 0)
                {
                    PerformanceTracker.RecordParseMicroseconds(parseUs / frames.Count);
                }

                foreach (var frame in frames)
                {
                    if (!await HandleAuthenticatedFrameAsync(frame, ct).ConfigureAwait(false))
                    {
                        return;
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException)
        {
            CleanupSession($"Bluetooth link interrupted ({ex.Message}).", fireDisconnectEvent: true);
        }
        finally
        {
            try { await Task.WhenAny(heartbeatTask, Task.Delay(250)).ConfigureAwait(false); } catch { }
        }
    }

    private async Task<bool> HandleAuthenticatedFrameAsync(DecodedFrame frame, CancellationToken ct)
    {
        switch (frame.MsgType)
        {
            case MessageType.ControllerState:
                var snap = BondPadCodec.DecodeControllerState(frame);
                if (snap.SessionId != _sessionId)
                {
                    Interlocked.Increment(ref _invalidPackets);
                    return true;
                }

                Interlocked.Increment(ref _receivedPackets);
                Interlocked.Increment(ref _rateWindowPackets);

                if (_hasReceivedControllerPacket && snap.Sequence <= _latestSequence)
                {
                    Interlocked.Increment(ref _sequenceErrors);
                    // Reject duplicate/outdated sequence so stale packets never overwrite newer state.
                    return true;
                }

                _hasReceivedControllerPacket = true;
                _latestSequence = snap.Sequence;
                ControllerPacketDecoded?.Invoke(snap);
                return true;

            case MessageType.Heartbeat:
                if (BondPadCodec.DecodeHeartbeatSessionId(frame) != _sessionId)
                {
                    Interlocked.Increment(ref _invalidPackets);
                }
                return true;

            case MessageType.Ping:
                var (sid, pingId) = BondPadCodec.DecodePing(frame);
                if (sid == _sessionId)
                {
                    await SendFrameAsync(BondPadCodec.EncodePong(NextSeq(), sid, pingId), ct).ConfigureAwait(false);
                }
                return true;

            case MessageType.Pong:
                var pong = BondPadCodec.DecodePong(frame);
                if (pong.SessionId == _sessionId && _pendingPings.TryRemove(pong.PingId, out long sentTicks))
                {
                    double rttMs = Math.Max(0.0, (Stopwatch.GetTimestamp() - sentTicks) * 1000.0 / Stopwatch.Frequency);
                    PerformanceTracker.RecordRttMs(rttMs);
                }
                return true;

            case MessageType.Disconnect:
                CleanupSession("Android ended the Bluetooth session.", fireDisconnectEvent: true);
                return false;

            default:
                Interlocked.Increment(ref _invalidPackets);
                return true;
        }
    }

    private async Task RunHeartbeatAndTimeoutLoopAsync(CancellationToken ct)
    {
        long lastHeartbeatMs = Environment.TickCount64;
        long lastPingMs = Environment.TickCount64;
        try
        {
            while (!ct.IsCancellationRequested && HasActiveSession)
            {
                await Task.Delay(250, ct).ConfigureAwait(false);

                long sinceRxMs = (Stopwatch.GetTimestamp() - Interlocked.Read(ref _lastRxTicks)) * 1000L / Stopwatch.Frequency;
                if (sinceRxMs > _sessionTimeoutMs)
                {
                    CleanupSession("Bluetooth connection timed out (no heartbeat from Android).", fireDisconnectEvent: true);
                    return;
                }

                long nowTicks = Stopwatch.GetTimestamp();
                double windowSec = (double)(nowTicks - _rateWindowStartTicks) / Stopwatch.Frequency;
                if (windowSec >= 0.6)
                {
                    long count = Interlocked.Exchange(ref _rateWindowPackets, 0);
                    _currentRateHz = count / windowSec;
                    _rateWindowStartTicks = nowTicks;
                    PerformanceTracker.UpdateRates(
                        _currentRateHz,
                        Interlocked.Read(ref _receivedPackets),
                        Interlocked.Read(ref _sequenceErrors));
                }

                long nowMs = Environment.TickCount64;
                if (nowMs - lastHeartbeatMs >= HeartbeatIntervalMs && _sessionId != 0)
                {
                    lastHeartbeatMs = nowMs;
                    await SendFrameAsync(BondPadCodec.EncodeHeartbeat(NextSeq(), _sessionId), ct).ConfigureAwait(false);
                }

                if (nowMs - lastPingMs >= PingIntervalMs && _sessionId != 0)
                {
                    lastPingMs = nowMs;
                    uint pingId = Interlocked.Increment(ref _pingCounter);
                    _pendingPings[pingId] = Stopwatch.GetTimestamp();
                    if (_pendingPings.Count > 32) _pendingPings.Clear();
                    await SendFrameAsync(BondPadCodec.EncodePing(NextSeq(), _sessionId, pingId), ct).ConfigureAwait(false);
                }

                StateChanged?.Invoke();
            }
        }
        catch (OperationCanceledException) { }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException)
        {
            CleanupSession($"Bluetooth heartbeat failed ({ex.Message}).", fireDisconnectEvent: true);
        }
    }

    private async Task<(bool Accepted, string Message)> RejectHandshakeAsync(string reason, Action closeTransport)
    {
        try { closeTransport(); } catch { }
        _statusMessage = reason;
        Interlocked.Exchange(ref _activeSessionFlag, 0);
        StateChanged?.Invoke();
        await Task.CompletedTask;
        return (false, reason);
    }

    private void CleanupSession(string reason, bool fireDisconnectEvent)
    {
        bool hadSession = _sessionId != 0 || Volatile.Read(ref _activeSessionFlag) == 1;
        _sessionId = 0;
        _connectedAtUtc = null;
        _currentRateHz = 0;
        _statusMessage = reason;

        var closeAction = Interlocked.Exchange(ref _activeCloseAction, null);
        _activeReadStream = null;
        _activeWriteStream = null;

        try { closeAction?.Invoke(); } catch { }

        Interlocked.Exchange(ref _activeSessionFlag, 0);

        if (hadSession && fireDisconnectEvent)
        {
            SessionDisconnected?.Invoke(reason);
        }
        StateChanged?.Invoke();
    }

    private static async Task<DecodedFrame?> ReadNextFrameAsync(Stream stream, RfcommFrameStreamParser parser, CancellationToken ct)
    {
        byte[] oneBuf = new byte[128];
        while (true)
        {
            int n = await stream.ReadAsync(oneBuf.AsMemory(0, oneBuf.Length), ct).ConfigureAwait(false);
            if (n <= 0) return null;
            var frames = parser.Feed(oneBuf.AsSpan(0, n));
            if (frames.Count > 0) return frames[0];
        }
    }

    private async Task SendFrameAsync(byte[] frame, CancellationToken ct)
    {
        await _writeLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var stream = _activeWriteStream;
            if (stream is null) return;
            await stream.WriteAsync(frame, ct).ConfigureAwait(false);
            await stream.FlushAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _writeLock.Release();
        }
    }

    private static async Task WriteRawAsync(Stream stream, byte[] frame, CancellationToken ct)
    {
        await stream.WriteAsync(frame, ct).ConfigureAwait(false);
        await stream.FlushAsync(ct).ConfigureAwait(false);
    }

    private static ulong GenerateNonZeroSessionId()
    {
        Span<byte> buf = stackalloc byte[8];
        ulong val;
        do
        {
            RandomNumberGenerator.Fill(buf);
            val = BinaryPrimitives.ReadUInt64LittleEndian(buf);
        } while (val == 0);
        return val;
    }

    private uint NextSeq() => Interlocked.Increment(ref _txSeq);

    public async ValueTask DisposeAsync()
    {
        await DisconnectActiveSessionAsync("Bluetooth handler disposed").ConfigureAwait(false);
        _writeLock.Dispose();
    }
}
