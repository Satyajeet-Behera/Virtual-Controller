using System.Runtime.InteropServices;
using BondPad.Protocol;

namespace BondPad.VirtualGamepad;

/// <summary>
/// Explicit installation and operational state for a Windows virtual gamepad driver.
/// </summary>
public enum DriverInstallStatus
{
    NotInstalled,
    Installed,
    Unsupported,
    NeedsRestart,
    Unavailable
}

/// <summary>
/// Explicit lifecycle state of the virtual Xbox controller device.
/// Never reports Connected unless the Windows backend actually created and attached a virtual target.
/// </summary>
public enum VirtualDeviceConnectionState
{
    Disconnected,
    Initializing,
    Connected,
    Unavailable,
    Error
}

/// <summary>
/// Complete environment and driver inspection report shown in Driver Management and Diagnostics.
/// </summary>
public sealed record DriverCompatibilityReport(
    string DriverName,
    string BackendId,
    bool IsLegacyDiscontinued,
    string OfficialSourceUrl,
    string OsDescription,
    string ProcessArchitecture,
    string OsArchitecture,
    DriverInstallStatus InstallStatus,
    bool DriverServiceFound,
    bool DriverDeviceInterfacePresent,
    string DriverVersion,
    bool ClientLibraryPresent,
    string ClientLibraryPath,
    string ClientLibraryStatus,
    bool RequiresExplicitUserConsent,
    bool UserConsentGranted,
    bool IsCompatible,
    bool CanCreateVirtualController,
    string CompatibilitySummary,
    string RecommendedAction);

/// <summary>
/// Real-time status returned by IVirtualGamepadBackend.GetBackendStatus().
/// </summary>
public sealed record BackendStatus(
    string BackendId,
    string DriverName,
    bool IsLegacyBackend,
    DriverInstallStatus DriverStatus,
    VirtualDeviceConnectionState DeviceState,
    bool BusConnected,
    bool ControllerCreated,
    int? AssignedXInputUserIndex,
    bool UserConsentGranted,
    string StatusMessage,
    string? LastErrorCode,
    DriverCompatibilityReport Compatibility);

/// <summary>
/// Result returned by lifecycle and availability operations on a virtual gamepad backend.
/// </summary>
public readonly record struct BackendOperationResult(
    bool Success,
    string Message,
    string? ErrorCode = null);

/// <summary>
/// Windows-side calibration and mapping configuration applied inside ControllerStateMapper.
/// Smoothing is strictly disabled by default to avoid artificial input lag.
/// </summary>
public sealed record ControllerMappingOptions(
    double LeftStickDeadZone = 0.0,
    double RightStickDeadZone = 0.0,
    bool InvertLeftStickX = false,
    bool InvertLeftStickY = false,
    bool InvertRightStickX = false,
    bool InvertRightStickY = false,
    bool ForwardGuideToXUsbBit = false,
    double LeftStickSensitivity = 1.0,
    double RightStickSensitivity = 1.0,
    double LeftCenterOffsetX = 0.0,
    double LeftCenterOffsetY = 0.0,
    double RightCenterOffsetX = 0.0,
    double RightCenterOffsetY = 0.0,
    bool SmoothingEnabled = false,
    double SmoothingAlpha = 0.35)
{
    public static readonly ControllerMappingOptions Default = new();

    public double ClampDeadZone(double value) => Math.Clamp(value, 0.0, 0.45);
    public double ClampSensitivity(double value) => Math.Clamp(value, 0.5, 2.0);
    public double ClampCenterOffset(double value) => Math.Clamp(value, -0.35, 0.35);
    public double ClampSmoothingAlpha(double value) => Math.Clamp(value, 0.1, 0.9);
}

/// <summary>
/// Standard XInput / XUSB 16-bit button bitmask layout matching Microsoft XINPUT_GAMEPAD and ViGEm XUSB_REPORT.
/// Guide (0x0400) exists in XUSB reports when explicitly forwarded, though standard XInputGetState and
/// browser Gamepad APIs typically reserve or suppress the Guide button on Windows.
/// </summary>
[Flags]
public enum XInputButtons : ushort
{
    None       = 0x0000,
    DpadUp     = 0x0001,
    DpadDown   = 0x0002,
    DpadLeft   = 0x0004,
    DpadRight  = 0x0008,
    Start      = 0x0010, // Xbox Menu
    Back       = 0x0020, // Xbox View
    LeftThumb  = 0x0040, // L3
    RightThumb = 0x0080, // R3
    LeftShoulder  = 0x0100, // LB
    RightShoulder = 0x0200, // RB
    Guide      = 0x0400, // Special XUSB Guide bit (often reserved by Windows Game Bar / XInput)
    A          = 0x1000,
    B          = 0x2000,
    X          = 0x4000,
    Y          = 0x8000
}

/// <summary>
/// Native XUSB_REPORT / XINPUT_GAMEPAD binary structure (exact 12-byte sequential layout).
/// </summary>
[StructLayout(LayoutKind.Sequential)]
public struct XUsbReport : IEquatable<XUsbReport>
{
    public ushort Buttons;
    public byte LeftTrigger;
    public byte RightTrigger;
    public short ThumbLX;
    public short ThumbLY;
    public short ThumbRX;
    public short ThumbRY;

    public static readonly XUsbReport Neutral = new()
    {
        Buttons = 0,
        LeftTrigger = 0,
        RightTrigger = 0,
        ThumbLX = 0,
        ThumbLY = 0,
        ThumbRX = 0,
        ThumbRY = 0
    };

    public bool Equals(XUsbReport other) =>
        Buttons == other.Buttons &&
        LeftTrigger == other.LeftTrigger &&
        RightTrigger == other.RightTrigger &&
        ThumbLX == other.ThumbLX &&
        ThumbLY == other.ThumbLY &&
        ThumbRX == other.ThumbRX &&
        ThumbRY == other.ThumbRY;

    public override bool Equals(object? obj) => obj is XUsbReport other && Equals(other);

    public override int GetHashCode() =>
        HashCode.Combine(Buttons, LeftTrigger, RightTrigger, ThumbLX, ThumbLY, ThumbRX, ThumbRY);

    public static bool operator ==(XUsbReport left, XUsbReport right) => left.Equals(right);
    public static bool operator !=(XUsbReport left, XUsbReport right) => !left.Equals(right);
}

/// <summary>
/// Fully validated XInput-compatible controller state produced by ControllerStateMapper.
/// </summary>
public readonly record struct MappedControllerState(
    uint SourceSequence,
    ulong SourceTimestampUs,
    XInputButtons Buttons,
    byte LeftTrigger,
    byte RightTrigger,
    short LeftStickX,
    short LeftStickY,
    short RightStickX,
    short RightStickY,
    bool GuideRequested,
    bool GuideForwardedToXUsb)
{
    public static readonly MappedControllerState Neutral = new(
        SourceSequence: 0,
        SourceTimestampUs: 0,
        Buttons: XInputButtons.None,
        LeftTrigger: 0,
        RightTrigger: 0,
        LeftStickX: 0,
        LeftStickY: 0,
        RightStickX: 0,
        RightStickY: 0,
        GuideRequested: false,
        GuideForwardedToXUsb: false);

    public XUsbReport ToXUsbReport() => new()
    {
        Buttons = (ushort)Buttons,
        LeftTrigger = LeftTrigger,
        RightTrigger = RightTrigger,
        ThumbLX = LeftStickX,
        ThumbLY = LeftStickY,
        ThumbRX = RightStickX,
        ThumbRY = RightStickY
    };

    public bool IsPressed(XInputButtons button) => (Buttons & button) != 0;

    public string BitmaskHex() => $"0x{(ushort)Buttons:X4}";

    public string DpadDirectionLabel()
    {
        bool up = IsPressed(XInputButtons.DpadUp);
        bool down = IsPressed(XInputButtons.DpadDown);
        bool left = IsPressed(XInputButtons.DpadLeft);
        bool right = IsPressed(XInputButtons.DpadRight);

        if (up && left) return "UP-LEFT";
        if (up && right) return "UP-RIGHT";
        if (down && left) return "DOWN-LEFT";
        if (down && right) return "DOWN-RIGHT";
        if (up) return "UP";
        if (down) return "DOWN";
        if (left) return "LEFT";
        if (right) return "RIGHT";
        return "NEUTRAL";
    }
}

/// <summary>
/// Result of mapping an incoming ControllerSnapshot with strict validation diagnostics.
/// </summary>
public readonly record struct MappingResult(
    bool IsValid,
    MappedControllerState State,
    string? ValidationError = null);

/// <summary>
/// Snapshot independently read back from Windows XInput (XInputGetState) for verification.
/// Clearly distinguishes OS-level XInput state from Android network packets or backend submissions.
/// </summary>
public readonly record struct XInputReadbackSnapshot(
    bool ApiAvailable,
    string ApiLibraryName,
    int UserIndex,
    bool SlotConnected,
    uint PacketNumber,
    XInputButtons Buttons,
    byte LeftTrigger,
    byte RightTrigger,
    short LeftStickX,
    short LeftStickY,
    short RightStickX,
    short RightStickY,
    string StatusMessage)
{
    public static XInputReadbackSnapshot Unavailable(int userIndex, string reason) => new(
        ApiAvailable: false,
        ApiLibraryName: "Unavailable",
        UserIndex: userIndex,
        SlotConnected: false,
        PacketNumber: 0,
        Buttons: XInputButtons.None,
        LeftTrigger: 0,
        RightTrigger: 0,
        LeftStickX: 0,
        LeftStickY: 0,
        RightStickX: 0,
        RightStickY: 0,
        StatusMessage: reason);

    public bool IsPressed(XInputButtons button) => SlotConnected && (Buttons & button) != 0;
}

/// <summary>
/// Combined telemetry for the Virtual Controller Engine displayed in MainWindow and CalibrationTestWindow.
/// </summary>
public sealed record VirtualControllerTelemetry(
    BackendStatus Backend,
    bool InputTransmissionActive,
    bool UsbLinkConnected,
    double SubmissionRateHz,
    long SubmittedUpdates,
    long RejectedSnapshots,
    long DroppedStaleSnapshots,
    long NeutralFailsafeCount,
    uint LatestReceivedSequence,
    uint LatestSubmittedSequence,
    DateTimeOffset? LastInputReceivedUtc,
    DateTimeOffset? LastInputSubmittedUtc,
    string TransmissionStatusText,
    string? LastValidationError,
    ControllerSnapshot LatestAndroidSnapshot,
    MappedControllerState LatestSubmittedState,
    string ActiveTransportName = "USB");
