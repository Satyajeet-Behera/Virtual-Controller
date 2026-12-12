using BondPad.Protocol;

namespace BondPad.Networking;

public sealed record DualTransportSnapshot(
    TransportKind ActiveTransport,
    bool ActiveTransportConnected,
    bool AutoFailoverEnabled,
    TransportStatusInfo UsbStatus,
    TransportStatusInfo BluetoothStatus,
    string SwitchStatusMessage);

/// <summary>
/// Common Windows input transport router enforcing a SINGLE active controller input source
/// (either USB TCP or Bluetooth Classic RFCOMM) feeding the shared ControllerStateMapper and
/// single VirtualControllerEngine.
///
/// Safe transport switching guarantees:
/// 1. Stops forwarding packets from the outgoing transport.
/// 2. Immediately notifies the VirtualControllerEngine to submit a neutral failsafe state.
/// 3. Resets stale sequence tracking by switching cleanly to the target transport.
/// 4. Never allows USB and Bluetooth to control the virtual Xbox gamepad simultaneously.
/// 5. Never silently switches transports unless AutoFailoverEnabled is explicitly turned on.
/// </summary>
public sealed class DualTransportHub : IDisposable
{
    private readonly object _lock = new();
    private readonly IControllerTransport _usbTransport;
    private readonly IControllerTransport _bluetoothTransport;

    private TransportKind _activeTransport;
    private bool _autoFailoverEnabled;
    private string _switchStatusMessage = "Active input source: USB Tethering (TCP)";
    private bool _disposed;

    public event Action<ControllerSnapshot>? ActiveControllerPacketReceived;
    public event Action<string>? ActiveTransportDisconnected;
    public event Action<DualTransportSnapshot>? HubStatusChanged;

    public TransportKind ActiveTransport
    {
        get { lock (_lock) return _activeTransport; }
    }

    public bool AutoFailoverEnabled
    {
        get { lock (_lock) return _autoFailoverEnabled; }
        set
        {
            lock (_lock) _autoFailoverEnabled = value;
            PublishStatus();
        }
    }

    public bool IsActiveTransportConnected
    {
        get
        {
            lock (_lock)
            {
                return GetTransport(_activeTransport)?.IsConnected ?? false;
            }
        }
    }

    public DualTransportHub(
        IControllerTransport usbTransport,
        IControllerTransport bluetoothTransport,
        TransportKind initialActive = TransportKind.Usb)
    {
        _usbTransport = usbTransport ?? throw new ArgumentNullException(nameof(usbTransport));
        _bluetoothTransport = bluetoothTransport ?? throw new ArgumentNullException(nameof(bluetoothTransport));
        _activeTransport = initialActive == TransportKind.None ? TransportKind.Usb : initialActive;

        _usbTransport.ControllerPacketDecoded += OnUsbPacket;
        _usbTransport.SessionDisconnected += OnUsbDisconnected;
        _usbTransport.StatusChanged += OnChildStatusChanged;

        _bluetoothTransport.ControllerPacketDecoded += OnBluetoothPacket;
        _bluetoothTransport.SessionDisconnected += OnBluetoothDisconnected;
        _bluetoothTransport.StatusChanged += OnChildStatusChanged;
    }

    /// <summary>
    /// Safely switches active controller input source between USB and Bluetooth without creating
    /// a second virtual controller. Immediately neutralizes virtual controller controls on switch.
    /// </summary>
    public async Task<(bool Switched, string Message)> SwitchActiveTransportAsync(
        TransportKind target,
        bool disconnectPrevious = false)
    {
        if (target == TransportKind.None)
        {
            return (false, "Select either USB or Bluetooth as the active transport.");
        }

        IControllerTransport? previousToDisconnect = null;
        string msg;

        lock (_lock)
        {
            if (_activeTransport == target)
            {
                msg = $"Active transport is already {target}.";
                return (true, msg);
            }

            if (disconnectPrevious)
            {
                previousToDisconnect = GetTransport(_activeTransport);
            }

            _activeTransport = target;
            bool targetConnected = GetTransport(target)?.IsConnected ?? false;
            _switchStatusMessage = targetConnected
                ? $"Switched active input source to {target} (authenticated session active)."
                : $"Switched active input source to {target} (waiting for authenticated {target} session).";
            msg = _switchStatusMessage;
        }

        // Step 2: Release all virtual controller controls & reset sequence state cleanly during handoff.
        ActiveTransportDisconnected?.Invoke($"Transport switched to {target} — controls neutralized.");

        if (previousToDisconnect is not null && previousToDisconnect.IsConnected)
        {
            await previousToDisconnect.DisconnectAsync($"Switched active transport to {target}").ConfigureAwait(false);
        }

        PublishStatus();
        return (true, msg);
    }

    public DualTransportSnapshot GetSnapshot()
    {
        lock (_lock)
        {
            var usbStat = _usbTransport.GetTransportStatus();
            var btStat = _bluetoothTransport.GetTransportStatus();
            bool activeConn = _activeTransport == TransportKind.Usb ? usbStat.IsConnected : btStat.IsConnected;
            return new DualTransportSnapshot(
                ActiveTransport: _activeTransport,
                ActiveTransportConnected: activeConn,
                AutoFailoverEnabled: _autoFailoverEnabled,
                UsbStatus: usbStat,
                BluetoothStatus: btStat,
                SwitchStatusMessage: _switchStatusMessage);
        }
    }

    private void OnUsbPacket(ControllerSnapshot snapshot)
    {
        // Strictly ignore packets from inactive transport so USB & Bluetooth NEVER control the gamepad simultaneously.
        if (ActiveTransport != TransportKind.Usb) return;
        ActiveControllerPacketReceived?.Invoke(snapshot);
    }

    private void OnBluetoothPacket(ControllerSnapshot snapshot)
    {
        if (ActiveTransport != TransportKind.Bluetooth) return;
        ActiveControllerPacketReceived?.Invoke(snapshot);
    }

    private void OnUsbDisconnected(string reason)
    {
        HandleTransportDropped(TransportKind.Usb, reason);
    }

    private void OnBluetoothDisconnected(string reason)
    {
        HandleTransportDropped(TransportKind.Bluetooth, reason);
    }

    private void HandleTransportDropped(TransportKind dropped, string reason)
    {
        bool wasActive;
        bool failoverToOther = false;
        TransportKind alternate = dropped == TransportKind.Usb ? TransportKind.Bluetooth : TransportKind.Usb;

        lock (_lock)
        {
            wasActive = _activeTransport == dropped;
            if (wasActive && _autoFailoverEnabled && (GetTransport(alternate)?.IsConnected ?? false))
            {
                _activeTransport = alternate;
                _switchStatusMessage = $"Auto-failover activated: switched to {alternate} after {dropped} dropped.";
                failoverToOther = true;
            }
        }

        if (wasActive)
        {
            // Always neutralize controls immediately on disconnect (even when auto-failover is enabled).
            ActiveTransportDisconnected?.Invoke(failoverToOther ? $"{reason} (Failover to {alternate})" : reason);
        }

        PublishStatus();
    }

    private void OnChildStatusChanged(TransportStatusInfo _)
    {
        PublishStatus();
    }

    private IControllerTransport? GetTransport(TransportKind kind) => kind switch
    {
        TransportKind.Usb => _usbTransport,
        TransportKind.Bluetooth => _bluetoothTransport,
        _ => null
    };

    private void PublishStatus()
    {
        HubStatusChanged?.Invoke(GetSnapshot());
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _usbTransport.ControllerPacketDecoded -= OnUsbPacket;
        _usbTransport.SessionDisconnected -= OnUsbDisconnected;
        _usbTransport.StatusChanged -= OnChildStatusChanged;
        _bluetoothTransport.ControllerPacketDecoded -= OnBluetoothPacket;
        _bluetoothTransport.SessionDisconnected -= OnBluetoothDisconnected;
        _bluetoothTransport.StatusChanged -= OnChildStatusChanged;
    }
}
