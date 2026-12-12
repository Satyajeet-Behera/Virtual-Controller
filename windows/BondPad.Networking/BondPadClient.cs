using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using BondPad.Protocol;

namespace BondPad.Networking;

public enum ClientConnectionState
{
    Disconnected,
    Connecting,
    Pairing,
    Connected,
    Reconnecting,
    Error
}

public sealed record ConnectionTelemetry(
    ClientConnectionState ConnectionState,
    string PairingState,
    string AdapterDescription,
    string PhoneIp,
    int Port,
    TimeSpan ConnectionDuration,
    long ReceivedPacketCount,
    double PacketRateHz,
    long SequenceErrors,
    long InvalidPackets,
    uint LatestSequence,
    double? RttMilliseconds,
    bool DiagnosticsActive,
    string StatusMessage);

/// <summary>
/// Asynchronous Windows TCP client for BOND PAD Phase 2.
///
/// Handles:
/// - TCP_NODELAY persistent link with single controlled write lock.
/// - HELLO / PAIR_REQUEST / PAIR_RESPONSE authentication with 6-digit code.
/// - Continuous decoding of Android CONTROLLER_STATE snapshots.
/// - Sequence gap & malformed packet accounting.
/// - Windows-only Stopwatch PING/PONG RTT diagnostics (never compares Android clock vs Windows clock).
/// - Heartbeat monitoring, adapter disappearance detection, and immediate stale-input clearing on disconnect.
/// </summary>
public sealed class BondPadClient : IAsyncDisposable
{
    private const int HeartbeatIntervalMs = 1000;
    private const int PingIntervalMs = 500;
    private const int PingIntervalBackgroundMs = 1000;
    private const int SessionTimeoutMs = 4000;

    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private readonly ConcurrentDictionary<uint, long> _pendingPings = new();

    private TcpClient? _tcpClient;
    private NetworkStream? _stream;
    private CancellationTokenSource? _sessionCts;
    private Task? _receiveLoopTask;
    private Task? _maintenanceLoopTask;

    private ulong _sessionId;
    private uint _txSequence;
    private uint _pingCounter;
    private string? _boundAdapterId;
    private string _adapterDescription = "Manual / Not Selected";
    private string _phoneIp = string.Empty;
    private int _port = BondPadCodec.DefaultPort;
    private DateTimeOffset? _connectedAtUtc;
    private long _lastRxTicks;

    // Telemetry counters
    private long _receivedPackets;
    private long _sequenceErrors;
    private long _invalidPackets;
    private uint _latestControllerSequence;
    private bool _hasReceivedControllerPacket;
    private double? _lastRttMs;
    private bool _diagnosticsActive = true;

    private long _rateWindowStartTicks = Stopwatch.GetTimestamp();
    private long _rateWindowPackets;
    private double _currentRateHz;

    private ClientConnectionState _connectionState = ClientConnectionState.Disconnected;
    private string _pairingState = "Not paired";
    private string _statusMessage = "Disconnected";
    private bool _hasConnectedOnce;

    public PerformanceMetricsTracker PerformanceTracker { get; } =
        new(TransportKind.Usb, "USB Tethering (TCP)");

    public event Action<ControllerSnapshot>? ControllerStateReceived;
    public event Action<ControllerSnapshot>? ControllerPacketDecoded;
    public event Action<string>? SessionDisconnected;
    public event Action<ConnectionTelemetry>? TelemetryUpdated;

    public ControllerSnapshot LatestSnapshot { get; private set; } = ControllerSnapshot.Neutral;
    public bool IsConnected => _connectionState == ClientConnectionState.Connected && _sessionId != 0;

    public BondPadClient()
    {
        NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;
    }

    public void SetDiagnosticsEnabled(bool enabled)
    {
        _diagnosticsActive = enabled;
        PublishTelemetry();
    }

    public async Task<(bool Success, string Message)> ConnectAndPairAsync(
        string phoneIp,
        int port,
        string sixDigitPairingCode,
        UsbAdapterCandidate? adapter = null,
        CancellationToken ct = default)
    {
        await DisconnectAsync("Starting new connection").ConfigureAwait(false);

        if (!IPAddress.TryParse(phoneIp, out var parsedIp) || parsedIp.AddressFamily != AddressFamily.InterNetwork)
        {
            SetError("Invalid IPv4 address.");
            return (false, "Invalid IPv4 address.");
        }

        if (port is < 1024 or > 65535)
        {
            SetError("Port must be between 1024 and 65535.");
            return (false, "Port must be between 1024 and 65535.");
        }

        if (string.IsNullOrWhiteSpace(sixDigitPairingCode) ||
            sixDigitPairingCode.Length != 6 ||
            !sixDigitPairingCode.All(char.IsAsciiDigit))
        {
            SetError("Enter the 6-digit pairing code shown on Android.");
            return (false, "Pairing code must be 6 digits.");
        }

        _phoneIp = phoneIp;
        _port = port;
        _boundAdapterId = adapter?.AdapterId;
        _adapterDescription = adapter?.AdapterDescription ?? "Manual IPv4 Connection";
        _connectionState = ClientConnectionState.Connecting;
        _pairingState = "Connecting...";
        _statusMessage = $"Connecting to {phoneIp}:{port}...";
        PublishTelemetry();

        var client = new TcpClient { NoDelay = true };
        using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        connectCts.CancelAfter(TimeSpan.FromSeconds(5));

        try
        {
            await client.ConnectAsync(parsedIp, port, connectCts.Token).ConfigureAwait(false);
            var stream = client.GetStream();

            // Step 1: HELLO -> HELLO_ACK
            _txSequence = 0;
            await WriteRawInternalAsync(stream, BondPadCodec.EncodeHello(NextSeq()), connectCts.Token).ConfigureAwait(false);

            var ackFrame = await BondPadCodec.ReadFrameAsync(stream, connectCts.Token).ConfigureAwait(false);
            if (ackFrame is null || ackFrame.Value.MsgType != MessageType.HelloAck)
            {
                client.Dispose();
                SetError("Target device is not a valid BOND PAD server.");
                return (false, "Invalid HELLO_ACK from server.");
            }

            var helloAck = BondPadCodec.DecodeHelloAck(ackFrame.Value);
            if (helloAck.Status == BondPadCodec.HelloStatusBusy)
            {
                client.Dispose();
                SetError("Android phone is already paired to another PC.");
                return (false, "Server busy (already paired).");
            }

            // Step 2: PAIR_REQUEST -> PAIR_RESPONSE
            _connectionState = ClientConnectionState.Pairing;
            _pairingState = "Verifying 6-digit pairing code...";
            _statusMessage = "Authenticating session...";
            PublishTelemetry();

            await WriteRawInternalAsync(stream, BondPadCodec.EncodePairRequest(NextSeq(), sixDigitPairingCode), connectCts.Token).ConfigureAwait(false);
            var pairFrame = await BondPadCodec.ReadFrameAsync(stream, connectCts.Token).ConfigureAwait(false);
            if (pairFrame is null || pairFrame.Value.MsgType != MessageType.PairResponse)
            {
                client.Dispose();
                SetError("Server closed connection during pairing.");
                return (false, "No PAIR_RESPONSE received.");
            }

            var pairResp = BondPadCodec.DecodePairResponse(pairFrame.Value);
            if (pairResp.Result != PairResult.Accepted || pairResp.SessionId == 0)
            {
                client.Dispose();
                string rejectReason = pairResp.Result switch
                {
                    PairResult.RejectedExpired => "Pairing code expired. Tap Rotate Code on Android.",
                    PairResult.RejectedBusy => "Android server is busy with another connection.",
                    PairResult.RejectedTooManyAttempts => "Too many wrong pairing codes. Rotate code on Android.",
                    _ => "Incorrect pairing code rejected by Android."
                };
                SetError(rejectReason);
                return (false, rejectReason);
            }

            // Authenticated! Activate session loops.
            _tcpClient = client;
            _stream = stream;
            _sessionId = pairResp.SessionId;
            _connectedAtUtc = DateTimeOffset.UtcNow;
            _lastRxTicks = Stopwatch.GetTimestamp();
            _receivedPackets = 0;
            _sequenceErrors = 0;
            _invalidPackets = 0;
            _latestControllerSequence = 0;
            _hasReceivedControllerPacket = false;
            _lastRttMs = null;
            _pendingPings.Clear();
            _rateWindowStartTicks = Stopwatch.GetTimestamp();
            _rateWindowPackets = 0;
            _currentRateHz = 0;

            if (_hasConnectedOnce)
            {
                PerformanceTracker.RecordReconnection();
            }
            _hasConnectedOnce = true;

            _connectionState = ClientConnectionState.Connected;
            _pairingState = $"Paired (0x{(_sessionId & 0xFFFFFF):X6})";
            _statusMessage = $"Connected to {phoneIp}:{port} (USB TCP)";
            PublishTelemetry();

            _sessionCts = new CancellationTokenSource();
            var sessionToken = _sessionCts.Token;
            _receiveLoopTask = Task.Run(() => RunReceiveLoopAsync(stream, sessionToken), sessionToken);
            _maintenanceLoopTask = Task.Run(() => RunMaintenanceLoopAsync(sessionToken), sessionToken);

            return (true, _statusMessage);
        }
        catch (Exception ex)
        {
            client.Dispose();
            SetError($"Connection failed: {ex.Message}");
            return (false, ex.Message);
        }
    }

    public async Task DisconnectAsync(string reason = "Disconnected by user")
    {
        var cts = _sessionCts;
        _sessionCts = null;

        if (_stream is not null && _sessionId != 0)
        {
            try
            {
                using var byeCts = new CancellationTokenSource(300);
                await SendFrameAsync(BondPadCodec.EncodeDisconnect(NextSeq(), _sessionId, DisconnectReason.Normal), byeCts.Token)
                    .ConfigureAwait(false);
            }
            catch { /* Best-effort graceful disconnect */ }
        }

        if (cts is not null)
        {
            try { await cts.CancelAsync().ConfigureAwait(false); } catch { }
            cts.Dispose();
        }

        CleanupSocketsOnly();

        if (_receiveLoopTask is not null)
        {
            try { await Task.WhenAny(_receiveLoopTask, Task.Delay(300)).ConfigureAwait(false); } catch { }
            _receiveLoopTask = null;
        }
        if (_maintenanceLoopTask is not null)
        {
            try { await Task.WhenAny(_maintenanceLoopTask, Task.Delay(300)).ConfigureAwait(false); } catch { }
            _maintenanceLoopTask = null;
        }

        _connectionState = ClientConnectionState.Disconnected;
        _pairingState = "Not paired";
        _statusMessage = reason;
        _connectedAtUtc = null;
        _lastRttMs = null;
        _currentRateHz = 0;
        _pendingPings.Clear();

        // CRITICAL: Never leave stale button or analog stick states after disconnect.
        ClearStaleInputs();
        SessionDisconnected?.Invoke(reason);
        PublishTelemetry();
    }

    private async Task RunReceiveLoopAsync(NetworkStream stream, CancellationToken ct)
    {
        var parser = new RfcommFrameStreamParser();
        var readBuffer = new byte[2048];
        try
        {
            while (!ct.IsCancellationRequested)
            {
                int bytesRead = await stream.ReadAsync(readBuffer.AsMemory(0, readBuffer.Length), ct).ConfigureAwait(false);
                if (bytesRead <= 0)
                {
                    await HandleUnexpectedDisconnectAsync("Android server closed the connection").ConfigureAwait(false);
                    return;
                }

                long parseStartTicks = Stopwatch.GetTimestamp();
                Interlocked.Exchange(ref _lastRxTicks, parseStartTicks);

                List<DecodedFrame> frames;
                try
                {
                    frames = parser.Feed(readBuffer.AsSpan(0, bytesRead));
                }
                catch (MalformedPacketException)
                {
                    Interlocked.Increment(ref _invalidPackets);
                    await HandleUnexpectedDisconnectAsync("Malformed packet rejected — connection closed").ConfigureAwait(false);
                    return;
                }

                double parseUs = (Stopwatch.GetTimestamp() - parseStartTicks) * 1_000_000.0 / Stopwatch.Frequency;
                if (frames.Count > 0)
                {
                    PerformanceTracker.RecordParseMicroseconds(parseUs / frames.Count);
                }

                foreach (var frame in frames)
                {
                    switch (frame.MsgType)
                    {
                        case MessageType.ControllerState:
                            HandleControllerStateFrame(frame);
                            break;

                        case MessageType.Pong:
                            HandlePongFrame(frame);
                            break;

                        case MessageType.Heartbeat:
                            break;

                        case MessageType.Disconnect:
                            await HandleUnexpectedDisconnectAsync("Android ended USB session").ConfigureAwait(false);
                            return;

                        default:
                            Interlocked.Increment(ref _invalidPackets);
                            break;
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Expected during user disconnect
        }
        catch (Exception ex) when (ex is IOException or SocketException or ObjectDisposedException)
        {
            await HandleUnexpectedDisconnectAsync($"USB connection interrupted ({ex.Message})").ConfigureAwait(false);
        }
    }

    private void HandleControllerStateFrame(DecodedFrame frame)
    {
        var snapshot = BondPadCodec.DecodeControllerState(frame);
        if (snapshot.SessionId != _sessionId)
        {
            Interlocked.Increment(ref _invalidPackets);
            return;
        }

        Interlocked.Increment(ref _receivedPackets);
        Interlocked.Increment(ref _rateWindowPackets);

        if (_hasReceivedControllerPacket)
        {
            // Sequence numbers increment strictly across all server frames; drop duplicates or regressions
            // so stale state never overwrites newer controller inputs.
            if (snapshot.Sequence <= _latestControllerSequence)
            {
                Interlocked.Increment(ref _sequenceErrors);
                return;
            }
        }
        _hasReceivedControllerPacket = true;
        _latestControllerSequence = snapshot.Sequence;

        LatestSnapshot = snapshot;
        ControllerPacketDecoded?.Invoke(snapshot);

        if (_diagnosticsActive)
        {
            ControllerStateReceived?.Invoke(snapshot);
        }
    }

    private void HandlePongFrame(DecodedFrame frame)
    {
        var pong = BondPadCodec.DecodePong(frame);
        if (pong.SessionId != _sessionId) return;

        if (_pendingPings.TryRemove(pong.PingId, out long sentTicks))
        {
            long elapsedTicks = Stopwatch.GetTimestamp() - sentTicks;
            // Pure Windows Stopwatch RTT calculation (never compares Android monotonic clock)
            double rtt = Math.Max(0.0, elapsedTicks * 1000.0 / Stopwatch.Frequency);
            _lastRttMs = rtt;
            PerformanceTracker.RecordRttMs(rtt);
        }
    }

    private async Task RunMaintenanceLoopAsync(CancellationToken ct)
    {
        long lastHeartbeatMs = Environment.TickCount64;
        long lastPingMs = Environment.TickCount64;

        try
        {
            while (!ct.IsCancellationRequested)
            {
                await Task.Delay(250, ct).ConfigureAwait(false);

                // Check USB RNDIS adapter disappearance
                if (!UsbTetherDiscovery.IsAdapterStillUp(_boundAdapterId))
                {
                    await HandleUnexpectedDisconnectAsync("USB network adapter disappeared (cable unplugged or tethering off)").ConfigureAwait(false);
                    return;
                }

                // Check session timeout
                long sinceRxMs = (Stopwatch.GetTimestamp() - Interlocked.Read(ref _lastRxTicks)) * 1000L / Stopwatch.Frequency;
                if (sinceRxMs > SessionTimeoutMs)
                {
                    await HandleUnexpectedDisconnectAsync("Connection timed out (no heartbeat from Android)").ConfigureAwait(false);
                    return;
                }

                // Compute packet reception rate every ~1s
                long nowTicks = Stopwatch.GetTimestamp();
                double windowSec = (double)(nowTicks - _rateWindowStartTicks) / Stopwatch.Frequency;
                if (windowSec >= 0.8)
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
                if (nowMs - lastHeartbeatMs >= HeartbeatIntervalMs)
                {
                    lastHeartbeatMs = nowMs;
                    await SendFrameAsync(BondPadCodec.EncodeHeartbeat(NextSeq(), _sessionId), ct).ConfigureAwait(false);
                }

                int pingInterval = _diagnosticsActive ? PingIntervalMs : PingIntervalBackgroundMs;
                if (nowMs - lastPingMs >= pingInterval)
                {
                    lastPingMs = nowMs;
                    uint pingId = Interlocked.Increment(ref _pingCounter);
                    _pendingPings[pingId] = Stopwatch.GetTimestamp();
                    if (_pendingPings.Count > 32)
                    {
                        _pendingPings.Clear();
                    }
                    await SendFrameAsync(BondPadCodec.EncodePing(NextSeq(), _sessionId, pingId), ct).ConfigureAwait(false);
                }

                PublishTelemetry();
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown
        }
        catch (Exception ex) when (ex is IOException or SocketException or ObjectDisposedException)
        {
            await HandleUnexpectedDisconnectAsync($"USB link lost ({ex.Message})").ConfigureAwait(false);
        }
    }

    private async Task HandleUnexpectedDisconnectAsync(string reason)
    {
        if (_connectionState == ClientConnectionState.Disconnected) return;

        var cts = _sessionCts;
        _sessionCts = null;
        if (cts is not null)
        {
            try { await cts.CancelAsync().ConfigureAwait(false); } catch { }
            cts.Dispose();
        }

        CleanupSocketsOnly();
        _connectionState = ClientConnectionState.Disconnected;
        _pairingState = "Disconnected";
        _statusMessage = reason;
        _connectedAtUtc = null;
        _lastRttMs = null;
        _currentRateHz = 0;
        _pendingPings.Clear();

        ClearStaleInputs();
        SessionDisconnected?.Invoke(reason);
        PublishTelemetry();
    }

    private void OnNetworkAddressChanged(object? sender, EventArgs e)
    {
        if (IsConnected && !UsbTetherDiscovery.IsAdapterStillUp(_boundAdapterId))
        {
            _ = HandleUnexpectedDisconnectAsync("USB adapter removed");
        }
    }

    private void CleanupSocketsOnly()
    {
        _sessionId = 0;
        try { _stream?.Dispose(); } catch { }
        try { _tcpClient?.Dispose(); } catch { }
        _stream = null;
        _tcpClient = null;
    }

    private async Task SendFrameAsync(byte[] frame, CancellationToken ct)
    {
        await _writeLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var stream = _stream;
            if (stream is null) return;
            await stream.WriteAsync(frame, ct).ConfigureAwait(false);
            await stream.FlushAsync(ct).ConfigureAwait(false);
        }
        finally
        {
            _writeLock.Release();
        }
    }

    private static async Task WriteRawInternalAsync(NetworkStream stream, byte[] frame, CancellationToken ct)
    {
        await stream.WriteAsync(frame, ct).ConfigureAwait(false);
        await stream.FlushAsync(ct).ConfigureAwait(false);
    }

    private void ClearStaleInputs()
    {
        LatestSnapshot = ControllerSnapshot.Neutral;
        ControllerStateReceived?.Invoke(ControllerSnapshot.Neutral);
    }

    private void SetError(string message)
    {
        _connectionState = ClientConnectionState.Error;
        _pairingState = "Failed";
        _statusMessage = message;
        ClearStaleInputs();
        PublishTelemetry();
    }

    private uint NextSeq() => Interlocked.Increment(ref _txSequence);

    public ConnectionTelemetry GetTelemetrySnapshot()
    {
        var duration = _connectedAtUtc.HasValue
            ? DateTimeOffset.UtcNow - _connectedAtUtc.Value
            : TimeSpan.Zero;

        return new ConnectionTelemetry(
            ConnectionState: _connectionState,
            PairingState: _pairingState,
            AdapterDescription: _adapterDescription,
            PhoneIp: string.IsNullOrEmpty(_phoneIp) ? "—" : _phoneIp,
            Port: _port,
            ConnectionDuration: duration,
            ReceivedPacketCount: Interlocked.Read(ref _receivedPackets),
            PacketRateHz: _currentRateHz,
            SequenceErrors: Interlocked.Read(ref _sequenceErrors),
            InvalidPackets: Interlocked.Read(ref _invalidPackets),
            LatestSequence: _latestControllerSequence,
            RttMilliseconds: _lastRttMs,
            DiagnosticsActive: _diagnosticsActive,
            StatusMessage: _statusMessage);
    }

    private void PublishTelemetry()
    {
        TelemetryUpdated?.Invoke(GetTelemetrySnapshot());
    }

    public async ValueTask DisposeAsync()
    {
        NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
        await DisconnectAsync("Companion closed").ConfigureAwait(false);
        _writeLock.Dispose();
    }
}
