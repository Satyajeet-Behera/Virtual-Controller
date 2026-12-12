namespace BondPad.Protocol;

/// <summary>
/// Standard XInput-compatible digital button bitmask matching Android Phase 1 XboxButton.kt.
/// Xbox Guide is intentionally separate (ControllerSnapshot.GuidePressed).
/// </summary>
[Flags]
public enum XboxButtons : ushort
{
    None      = 0x0000,
    DpadUp    = 0x0001,
    DpadDown  = 0x0002,
    DpadLeft  = 0x0004,
    DpadRight = 0x0008,
    Menu      = 0x0010,
    View      = 0x0020,
    L3        = 0x0040,
    R3        = 0x0080,
    LB        = 0x0100,
    RB        = 0x0200,
    A         = 0x1000,
    B         = 0x2000,
    X         = 0x4000,
    Y         = 0x8000
}

public readonly record struct ControllerSnapshot(
    uint Sequence,
    ulong SessionId,
    ulong MonotonicTimestampUs,
    XboxButtons Buttons,
    short LeftStickX,
    short LeftStickY,
    short RightStickX,
    short RightStickY,
    byte LeftTrigger,
    byte RightTrigger,
    bool GuidePressed)
{
    public static readonly ControllerSnapshot Neutral = new(
        Sequence: 0,
        SessionId: 0,
        MonotonicTimestampUs: 0,
        Buttons: XboxButtons.None,
        LeftStickX: 0,
        LeftStickY: 0,
        RightStickX: 0,
        RightStickY: 0,
        LeftTrigger: 0,
        RightTrigger: 0,
        GuidePressed: false);

    public bool IsPressed(XboxButtons button) => (Buttons & button) != 0;

    public string DpadDirectionLabel()
    {
        bool up = IsPressed(XboxButtons.DpadUp);
        bool down = IsPressed(XboxButtons.DpadDown);
        bool left = IsPressed(XboxButtons.DpadLeft);
        bool right = IsPressed(XboxButtons.DpadRight);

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

    public string BitmaskHex() => $"0x{(ushort)Buttons:X4}";
}
