using BondPad.Protocol;

namespace BondPad.VirtualGamepad;

/// <summary>
/// Centralized controller mapping engine translating BOND PAD ControllerSnapshot packets
/// (from either USB or Bluetooth) into validated XInput-compatible MappedControllerState values.
///
/// Phase 5 Precision & Calibration guarantees:
/// - Exact XInput bitmasks for all 14 standard buttons + explicit Xbox Guide separation.
/// - Continuous 0..255 analog triggers preserved without binary thresholding.
/// - Independent Left/Right stick calibration:
///   * Center offset calibration
///   * Radial dead zone with smooth [deadZone..1] -> [0..1] rescaling (zero boundary jump)
///   * Independent sensitivity curve preserving exact diagonal direction and full range
///   * Independent X/Y axis inversion
///   * Optional disableable low-pass smoothing (strictly OFF by default for zero artificial lag)
/// - Strict validation rejecting malformed button masks or physically contradictory D-pad inputs.
/// </summary>
public sealed class ControllerStateMapper
{
    private const ushort ValidProtocolButtonMask =
        (ushort)(
            XboxButtons.DpadUp |
            XboxButtons.DpadDown |
            XboxButtons.DpadLeft |
            XboxButtons.DpadRight |
            XboxButtons.Menu |
            XboxButtons.View |
            XboxButtons.L3 |
            XboxButtons.R3 |
            XboxButtons.LB |
            XboxButtons.RB |
            XboxButtons.A |
            XboxButtons.B |
            XboxButtons.X |
            XboxButtons.Y);

    private readonly object _optionsLock = new();
    private ControllerMappingOptions _options;

    // Optional smoothing filter state (inactive when SmoothingEnabled == false)
    private double _smoothLx, _smoothLy, _smoothRx, _smoothRy;
    private bool _hasSmoothingState;

    public ControllerStateMapper(ControllerMappingOptions? initialOptions = null)
    {
        _options = SanitizeOptions(initialOptions ?? ControllerMappingOptions.Default);
    }

    public ControllerMappingOptions Options
    {
        get
        {
            lock (_optionsLock)
            {
                return _options;
            }
        }
        set
        {
            lock (_optionsLock)
            {
                _options = SanitizeOptions(value ?? ControllerMappingOptions.Default);
                if (!_options.SmoothingEnabled)
                {
                    _hasSmoothingState = false;
                }
            }
        }
    }

    public void ResetSmoothing()
    {
        lock (_optionsLock)
        {
            _smoothLx = 0;
            _smoothLy = 0;
            _smoothRx = 0;
            _smoothRy = 0;
            _hasSmoothingState = false;
        }
    }

    /// <summary>
    /// Captures the current resting stick reading as the calibrated center offset for the left or right stick.
    /// </summary>
    public ControllerMappingOptions CalibrateCenterFromSnapshot(ControllerSnapshot restingSnapshot, bool calibrateLeft, bool calibrateRight)
    {
        lock (_optionsLock)
        {
            double lcx = calibrateLeft ? _options.ClampCenterOffset(NormalizeAxis(restingSnapshot.LeftStickX)) : _options.LeftCenterOffsetX;
            double lcy = calibrateLeft ? _options.ClampCenterOffset(NormalizeAxis(restingSnapshot.LeftStickY)) : _options.LeftCenterOffsetY;
            double rcx = calibrateRight ? _options.ClampCenterOffset(NormalizeAxis(restingSnapshot.RightStickX)) : _options.RightCenterOffsetX;
            double rcy = calibrateRight ? _options.ClampCenterOffset(NormalizeAxis(restingSnapshot.RightStickY)) : _options.RightCenterOffsetY;

            _options = SanitizeOptions(_options with
            {
                LeftCenterOffsetX = lcx,
                LeftCenterOffsetY = lcy,
                RightCenterOffsetX = rcx,
                RightCenterOffsetY = rcy
            });
            return _options;
        }
    }

    public MappedControllerState CreateNeutralState(uint sequence = 0) =>
        MappedControllerState.Neutral with { SourceSequence = sequence };

    /// <summary>
    /// Validates and translates a received ControllerSnapshot into a MappedControllerState.
    /// Rejects malformed button masks and contradictory opposing D-pad states.
    /// </summary>
    public MappingResult TryMap(ControllerSnapshot snapshot)
    {
        ushort rawMask = (ushort)snapshot.Buttons;
        ushort unknownBits = (ushort)(rawMask & ~ValidProtocolButtonMask);
        if (unknownBits != 0)
        {
            return new MappingResult(
                IsValid: false,
                State: MappedControllerState.Neutral,
                ValidationError: $"Rejected malformed button bitmask 0x{rawMask:X4} (unknown bits 0x{unknownBits:X4}).");
        }

        bool up = snapshot.IsPressed(XboxButtons.DpadUp);
        bool down = snapshot.IsPressed(XboxButtons.DpadDown);
        bool left = snapshot.IsPressed(XboxButtons.DpadLeft);
        bool right = snapshot.IsPressed(XboxButtons.DpadRight);
        if ((up && down) || (left && right))
        {
            return new MappingResult(
                IsValid: false,
                State: MappedControllerState.Neutral,
                ValidationError: $"Rejected contradictory opposing D-pad mask 0x{rawMask:X4}.");
        }

        var cfg = Options;

        XInputButtons xButtons = XInputButtons.None;
        if (up) xButtons |= XInputButtons.DpadUp;
        if (down) xButtons |= XInputButtons.DpadDown;
        if (left) xButtons |= XInputButtons.DpadLeft;
        if (right) xButtons |= XInputButtons.DpadRight;
        if (snapshot.IsPressed(XboxButtons.Menu)) xButtons |= XInputButtons.Start;
        if (snapshot.IsPressed(XboxButtons.View)) xButtons |= XInputButtons.Back;
        if (snapshot.IsPressed(XboxButtons.L3)) xButtons |= XInputButtons.LeftThumb;
        if (snapshot.IsPressed(XboxButtons.R3)) xButtons |= XInputButtons.RightThumb;
        if (snapshot.IsPressed(XboxButtons.LB)) xButtons |= XInputButtons.LeftShoulder;
        if (snapshot.IsPressed(XboxButtons.RB)) xButtons |= XInputButtons.RightShoulder;
        if (snapshot.IsPressed(XboxButtons.A)) xButtons |= XInputButtons.A;
        if (snapshot.IsPressed(XboxButtons.B)) xButtons |= XInputButtons.B;
        if (snapshot.IsPressed(XboxButtons.X)) xButtons |= XInputButtons.X;
        if (snapshot.IsPressed(XboxButtons.Y)) xButtons |= XInputButtons.Y;

        bool guideForwarded = false;
        if (snapshot.GuidePressed && cfg.ForwardGuideToXUsbBit)
        {
            xButtons |= XInputButtons.Guide;
            guideForwarded = true;
        }

        var (lx, ly) = ProcessStick(
            snapshot.LeftStickX,
            snapshot.LeftStickY,
            cfg.LeftStickDeadZone,
            cfg.InvertLeftStickX,
            cfg.InvertLeftStickY,
            cfg.LeftStickSensitivity,
            cfg.LeftCenterOffsetX,
            cfg.LeftCenterOffsetY);

        var (rx, ry) = ProcessStick(
            snapshot.RightStickX,
            snapshot.RightStickY,
            cfg.RightStickDeadZone,
            cfg.InvertRightStickX,
            cfg.InvertRightStickY,
            cfg.RightStickSensitivity,
            cfg.RightCenterOffsetX,
            cfg.RightCenterOffsetY);

        if (cfg.SmoothingEnabled)
        {
            double alpha = cfg.ClampSmoothingAlpha(cfg.SmoothingAlpha);
            lock (_optionsLock)
            {
                double nlx = NormalizeAxis(lx);
                double nly = NormalizeAxis(ly);
                double nrx = NormalizeAxis(rx);
                double nry = NormalizeAxis(ry);

                if (!_hasSmoothingState)
                {
                    _smoothLx = nlx;
                    _smoothLy = nly;
                    _smoothRx = nrx;
                    _smoothRy = nry;
                    _hasSmoothingState = true;
                }
                else
                {
                    _smoothLx += alpha * (nlx - _smoothLx);
                    _smoothLy += alpha * (nly - _smoothLy);
                    _smoothRx += alpha * (nrx - _smoothRx);
                    _smoothRy += alpha * (nry - _smoothRy);
                }

                lx = DenormalizeAxis(_smoothLx);
                ly = DenormalizeAxis(_smoothLy);
                rx = DenormalizeAxis(_smoothRx);
                ry = DenormalizeAxis(_smoothRy);
            }
        }

        var mapped = new MappedControllerState(
            SourceSequence: snapshot.Sequence,
            SourceTimestampUs: snapshot.MonotonicTimestampUs,
            Buttons: xButtons,
            LeftTrigger: snapshot.LeftTrigger,
            RightTrigger: snapshot.RightTrigger,
            LeftStickX: lx,
            LeftStickY: ly,
            RightStickX: rx,
            RightStickY: ry,
            GuideRequested: snapshot.GuidePressed,
            GuideForwardedToXUsb: guideForwarded);

        return new MappingResult(IsValid: true, State: mapped);
    }

    /// <summary>
    /// Applies center calibration, radial dead zone with smooth center rescaling,
    /// sensitivity response curve (preserving full diagonal direction), and optional axis inversion.
    /// Preserves exact full-scale signed 16-bit values (-32768..32767) when default identity settings apply.
    /// </summary>
    public static (short X, short Y) ProcessStick(
        short rawX,
        short rawY,
        double deadZone,
        bool invertX,
        bool invertY,
        double sensitivity = 1.0,
        double centerOffsetX = 0.0,
        double centerOffsetY = 0.0)
    {
        double dz = Math.Clamp(deadZone, 0.0, 0.45);
        double sens = Math.Clamp(sensitivity, 0.5, 2.0);
        double cx = Math.Clamp(centerOffsetX, -0.35, 0.35);
        double cy = Math.Clamp(centerOffsetY, -0.35, 0.35);

        bool isIdentity = dz == 0.0 && Math.Abs(sens - 1.0) < 0.0001 && Math.Abs(cx) < 0.0001 && Math.Abs(cy) < 0.0001;
        if (isIdentity)
        {
            short xDirect = invertX ? NegateShortSafe(rawX) : rawX;
            short yDirect = invertY ? NegateShortSafe(rawY) : rawY;
            return (xDirect, yDirect);
        }

        // Remove calibrated center offset and rescale remaining range so full deflection still reaches +/-1.0.
        double nx = RecenterAxis(NormalizeAxis(rawX), cx);
        double ny = RecenterAxis(NormalizeAxis(rawY), cy);

        if (invertX) nx = -nx;
        if (invertY) ny = -ny;

        double magnitude = Math.Sqrt(nx * nx + ny * ny);
        if (magnitude <= dz || magnitude <= 1e-6)
        {
            return (0, 0);
        }

        double dirX = nx / magnitude;
        double dirY = ny / magnitude;

        // Preserve diagonal fidelity: clamp radial magnitude smoothly to unit circle,
        // rescale [dz..1] -> [0..1] without step jump, then apply radial sensitivity curve.
        double clampedMag = Math.Min(magnitude, 1.0);
        double rescaledMag = dz > 0.0 ? (clampedMag - dz) / (1.0 - dz) : clampedMag;
        double curvedMag = Math.Abs(sens - 1.0) < 0.0001
            ? rescaledMag
            : Math.Pow(Math.Clamp(rescaledMag, 0.0, 1.0), 1.0 / sens);

        double outX = Math.Clamp(dirX * curvedMag, -1.0, 1.0);
        double outY = Math.Clamp(dirY * curvedMag, -1.0, 1.0);
        return (DenormalizeAxis(outX), DenormalizeAxis(outY));
    }

    private static double RecenterAxis(double normalized, double centerOffset)
    {
        if (Math.Abs(centerOffset) < 0.0001) return normalized;
        double shifted = normalized - centerOffset;
        double span = shifted >= 0.0 ? (1.0 - centerOffset) : (1.0 + centerOffset);
        if (span <= 0.1) return Math.Clamp(shifted, -1.0, 1.0);
        return Math.Clamp(shifted / span, -1.0, 1.0);
    }

    public static double NormalizeAxis(short raw) =>
        raw >= 0 ? raw / 32767.0 : raw / 32768.0;

    public static short DenormalizeAxis(double normalized)
    {
        double clamped = Math.Clamp(normalized, -1.0, 1.0);
        if (clamped >= 0.0)
        {
            return (short)Math.Clamp(Math.Round(clamped * 32767.0), 0.0, 32767.0);
        }
        return (short)Math.Clamp(Math.Round(clamped * 32768.0), -32768.0, 0.0);
    }

    private static short NegateShortSafe(short value) =>
        value == short.MinValue ? short.MaxValue : (short)(-value);

    private static ControllerMappingOptions SanitizeOptions(ControllerMappingOptions opts) =>
        opts with
        {
            LeftStickDeadZone = opts.ClampDeadZone(opts.LeftStickDeadZone),
            RightStickDeadZone = opts.ClampDeadZone(opts.RightStickDeadZone),
            LeftStickSensitivity = opts.ClampSensitivity(opts.LeftStickSensitivity),
            RightStickSensitivity = opts.ClampSensitivity(opts.RightStickSensitivity),
            LeftCenterOffsetX = opts.ClampCenterOffset(opts.LeftCenterOffsetX),
            LeftCenterOffsetY = opts.ClampCenterOffset(opts.LeftCenterOffsetY),
            RightCenterOffsetX = opts.ClampCenterOffset(opts.RightCenterOffsetX),
            RightCenterOffsetY = opts.ClampCenterOffset(opts.RightCenterOffsetY),
            SmoothingAlpha = opts.ClampSmoothingAlpha(opts.SmoothingAlpha)
        };
}
