using System.Globalization;
using System.Text;
using System.Text.Json;

namespace BondPad.Networking;

public sealed record TransportPerformanceSnapshot(
    TransportKind Transport,
    string TransportName,
    double ReceivedPacketRateHz,
    double VirtualUpdateRateHz,
    long TotalReceivedPackets,
    long SequenceGaps,
    double AvgParseTimeUs,
    double MaxParseTimeUs,
    double AvgMappingTimeUs,
    double MaxMappingTimeUs,
    double AvgSubmissionTimeUs,
    double MaxSubmissionTimeUs,
    int RttSampleCount,
    double? LatestRttMs,
    double? MinRttMs,
    double? AvgRttMs,
    double? P95RttMs,
    double? P99RttMs,
    double? MaxRttMs,
    double? JitterMs,
    long ReconnectionCount,
    DateTimeOffset CapturedAtUtc);

/// <summary>
/// Lightweight, fixed-memory rolling performance & latency tracker instantiated separately
/// for USB and Bluetooth transports.
///
/// Methodology guarantee:
/// - RTT is measured strictly on Windows using Stopwatch ticks around PING -> PONG round-trips.
/// - Never subtracts unsynchronized Android and Windows clocks.
/// - Zero per-sample heap allocations on hot paths; percentiles are computed only on snapshot reads.
/// </summary>
public sealed class PerformanceMetricsTracker
{
    private const int RingCapacity = 512;

    private readonly object _lock = new();
    private readonly TransportKind _transport;
    private readonly string _transportName;

    private readonly double[] _rttSamples = new double[RingCapacity];
    private int _rttWriteIdx;
    private int _rttCount;
    private double? _latestRttMs;
    private double? _prevRttMs;
    private double _rfcJitterMs;
    private bool _hasJitter;

    private readonly double[] _parseUs = new double[RingCapacity];
    private int _parseWriteIdx;
    private int _parseCount;
    private double _maxParseUs;

    private readonly double[] _mappingUs = new double[RingCapacity];
    private int _mappingWriteIdx;
    private int _mappingCount;
    private double _maxMappingUs;

    private readonly double[] _submitUs = new double[RingCapacity];
    private int _submitWriteIdx;
    private int _submitCount;
    private double _maxSubmitUs;

    private double _rxPacketRateHz;
    private double _virtualUpdateRateHz;
    private long _totalReceivedPackets;
    private long _sequenceGaps;
    private long _reconnectionCount;

    public PerformanceMetricsTracker(TransportKind transport, string transportName)
    {
        _transport = transport;
        _transportName = transportName;
    }

    public void RecordRttMs(double rttMs)
    {
        if (!double.IsFinite(rttMs) || rttMs < 0.0) return;
        lock (_lock)
        {
            _rttSamples[_rttWriteIdx] = rttMs;
            _rttWriteIdx = (_rttWriteIdx + 1) % RingCapacity;
            if (_rttCount < RingCapacity) _rttCount++;

            if (_prevRttMs.HasValue)
            {
                double delta = Math.Abs(rttMs - _prevRttMs.Value);
                _rfcJitterMs = _hasJitter ? (_rfcJitterMs + (delta - _rfcJitterMs) / 16.0) : delta;
                _hasJitter = true;
            }
            _prevRttMs = rttMs;
            _latestRttMs = rttMs;
        }
    }

    public void RecordParseMicroseconds(double us)
    {
        if (!double.IsFinite(us) || us < 0.0) return;
        lock (_lock)
        {
            _parseUs[_parseWriteIdx] = us;
            _parseWriteIdx = (_parseWriteIdx + 1) % RingCapacity;
            if (_parseCount < RingCapacity) _parseCount++;
            if (us > _maxParseUs) _maxParseUs = us;
        }
    }

    public void RecordMappingMicroseconds(double us)
    {
        if (!double.IsFinite(us) || us < 0.0) return;
        lock (_lock)
        {
            _mappingUs[_mappingWriteIdx] = us;
            _mappingWriteIdx = (_mappingWriteIdx + 1) % RingCapacity;
            if (_mappingCount < RingCapacity) _mappingCount++;
            if (us > _maxMappingUs) _maxMappingUs = us;
        }
    }

    public void RecordSubmissionMicroseconds(double us)
    {
        if (!double.IsFinite(us) || us < 0.0) return;
        lock (_lock)
        {
            _submitUs[_submitWriteIdx] = us;
            _submitWriteIdx = (_submitWriteIdx + 1) % RingCapacity;
            if (_submitCount < RingCapacity) _submitCount++;
            if (us > _maxSubmitUs) _maxSubmitUs = us;
        }
    }

    public void UpdateRates(double rxRateHz, long totalReceivedPackets, long sequenceGaps)
    {
        lock (_lock)
        {
            _rxPacketRateHz = Math.Max(0.0, rxRateHz);
            _totalReceivedPackets = totalReceivedPackets;
            _sequenceGaps = sequenceGaps;
        }
    }

    public void UpdateVirtualSubmissionRate(double virtualRateHz)
    {
        lock (_lock)
        {
            _virtualUpdateRateHz = Math.Max(0.0, virtualRateHz);
        }
    }

    public void RecordReconnection()
    {
        lock (_lock)
        {
            _reconnectionCount++;
        }
    }

    public void Reset()
    {
        lock (_lock)
        {
            _rttWriteIdx = 0;
            _rttCount = 0;
            _latestRttMs = null;
            _prevRttMs = null;
            _rfcJitterMs = 0.0;
            _hasJitter = false;

            _parseWriteIdx = 0;
            _parseCount = 0;
            _maxParseUs = 0.0;

            _mappingWriteIdx = 0;
            _mappingCount = 0;
            _maxMappingUs = 0.0;

            _submitWriteIdx = 0;
            _submitCount = 0;
            _maxSubmitUs = 0.0;

            _rxPacketRateHz = 0.0;
            _virtualUpdateRateHz = 0.0;
            _totalReceivedPackets = 0;
            _sequenceGaps = 0;
            _reconnectionCount = 0;
        }
    }

    public TransportPerformanceSnapshot GetSnapshot()
    {
        lock (_lock)
        {
            double? minRtt = null, avgRtt = null, p95Rtt = null, p99Rtt = null, maxRtt = null;
            if (_rttCount > 0)
            {
                double[] sorted = new double[_rttCount];
                Array.Copy(_rttSamples, 0, sorted, 0, _rttCount);
                Array.Sort(sorted);

                double sum = 0;
                for (int i = 0; i < sorted.Length; i++) sum += sorted[i];

                minRtt = sorted[0];
                maxRtt = sorted[^1];
                avgRtt = sum / sorted.Length;
                p95Rtt = PercentileSorted(sorted, 0.95);
                p99Rtt = PercentileSorted(sorted, 0.99);
            }

            return new TransportPerformanceSnapshot(
                Transport: _transport,
                TransportName: _transportName,
                ReceivedPacketRateHz: _rxPacketRateHz,
                VirtualUpdateRateHz: _virtualUpdateRateHz,
                TotalReceivedPackets: _totalReceivedPackets,
                SequenceGaps: _sequenceGaps,
                AvgParseTimeUs: AverageRing(_parseUs, _parseCount),
                MaxParseTimeUs: _maxParseUs,
                AvgMappingTimeUs: AverageRing(_mappingUs, _mappingCount),
                MaxMappingTimeUs: _maxMappingUs,
                AvgSubmissionTimeUs: AverageRing(_submitUs, _submitCount),
                MaxSubmissionTimeUs: _maxSubmitUs,
                RttSampleCount: _rttCount,
                LatestRttMs: _latestRttMs,
                MinRttMs: minRtt,
                AvgRttMs: avgRtt,
                P95RttMs: p95Rtt,
                P99RttMs: p99Rtt,
                MaxRttMs: maxRtt,
                JitterMs: _hasJitter ? _rfcJitterMs : null,
                ReconnectionCount: _reconnectionCount,
                CapturedAtUtc: DateTimeOffset.UtcNow);
        }
    }

    public static string BuildExportJson(
        TransportPerformanceSnapshot usb,
        TransportPerformanceSnapshot bluetooth,
        string activeTransport,
        string virtualControllerStatus)
    {
        var payload = new
        {
            Application = "BOND PAD Windows Companion v1.0",
            ExportedAtUtc = DateTimeOffset.UtcNow,
            MethodologyNote = "Round-trip latency (RTT) is measured strictly on the Windows Stopwatch clock via BPv1 PING/PONG frames. RTT measures bidirectional network transport round-trip and is distinct from one-way touchscreen-to-game input latency. Unsynchronized Android and Windows clocks are never subtracted.",
            ActiveTransport = activeTransport,
            VirtualControllerStatus = virtualControllerStatus,
            UsbMetrics = usb,
            BluetoothMetrics = bluetooth
        };
        return JsonSerializer.Serialize(payload, new JsonSerializerOptions { WriteIndented = true });
    }

    public static string BuildExportCsv(
        TransportPerformanceSnapshot usb,
        TransportPerformanceSnapshot bluetooth)
    {
        var sb = new StringBuilder();
        sb.AppendLine("# BOND PAD v1.0 Performance Export (RTT measured on Windows Stopwatch clock via PING/PONG; distinct from one-way input latency)");
        sb.AppendLine("Transport,RxRateHz,VirtualUpdateRateHz,TotalPackets,SequenceGaps,AvgParseUs,MaxParseUs,AvgMapUs,MaxMapUs,AvgSubmitUs,MaxSubmitUs,RttSamples,LatestRttMs,MinRttMs,AvgRttMs,P95RttMs,P99RttMs,MaxRttMs,JitterMs,Reconnects");
        AppendCsvRow(sb, usb);
        AppendCsvRow(sb, bluetooth);
        return sb.ToString();
    }

    private static void AppendCsvRow(StringBuilder sb, TransportPerformanceSnapshot s)
    {
        string F(double? v) => v.HasValue ? v.Value.ToString("0.000", CultureInfo.InvariantCulture) : "";
        sb.AppendLine(string.Join(",",
            s.TransportName,
            s.ReceivedPacketRateHz.ToString("0.0", CultureInfo.InvariantCulture),
            s.VirtualUpdateRateHz.ToString("0.0", CultureInfo.InvariantCulture),
            s.TotalReceivedPackets.ToString(CultureInfo.InvariantCulture),
            s.SequenceGaps.ToString(CultureInfo.InvariantCulture),
            s.AvgParseTimeUs.ToString("0.0", CultureInfo.InvariantCulture),
            s.MaxParseTimeUs.ToString("0.0", CultureInfo.InvariantCulture),
            s.AvgMappingTimeUs.ToString("0.0", CultureInfo.InvariantCulture),
            s.MaxMappingTimeUs.ToString("0.0", CultureInfo.InvariantCulture),
            s.AvgSubmissionTimeUs.ToString("0.0", CultureInfo.InvariantCulture),
            s.MaxSubmissionTimeUs.ToString("0.0", CultureInfo.InvariantCulture),
            s.RttSampleCount.ToString(CultureInfo.InvariantCulture),
            F(s.LatestRttMs),
            F(s.MinRttMs),
            F(s.AvgRttMs),
            F(s.P95RttMs),
            F(s.P99RttMs),
            F(s.MaxRttMs),
            F(s.JitterMs),
            s.ReconnectionCount.ToString(CultureInfo.InvariantCulture)));
    }

    private static double AverageRing(double[] ring, int count)
    {
        if (count == 0) return 0.0;
        double sum = 0.0;
        for (int i = 0; i < count; i++) sum += ring[i];
        return sum / count;
    }

    private static double PercentileSorted(double[] sorted, double percentile)
    {
        if (sorted.Length == 0) return 0.0;
        if (sorted.Length == 1) return sorted[0];
        double rank = percentile * (sorted.Length - 1);
        int lo = (int)Math.Floor(rank);
        int hi = Math.Min(lo + 1, sorted.Length - 1);
        double frac = rank - lo;
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac;
    }
}
