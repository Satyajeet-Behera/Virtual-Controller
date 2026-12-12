using BondPad.Protocol;

namespace BondPad.Networking;

/// <summary>
/// Phase 2 USB TCP implementation of IControllerTransport wrapping BondPadClient
/// without modifying or breaking existing Phase 2 networking functionality.
/// </summary>
public sealed class UsbControllerTransport : IControllerTransport
{
    private readonly BondPadClient _client;

    public TransportKind Kind => TransportKind.Usb;
    public bool IsConnected => _client.IsConnected;
    public BondPadClient Client => _client;

    public event Action<ControllerSnapshot>? ControllerPacketDecoded;
    public event Action<string>? SessionDisconnected;
    public event Action<TransportStatusInfo>? StatusChanged;

    public UsbControllerTransport(BondPadClient client)
    {
        _client = client ?? throw new ArgumentNullException(nameof(client));
        _client.ControllerPacketDecoded += OnPacket;
        _client.SessionDisconnected += OnDisconnected;
        _client.TelemetryUpdated += OnTelemetry;
    }

    public Task<(bool Success, string Message)> ConnectAsync(CancellationToken ct = default)
    {
        // USB TCP connection requires IPv4 + 6-digit pairing code provided via BondPadClient.ConnectAndPairAsync.
        return Task.FromResult((
            _client.IsConnected,
            _client.IsConnected
                ? "USB TCP session is already connected."
                : "Use Find Phone and Connect with the Android 6-digit pairing code to start USB TCP."));
    }

    public Task DisconnectAsync(string reason = "Disconnected by user") =>
        _client.DisconnectAsync(reason);

    public Task<bool> SendControllerStateAsync(ControllerSnapshot snapshot, CancellationToken ct = default) =>
        // Windows companion is the receiver of Android controller states; outbound state send is not used.
        Task.FromResult(false);

    public TransportStatusInfo GetTransportStatus()
    {
        var t = _client.GetTelemetrySnapshot();
        string protoStatus = t.InvalidPackets == 0 && t.SequenceErrors == 0
            ? "BPv1 Validated"
            : $"BPv1 Warnings (SeqErr: {t.SequenceErrors}, Invalid: {t.InvalidPackets})";

        return new TransportStatusInfo(
            Kind: TransportKind.Usb,
            DisplayName: "USB Tethering (TCP)",
            IsConnected: _client.IsConnected,
            IsListeningOrAdvertising: false,
            StateLabel: t.ConnectionState.ToString(),
            PeerName: _client.IsConnected ? "Android Phone (USB)" : "—",
            PeerAddress: t.PhoneIp,
            ConnectionDuration: t.ConnectionDuration,
            ReceivedPackets: t.ReceivedPacketCount,
            PacketRateHz: t.PacketRateHz,
            LatestSequence: t.LatestSequence,
            SequenceErrors: t.SequenceErrors,
            InvalidPackets: t.InvalidPackets,
            ProtocolValidationStatus: protoStatus,
            StatusMessage: t.StatusMessage);
    }

    private void OnPacket(ControllerSnapshot snapshot) => ControllerPacketDecoded?.Invoke(snapshot);
    private void OnDisconnected(string reason) => SessionDisconnected?.Invoke(reason);
    private void OnTelemetry(ConnectionTelemetry _) => StatusChanged?.Invoke(GetTransportStatus());

    public void Dispose()
    {
        _client.ControllerPacketDecoded -= OnPacket;
        _client.SessionDisconnected -= OnDisconnected;
        _client.TelemetryUpdated -= OnTelemetry;
    }

    public ValueTask DisposeAsync()
    {
        Dispose();
        return ValueTask.CompletedTask;
    }
}
