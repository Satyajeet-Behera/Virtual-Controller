using System.Security.Cryptography;

namespace BondPad.Networking;

/// <summary>
/// Manages temporary rotating 6-digit Bluetooth session confirmation codes on Windows
/// using cryptographic randomness (RandomNumberGenerator) with a 2-minute TTL and
/// failed-attempt lockout. Never uses a permanently hardcoded password.
/// </summary>
public sealed class BluetoothSessionCodeManager
{
    public const int DefaultTtlSeconds = 120;
    public const int MaxFailedAttempts = 5;

    private readonly object _lock = new();
    private string _currentCode = string.Empty;
    private DateTimeOffset _expiresAtUtc = DateTimeOffset.MinValue;
    private int _failedAttempts;

    public BluetoothSessionCodeManager()
    {
        RotateCode();
    }

    public string CurrentCode
    {
        get
        {
            lock (_lock)
            {
                return _currentCode;
            }
        }
    }

    public int SecondsRemaining
    {
        get
        {
            lock (_lock)
            {
                var remaining = (int)Math.Ceiling((_expiresAtUtc - DateTimeOffset.UtcNow).TotalSeconds);
                return Math.Max(0, remaining);
            }
        }
    }

    public bool IsExpired => SecondsRemaining <= 0;

    public bool IsLockedOut
    {
        get
        {
            lock (_lock)
            {
                return _failedAttempts >= MaxFailedAttempts;
            }
        }
    }

    public string RotateCode(int ttlSeconds = DefaultTtlSeconds)
    {
        lock (_lock)
        {
            int numeric = RandomNumberGenerator.GetInt32(0, 1_000_000);
            _currentCode = numeric.ToString("D6");
            _expiresAtUtc = DateTimeOffset.UtcNow.AddSeconds(ttlSeconds);
            _failedAttempts = 0;
            return _currentCode;
        }
    }

    /// <summary>
    /// Validates a 32-byte HMAC-SHA256 authentication proof in constant time without ever
    /// exposing or transmitting the temporary session code over Bluetooth.
    /// </summary>
    public (bool Valid, Protocol.PairResult Result) VerifyChallengeProof(
        ReadOnlySpan<byte> challengeNonce,
        ulong sessionId,
        ReadOnlySpan<byte> clientProof)
    {
        lock (_lock)
        {
            if (_failedAttempts >= MaxFailedAttempts)
            {
                return (false, Protocol.PairResult.RejectedTooManyAttempts);
            }

            if (DateTimeOffset.UtcNow > _expiresAtUtc || string.IsNullOrEmpty(_currentCode))
            {
                return (false, Protocol.PairResult.RejectedExpired);
            }

            byte[] expected = Protocol.BondPadCodec.ComputeAuthProof(
                _currentCode,
                challengeNonce,
                sessionId,
                Protocol.BondPadCodec.ProtocolVersion);

            if (!Protocol.BondPadCodec.VerifyAuthProofConstantTime(expected, clientProof))
            {
                _failedAttempts++;
                return _failedAttempts >= MaxFailedAttempts
                    ? (false, Protocol.PairResult.RejectedTooManyAttempts)
                    : (false, Protocol.PairResult.RejectedInvalidCode);
            }

            _failedAttempts = 0;
            return (true, Protocol.PairResult.Accepted);
        }
    }
}
