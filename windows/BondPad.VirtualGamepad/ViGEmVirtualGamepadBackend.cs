using System.Diagnostics;

namespace BondPad.VirtualGamepad;

/// <summary>
/// Legacy optional virtual Xbox 360 controller backend powered by official ViGEmBus + ViGEmClient.dll.
///
/// Safety & architectural rules:
/// - Requires explicit user consent because ViGEmBus is an archived/discontinued project.
/// - Never silently downloads or installs drivers.
/// - Enforces at most ONE active virtual Xbox 360 target per backend instance.
/// - Immediately releases unmanaged handles and detaches the virtual device on Disconnect/Dispose.
/// - Never reports Connected unless vigem_connect and vigem_target_add both return VIGEM_ERROR_NONE.
/// </summary>
public sealed class ViGEmVirtualGamepadBackend : IVirtualGamepadBackend
{
    private const int MaxUserIndexQueryAttempts = 5;
    private const long UserIndexQueryIntervalMs = 2000;

    private readonly object _sync = new();

    private ViGEmNativeLibrary? _native;
    private IntPtr _clientHandle;
    private IntPtr _x360TargetHandle;
    private bool _busConnected;
    private bool _controllerCreated;
    private int? _assignedUserIndex;
    private int _userIndexQueryAttempts;
    private long _lastUserIndexQueryTicks;
    private bool _userConsentGranted;
    private bool _disposed;
    private string _statusMessage = "Not initialized — check driver details and grant consent to use legacy ViGEmBus.";
    private string? _lastErrorCode;
    private DriverCompatibilityReport _lastReport;

    public string BackendId => DriverCompatibilityInspector.ViGEmBackendId;
    public string DriverName => DriverCompatibilityInspector.ViGEmDisplayName;
    public bool IsLegacyBackend => true;

    public bool UserConsentGranted
    {
        get
        {
            lock (_sync)
            {
                return _userConsentGranted;
            }
        }
    }

    public ViGEmVirtualGamepadBackend()
    {
        _lastReport = DriverCompatibilityInspector.InspectViGEm(userConsentGranted: false);
    }

    public void SetUserConsent(bool granted)
    {
        lock (_sync)
        {
            _userConsentGranted = granted;
            _lastReport = DriverCompatibilityInspector.InspectViGEm(_userConsentGranted);
            if (!granted && (_controllerCreated || _busConnected))
            {
                DisconnectInternal();
                _statusMessage = "Legacy ViGEmBus consent revoked — virtual controller disconnected.";
            }
            else if (granted && !_controllerCreated)
            {
                _statusMessage = _lastReport.CanCreateVirtualController
                    ? "Legacy ViGEmBus consent granted. Ready to create virtual Xbox 360 controller."
                    : _lastReport.CompatibilitySummary;
            }
        }
    }

    public BackendOperationResult Initialize()
    {
        lock (_sync)
        {
            ThrowIfDisposed();
            _lastReport = DriverCompatibilityInspector.InspectViGEm(_userConsentGranted);

            if (!OperatingSystem.IsWindows())
            {
                _lastErrorCode = "UNSUPPORTED_OS";
                _statusMessage = _lastReport.CompatibilitySummary;
                return new BackendOperationResult(false, _statusMessage, _lastErrorCode);
            }

            if (_native is not null)
            {
                return new BackendOperationResult(true, "ViGEmClient native library already loaded.");
            }

            var (lib, _, message) = ViGEmNativeLibrary.TryLoad();
            if (lib is null)
            {
                _lastErrorCode = "VIGEM_CLIENT_DLL_MISSING";
                _statusMessage = message;
                return new BackendOperationResult(false, message, _lastErrorCode);
            }

            _native = lib;
            _lastErrorCode = null;
            _statusMessage = _userConsentGranted
                ? "ViGEmClient.dll loaded. Ready to connect to ViGEmBus."
                : "ViGEmClient.dll loaded. Waiting for explicit user consent to enable legacy ViGEmBus.";
            return new BackendOperationResult(true, _statusMessage);
        }
    }

    public DriverCompatibilityReport CheckAvailability()
    {
        lock (_sync)
        {
            _lastReport = DriverCompatibilityInspector.InspectViGEm(_userConsentGranted);
            return _lastReport;
        }
    }

    public BackendOperationResult Connect()
    {
        lock (_sync)
        {
            ThrowIfDisposed();

            if (!_userConsentGranted)
            {
                _lastErrorCode = "CONSENT_REQUIRED";
                _statusMessage = "Explicit user approval is required before connecting to the legacy discontinued ViGEmBus driver.";
                return new BackendOperationResult(false, _statusMessage, _lastErrorCode);
            }

            if (_native is null)
            {
                var init = Initialize();
                if (!init.Success)
                {
                    return init;
                }
            }

            if (_busConnected && _clientHandle != IntPtr.Zero)
            {
                return new BackendOperationResult(true, "Already connected to ViGEmBus.");
            }

            _clientHandle = _native!.Alloc();
            if (_clientHandle == IntPtr.Zero)
            {
                _lastErrorCode = "VIGEM_ALLOC_FAILED";
                _statusMessage = "Failed to allocate ViGEmClient handle (out of native memory).";
                return new BackendOperationResult(false, _statusMessage, _lastErrorCode);
            }

            var err = _native.Connect(_clientHandle);
            if (!ViGEmNativeLibrary.IsSuccess(err))
            {
                _native.Free(_clientHandle);
                _clientHandle = IntPtr.Zero;
                _busConnected = false;
                _lastErrorCode = err.ToString();
                _statusMessage = ViGEmNativeLibrary.DescribeError(err);
                _lastReport = DriverCompatibilityInspector.InspectViGEm(_userConsentGranted);
                return new BackendOperationResult(false, _statusMessage, _lastErrorCode);
            }

            _busConnected = true;
            _lastErrorCode = null;
            _statusMessage = "Connected to ViGEmBus driver.";
            return new BackendOperationResult(true, _statusMessage);
        }
    }

    public BackendOperationResult CreateController()
    {
        lock (_sync)
        {
            ThrowIfDisposed();

            if (_controllerCreated && _x360TargetHandle != IntPtr.Zero && _busConnected)
            {
                return new BackendOperationResult(true, "Virtual Xbox 360 controller already active (reusing existing device).");
            }

            if (!_busConnected)
            {
                var conn = Connect();
                if (!conn.Success)
                {
                    return conn;
                }
            }

            _x360TargetHandle = _native!.TargetX360Alloc();
            if (_x360TargetHandle == IntPtr.Zero)
            {
                _lastErrorCode = "TARGET_ALLOC_FAILED";
                _statusMessage = "Failed to allocate virtual Xbox 360 target.";
                return new BackendOperationResult(false, _statusMessage, _lastErrorCode);
            }

            var err = _native.TargetAdd(_clientHandle, _x360TargetHandle);
            if (!ViGEmNativeLibrary.IsSuccess(err))
            {
                _native.TargetFree(_x360TargetHandle);
                _x360TargetHandle = IntPtr.Zero;
                _controllerCreated = false;
                _assignedUserIndex = null;
                _lastErrorCode = err.ToString();
                _statusMessage = ViGEmNativeLibrary.DescribeError(err);
                return new BackendOperationResult(false, _statusMessage, _lastErrorCode);
            }

            _controllerCreated = true;
            _lastErrorCode = null;

            // Submit an immediate clean neutral report on creation.
            _native.TargetX360Update(_clientHandle, _x360TargetHandle, XUsbReport.Neutral);

            // Attempt to query assigned XInput slot (0..3) if supported by this ViGEmClient build.
            _userIndexQueryAttempts = 1;
            _lastUserIndexQueryTicks = Stopwatch.GetTimestamp();
            _assignedUserIndex = TryQueryAssignedUserIndex();
            string slotText = _assignedUserIndex.HasValue
                ? $" (XInput slot {_assignedUserIndex.Value + 1})"
                : " (XInput slot assigned by Windows)";

            _statusMessage = $"Virtual Xbox 360 Controller created and connected{slotText}.";
            return new BackendOperationResult(true, _statusMessage);
        }
    }

    public BackendOperationResult UpdateControllerState(MappedControllerState state)
    {
        lock (_sync)
        {
            if (_disposed || !_busConnected || !_controllerCreated || _native is null || _x360TargetHandle == IntPtr.Zero)
            {
                return new BackendOperationResult(false, "Virtual controller is not connected.", "NOT_CONNECTED");
            }

            var report = state.ToXUsbReport();
            var err = _native.TargetX360Update(_clientHandle, _x360TargetHandle, report);
            if (!ViGEmNativeLibrary.IsSuccess(err))
            {
                _lastErrorCode = err.ToString();
                _statusMessage = ViGEmNativeLibrary.DescribeError(err);
                return new BackendOperationResult(false, _statusMessage, _lastErrorCode);
            }

            // Lazily refresh assigned XInput slot at most once every 2s (capped at 5 tries)
            // so the 120 Hz input hot path never spams synchronous native IOCTLs.
            if (!_assignedUserIndex.HasValue && _userIndexQueryAttempts < MaxUserIndexQueryAttempts)
            {
                long nowTicks = Stopwatch.GetTimestamp();
                long elapsedMs = (nowTicks - _lastUserIndexQueryTicks) * 1000L / Stopwatch.Frequency;
                if (elapsedMs >= UserIndexQueryIntervalMs)
                {
                    _lastUserIndexQueryTicks = nowTicks;
                    _userIndexQueryAttempts++;
                    _assignedUserIndex = TryQueryAssignedUserIndex();
                }
            }

            return new BackendOperationResult(true, "Updated");
        }
    }

    public BackendOperationResult ResetControllerState()
    {
        return UpdateControllerState(MappedControllerState.Neutral);
    }

    public BackendOperationResult DisconnectController()
    {
        lock (_sync)
        {
            if (_disposed)
            {
                return new BackendOperationResult(true, "Backend already disposed.");
            }

            DisconnectInternal();
            _statusMessage = "Virtual Xbox 360 controller disconnected cleanly.";
            _lastErrorCode = null;
            return new BackendOperationResult(true, _statusMessage);
        }
    }

    public BackendStatus GetBackendStatus()
    {
        lock (_sync)
        {
            var deviceState = _controllerCreated && _busConnected
                ? VirtualDeviceConnectionState.Connected
                : !_lastReport.IsCompatible
                    ? VirtualDeviceConnectionState.Unavailable
                    : _lastErrorCode is not null
                        ? VirtualDeviceConnectionState.Error
                        : VirtualDeviceConnectionState.Disconnected;

            return new BackendStatus(
                BackendId: BackendId,
                DriverName: DriverName,
                IsLegacyBackend: IsLegacyBackend,
                DriverStatus: _lastReport.InstallStatus,
                DeviceState: deviceState,
                BusConnected: _busConnected,
                ControllerCreated: _controllerCreated,
                AssignedXInputUserIndex: _assignedUserIndex,
                UserConsentGranted: _userConsentGranted,
                StatusMessage: _statusMessage,
                LastErrorCode: _lastErrorCode,
                Compatibility: _lastReport);
        }
    }

    private int? TryQueryAssignedUserIndex()
    {
        if (_native?.TargetX360GetUserIndex is null || _clientHandle == IntPtr.Zero || _x360TargetHandle == IntPtr.Zero)
        {
            return null;
        }

        try
        {
            var err = _native.TargetX360GetUserIndex(_clientHandle, _x360TargetHandle, out uint index);
            if (ViGEmNativeLibrary.IsSuccess(err) && index <= 3)
            {
                return (int)index;
            }
        }
        catch
        {
            // Non-fatal: Windows XInput slot will still be discovered by XInputReadbackVerifier.
        }

        return null;
    }

    private void DisconnectInternal()
    {
        if (_native is not null)
        {
            if (_controllerCreated && _clientHandle != IntPtr.Zero && _x360TargetHandle != IntPtr.Zero)
            {
                try
                {
                    // Always submit neutral state before detaching so games never see stuck inputs.
                    _native.TargetX360Update(_clientHandle, _x360TargetHandle, XUsbReport.Neutral);
                    _native.TargetRemove(_clientHandle, _x360TargetHandle);
                }
                catch { /* Best-effort cleanup */ }
            }

            if (_x360TargetHandle != IntPtr.Zero)
            {
                try { _native.TargetFree(_x360TargetHandle); } catch { }
                _x360TargetHandle = IntPtr.Zero;
            }

            if (_busConnected && _clientHandle != IntPtr.Zero)
            {
                try { _native.Disconnect(_clientHandle); } catch { }
            }

            if (_clientHandle != IntPtr.Zero)
            {
                try { _native.Free(_clientHandle); } catch { }
                _clientHandle = IntPtr.Zero;
            }
        }

        _controllerCreated = false;
        _busConnected = false;
        _assignedUserIndex = null;
        _userIndexQueryAttempts = 0;
        _lastUserIndexQueryTicks = 0;
    }

    private void ThrowIfDisposed()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
    }

    public void Dispose()
    {
        lock (_sync)
        {
            if (_disposed) return;
            DisconnectInternal();
            _native?.Dispose();
            _native = null;
            _disposed = true;
        }
    }
}
