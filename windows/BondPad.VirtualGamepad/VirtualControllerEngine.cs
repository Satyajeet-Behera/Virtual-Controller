using System.Diagnostics;
using BondPad.Networking;
using BondPad.Protocol;

namespace BondPad.VirtualGamepad;

/// <summary>
/// Live Virtual Controller Engine bridging USB & Bluetooth packets (via DualTransportHub or BondPadClient)
/// into ControllerStateMapper and an interchangeable IVirtualGamepadBackend.
///
/// Phase 5 Engineering guarantees:
/// - Never creates duplicate virtual controllers (reuses active virtual device across USB/Bluetooth switches & reconnects).
/// - Runs backend submission on a dedicated AboveNormal-priority thread off the UI thread.
/// - Hybrid RealTimeInputBuffer preserves every rapid digital button press/release transition while
///   coalescing analog movement with zero stale queue buildup.
/// - Records exact mapping time (us) and virtual gamepad submission time (us) per active transport.
/// - Critical disconnect/timeout failsafe: immediately resets the virtual controller to neutral on
///   USB/Bluetooth drop, transport switch, timeout, or manual RELEASE ALL CONTROLS.
/// </summary>
public sealed class VirtualControllerEngine : IAsyncDisposable, IDisposable
{
    private readonly object _stateLock = new();
    private readonly object _backendLock = new();
    private readonly AutoResetEvent _submitSignal = new(false);
    private readonly CancellationTokenSource _workerCts = new();
    private readonly Thread _workerThread;

    private readonly BondPadClient? _usbClient;
    private readonly DualTransportHub? _transportHub;
    private readonly PerformanceMetricsTracker? _usbPerfTracker;
    private readonly PerformanceMetricsTracker? _btPerfTracker;
    private readonly RealTimeInputBuffer _inputBuffer = new(transitionCapacity: 16);
    private IVirtualGamepadBackend _backend;
    private readonly ControllerStateMapper _mapper;

    // Sequence & telemetry state
    private bool _usbConnected;
    private uint _lastAcceptedSequence;
    private bool _hasAcceptedSequence;
    private ulong _lastSessionId;
    private long _submittedUpdates;
    private long _rejectedSnapshots;
    private long _droppedStaleSnapshots;
    private long _neutralFailsafeCount;
    private uint _latestReceivedSequence;
    private uint _latestSubmittedSequence;
    private DateTimeOffset? _lastInputReceivedUtc;
    private DateTimeOffset? _lastInputSubmittedUtc;
    private string? _lastValidationError;
    private ControllerSnapshot _latestAndroidSnapshot = ControllerSnapshot.Neutral;
    private MappedControllerState _latestSubmittedState = MappedControllerState.Neutral;

    private long _rateWindowStartTicks = Stopwatch.GetTimestamp();
    private long _rateWindowUpdates;
    private double _currentSubmissionRateHz;

    private bool _disposed;

    public event Action<VirtualControllerTelemetry>? TelemetryChanged;

    public ControllerStateMapper Mapper => _mapper;
    public RealTimeInputBuffer InputBuffer => _inputBuffer;

    public VirtualControllerEngine(
        IVirtualGamepadBackend initialBackend,
        ControllerStateMapper? mapper = null,
        BondPadClient? usbClient = null,
        DualTransportHub? transportHub = null,
        PerformanceMetricsTracker? usbPerfTracker = null,
        PerformanceMetricsTracker? btPerfTracker = null)
    {
        _backend = initialBackend ?? throw new ArgumentNullException(nameof(initialBackend));
        _mapper = mapper ?? new ControllerStateMapper();
        _usbClient = usbClient;
        _transportHub = transportHub;
        _usbPerfTracker = usbPerfTracker ?? usbClient?.PerformanceTracker;
        _btPerfTracker = btPerfTracker;

        if (_transportHub is not null)
        {
            _transportHub.ActiveControllerPacketReceived += OnActiveTransportPacketDecoded;
            _transportHub.ActiveTransportDisconnected += OnActiveTransportDisconnected;
            _transportHub.HubStatusChanged += OnTransportHubStatusChanged;
        }
        else if (_usbClient is not null)
        {
            _usbClient.ControllerPacketDecoded += OnUsbControllerPacketDecoded;
            _usbClient.SessionDisconnected += OnUsbSessionDisconnected;
            _usbClient.TelemetryUpdated += OnUsbTelemetryUpdated;
        }

        _workerThread = new Thread(RunSubmissionLoop)
        {
            Name = "BondPad-VirtualControllerWorker",
            IsBackground = true,
            Priority = ThreadPriority.AboveNormal
        };
        _workerThread.Start();
    }

    public IVirtualGamepadBackend CurrentBackend
    {
        get
        {
            lock (_backendLock)
            {
                return _backend;
            }
        }
    }

    public void SwitchBackend(IVirtualGamepadBackend newBackend)
    {
        ArgumentNullException.ThrowIfNull(newBackend);
        lock (_backendLock)
        {
            if (ReferenceEquals(_backend, newBackend)) return;
            _backend.DisconnectController();
            _backend = newBackend;
        }
        PublishTelemetry();
    }

    public DriverCompatibilityReport RecheckDriverCompatibility()
    {
        DriverCompatibilityReport report;
        lock (_backendLock)
        {
            report = _backend.CheckAvailability();
        }
        PublishTelemetry();
        return report;
    }

    public void SetLegacyUserConsent(bool granted)
    {
        lock (_backendLock)
        {
            _backend.SetUserConsent(granted);
        }
        PublishTelemetry();
    }

    public BackendOperationResult CreateVirtualController()
    {
        BackendOperationResult result;
        lock (_backendLock)
        {
            var status = _backend.GetBackendStatus();
            if (status.ControllerCreated && status.BusConnected)
            {
                result = new BackendOperationResult(true, "Virtual controller is already created and connected (reusing existing device).");
            }
            else
            {
                var init = _backend.Initialize();
                if (!init.Success)
                {
                    result = init;
                }
                else
                {
                    var connect = _backend.Connect();
                    if (!connect.Success)
                    {
                        result = connect;
                    }
                    else
                    {
                        result = _backend.CreateController();
                        if (result.Success)
                        {
                            _backend.ResetControllerState();
                            lock (_stateLock)
                            {
                                _latestSubmittedState = MappedControllerState.Neutral;
                            }
                        }
                    }
                }
            }
        }

        PublishTelemetry();
        return result;
    }

    public BackendOperationResult DisconnectVirtualController()
    {
        _mapper.ResetSmoothing();
        _inputBuffer.Clear();

        BackendOperationResult result;
        lock (_backendLock)
        {
            _backend.ResetControllerState();
            result = _backend.DisconnectController();
        }

        lock (_stateLock)
        {
            _latestSubmittedState = MappedControllerState.Neutral;
            _currentSubmissionRateHz = 0;
            _rateWindowUpdates = 0;
        }

        PublishTelemetry();
        return result;
    }

    public BackendOperationResult ReleaseAllControls(string reason = "Manual RELEASE ALL CONTROLS")
    {
        _mapper.ResetSmoothing();
        _inputBuffer.Clear();

        lock (_stateLock)
        {
            _latestAndroidSnapshot = ControllerSnapshot.Neutral;
            _latestSubmittedState = MappedControllerState.Neutral;
            _lastValidationError = null;
            _neutralFailsafeCount++;
        }

        BackendOperationResult result;
        lock (_backendLock)
        {
            var status = _backend.GetBackendStatus();
            result = status.ControllerCreated
                ? _backend.ResetControllerState()
                : new BackendOperationResult(true, $"{reason}: state cleared to neutral (no active virtual controller).");
        }

        PublishTelemetry();
        return result;
    }

    public void ProcessIncomingSnapshot(ControllerSnapshot snapshot)
    {
        long mapStartTicks = Stopwatch.GetTimestamp();
        var mapping = _mapper.TryMap(snapshot);
        double mapUs = (Stopwatch.GetTimestamp() - mapStartTicks) * 1_000_000.0 / Stopwatch.Frequency;
        GetActivePerfTracker()?.RecordMappingMicroseconds(mapUs);

        lock (_stateLock)
        {
            _latestAndroidSnapshot = snapshot;
            _latestReceivedSequence = snapshot.Sequence;
            _lastInputReceivedUtc = DateTimeOffset.UtcNow;

            if (!mapping.IsValid)
            {
                _rejectedSnapshots++;
                _lastValidationError = mapping.ValidationError;
                return;
            }

            _lastValidationError = null;

            if (snapshot.SessionId != _lastSessionId)
            {
                _lastSessionId = snapshot.SessionId;
                _hasAcceptedSequence = false;
                _lastAcceptedSequence = 0;
            }

            if (_hasAcceptedSequence && snapshot.Sequence != 0 && snapshot.Sequence < _lastAcceptedSequence)
            {
                _droppedStaleSnapshots++;
                return;
            }

            _hasAcceptedSequence = true;
            _lastAcceptedSequence = snapshot.Sequence;
        }

        _inputBuffer.Enqueue(mapping.State);
        _submitSignal.Set();
    }

    public void HandleTransportDisconnected(string reason)
    {
        _mapper.ResetSmoothing();
        _inputBuffer.EnqueueNeutralFailsafe();

        lock (_stateLock)
        {
            _usbConnected = false;
            _hasAcceptedSequence = false;
            _lastAcceptedSequence = 0;
            _latestAndroidSnapshot = ControllerSnapshot.Neutral;
            _neutralFailsafeCount++;
            _currentSubmissionRateHz = 0;
            _rateWindowUpdates = 0;
        }

        lock (_backendLock)
        {
            var status = _backend.GetBackendStatus();
            if (status.ControllerCreated && status.BusConnected)
            {
                _backend.ResetControllerState();
                lock (_stateLock)
                {
                    _latestSubmittedState = MappedControllerState.Neutral;
                    _lastInputSubmittedUtc = DateTimeOffset.UtcNow;
                }
            }
        }

        GetActivePerfTracker()?.UpdateVirtualSubmissionRate(0.0);
        _submitSignal.Set();
        PublishTelemetry();
    }

    /// <summary>
    /// Drains all currently queued transitions / latest state synchronously (for deterministic testing).
    /// </summary>
    public bool FlushPendingNow()
    {
        bool submittedAny = false;
        while (TrySubmitNextPending())
        {
            submittedAny = true;
        }
        return submittedAny;
    }

    public VirtualControllerTelemetry GetTelemetrySnapshot()
    {
        BackendStatus backendStatus;
        lock (_backendLock)
        {
            backendStatus = _backend.GetBackendStatus();
        }

        lock (_stateLock)
        {
            bool activeLinked = _transportHub is not null
                ? _transportHub.IsActiveTransportConnected
                : (_usbClient?.IsConnected ?? _usbConnected);
            string transportLabel = _transportHub is not null
                ? (_transportHub.ActiveTransport == TransportKind.Bluetooth ? "Bluetooth Classic" : "USB Tethering")
                : "USB";
            bool transmitting = backendStatus.ControllerCreated && backendStatus.BusConnected && activeLinked;
            string transmissionText = (backendStatus.ControllerCreated, activeLinked) switch
            {
                (true, true) => $"Active via {transportLabel} ({_currentSubmissionRateHz:0.0} Hz to Windows)",
                (true, false) => $"Idle / Neutral Failsafe (Waiting for Android {transportLabel} link)",
                (false, true) => $"Not transmitting ({transportLabel} connected — create virtual controller to start)",
                _ => "Stopped"
            };

            return new VirtualControllerTelemetry(
                Backend: backendStatus,
                InputTransmissionActive: transmitting,
                UsbLinkConnected: activeLinked,
                SubmissionRateHz: transmitting ? _currentSubmissionRateHz : 0.0,
                SubmittedUpdates: _submittedUpdates,
                RejectedSnapshots: _rejectedSnapshots,
                DroppedStaleSnapshots: _droppedStaleSnapshots + _inputBuffer.CoalescedAnalogStates,
                NeutralFailsafeCount: _neutralFailsafeCount,
                LatestReceivedSequence: _latestReceivedSequence,
                LatestSubmittedSequence: _latestSubmittedSequence,
                LastInputReceivedUtc: _lastInputReceivedUtc,
                LastInputSubmittedUtc: _lastInputSubmittedUtc,
                TransmissionStatusText: transmissionText,
                LastValidationError: _lastValidationError,
                LatestAndroidSnapshot: _latestAndroidSnapshot,
                LatestSubmittedState: _latestSubmittedState,
                ActiveTransportName: transportLabel);
        }
    }

    private PerformanceMetricsTracker? GetActivePerfTracker()
    {
        if (_transportHub is not null)
        {
            return _transportHub.ActiveTransport == TransportKind.Bluetooth
                ? _btPerfTracker
                : _usbPerfTracker;
        }
        return _usbPerfTracker;
    }

    private void OnActiveTransportPacketDecoded(ControllerSnapshot snapshot)
    {
        lock (_stateLock)
        {
            _usbConnected = true;
        }
        ProcessIncomingSnapshot(snapshot);
    }

    private void OnActiveTransportDisconnected(string reason)
    {
        HandleTransportDisconnected(reason);
    }

    private void OnTransportHubStatusChanged(DualTransportSnapshot hubSnapshot)
    {
        lock (_stateLock)
        {
            _usbConnected = hubSnapshot.ActiveTransportConnected;
        }
        PublishTelemetry();
    }

    private void OnUsbControllerPacketDecoded(ControllerSnapshot snapshot)
    {
        lock (_stateLock)
        {
            _usbConnected = true;
        }
        ProcessIncomingSnapshot(snapshot);
    }

    private void OnUsbSessionDisconnected(string reason)
    {
        HandleTransportDisconnected(reason);
    }

    private void OnUsbTelemetryUpdated(ConnectionTelemetry telemetry)
    {
        bool connected = telemetry.ConnectionState == ClientConnectionState.Connected;
        lock (_stateLock)
        {
            _usbConnected = connected;
        }
        PublishTelemetry();
    }

    private void RunSubmissionLoop()
    {
        var token = _workerCts.Token;
        long lastTelemetryPublishTicks = Stopwatch.GetTimestamp();

        while (!token.IsCancellationRequested)
        {
            if (!_inputBuffer.HasPending)
            {
                _submitSignal.WaitOne(100);
            }
            if (token.IsCancellationRequested) break;

            bool didWork = false;
            while (!token.IsCancellationRequested && TrySubmitNextPending())
            {
                didWork = true;
            }

            if (didWork)
            {
                // Throttle UI telemetry notifications to <= 30 Hz so dashboard rendering never delays input.
                long now = Stopwatch.GetTimestamp();
                double msSincePublish = (now - lastTelemetryPublishTicks) * 1000.0 / Stopwatch.Frequency;
                if (msSincePublish >= 33.0)
                {
                    lastTelemetryPublishTicks = now;
                    PublishTelemetry();
                }
            }
            else
            {
                UpdateRateWindowIfIdle();
            }
        }
    }

    private bool TrySubmitNextPending()
    {
        if (!_inputBuffer.TryDequeue(out var toSubmit, out bool isReset))
        {
            return false;
        }

        long submitStartTicks = Stopwatch.GetTimestamp();
        BackendOperationResult opResult;
        lock (_backendLock)
        {
            var status = _backend.GetBackendStatus();
            if (!status.ControllerCreated || !status.BusConnected)
            {
                return false;
            }

            opResult = isReset
                ? _backend.ResetControllerState()
                : _backend.UpdateControllerState(toSubmit);
        }

        if (!opResult.Success)
        {
            return false;
        }

        double submitUs = (Stopwatch.GetTimestamp() - submitStartTicks) * 1_000_000.0 / Stopwatch.Frequency;
        var activeTracker = GetActivePerfTracker();
        activeTracker?.RecordSubmissionMicroseconds(submitUs);

        lock (_stateLock)
        {
            _submittedUpdates++;
            _rateWindowUpdates++;
            _latestSubmittedSequence = toSubmit.SourceSequence;
            _latestSubmittedState = isReset ? MappedControllerState.Neutral : toSubmit;
            _lastInputSubmittedUtc = DateTimeOffset.UtcNow;

            long nowTicks = Stopwatch.GetTimestamp();
            double windowSec = (double)(nowTicks - _rateWindowStartTicks) / Stopwatch.Frequency;
            if (windowSec >= 0.5)
            {
                _currentSubmissionRateHz = _rateWindowUpdates / windowSec;
                _rateWindowUpdates = 0;
                _rateWindowStartTicks = nowTicks;
                activeTracker?.UpdateVirtualSubmissionRate(_currentSubmissionRateHz);
            }
        }

        return true;
    }

    private void UpdateRateWindowIfIdle()
    {
        lock (_stateLock)
        {
            long nowTicks = Stopwatch.GetTimestamp();
            double windowSec = (double)(nowTicks - _rateWindowStartTicks) / Stopwatch.Frequency;
            if (windowSec >= 1.0 && _rateWindowUpdates == 0 && _currentSubmissionRateHz > 0)
            {
                _currentSubmissionRateHz = 0;
                _rateWindowStartTicks = nowTicks;
                GetActivePerfTracker()?.UpdateVirtualSubmissionRate(0.0);
            }
        }
    }

    private void PublishTelemetry()
    {
        TelemetryChanged?.Invoke(GetTelemetrySnapshot());
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;

        if (_transportHub is not null)
        {
            _transportHub.ActiveControllerPacketReceived -= OnActiveTransportPacketDecoded;
            _transportHub.ActiveTransportDisconnected -= OnActiveTransportDisconnected;
            _transportHub.HubStatusChanged -= OnTransportHubStatusChanged;
        }

        if (_usbClient is not null)
        {
            _usbClient.ControllerPacketDecoded -= OnUsbControllerPacketDecoded;
            _usbClient.SessionDisconnected -= OnUsbSessionDisconnected;
            _usbClient.TelemetryUpdated -= OnUsbTelemetryUpdated;
        }

        _workerCts.Cancel();
        _submitSignal.Set();
        try { _workerThread.Join(400); } catch { }

        lock (_backendLock)
        {
            try { _backend.ResetControllerState(); } catch { }
            try { _backend.DisconnectController(); } catch { }
            _backend.Dispose();
        }

        _workerCts.Dispose();
        _submitSignal.Dispose();
    }

    public ValueTask DisposeAsync()
    {
        Dispose();
        return ValueTask.CompletedTask;
    }
}
