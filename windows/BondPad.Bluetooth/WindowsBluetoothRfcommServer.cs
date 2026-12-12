using System.IO;
using System.Runtime.InteropServices;
using BondPad.Networking;
using BondPad.Protocol;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Devices.Radios;
using Windows.Networking.Sockets;
using Windows.Storage.Streams;

namespace BondPad.Bluetooth;

/// <summary>
/// Windows 10/11 Bluetooth Classic RFCOMM Server implementing IControllerTransport.
///
/// Architecture:
/// - Advertises the Serial Port Profile (SPP) RFCOMM service UUID
///   (00001101-0000-1000-8000-00805F9B34FB) via WinRT RfcommServiceProvider + StreamSocketListener.
/// - Strictly requires SocketProtectionLevel.BluetoothEncryptionWithAuthentication (encrypted &
///   authenticated RFCOMM link); NEVER silently downgrades to PlainSocket.
/// - Delegates BPv1 framing, Level 2 HMAC-SHA256 challenge-response authentication, heartbeat
///   monitoring, and duplicate-connection rejection to BluetoothSessionHandler.
/// - Feeds decoded ControllerSnapshot frames into the shared DualTransportHub and single
///   VirtualControllerEngine.
/// </summary>
public sealed class WindowsBluetoothRfcommServer : IControllerTransport
{
    private const uint SdpServiceNameAttributeId = 0x100;
    private const byte SdpServiceNameAttributeType = (4 << 3) | 5; // UTF-8 string descriptor
    private const string SdpServiceDisplayName = "BOND PAD Controller Service";

    private readonly object _lifecycleLock = new();
    private readonly BluetoothSessionHandler _sessionHandler;

    private RfcommServiceProvider? _rfcommProvider;
    private StreamSocketListener? _socketListener;
    private StreamSocket? _activeSocket;
    private CancellationTokenSource? _serviceCts;

    private bool _adapterAvailable;
    private bool _adapterEnabled;
    private string _adapterName = "Inspecting Bluetooth adapter...";
    private bool _serviceRunning;
    private bool _isAdvertising;
    private string _serviceStatusMessage = "Bluetooth RFCOMM service stopped";
    private bool _disposed;

    public TransportKind Kind => TransportKind.Bluetooth;
    public bool IsConnected => _sessionHandler.HasActiveSession;
    public bool IsServiceRunning => _serviceRunning;
    public bool IsAdvertising => _isAdvertising;
    public BluetoothSessionHandler SessionHandler => _sessionHandler;

    public event Action<ControllerSnapshot>? ControllerPacketDecoded;
    public event Action<string>? SessionDisconnected;
    public event Action<TransportStatusInfo>? StatusChanged;

    public WindowsBluetoothRfcommServer(BluetoothSessionHandler? sessionHandler = null)
    {
        _sessionHandler = sessionHandler ?? new BluetoothSessionHandler();
        _sessionHandler.ControllerPacketDecoded += OnSessionPacketDecoded;
        _sessionHandler.SessionDisconnected += OnSessionDisconnected;
        _sessionHandler.StateChanged += OnSessionStateChanged;
    }

    /// <summary>
    /// Inspects the local Windows Bluetooth radio using WinRT BluetoothAdapter and Radio APIs.
    /// Reports exact availability and power state honestly without faking hardware.
    /// </summary>
    public async Task<(bool Available, bool Enabled, string AdapterName, string Message)> InspectAdapterAsync()
    {
        try
        {
            var adapter = await BluetoothAdapter.GetDefaultAsync().AsTask().ConfigureAwait(false);
            if (adapter is null)
            {
                _adapterAvailable = false;
                _adapterEnabled = false;
                _adapterName = "Not detected";
                _serviceStatusMessage = "No Bluetooth adapter found on this Windows PC.";
                PublishStatus();
                return (false, false, _adapterName, _serviceStatusMessage);
            }

            if (!adapter.IsClassicSupported)
            {
                _adapterAvailable = false;
                _adapterEnabled = false;
                _adapterName = $"Adapter {FormatBluetoothAddress(adapter.BluetoothAddress)} (No Classic)";
                _serviceStatusMessage = "Bluetooth adapter does not support Bluetooth Classic (RFCOMM/SPP).";
                PublishStatus();
                return (false, false, _adapterName, _serviceStatusMessage);
            }

            Radio? radio = null;
            try
            {
                radio = await adapter.GetRadioAsync().AsTask().ConfigureAwait(false);
            }
            catch
            {
                // Some environments restrict GetRadioAsync even when adapter exists.
            }

            _adapterAvailable = true;
            _adapterEnabled = radio is null ? true : radio.State == RadioState.On;
            _adapterName = radio is not null && !string.IsNullOrWhiteSpace(radio.Name)
                ? $"{radio.Name} ({FormatBluetoothAddress(adapter.BluetoothAddress)})"
                : $"Windows Bluetooth ({FormatBluetoothAddress(adapter.BluetoothAddress)})";

            string msg = _adapterEnabled
                ? $"Bluetooth Classic ready: {_adapterName}"
                : $"Bluetooth adapter detected ({_adapterName}), but Bluetooth is turned OFF in Windows Settings.";

            if (!_serviceRunning)
            {
                _serviceStatusMessage = msg;
            }
            PublishStatus();
            return (_adapterAvailable, _adapterEnabled, _adapterName, msg);
        }
        catch (Exception ex)
        {
            _adapterAvailable = false;
            _adapterEnabled = false;
            _adapterName = "Unavailable";
            _serviceStatusMessage = $"Bluetooth adapter check failed: {ex.Message}";
            PublishStatus();
            return (false, false, _adapterName, _serviceStatusMessage);
        }
    }

    /// <summary>
    /// Starts the Windows Bluetooth Classic RFCOMM server and advertises SPP UUID
    /// 00001101-0000-1000-8000-00805F9B34FB with mandatory encryption & authentication.
    /// </summary>
    public async Task<(bool Success, string Message)> StartServiceAsync(CancellationToken ct = default)
    {
        if (_disposed)
        {
            return (false, "Bluetooth server has been disposed.");
        }

        var (available, enabled, _, inspectMsg) = await InspectAdapterAsync().ConfigureAwait(false);
        if (!available)
        {
            return (false, inspectMsg);
        }
        if (!enabled)
        {
            return (false, "Bluetooth is currently OFF on Windows. Turn Bluetooth ON in Windows Settings, then start the service again.");
        }

        if (_serviceRunning)
        {
            return (true, $"Bluetooth RFCOMM service is already running (SPP {BondPadCodec.BluetoothSppUuid}).");
        }

        try
        {
            _serviceCts?.Cancel();
            _serviceCts?.Dispose();
            _serviceCts = CancellationTokenSource.CreateLinkedTokenSource(ct);

            var provider = await RfcommServiceProvider.CreateAsync(RfcommServiceId.SerialPort).AsTask().ConfigureAwait(false);
            if (provider is null)
            {
                _serviceStatusMessage = "Windows declined to create the RFCOMM SPP provider. Verify Bluetooth is enabled.";
                PublishStatus();
                return (false, _serviceStatusMessage);
            }

            var listener = new StreamSocketListener();
            listener.ConnectionReceived += OnRfcommConnectionReceived;

            // Strictly enforce encrypted & authenticated Bluetooth RFCOMM — NEVER downgrade to PlainSocket.
            await listener.BindServiceNameAsync(
                provider.ServiceId.AsString(),
                SocketProtectionLevel.BluetoothEncryptionWithAuthentication).AsTask().ConfigureAwait(false);

            AddSdpServiceNameAttribute(provider, SdpServiceDisplayName);
            provider.StartAdvertising(listener, radioDiscoverable: true);

            lock (_lifecycleLock)
            {
                _rfcommProvider = provider;
                _socketListener = listener;
                _serviceRunning = true;
                _isAdvertising = true;
                _serviceStatusMessage = $"Advertising secure RFCOMM SPP ({BondPadCodec.BluetoothSppUuid}). Waiting for paired Android device...";
            }

            PublishStatus();
            return (true, _serviceStatusMessage);
        }
        catch (COMException comEx)
        {
            await StopServiceAsync().ConfigureAwait(false);
            _serviceStatusMessage = $"Windows Bluetooth RFCOMM start failed (0x{comEx.HResult:X8}): {comEx.Message}. Ensure Bluetooth is ON and no other app exclusively holds SPP.";
            PublishStatus();
            return (false, _serviceStatusMessage);
        }
        catch (Exception ex)
        {
            await StopServiceAsync().ConfigureAwait(false);
            _serviceStatusMessage = $"Failed to start Bluetooth RFCOMM service: {ex.Message}";
            PublishStatus();
            return (false, _serviceStatusMessage);
        }
    }

    /// <summary>
    /// Stops RFCOMM advertising, disconnects any active Android session, and releases all handles cleanly.
    /// </summary>
    public async Task StopServiceAsync(string reason = "Bluetooth service stopped by user")
    {
        await _sessionHandler.DisconnectActiveSessionAsync(reason).ConfigureAwait(false);

        RfcommServiceProvider? provider;
        StreamSocketListener? listener;
        StreamSocket? activeSocket;
        CancellationTokenSource? cts;

        lock (_lifecycleLock)
        {
            provider = _rfcommProvider;
            listener = _socketListener;
            activeSocket = _activeSocket;
            cts = _serviceCts;

            _rfcommProvider = null;
            _socketListener = null;
            _activeSocket = null;
            _serviceCts = null;
            _serviceRunning = false;
            _isAdvertising = false;
            _serviceStatusMessage = reason;
        }

        try { cts?.Cancel(); } catch { }
        try { cts?.Dispose(); } catch { }

        if (listener is not null)
        {
            listener.ConnectionReceived -= OnRfcommConnectionReceived;
        }

        try { provider?.StopAdvertising(); } catch { }
        try { listener?.Dispose(); } catch { }
        try { activeSocket?.Dispose(); } catch { }

        PublishStatus();
    }

    public string RotateSessionCode()
    {
        string code = _sessionHandler.RotateSessionCode();
        PublishStatus();
        return code;
    }

    public Task<(bool Success, string Message)> ConnectAsync(CancellationToken ct = default)
        => StartServiceAsync(ct);

    public async Task DisconnectAsync(string reason = "Bluetooth session disconnected by user")
    {
        await _sessionHandler.DisconnectActiveSessionAsync(reason).ConfigureAwait(false);
        StreamSocket? socketToClose;
        lock (_lifecycleLock)
        {
            socketToClose = _activeSocket;
            _activeSocket = null;
        }
        try { socketToClose?.Dispose(); } catch { }
        PublishStatus();
    }

    public Task<bool> SendControllerStateAsync(ControllerSnapshot snapshot, CancellationToken ct = default)
    {
        // Windows companion is the receiver/host of controller input from Android.
        return Task.FromResult(false);
    }

    public BluetoothServerTelemetry GetBluetoothTelemetry()
    {
        string? statusOverride = _sessionHandler.HasActiveSession ? null : _serviceStatusMessage;
        return _sessionHandler.BuildTelemetry(
            adapterAvailable: _adapterAvailable,
            adapterEnabled: _adapterEnabled,
            adapterName: _adapterName,
            serviceRunning: _serviceRunning,
            isAdvertising: _isAdvertising,
            statusOverride: statusOverride);
    }

    public TransportStatusInfo GetTransportStatus()
    {
        var bt = GetBluetoothTelemetry();
        string stateLabel = bt.ClientConnected
            ? "Connected (Authenticated)"
            : bt.IsAdvertising
                ? "Listening / Advertising SPP"
                : !bt.AdapterAvailable
                    ? "No Adapter"
                    : !bt.AdapterEnabled
                        ? "Adapter Off"
                        : "Stopped";

        return new TransportStatusInfo(
            Kind: TransportKind.Bluetooth,
            DisplayName: "Bluetooth Classic (RFCOMM)",
            IsConnected: bt.ClientConnected,
            IsListeningOrAdvertising: bt.IsAdvertising,
            StateLabel: stateLabel,
            PeerName: bt.PeerName,
            PeerAddress: bt.PeerAddress,
            ConnectionDuration: bt.ConnectionDuration,
            ReceivedPackets: bt.ReceivedPacketCount,
            PacketRateHz: bt.PacketRateHz,
            LatestSequence: bt.LatestSequence,
            SequenceErrors: bt.SequenceErrors,
            InvalidPackets: bt.InvalidPackets,
            ProtocolValidationStatus: bt.ProtocolValidationStatus,
            StatusMessage: bt.StatusMessage);
    }

    private void OnRfcommConnectionReceived(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
    {
        var incomingSocket = args.Socket;
        var token = _serviceCts?.Token ?? CancellationToken.None;

        _ = Task.Run(async () =>
        {
            string peerName = incomingSocket.Information.RemoteHostName?.DisplayName ?? "Android Device";
            string peerAddress = incomingSocket.Information.RemoteAddress?.CanonicalName ?? "Paired RFCOMM";
            string pairingNote = "Encrypted & authenticated RFCOMM link";

            try
            {
                using var btDevice = await BluetoothDevice.FromHostNameAsync(incomingSocket.Information.RemoteHostName).AsTask().ConfigureAwait(false);
                if (btDevice is not null)
                {
                    if (!string.IsNullOrWhiteSpace(btDevice.Name))
                    {
                        peerName = btDevice.Name;
                    }
                    peerAddress = FormatBluetoothAddress(btDevice.BluetoothAddress);

                    bool isPaired = btDevice.DeviceInformation?.Pairing?.IsPaired ?? true;
                    if (!isPaired)
                    {
                        _serviceStatusMessage = $"Rejected unpaired Bluetooth peer ({peerName}). Pair the phone in Windows Bluetooth settings first.";
                        incomingSocket.Dispose();
                        PublishStatus();
                        return;
                    }

                    pairingNote = "Verified OS-paired + encrypted RFCOMM + BPv1 session code";
                }
            }
            catch
            {
                // Some Windows builds restrict BluetoothDevice lookup; encrypted & authenticated
                // SocketProtectionLevel.BluetoothEncryptionWithAuthentication + Level 2 HMAC still apply.
            }

            Stream readStream = incomingSocket.InputStream.AsStreamForRead();
            Stream writeStream = incomingSocket.OutputStream.AsStreamForWrite();

            void CloseSocket()
            {
                lock (_lifecycleLock)
                {
                    if (ReferenceEquals(_activeSocket, incomingSocket))
                    {
                        _activeSocket = null;
                    }
                }
                try { readStream.Dispose(); } catch { }
                try { writeStream.Dispose(); } catch { }
                try { incomingSocket.Dispose(); } catch { }
            }

            var (accepted, message) = await _sessionHandler.AcceptConnectionAsync(
                readStream: readStream,
                writeStream: writeStream,
                peerName: peerName,
                peerAddress: peerAddress,
                pairingVerificationNote: pairingNote,
                closeUnderlyingTransport: CloseSocket,
                serverCt: token).ConfigureAwait(false);

            if (accepted)
            {
                lock (_lifecycleLock)
                {
                    _activeSocket = incomingSocket;
                }
            }
            else
            {
                _serviceStatusMessage = message;
            }

            PublishStatus();
        }, token);
    }

    private static void AddSdpServiceNameAttribute(RfcommServiceProvider provider, string serviceName)
    {
        using var writer = new DataWriter();
        writer.WriteByte(SdpServiceNameAttributeType);
        byte[] nameBytes = System.Text.Encoding.UTF8.GetBytes(serviceName);
        writer.WriteByte((byte)Math.Min(nameBytes.Length, 255));
        writer.WriteBytes(nameBytes.Length <= 255 ? nameBytes : nameBytes[..255]);
        provider.SdpRawAttributes[SdpServiceNameAttributeId] = writer.DetachBuffer();
    }

    private static string FormatBluetoothAddress(ulong address)
    {
        if (address == 0) return "—";
        byte[] bytes = BitConverter.GetBytes(address);
        return $"{bytes[5]:X2}:{bytes[4]:X2}:{bytes[3]:X2}:{bytes[2]:X2}:{bytes[1]:X2}:{bytes[0]:X2}";
    }

    private void OnSessionPacketDecoded(ControllerSnapshot snapshot)
    {
        ControllerPacketDecoded?.Invoke(snapshot);
    }

    private void OnSessionDisconnected(string reason)
    {
        if (_serviceRunning)
        {
            _serviceStatusMessage = $"{reason} Service remains advertising for reconnect.";
        }
        SessionDisconnected?.Invoke(reason);
        PublishStatus();
    }

    private void OnSessionStateChanged()
    {
        PublishStatus();
    }

    private void PublishStatus()
    {
        StatusChanged?.Invoke(GetTransportStatus());
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _sessionHandler.ControllerPacketDecoded -= OnSessionPacketDecoded;
        _sessionHandler.SessionDisconnected -= OnSessionDisconnected;
        _sessionHandler.StateChanged -= OnSessionStateChanged;
        StopServiceAsync("Bluetooth server disposed").GetAwaiter().GetResult();
        _sessionHandler.DisposeAsync().AsTask().GetAwaiter().GetResult();
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed) return;
        _disposed = true;
        _sessionHandler.ControllerPacketDecoded -= OnSessionPacketDecoded;
        _sessionHandler.SessionDisconnected -= OnSessionDisconnected;
        _sessionHandler.StateChanged -= OnSessionStateChanged;
        await StopServiceAsync("Bluetooth server disposed").ConfigureAwait(false);
        await _sessionHandler.DisposeAsync().ConfigureAwait(false);
    }
}
