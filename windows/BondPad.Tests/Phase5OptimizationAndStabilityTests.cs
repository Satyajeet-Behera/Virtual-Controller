using BondPad.Networking;
using BondPad.Protocol;
using BondPad.VirtualGamepad;
using Xunit;

namespace BondPad.Tests;

public sealed class Phase5OptimizationAndStabilityTests
{
    private sealed class RecordingBackend : IVirtualGamepadBackend
    {
        public string BackendId => "phase5-recording";
        public string DriverName => "Recording Virtual Xbox 360";
        public bool IsLegacyBackend => true;
        public bool UserConsentGranted { get; private set; } = true;
        public int CreateControllerCalls { get; private set; }
        public int ResetCalls { get; private set; }
        public List<MappedControllerState> SubmittedStates { get; } = [];

        private bool _busConnected;
        private bool _created;

        public void SetUserConsent(bool granted) => UserConsentGranted = granted;
        public BackendOperationResult Initialize() => new(true, "Init");
        public DriverCompatibilityReport CheckAvailability() => new(
            DriverName, BackendId, true, "https://example.invalid", "Win11", "X64", "X64",
            DriverInstallStatus.Installed, true, true, "1.22.0", true, "fake.dll", "Loaded",
            true, UserConsentGranted, true, UserConsentGranted, "OK", "None");
        public BackendOperationResult Connect() { _busConnected = true; return new(true, "Connected"); }
        public BackendOperationResult CreateController()
        {
            if (_created) return new(true, "Reused");
            CreateControllerCalls++;
            _created = true;
            return new(true, "Created");
        }
        public BackendOperationResult UpdateControllerState(MappedControllerState state)
        {
            if (!_created) return new(false, "Not created");
            SubmittedStates.Add(state);
            return new(true, "Updated");
        }
        public BackendOperationResult ResetControllerState()
        {
            ResetCalls++;
            if (_created) SubmittedStates.Add(MappedControllerState.Neutral);
            return new(true, "Neutral");
        }
        public BackendOperationResult DisconnectController()
        {
            _created = false;
            _busConnected = false;
            return new(true, "Disconnected");
        }
        public BackendStatus GetBackendStatus() => new(
            BackendId, DriverName, true, DriverInstallStatus.Installed,
            _created ? VirtualDeviceConnectionState.Connected : VirtualDeviceConnectionState.Disconnected,
            _busConnected, _created, _created ? 0 : null, UserConsentGranted,
            _created ? "Connected" : "Disconnected", null, CheckAvailability());
        public void Dispose() => DisconnectController();
    }

    private sealed class SwitchableTransport : IControllerTransport
    {
        public TransportKind Kind { get; }
        public bool IsConnected { get; set; }
        public event Action<ControllerSnapshot>? ControllerPacketDecoded;
        public event Action<string>? SessionDisconnected;
        public event Action<TransportStatusInfo>? StatusChanged;

        public SwitchableTransport(TransportKind kind, bool connected = true)
        {
            Kind = kind;
            IsConnected = connected;
        }

        public void Emit(ControllerSnapshot snapshot) => ControllerPacketDecoded?.Invoke(snapshot);
        public void Drop(string reason)
        {
            IsConnected = false;
            SessionDisconnected?.Invoke(reason);
            StatusChanged?.Invoke(GetTransportStatus());
        }

        public Task<(bool Success, string Message)> ConnectAsync(CancellationToken ct = default)
        {
            IsConnected = true;
            StatusChanged?.Invoke(GetTransportStatus());
            return Task.FromResult((true, "Connected"));
        }

        public Task DisconnectAsync(string reason = "Disconnected")
        {
            IsConnected = false;
            SessionDisconnected?.Invoke(reason);
            StatusChanged?.Invoke(GetTransportStatus());
            return Task.CompletedTask;
        }

        public Task<bool> SendControllerStateAsync(ControllerSnapshot snapshot, CancellationToken ct = default)
            => Task.FromResult(false);

        public TransportStatusInfo GetTransportStatus() => new(
            Kind, Kind.ToString(), IsConnected, false,
            IsConnected ? "Connected" : "Disconnected",
            "Phone", "AA:BB", TimeSpan.Zero, 0, 0, 0, 0, 0, "BPv1 Clean", "OK");

        public void Dispose() { }
        public ValueTask DisposeAsync() => ValueTask.CompletedTask;
    }

    [Fact]
    public void RealTimeInputBuffer_PreservesRapidButtonTransitionsAndCoalescesAnalog()
    {
        var buffer = new RealTimeInputBuffer(transitionCapacity: 16);

        // Enqueue 40 analog-only updates
        for (int i = 1; i <= 40; i++)
        {
            buffer.Enqueue(MappedControllerState.Neutral with { SourceSequence = (uint)i, LeftStickX = (short)(i * 700) });
        }
        Assert.Equal(39, buffer.CoalescedAnalogStates);

        // Rapid A press -> immediate A release -> B press -> B release
        buffer.Enqueue(MappedControllerState.Neutral with { SourceSequence = 41, Buttons = XInputButtons.A });
        buffer.Enqueue(MappedControllerState.Neutral with { SourceSequence = 42, Buttons = XInputButtons.None });
        buffer.Enqueue(MappedControllerState.Neutral with { SourceSequence = 43, Buttons = XInputButtons.B });
        buffer.Enqueue(MappedControllerState.Neutral with { SourceSequence = 44, Buttons = XInputButtons.None });

        Assert.True(buffer.TryDequeue(out var s1, out bool r1) && !r1 && s1.IsPressed(XInputButtons.A));
        Assert.True(buffer.TryDequeue(out var s2, out bool r2) && !r2 && s2.Buttons == XInputButtons.None);
        Assert.True(buffer.TryDequeue(out var s3, out bool r3) && !r3 && s3.IsPressed(XInputButtons.B));
        Assert.True(buffer.TryDequeue(out var s4, out bool r4) && !r4 && s4.Buttons == XInputButtons.None);
        Assert.False(buffer.TryDequeue(out _, out _));

        // Failsafe neutral wipes stale transitions immediately
        buffer.Enqueue(MappedControllerState.Neutral with { SourceSequence = 45, Buttons = XInputButtons.X });
        buffer.EnqueueNeutralFailsafe();
        Assert.True(buffer.TryDequeue(out var resetState, out bool isReset));
        Assert.True(isReset);
        Assert.Equal(MappedControllerState.Neutral, resetState);
        Assert.False(buffer.TryDequeue(out _, out _));
    }

    [Fact]
    public void ControllerStateMapper_IndependentCalibrationDeadZoneSensitivityAndSmoothing()
    {
        var mapper = new ControllerStateMapper();

        // 1. Center calibration cancels resting stick drift cleanly
        var driftedRest = ControllerSnapshot.Neutral with
        {
            LeftStickX = 3277,   // ~+0.10 resting drift
            LeftStickY = -3277,  // ~-0.10 resting drift
            RightStickX = -4915, // ~-0.15 resting drift
            RightStickY = 1638
        };
        mapper.CalibrateCenterFromSnapshot(driftedRest, calibrateLeft: true, calibrateRight: true);
        var centered = mapper.TryMap(driftedRest);
        Assert.True(centered.IsValid);
        Assert.InRange(centered.State.LeftStickX, -100, 100);
        Assert.InRange(centered.State.LeftStickY, -100, 100);
        Assert.InRange(centered.State.RightStickX, -100, 100);
        Assert.InRange(centered.State.RightStickY, -100, 100);

        // 2. Radial dead zone + smooth boundary rescaling + diagonal fidelity
        var (dxInside, dyInside) = ControllerStateMapper.ProcessStick(2000, 2000, deadZone: 0.15, invertX: false, invertY: false);
        Assert.Equal((short)0, dxInside);
        Assert.Equal((short)0, dyInside);

        // Pure 45-degree diagonal at full magnitude preserves equal X/Y and full circular reach
        short diag = (short)Math.Round(0.70710678 * 32767.0);
        var (diagX, diagY) = ControllerStateMapper.ProcessStick(diag, diag, deadZone: 0.10, invertX: false, invertY: false, sensitivity: 1.0);
        Assert.InRange(Math.Abs(diagX - diagY), 0, 5);
        Assert.InRange(diagX, 22800, 23400);

        // 3. Sensitivity curve (>1.0 boosts mid-range response; <1.0 softens mid-range precision)
        var (midLinear, _) = ControllerStateMapper.ProcessStick(16384, 0, deadZone: 0.0, invertX: false, invertY: false, sensitivity: 1.0);
        var (midHighSens, _) = ControllerStateMapper.ProcessStick(16384, 0, deadZone: 0.0, invertX: false, invertY: false, sensitivity: 1.6);
        var (midLowSens, _) = ControllerStateMapper.ProcessStick(16384, 0, deadZone: 0.0, invertX: false, invertY: false, sensitivity: 0.6);
        Assert.True(midHighSens > midLinear, "Higher sensitivity must amplify mid-range movement");
        Assert.True(midLowSens < midLinear, "Lower sensitivity must soften mid-range movement");

        // 4. Optional smoothing defaults OFF and dampens step changes only when explicitly enabled
        Assert.False(ControllerMappingOptions.Default.SmoothingEnabled);
        var smoothMapper = new ControllerStateMapper(ControllerMappingOptions.Default with
        {
            SmoothingEnabled = true,
            SmoothingAlpha = 0.25
        });
        var s0 = smoothMapper.TryMap(ControllerSnapshot.Neutral with { LeftStickX = 0 });
        var s1 = smoothMapper.TryMap(ControllerSnapshot.Neutral with { LeftStickX = 32767 });
        Assert.Equal((short)0, s0.State.LeftStickX);
        Assert.InRange(s1.State.LeftStickX, 7500, 9000); // ~25% step response
        smoothMapper.ResetSmoothing();
        var sReset = smoothMapper.TryMap(ControllerSnapshot.Neutral with { LeftStickX = 32767 });
        Assert.Equal((short)32767, sReset.State.LeftStickX);
    }

    [Fact]
    public void PerformanceMetricsTracker_ComputesAccuratePercentilesJitterAndExports()
    {
        var usb = new PerformanceMetricsTracker(TransportKind.Usb, "USB Tethering");
        var bt = new PerformanceMetricsTracker(TransportKind.Bluetooth, "Bluetooth Classic");

        // Feed 100 known RTT samples: 1.0, 2.0, ..., 100.0 ms
        for (int i = 1; i <= 100; i++)
        {
            usb.RecordRttMs(i);
            usb.RecordParseMicroseconds(10.0 + (i % 5));
            usb.RecordMappingMicroseconds(4.0);
            usb.RecordSubmissionMicroseconds(12.0);
        }
        usb.UpdateRates(120.0, 1200, 0);
        usb.UpdateVirtualSubmissionRate(119.8);

        bt.RecordRttMs(18.0);
        bt.RecordRttMs(24.0);
        bt.RecordRttMs(20.0);
        bt.RecordReconnection();
        bt.UpdateRates(60.0, 600, 1);

        var usbSnap = usb.GetSnapshot();
        var btSnap = bt.GetSnapshot();

        Assert.Equal(100, usbSnap.RttSampleCount);
        Assert.Equal(1.0, usbSnap.MinRttMs);
        Assert.Equal(100.0, usbSnap.MaxRttMs);
        Assert.Equal(50.5, usbSnap.AvgRttMs);
        Assert.InRange(usbSnap.P95RttMs!.Value, 94.9, 95.1);
        Assert.InRange(usbSnap.P99RttMs!.Value, 98.9, 99.1);
        Assert.True(usbSnap.JitterMs.HasValue && usbSnap.JitterMs.Value > 0.0);

        Assert.Equal(1, btSnap.ReconnectionCount);
        Assert.Equal(3, btSnap.RttSampleCount);

        string json = PerformanceMetricsTracker.BuildExportJson(usbSnap, btSnap, "USB Tethering", "Connected");
        Assert.Contains("USB Tethering", json);
        Assert.Contains("Bluetooth Classic", json);
        Assert.Contains("Stopwatch", json);

        string csv = PerformanceMetricsTracker.BuildExportCsv(usbSnap, btSnap);
        Assert.Contains("Transport,RxRateHz,VirtualUpdateRateHz", csv);
        Assert.Contains("USB Tethering", csv);
        Assert.Contains("Bluetooth Classic", csv);
    }

    [Fact]
    public async Task LongDurationStability_12000PacketsAndRepeatedTransportSwitches_SingleControllerZeroStuckInputs()
    {
        var usb = new SwitchableTransport(TransportKind.Usb, connected: true);
        var bt = new SwitchableTransport(TransportKind.Bluetooth, connected: true);
        var usbPerf = new PerformanceMetricsTracker(TransportKind.Usb, "USB");
        var btPerf = new PerformanceMetricsTracker(TransportKind.Bluetooth, "Bluetooth");

        using var hub = new DualTransportHub(usb, bt, initialActive: TransportKind.Usb);
        var backend = new RecordingBackend();
        using var engine = new VirtualControllerEngine(
            backend,
            new ControllerStateMapper(),
            usbClient: null,
            transportHub: hub,
            usbPerfTracker: usbPerf,
            btPerfTracker: btPerf);

        Assert.True(engine.CreateVirtualController().Success);
        Assert.Equal(1, backend.CreateControllerCalls);

        uint usbSeq = 1;
        uint btSeq = 1;

        for (int cycle = 0; cycle < 10; cycle++)
        {
            // 600 packets on USB (including rapid button taps)
            await hub.SwitchActiveTransportAsync(TransportKind.Usb);
            for (int i = 0; i < 600; i++)
            {
                var btns = (i % 50 == 0) ? XboxButtons.A : XboxButtons.None;
                usb.Emit(ControllerSnapshot.Neutral with
                {
                    Sequence = usbSeq++,
                    SessionId = 1001,
                    Buttons = btns,
                    LeftStickX = (short)((i * 53) % 32767),
                    RightTrigger = (byte)(i % 256)
                });
            }
            engine.FlushPendingNow();

            // Switch to Bluetooth -> must neutralize and reuse the exact same virtual controller
            await hub.SwitchActiveTransportAsync(TransportKind.Bluetooth);
            engine.FlushPendingNow();
            Assert.Equal(MappedControllerState.Neutral, engine.GetTelemetrySnapshot().LatestSubmittedState);
            Assert.Equal(1, backend.CreateControllerCalls);

            // 600 packets on Bluetooth
            for (int i = 0; i < 600; i++)
            {
                var btns = (i % 50 == 0) ? XboxButtons.B : XboxButtons.None;
                bt.Emit(ControllerSnapshot.Neutral with
                {
                    Sequence = btSeq++,
                    SessionId = 2002,
                    Buttons = btns,
                    RightStickY = (short)((i * 47) % 32767),
                    LeftTrigger = (byte)(i % 256)
                });
            }
            engine.FlushPendingNow();
        }

        // Simulate abrupt disconnect while holding buttons -> must return to neutral with zero stuck controls
        bt.Emit(ControllerSnapshot.Neutral with
        {
            Sequence = btSeq++,
            SessionId = 2002,
            Buttons = XboxButtons.A | XboxButtons.RB,
            RightTrigger = 255
        });
        engine.FlushPendingNow();
        bt.Drop("Simulated radio drop");
        engine.FlushPendingNow();

        var finalSnap = engine.GetTelemetrySnapshot();
        Assert.Equal(MappedControllerState.Neutral, finalSnap.LatestSubmittedState);
        Assert.Equal(1, backend.CreateControllerCalls);
        Assert.True(usbPerf.GetSnapshot().AvgMappingTimeUs >= 0.0);
        Assert.True(btPerf.GetSnapshot().AvgMappingTimeUs >= 0.0);
    }
}
