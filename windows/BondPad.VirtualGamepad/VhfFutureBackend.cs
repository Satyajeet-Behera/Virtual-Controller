namespace BondPad.VirtualGamepad;

/// <summary>
/// Honest architectural placeholder for a future Microsoft Virtual HID Framework (VHF) backend.
///
/// Demonstrates backend replaceability without falsely claiming kernel driver availability or
/// attempting unsigned kernel driver installation. Implementing this backend in the future
/// requires authoring, EV-signing, and WHQL-attestation of a KMDF VHF HID source driver.
/// </summary>
public sealed class VhfFutureBackend : IVirtualGamepadBackend
{
    private readonly DriverCompatibilityReport _report = DriverCompatibilityInspector.InspectVhfFuture();

    public string BackendId => DriverCompatibilityInspector.VhfBackendId;
    public string DriverName => DriverCompatibilityInspector.VhfDisplayName;
    public bool IsLegacyBackend => false;
    public bool UserConsentGranted => false;

    public void SetUserConsent(bool granted) { }

    public BackendOperationResult Initialize() =>
        new(false, "Microsoft VHF backend is not installed (requires a signed custom KMDF driver).", "VHF_NOT_IMPLEMENTED");

    public DriverCompatibilityReport CheckAvailability() => _report;

    public BackendOperationResult Connect() =>
        new(false, "Cannot connect: Microsoft VHF KMDF driver is a future architectural backend.", "VHF_NOT_IMPLEMENTED");

    public BackendOperationResult CreateController() =>
        new(false, "Cannot create virtual controller: Microsoft VHF backend is not implemented in Phase 3.", "VHF_NOT_IMPLEMENTED");

    public BackendOperationResult UpdateControllerState(MappedControllerState state) =>
        new(false, "Microsoft VHF backend is unavailable.", "VHF_NOT_IMPLEMENTED");

    public BackendOperationResult ResetControllerState() =>
        new(true, "No active VHF device to reset.");

    public BackendOperationResult DisconnectController() =>
        new(true, "No active VHF device to disconnect.");

    public BackendStatus GetBackendStatus() => new(
        BackendId: BackendId,
        DriverName: DriverName,
        IsLegacyBackend: false,
        DriverStatus: DriverInstallStatus.NotInstalled,
        DeviceState: VirtualDeviceConnectionState.Unavailable,
        BusConnected: false,
        ControllerCreated: false,
        AssignedXInputUserIndex: null,
        UserConsentGranted: false,
        StatusMessage: "Future backend placeholder — select legacy ViGEmBus for Phase 3 testing on Windows.",
        LastErrorCode: "VHF_NOT_IMPLEMENTED",
        Compatibility: _report);

    public void Dispose() { }
}
