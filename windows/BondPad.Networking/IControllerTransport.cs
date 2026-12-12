using BondPad.Protocol;

namespace BondPad.Networking;

public enum TransportKind
{
    None,
    Usb,
    Bluetooth
}

public sealed record TransportStatusInfo(
    TransportKind Kind,
    string DisplayName,
    bool IsConnected,
    bool IsListeningOrAdvertising,
    string StateLabel,
    string PeerName,
    string PeerAddress,
    TimeSpan ConnectionDuration,
    long ReceivedPackets,
    double PacketRateHz,
    uint LatestSequence,
    long SequenceErrors,
    long InvalidPackets,
    string ProtocolValidationStatus,
    string StatusMessage);

/// <summary>
/// Unified Windows controller transport abstraction implemented by both USB TCP (Phase 2)
/// and Bluetooth Classic RFCOMM (Phase 4). Both transports feed the exact same DualTransportHub,
/// ControllerStateMapper, and VirtualControllerEngine.
/// </summary>
public interface IControllerTransport : IAsyncDisposable, IDisposable
{
    TransportKind Kind { get; }
    bool IsConnected { get; }

    event Action<ControllerSnapshot>? ControllerPacketDecoded;
    event Action<string>? SessionDisconnected;
    event Action<TransportStatusInfo>? StatusChanged;

    Task<(bool Success, string Message)> ConnectAsync(CancellationToken ct = default);
    Task DisconnectAsync(string reason = "Disconnected by user");
    Task<bool> SendControllerStateAsync(ControllerSnapshot snapshot, CancellationToken ct = default);
    TransportStatusInfo GetTransportStatus();
}
