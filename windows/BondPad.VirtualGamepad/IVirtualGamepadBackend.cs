namespace BondPad.VirtualGamepad;

/// <summary>
/// Replaceable virtual gamepad backend abstraction.
///
/// The controller engine, mapper, USB networking layer, and WPF UI interact strictly through
/// this contract so legacy ViGEmBus can later be swapped for a Microsoft Virtual HID Framework
/// (VHF) KMDF backend or another signed Windows driver without altering Phases 1 or 2.
/// </summary>
public interface IVirtualGamepadBackend : IDisposable
{
    string BackendId { get; }
    string DriverName { get; }
    bool IsLegacyBackend { get; }

    /// <summary>
    /// Explicit user consent state for optional legacy backends such as ViGEmBus.
    /// </summary>
    bool UserConsentGranted { get; }

    void SetUserConsent(bool granted);

    /// <summary>
    /// Initializes native bindings or driver descriptors without silently installing drivers.
    /// </summary>
    BackendOperationResult Initialize();

    /// <summary>
    /// Inspects Windows driver installation, native client library availability, and compatibility.
    /// </summary>
    DriverCompatibilityReport CheckAvailability();

    /// <summary>
    /// Connects to the underlying virtual bus driver (must fail cleanly if driver/consent is missing).
    /// </summary>
    BackendOperationResult Connect();

    /// <summary>
    /// Creates and attaches a single virtual Xbox-compatible controller target.
    /// Calling this when a controller already exists must reuse it rather than creating duplicates.
    /// </summary>
    BackendOperationResult CreateController();

    /// <summary>
    /// Submits a validated XInput-compatible state report to the active virtual controller.
    /// </summary>
    BackendOperationResult UpdateControllerState(MappedControllerState state);

    /// <summary>
    /// Immediately submits a fully neutral state (all buttons released, triggers 0, sticks centered).
    /// </summary>
    BackendOperationResult ResetControllerState();

    /// <summary>
    /// Detaches and removes the virtual controller device from Windows and disconnects the bus handle.
    /// </summary>
    BackendOperationResult DisconnectController();

    /// <summary>
    /// Returns the current honest status of the backend, driver, and virtual device.
    /// </summary>
    BackendStatus GetBackendStatus();
}
