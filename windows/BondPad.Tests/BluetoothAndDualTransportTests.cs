using System.IO.Pipes;
using BondPad.Networking;
using BondPad.Protocol;
using BondPad.VirtualGamepad;
using Xunit;

namespace BondPad.Tests;

public sealed class BluetoothAndDualTransportTests
{
    private sealed class FakeTransport : IControllerTransport
    {
        public TransportKind Kind { get; }
        public bool IsConnected { get; set; }
        public int DisconnectCalls { get; private set; }

        public event Action<ControllerSnapshot>? ControllerPacketDecoded;
        public event Action<string>? SessionDisconnected;
        public event Action<TransportStatusInfo>? StatusChanged;

        public FakeTransport(TransportKind kind, bool connected = false)
        {
            Kind = kind;
            IsConnected = connected;
        }

        public void EmitPacket(ControllerSnapshot snapshot) => ControllerPacketDecoded?.Invoke(snapshot);

        public void SimulateDrop(string reason)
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
            DisconnectCalls++;
            IsConnected = false;
            SessionDisconnected?.Invoke(reason);
            StatusChanged?.Invoke(GetTransportStatus());
            return Task.CompletedTask;
        }

        public Task<bool> SendControllerStateAsync(ControllerSnapshot snapshot, CancellationToken ct = default)
            => Task.FromResult(false);

        public TransportStatusInfo GetTransportStatus() => new(
            Kind: Kind,
            DisplayName: Kind.ToString(),
            IsConnected: IsConnected,
            IsListeningOrAdvertising: false,
            StateLabel: IsConnected ? "Connected" : "Disconnected",
            PeerName: IsConnected ? "TestPhone" : "—",
            PeerAddress: IsConnected ? "AA:BB:CC:DD:EE:FF" : "—",
            ConnectionDuration: TimeSpan.Zero,
            ReceivedPackets: 0,
            PacketRateHz: 0,
            LatestSequence: 0,
            SequenceErrors: 0,
            InvalidPackets: 0,
            ProtocolValidationStatus: "BPv1 Clean",
            StatusMessage: IsConnected ? "Connected" : "Idle");

        public void Dispose() { }
        public ValueTask DisposeAsync() => ValueTask.CompletedTask;
    }

    private sealed class DeterministicVirtualBackend : IVirtualGamepadBackend
    {
        public string BackendId => "test-deterministic";
        public string DriverName => "Test Virtual Xbox 360";
        public bool IsLegacyBackend => true;
        public bool UserConsentGranted { get; private set; } = true;
        public int CreateControllerCalls { get; private set; }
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

    [Fact]
    public void RfcommFrameStreamParser_HandlesOneByteChunksAndConcatenatedFrames()
    {
        var parser = new RfcommFrameStreamParser();
        byte[] f1 = BondPadCodec.EncodeHello(1, BondPadCodec.CapabilityPhase4Bluetooth);
        byte[] f2 = BondPadCodec.EncodeHeartbeat(2, 0x123456789ABCDEF0UL);
        byte[] combined = new byte[f1.Length + f2.Length];
        Buffer.BlockCopy(f1, 0, combined, 0, f1.Length);
        Buffer.BlockCopy(f2, 0, combined, f1.Length, f2.Length);

        var decoded = new List<DecodedFrame>();
        for (int i = 0; i < combined.Length; i++)
        {
            decoded.AddRange(parser.Feed(combined.AsSpan(i, 1)));
        }

        Assert.Equal(2, decoded.Count);
        Assert.Equal(MessageType.Hello, decoded[0].MsgType);
        Assert.Equal(MessageType.Heartbeat, decoded[1].MsgType);
        Assert.Equal(0x123456789ABCDEF0UL, BondPadCodec.DecodeHeartbeatSessionId(decoded[1]));
    }

    [Fact]
    public void RfcommFrameStreamParser_RejectsBadMagicVersionAndCrc()
    {
        byte[] valid = BondPadCodec.EncodeHeartbeat(1, 42UL);

        byte[] badMagic = (byte[])valid.Clone();
        badMagic[0] = (byte)'X';
        Assert.Throws<MalformedPacketException>(() => new RfcommFrameStreamParser().Feed(badMagic));

        byte[] badVersion = (byte[])valid.Clone();
        badVersion[2] = 0x99;
        Assert.Throws<MalformedPacketException>(() => new RfcommFrameStreamParser().Feed(badVersion));

        byte[] badCrc = (byte[])valid.Clone();
        badCrc[^1] ^= 0xFF;
        Assert.Throws<MalformedPacketException>(() => new RfcommFrameStreamParser().Feed(badCrc));
    }

    [Fact]
    public async Task BluetoothSessionHandler_AuthenticatesValidCode_ForwardsInput_AndRejectsDuplicateSession()
    {
        var codeManager = new BluetoothSessionCodeManager();
        string validCode = codeManager.CurrentCode;
        await using var handler = new BluetoothSessionHandler(codeManager, sessionTimeoutMs: 4000, handshakeTimeoutMs: 4000);

        var received = new List<ControllerSnapshot>();
        var gotInput = new TaskCompletionSource<ControllerSnapshot>(TaskCreationOptions.RunContinuationsAsynchronously);
        handler.ControllerPacketDecoded += s =>
        {
            received.Add(s);
            gotInput.TrySetResult(s);
        };

        using var c2sOut = new AnonymousPipeServerStream(PipeDirection.Out);
        using var c2sIn = new AnonymousPipeClientStream(PipeDirection.In, c2sOut.GetClientHandleAsString());
        using var s2cOut = new AnonymousPipeServerStream(PipeDirection.Out);
        using var s2cIn = new AnonymousPipeClientStream(PipeDirection.In, s2cOut.GetClientHandleAsString());

        var acceptTask = handler.AcceptConnectionAsync(
            readStream: c2sIn,
            writeStream: s2cOut,
            peerName: "Pixel-Test",
            peerAddress: "11:22:33:44:55:66",
            pairingVerificationNote: "Test OS Paired",
            closeUnderlyingTransport: () =>
            {
                try { c2sIn.Dispose(); } catch { }
                try { s2cOut.Dispose(); } catch { }
            });

        // Client side BPv1 Level 2 handshake
        await c2sOut.WriteAsync(BondPadCodec.EncodeHello(1, BondPadCodec.CapabilityPhase4Bluetooth));
        await c2sOut.FlushAsync();

        var clientParser = new RfcommFrameStreamParser();
        var ack = await ReadFrameAsync(s2cIn, clientParser);
        Assert.Equal(MessageType.HelloAck, ack.MsgType);

        var challengeFrame = await ReadFrameAsync(s2cIn, clientParser);
        Assert.Equal(MessageType.AuthChallenge, challengeFrame.MsgType);
        var challenge = BondPadCodec.DecodeAuthChallenge(challengeFrame);

        byte[] proof = BondPadCodec.ComputeAuthProof(validCode, challenge.ChallengeNonce, challenge.SessionId);
        await c2sOut.WriteAsync(BondPadCodec.EncodeAuthResponse(2, challenge.SessionId, proof));
        await c2sOut.FlushAsync();

        var resultFrame = await ReadFrameAsync(s2cIn, clientParser);
        Assert.Equal(MessageType.AuthResult, resultFrame.MsgType);
        var authResult = BondPadCodec.DecodeAuthResult(resultFrame);
        Assert.Equal(PairResult.Accepted, authResult.Result);
        Assert.Equal(challenge.SessionId, authResult.SessionId);

        var (accepted, _) = await acceptTask;
        Assert.True(accepted);
        Assert.True(handler.HasActiveSession);

        // Send a duplicate concurrent connection while active -> MUST be rejected as BUSY
        using var dupC2sOut = new AnonymousPipeServerStream(PipeDirection.Out);
        using var dupC2sIn = new AnonymousPipeClientStream(PipeDirection.In, dupC2sOut.GetClientHandleAsString());
        using var dupS2cOut = new AnonymousPipeServerStream(PipeDirection.Out);
        using var dupS2cIn = new AnonymousPipeClientStream(PipeDirection.In, dupS2cOut.GetClientHandleAsString());

        await dupC2sOut.WriteAsync(BondPadCodec.EncodeHello(1, BondPadCodec.CapabilityPhase4Bluetooth));
        await dupC2sOut.FlushAsync();
        var (dupAccepted, _) = await handler.AcceptConnectionAsync(
            dupC2sIn, dupS2cOut, "SecondPhone", "99:88:77:66:55:44", "Test", () => { });
        Assert.False(dupAccepted);

        var dupAck = await ReadFrameAsync(dupS2cIn, new RfcommFrameStreamParser());
        Assert.Equal(MessageType.HelloAck, dupAck.MsgType);
        Assert.Equal(BondPadCodec.HelloStatusBusy, BondPadCodec.DecodeHelloAck(dupAck).Status);

        // Send authenticated controller state over the first session
        var expected = new ControllerSnapshot(
            Sequence: 10,
            SessionId: challenge.SessionId,
            MonotonicTimestampUs: 123456,
            Buttons: XboxButtons.A | XboxButtons.X | XboxButtons.LB,
            LeftStickX: 25000,
            LeftStickY: -18000,
            RightStickX: -32768,
            RightStickY: 32767,
            LeftTrigger: 128,
            RightTrigger: 255,
            GuidePressed: true);
        await c2sOut.WriteAsync(BondPadCodec.EncodeControllerState(expected));
        await c2sOut.FlushAsync();

        var decoded = await gotInput.Task.WaitAsync(TimeSpan.FromSeconds(2));
        Assert.Equal(expected.Buttons, decoded.Buttons);
        Assert.Equal(expected.LeftStickX, decoded.LeftStickX);
        Assert.Equal(expected.RightStickY, decoded.RightStickY);
        Assert.Equal(expected.LeftTrigger, decoded.LeftTrigger);
        Assert.Equal(expected.RightTrigger, decoded.RightTrigger);
        Assert.True(decoded.GuidePressed);

        await handler.DisconnectActiveSessionAsync("Test complete");
        Assert.False(handler.HasActiveSession);
    }

    [Fact]
    public async Task BluetoothSessionHandler_RejectsWrongCode()
    {
        var codeManager = new BluetoothSessionCodeManager();
        await using var handler = new BluetoothSessionHandler(codeManager, sessionTimeoutMs: 2000, handshakeTimeoutMs: 2000);

        using var c2sOut = new AnonymousPipeServerStream(PipeDirection.Out);
        using var c2sIn = new AnonymousPipeClientStream(PipeDirection.In, c2sOut.GetClientHandleAsString());
        using var s2cOut = new AnonymousPipeServerStream(PipeDirection.Out);
        using var s2cIn = new AnonymousPipeClientStream(PipeDirection.In, s2cOut.GetClientHandleAsString());

        var acceptTask = handler.AcceptConnectionAsync(c2sIn, s2cOut, "Phone", "AA:BB", "Test", () => { });

        await c2sOut.WriteAsync(BondPadCodec.EncodeHello(1, BondPadCodec.CapabilityPhase4Bluetooth));
        await c2sOut.FlushAsync();

        var parser = new RfcommFrameStreamParser();
        _ = await ReadFrameAsync(s2cIn, parser);
        var challenge = BondPadCodec.DecodeAuthChallenge(await ReadFrameAsync(s2cIn, parser));

        string wrongCode = codeManager.CurrentCode == "000000" ? "999999" : "000000";
        byte[] badProof = BondPadCodec.ComputeAuthProof(wrongCode, challenge.ChallengeNonce, challenge.SessionId);
        await c2sOut.WriteAsync(BondPadCodec.EncodeAuthResponse(2, challenge.SessionId, badProof));
        await c2sOut.FlushAsync();

        var res = BondPadCodec.DecodeAuthResult(await ReadFrameAsync(s2cIn, parser));
        Assert.Equal(PairResult.RejectedInvalidCode, res.Result);
        Assert.Equal(0UL, res.SessionId);

        var (accepted, _) = await acceptTask;
        Assert.False(accepted);
        Assert.False(handler.HasActiveSession);
    }

    [Fact]
    public async Task DualTransportHub_SwitchesSafelyWithoutCreatingSecondVirtualController_AndPreventsSimultaneousInput()
    {
        var usb = new FakeTransport(TransportKind.Usb, connected: true);
        var bt = new FakeTransport(TransportKind.Bluetooth, connected: true);
        using var hub = new DualTransportHub(usb, bt, initialActive: TransportKind.Usb);
        var backend = new DeterministicVirtualBackend();
        using var engine = new VirtualControllerEngine(backend, new ControllerStateMapper(), usbClient: null, transportHub: hub);

        Assert.True(engine.CreateVirtualController().Success);
        Assert.Equal(1, backend.CreateControllerCalls);

        // USB is active -> USB packet goes through, Bluetooth packet is strictly ignored
        usb.EmitPacket(ControllerSnapshot.Neutral with { Sequence = 1, SessionId = 10, Buttons = XboxButtons.A, RightTrigger = 200 });
        engine.FlushPendingNow();
        bt.EmitPacket(ControllerSnapshot.Neutral with { Sequence = 1, SessionId = 20, Buttons = XboxButtons.B, LeftTrigger = 255 });
        engine.FlushPendingNow();

        var snap1 = engine.GetTelemetrySnapshot();
        Assert.True(snap1.LatestSubmittedState.IsPressed(XInputButtons.A));
        Assert.False(snap1.LatestSubmittedState.IsPressed(XInputButtons.B));
        Assert.Equal((byte)200, snap1.LatestSubmittedState.RightTrigger);

        // Switch to Bluetooth -> MUST immediately neutralize virtual controller AND never create a second device!
        var (switched, _) = await hub.SwitchActiveTransportAsync(TransportKind.Bluetooth);
        Assert.True(switched);
        engine.FlushPendingNow();

        Assert.Equal(MappedControllerState.Neutral, engine.GetTelemetrySnapshot().LatestSubmittedState);
        Assert.Equal(1, backend.CreateControllerCalls);

        // Now Bluetooth drives the exact same virtual controller, and USB is ignored
        usb.EmitPacket(ControllerSnapshot.Neutral with { Sequence = 2, SessionId = 10, Buttons = XboxButtons.Y });
        bt.EmitPacket(ControllerSnapshot.Neutral with { Sequence = 2, SessionId = 20, Buttons = XboxButtons.X, LeftStickX = 30000 });
        engine.FlushPendingNow();

        var snap2 = engine.GetTelemetrySnapshot();
        Assert.True(snap2.LatestSubmittedState.IsPressed(XInputButtons.X));
        Assert.False(snap2.LatestSubmittedState.IsPressed(XInputButtons.Y));
        Assert.Equal((short)30000, snap2.LatestSubmittedState.LeftStickX);
        Assert.Equal(1, backend.CreateControllerCalls);

        // Bluetooth drops with AutoFailover OFF (default) -> neutralizes controls, does NOT silently switch to USB
        Assert.False(hub.AutoFailoverEnabled);
        bt.SimulateDrop("Bluetooth link dropped");
        engine.FlushPendingNow();

        Assert.Equal(TransportKind.Bluetooth, hub.ActiveTransport);
        Assert.Equal(MappedControllerState.Neutral, engine.GetTelemetrySnapshot().LatestSubmittedState);
        Assert.Equal(1, backend.CreateControllerCalls);
    }

    private static async Task<DecodedFrame> ReadFrameAsync(Stream stream, RfcommFrameStreamParser parser)
    {
        byte[] buf = new byte[1];
        while (true)
        {
            int n = await stream.ReadAsync(buf.AsMemory(0, 1));
            if (n <= 0) throw new EndOfStreamException();
            var frames = parser.Feed(buf.AsSpan(0, n));
            if (frames.Count > 0) return frames[0];
        }
    }
}
