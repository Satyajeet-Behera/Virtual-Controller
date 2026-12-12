using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using BondPad.Protocol;

namespace BondPad.Networking;

public sealed record UsbAdapterCandidate(
    string AdapterId,
    string AdapterName,
    string AdapterDescription,
    string LocalIpv4,
    string GatewayIpv4,
    int ConfidenceScore,
    string Reason);

public sealed record DiscoveryResult(
    bool Found,
    UsbAdapterCandidate? Adapter,
    string PhoneIp,
    int Port,
    bool ServerBusy,
    string Message);

/// <summary>
/// Discovers Android USB tethering (RNDIS / NCM) network adapters on Windows using
/// System.Net.NetworkInformation, inspects their IPv4 gateway addresses, and verifies
/// the BOND PAD server via a genuine HELLO/HELLO_ACK application handshake.
/// </summary>
public static class UsbTetherDiscovery
{
    private static readonly string[] PositiveUsbTokens =
    {
        "rndis", "remote ndis", "usb ethernet", "android", "usb network", "ncm", "tether"
    };

    private static readonly string[] ExcludedVirtualTokens =
    {
        "hyper-v", "vethernet", "vmware", "virtualbox", "wsl", "docker",
        "tailscale", "wireguard", "openvpn", "tap-windows", "nordlynx",
        "bluetooth", "loopback", "teredo", "isatap"
    };

    public static IReadOnlyList<UsbAdapterCandidate> EnumerateUsbAdapters()
    {
        var results = new List<UsbAdapterCandidate>();
        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (nic.OperationalStatus != OperationalStatus.Up) continue;
            if (nic.NetworkInterfaceType is NetworkInterfaceType.Loopback
                or NetworkInterfaceType.Tunnel
                or NetworkInterfaceType.Wireless80211)
            {
                continue;
            }

            var ipProps = nic.GetIPProperties();
            var localV4 = ipProps.UnicastAddresses
                .Select(a => a.Address)
                .FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a));
            var gatewayV4 = ipProps.GatewayAddresses
                .Select(g => g.Address)
                .FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork && !a.Equals(IPAddress.Any));

            if (localV4 is null || gatewayV4 is null) continue;

            var candidate = EvaluateAdapter(
                nic.Id,
                nic.Name,
                nic.Description,
                nic.NetworkInterfaceType,
                localV4.ToString(),
                gatewayV4.ToString());

            if (candidate is not null)
            {
                results.Add(candidate);
            }
        }

        return results
            .OrderByDescending(c => c.ConfidenceScore)
            .ThenBy(c => c.AdapterName, StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    /// <summary>
    /// Pure heuristic evaluator for unit testing across real-world Windows RNDIS & Ethernet descriptions.
    /// Does NOT treat every ordinary Ethernet adapter as a USB tethering adapter.
    /// </summary>
    public static UsbAdapterCandidate? EvaluateAdapter(
        string id,
        string name,
        string description,
        NetworkInterfaceType interfaceType,
        string localIpv4,
        string gatewayIpv4)
    {
        if (interfaceType is NetworkInterfaceType.Loopback
            or NetworkInterfaceType.Tunnel
            or NetworkInterfaceType.Wireless80211)
        {
            return null;
        }

        string combined = $"{name} {description}".ToLowerInvariant();
        if (ExcludedVirtualTokens.Any(combined.Contains))
        {
            return null;
        }

        if (!IsPrivateIpv4(localIpv4) || !IsPrivateIpv4(gatewayIpv4))
        {
            return null;
        }

        int score = 0;
        var reasons = new List<string>();

        if (PositiveUsbTokens.Any(combined.Contains))
        {
            score += 80;
            reasons.Add("RNDIS/USB tethering adapter metadata");
        }

        // Common Android USB tethering subnets (192.168.42.x, 192.168.44.x, 192.168.137.x)
        if (gatewayIpv4.StartsWith("192.168.42.", StringComparison.Ordinal) ||
            gatewayIpv4.StartsWith("192.168.44.", StringComparison.Ordinal))
        {
            score += 25;
            reasons.Add("Android tether subnet");
        }

        // Reject ordinary non-USB Ethernet cards that have no USB/RNDIS metadata and no tether subnet
        if (score < 25)
        {
            return null;
        }

        return new UsbAdapterCandidate(
            AdapterId: id,
            AdapterName: name,
            AdapterDescription: description,
            LocalIpv4: localIpv4,
            GatewayIpv4: gatewayIpv4,
            ConfidenceScore: score,
            Reason: string.Join(", ", reasons));
    }

    public static async Task<DiscoveryResult> FindPhoneAsync(
        int port = BondPadCodec.DefaultPort,
        CancellationToken ct = default)
    {
        var candidates = EnumerateUsbAdapters();
        if (candidates.Count == 0)
        {
            return new DiscoveryResult(
                Found: false,
                Adapter: null,
                PhoneIp: string.Empty,
                Port: port,
                ServerBusy: false,
                Message: "No USB tethering (RNDIS) adapter detected. Connect USB cable and enable USB tethering on Android, or enter the phone IP manually.");
        }

        foreach (var candidate in candidates)
        {
            var probe = await ProbeEndpointAsync(candidate.GatewayIpv4, port, candidate, ct).ConfigureAwait(false);
            if (probe.Found)
            {
                return probe;
            }
        }

        var top = candidates[0];
        return new DiscoveryResult(
            Found: false,
            Adapter: top,
            PhoneIp: top.GatewayIpv4,
            Port: port,
            ServerBusy: false,
            Message: $"Detected USB adapter '{top.AdapterDescription}' (gateway {top.GatewayIpv4}), but BOND PAD server was not reachable on port {port}. Ensure 'Start USB Session' is active on Android.");
    }

    /// <summary>
    /// Verifies that a target IPv4:port is genuinely a BOND PAD server via HELLO -> HELLO_ACK.
    /// </summary>
    public static async Task<DiscoveryResult> ProbeEndpointAsync(
        string ipAddress,
        int port,
        UsbAdapterCandidate? adapter = null,
        CancellationToken ct = default)
    {
        if (!IPAddress.TryParse(ipAddress, out var parsed) || parsed.AddressFamily != AddressFamily.InterNetwork)
        {
            return new DiscoveryResult(false, adapter, ipAddress, port, false, "Invalid IPv4 address.");
        }

        using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeoutCts.CancelAfter(TimeSpan.FromMilliseconds(1800));

        using var client = new TcpClient { NoDelay = true };
        try
        {
            await client.ConnectAsync(parsed, port, timeoutCts.Token).ConfigureAwait(false);
            var stream = client.GetStream();

            var hello = BondPadCodec.EncodeHello(1u);
            await stream.WriteAsync(hello, timeoutCts.Token).ConfigureAwait(false);
            await stream.FlushAsync(timeoutCts.Token).ConfigureAwait(false);

            var reply = await BondPadCodec.ReadFrameAsync(stream, timeoutCts.Token).ConfigureAwait(false);
            if (reply is null || reply.Value.MsgType != MessageType.HelloAck)
            {
                return new DiscoveryResult(false, adapter, ipAddress, port, false, "Endpoint did not answer with BOND PAD HELLO_ACK.");
            }

            var ack = BondPadCodec.DecodeHelloAck(reply.Value);

            // Cleanly close discovery probe
            try
            {
                var bye = BondPadCodec.EncodeDisconnect(2u, 0ul, DisconnectReason.Normal);
                await stream.WriteAsync(bye, timeoutCts.Token).ConfigureAwait(false);
            }
            catch { /* Best-effort probe close */ }

            bool busy = ack.Status == BondPadCodec.HelloStatusBusy;
            string msg = busy
                ? $"BOND PAD found at {ipAddress}:{port}, but another PC session is already active."
                : $"Verified BOND PAD server at {ipAddress}:{port}.";

            return new DiscoveryResult(true, adapter, ipAddress, port, busy, msg);
        }
        catch (Exception ex) when (ex is SocketException or OperationCanceledException or IOException)
        {
            return new DiscoveryResult(false, adapter, ipAddress, port, false, $"Could not reach BOND PAD at {ipAddress}:{port} ({ex.Message}).");
        }
    }

    public static bool IsAdapterStillUp(string? adapterId)
    {
        if (string.IsNullOrEmpty(adapterId)) return true;
        return NetworkInterface.GetAllNetworkInterfaces()
            .Any(n => string.Equals(n.Id, adapterId, StringComparison.OrdinalIgnoreCase)
                   && n.OperationalStatus == OperationalStatus.Up);
    }

    public static bool IsPrivateIpv4(string ip)
    {
        if (!IPAddress.TryParse(ip, out var addr) || addr.AddressFamily != AddressFamily.InterNetwork)
            return false;
        byte[] b = addr.GetAddressBytes();
        return b[0] == 10
            || (b[0] == 172 && b[1] >= 16 && b[1] <= 31)
            || (b[0] == 192 && b[1] == 168);
    }
}
