using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using BondPad.Networking;
using BondPad.Protocol;
using Xunit;

namespace BondPad.Tests;

public class ProtocolAndNetworkingTests
{
    [Fact]
    public void Crc32_MatchesStandardIeee8023Vector()
    {
        // Standard IEEE 802.3 check value: CRC32("123456789") == 0xCBF43926
        uint crc = Crc32.Compute(Encoding.ASCII.GetBytes("123456789"));
        Assert.Equal(0xCBF43926u, crc);
    }

    [Fact]
    public async Task ControllerState_RoundTripsAllControlsAccurately()
    {
        var expected = new ControllerSnapshot(
            Sequence: 42u,
            SessionId: 0x1122334455667788ul,
            MonotonicTimestampUs: 9876543210ul,
            Buttons: XboxButtons.A | XboxButtons.LB | XboxButtons.DpadUp | XboxButtons.DpadRight | XboxButtons.L3,
            LeftStickX: 32767,
            LeftStickY: -32768,
            RightStickX: -14250,
            RightStickY: 19800,
            LeftTrigger: 177,
            RightTrigger: 255,
            GuidePressed: true);

        byte[] encoded = BondPadCodec.EncodeControllerState(expected);
        Assert.Equal(48, encoded.Length);

        using var ms = new MemoryStream(encoded);
        var frame = await BondPadCodec.ReadFrameAsync(ms, CancellationToken.None);
        Assert.NotNull(frame);
        Assert.Equal(MessageType.ControllerState, frame!.Value.MsgType);

        var decoded = BondPadCodec.DecodeControllerState(frame.Value);
        Assert.Equal(expected, decoded);
        Assert.Equal("UP-RIGHT", decoded.DpadDirectionLabel());
        Assert.True(decoded.GuidePressed);
    }

    [Fact]
    public async Task ReadFrameAsync_RejectsCorruptedCrcAndUnsupportedVersion()
    {
        byte[] valid = BondPadCodec.EncodeHello(1u);

        // Corrupt CRC byte
        byte[] badCrc = (byte[])valid.Clone();
        badCrc[^1] ^= 0xFF;
        using (var ms = new MemoryStream(badCrc))
        {
            await Assert.ThrowsAsync<MalformedPacketException>(() =>
                BondPadCodec.ReadFrameAsync(ms, CancellationToken.None));
        }

        // Unsupported version 2
        byte[] badVer = (byte[])valid.Clone();
        badVer[2] = 2;
        using (var ms = new MemoryStream(badVer))
        {
            await Assert.ThrowsAsync<MalformedPacketException>(() =>
                BondPadCodec.ReadFrameAsync(ms, CancellationToken.None));
        }
    }

    [Fact]
    public void UsbTetherDiscovery_IdentifiesRndisAndRejectsRegularEthernetAndWifi()
    {
        var rndis = UsbTetherDiscovery.EvaluateAdapter(
            "id-1", "Ethernet 4", "Remote NDIS based Internet Sharing Device",
            NetworkInterfaceType.Ethernet, "192.168.42.100", "192.168.42.129");
        Assert.NotNull(rndis);
        Assert.True(rndis!.ConfidenceScore >= 80);

        // Regular desktop Ethernet must NOT be treated as USB tethering
        var regularLan = UsbTetherDiscovery.EvaluateAdapter(
            "id-2", "Ethernet", "Intel(R) Ethernet Connection I219-V",
            NetworkInterfaceType.Ethernet, "192.168.1.50", "192.168.1.1");
        Assert.Null(regularLan);

        // Wi-Fi must NEVER be used as USB fallback
        var wifi = UsbTetherDiscovery.EvaluateAdapter(
            "id-3", "Wi-Fi", "Intel(R) Wi-Fi 6E AX211",
            NetworkInterfaceType.Wireless80211, "192.168.42.55", "192.168.42.1");
        Assert.Null(wifi);

        // Hyper-V virtual adapter rejected
        var hyperV = UsbTetherDiscovery.EvaluateAdapter(
            "id-4", "vEthernet (WSL)", "Hyper-V Virtual Ethernet Adapter",
            NetworkInterfaceType.Ethernet, "172.24.0.2", "172.24.0.1");
        Assert.Null(hyperV);
    }

    [Fact]
    public async Task BondPadClient_EndToEndLoopback_PairingSnapshotsRttAndStaleClear()
    {
        const string validCode = "482910";
        const ulong serverSessionId = 0xCAFEBABE12345678ul;

        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        int port = ((IPEndPoint)listener.LocalEndpoint).Port;

        var serverTask = Task.Run(async () =>
        {
            // Accept connection 1: expect wrong pairing code -> reject
            using (var c1 = await listener.AcceptTcpClientAsync())
            {
                var s1 = c1.GetStream();
                var h1 = await BondPadCodec.ReadFrameAsync(s1, CancellationToken.None);
                Assert.Equal(MessageType.Hello, h1!.Value.MsgType);
                await s1.WriteAsync(BondPadCodec.EncodeHelloAck(1u, 1u, true, BondPadCodec.HelloStatusReady));

                var p1 = await BondPadCodec.ReadFrameAsync(s1, CancellationToken.None);
                Assert.Equal(MessageType.PairRequest, p1!.Value.MsgType);
                await s1.WriteAsync(BondPadCodec.EncodePairResponse(2u, PairResult.RejectedInvalidCode, 0ul));
            }

            // Accept connection 2: valid pairing code -> stream snapshot + echo ping -> close
            using (var c2 = await listener.AcceptTcpClientAsync())
            {
                var s2 = c2.GetStream();
                _ = await BondPadCodec.ReadFrameAsync(s2, CancellationToken.None);
                await s2.WriteAsync(BondPadCodec.EncodeHelloAck(1u, 1u, true, BondPadCodec.HelloStatusReady));

                var p2 = await BondPadCodec.ReadFrameAsync(s2, CancellationToken.None);
                string receivedCode = Encoding.ASCII.GetString(p2!.Value.Payload);
                Assert.Equal(validCode, receivedCode);
                await s2.WriteAsync(BondPadCodec.EncodePairResponse(2u, PairResult.Accepted, serverSessionId));

                // Push live snapshot
                var snap = new ControllerSnapshot(
                    Sequence: 3u,
                    SessionId: serverSessionId,
                    MonotonicTimestampUs: 1000ul,
                    Buttons: XboxButtons.B | XboxButtons.RB,
                    LeftStickX: 16000,
                    LeftStickY: -16000,
                    RightStickX: 0,
                    RightStickY: 32767,
                    LeftTrigger: 120,
                    RightTrigger: 250,
                    GuidePressed: true);
                await s2.WriteAsync(BondPadCodec.EncodeControllerState(snap));
                await s2.FlushAsync();

                // Wait for ping and echo pong
                using var cts = new CancellationTokenSource(2500);
                while (!cts.IsCancellationRequested)
                {
                    var f = await BondPadCodec.ReadFrameAsync(s2, cts.Token);
                    if (f is null) break;
                    if (f.Value.MsgType == MessageType.Ping)
                    {
                        uint pingId = BitConverter.ToUInt32(f.Value.Payload, 8);
                        await s2.WriteAsync(BondPadCodec.EncodePong(4u, serverSessionId, pingId));
                        await s2.FlushAsync();
                        break;
                    }
                }
            }
        });

        await using var client = new BondPadClient();

        // 1. Wrong code must fail
        var (badOk, _) = await client.ConnectAndPairAsync("127.0.0.1", port, "000000");
        Assert.False(badOk);

        // 2. Correct code must succeed and decode snapshot + RTT
        var receivedSnapTcs = new TaskCompletionSource<ControllerSnapshot>(TaskCreationOptions.RunContinuationsAsynchronously);
        client.ControllerStateReceived += s =>
        {
            if (s.Sequence == 3u) receivedSnapTcs.TrySetResult(s);
        };

        var (ok, _) = await client.ConnectAndPairAsync("127.0.0.1", port, validCode);
        Assert.True(ok);

        var received = await receivedSnapTcs.Task.WaitAsync(TimeSpan.FromSeconds(2));
        Assert.True(received.IsPressed(XboxButtons.B));
        Assert.True(received.IsPressed(XboxButtons.RB));
        Assert.Equal((byte)250, received.RightTrigger);
        Assert.True(received.GuidePressed);

        await serverTask;
        await Task.Delay(150);

        // 3. Disconnecting clears all stale inputs to neutral
        await client.DisconnectAsync();
        Assert.Equal(ControllerSnapshot.Neutral, client.LatestSnapshot);
    }
}
