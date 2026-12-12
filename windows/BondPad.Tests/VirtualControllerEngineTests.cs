using BondPad.Protocol;
using BondPad.VirtualGamepad;
using Xunit;

namespace BondPad.Tests;

public sealed class VirtualControllerEngineTests
{
    private sealed class FakeVirtualGamepadBackend : IVirtualGamepadBackend
    {
        public string BackendId => "fake-test-backend";
        public string DriverName => "Fake Deterministic Backend";
        public bool IsLegacyBackend => true;
        public bool UserConsentGranted { get; private set; }

        public int CreateControllerCalls { get; private set; }
        public int DisconnectCalls { get; private set; }
        public int ResetCalls { get; private set; }
        public List<MappedControllerState> SubmittedStates { get; } = [];

        private bool _busConnected;
        private bool _controllerCreated;

        public void SetUserConsent(bool granted) => UserConsentGranted = granted;

        public BackendOperationResult Initialize() => new(true, "Initialized");

        public DriverCompatibilityReport CheckAvailability() => new(
            DriverName, BackendId, true, "https://example.invalid", "TestOS", "X64", "X64",
            DriverInstallStatus.Installed, true, true, "1.22.0", true, "fake.dll", "Loaded",
            true, UserConsentGranted, true, UserConsentGranted, "Ready", "None");

        public BackendOperationResult Connect()
        {
            if (!UserConsentGranted)
            {
                return new BackendOperationResult(false, "Consent required", "CONSENT_REQUIRED");
            }
            _busConnected = true;
            return new BackendOperationResult(true, "Bus connected");
        }

        public BackendOperationResult CreateController()
        {
            if (!_busConnected) return new BackendOperationResult(false, "Bus not connected");
            if (_controllerCreated) return new BackendOperationResult(true, "Reused existing controller");
            CreateControllerCalls++;
            _controllerCreated = true;
            return new BackendOperationResult(true, "Created virtual controller");
        }

        public BackendOperationResult UpdateControllerState(MappedControllerState state)
        {
            if (!_controllerCreated) return new BackendOperationResult(false, "Not created");
            SubmittedStates.Add(state);
            return new BackendOperationResult(true, "Updated");
        }

        public BackendOperationResult ResetControllerState()
        {
            ResetCalls++;
            if (_controllerCreated)
            {
                SubmittedStates.Add(MappedControllerState.Neutral);
            }
            return new BackendOperationResult(true, "Reset to neutral");
        }

        public BackendOperationResult DisconnectController()
        {
            DisconnectCalls++;
            _controllerCreated = false;
            _busConnected = false;
            return new BackendOperationResult(true, "Disconnected");
        }

        public BackendStatus GetBackendStatus() => new(
            BackendId, DriverName, true, DriverInstallStatus.Installed,
            _controllerCreated ? VirtualDeviceConnectionState.Connected : VirtualDeviceConnectionState.Disconnected,
            _busConnected, _controllerCreated, _controllerCreated ? 0 : null, UserConsentGranted,
            _controllerCreated ? "Connected" : "Disconnected", null, CheckAvailability());

        public void Dispose()
        {
            DisconnectController();
        }
    }

    [Fact]
    public void CreateVirtualController_BlocksWithoutConsent_AndNeverCreatesDuplicates()
    {
        var fake = new FakeVirtualGamepadBackend();
        using var engine = new VirtualControllerEngine(fake);

        // Consent not granted yet -> must refuse cleanly
        var blocked = engine.CreateVirtualController();
        Assert.False(blocked.Success);
        Assert.Equal("CONSENT_REQUIRED", blocked.ErrorCode);
        Assert.Equal(0, fake.CreateControllerCalls);

        // Grant consent -> creates exactly ONE controller
        engine.SetLegacyUserConsent(true);
        var first = engine.CreateVirtualController();
        Assert.True(first.Success);
        Assert.Equal(1, fake.CreateControllerCalls);

        // Calling CreateVirtualController again must reuse the existing controller (never duplicate)
        var second = engine.CreateVirtualController();
        Assert.True(second.Success);
        Assert.Equal(1, fake.CreateControllerCalls);
    }

    [Fact]
    public void ProcessIncomingSnapshot_RejectsOutdatedSequences_AndDeliversLatestState()
    {
        var fake = new FakeVirtualGamepadBackend();
        fake.SetUserConsent(true);
        using var engine = new VirtualControllerEngine(fake);
        Assert.True(engine.CreateVirtualController().Success);

        var newer = ControllerSnapshot.Neutral with { Sequence = 100, SessionId = 7, Buttons = XboxButtons.A, RightTrigger = 200 };
        var older = ControllerSnapshot.Neutral with { Sequence = 95, SessionId = 7, Buttons = XboxButtons.B, RightTrigger = 10 };

        engine.ProcessIncomingSnapshot(newer);
        engine.FlushPendingNow();
        engine.ProcessIncomingSnapshot(older);
        engine.FlushPendingNow();

        var telemetry = engine.GetTelemetrySnapshot();
        Assert.Equal(100u, telemetry.LatestSubmittedSequence);
        Assert.True(telemetry.LatestSubmittedState.IsPressed(XInputButtons.A));
        Assert.False(telemetry.LatestSubmittedState.IsPressed(XInputButtons.B));
        Assert.Equal((byte)200, telemetry.LatestSubmittedState.RightTrigger);
        Assert.True(telemetry.DroppedStaleSnapshots >= 1);
    }

    [Fact]
    public void HandleTransportDisconnected_ImmediatelySubmitsNeutralFailsafeAndPreventsStuckInputs()
    {
        var fake = new FakeVirtualGamepadBackend();
        fake.SetUserConsent(true);
        using var engine = new VirtualControllerEngine(fake);
        Assert.True(engine.CreateVirtualController().Success);

        // Hold A + full Left Stick + full Right Trigger
        var held = new ControllerSnapshot(
            Sequence: 55,
            SessionId: 99,
            MonotonicTimestampUs: 1000,
            Buttons: XboxButtons.A | XboxButtons.Y,
            LeftStickX: 32767,
            LeftStickY: -32768,
            RightStickX: 15000,
            RightStickY: 15000,
            LeftTrigger: 255,
            RightTrigger: 255,
            GuidePressed: false);

        engine.ProcessIncomingSnapshot(held);
        engine.FlushPendingNow();
        Assert.True(engine.GetTelemetrySnapshot().LatestSubmittedState.IsPressed(XInputButtons.A));

        // Simulate abrupt USB cable unplug / disconnect
        engine.HandleTransportDisconnected("USB cable unplugged");
        engine.FlushPendingNow();

        var after = engine.GetTelemetrySnapshot();
        Assert.Equal(MappedControllerState.Neutral, after.LatestSubmittedState);
        Assert.Equal(MappedControllerState.Neutral, fake.SubmittedStates.Last());
        Assert.True(after.NeutralFailsafeCount >= 1);
        // Virtual device remains available to reuse when USB reconnects (no duplicate device created)
        Assert.True(after.Backend.ControllerCreated);
        Assert.Equal(1, fake.CreateControllerCalls);
    }

    [Fact]
    public void ReleaseAllControls_ImmediatelyNeutralizesActiveInputs()
    {
        var fake = new FakeVirtualGamepadBackend();
        fake.SetUserConsent(true);
        using var engine = new VirtualControllerEngine(fake);
        Assert.True(engine.CreateVirtualController().Success);

        engine.ProcessIncomingSnapshot(ControllerSnapshot.Neutral with { Sequence = 1, SessionId = 1, Buttons = XboxButtons.RB, LeftTrigger = 240 });
        engine.FlushPendingNow();

        var res = engine.ReleaseAllControls();
        Assert.True(res.Success);
        Assert.Equal(MappedControllerState.Neutral, engine.GetTelemetrySnapshot().LatestSubmittedState);
        Assert.Equal(MappedControllerState.Neutral, fake.SubmittedStates.Last());
    }

    [Fact]
    public void VhfFutureBackend_HonestPlaceholder_NeverReportsConnected()
    {
        using var vhf = new VhfFutureBackend();
        var report = vhf.CheckAvailability();
        Assert.False(report.IsCompatible);
        Assert.False(report.CanCreateVirtualController);
        Assert.False(vhf.CreateController().Success);
        Assert.Equal(VirtualDeviceConnectionState.Unavailable, vhf.GetBackendStatus().DeviceState);
    }
}
