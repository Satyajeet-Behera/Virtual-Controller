using System.Runtime.InteropServices;
using BondPad.Protocol;
using BondPad.VirtualGamepad;
using Xunit;

namespace BondPad.Tests;

public sealed class ControllerStateMapperTests
{
    [Fact]
    public void XUsbReport_BinaryLayout_MatchesExact12ByteXInputGamepadStruct()
    {
        Assert.Equal(12, Marshal.SizeOf<XUsbReport>());
        Assert.Equal(0, Marshal.OffsetOf<XUsbReport>(nameof(XUsbReport.Buttons)).ToInt32());
        Assert.Equal(2, Marshal.OffsetOf<XUsbReport>(nameof(XUsbReport.LeftTrigger)).ToInt32());
        Assert.Equal(3, Marshal.OffsetOf<XUsbReport>(nameof(XUsbReport.RightTrigger)).ToInt32());
        Assert.Equal(4, Marshal.OffsetOf<XUsbReport>(nameof(XUsbReport.ThumbLX)).ToInt32());
        Assert.Equal(6, Marshal.OffsetOf<XUsbReport>(nameof(XUsbReport.ThumbLY)).ToInt32());
        Assert.Equal(8, Marshal.OffsetOf<XUsbReport>(nameof(XUsbReport.ThumbRX)).ToInt32());
        Assert.Equal(10, Marshal.OffsetOf<XUsbReport>(nameof(XUsbReport.ThumbRY)).ToInt32());
    }

    [Theory]
    [InlineData(XboxButtons.DpadUp, XInputButtons.DpadUp)]
    [InlineData(XboxButtons.DpadDown, XInputButtons.DpadDown)]
    [InlineData(XboxButtons.DpadLeft, XInputButtons.DpadLeft)]
    [InlineData(XboxButtons.DpadRight, XInputButtons.DpadRight)]
    [InlineData(XboxButtons.Menu, XInputButtons.Start)]
    [InlineData(XboxButtons.View, XInputButtons.Back)]
    [InlineData(XboxButtons.L3, XInputButtons.LeftThumb)]
    [InlineData(XboxButtons.R3, XInputButtons.RightThumb)]
    [InlineData(XboxButtons.LB, XInputButtons.LeftShoulder)]
    [InlineData(XboxButtons.RB, XInputButtons.RightShoulder)]
    [InlineData(XboxButtons.A, XInputButtons.A)]
    [InlineData(XboxButtons.B, XInputButtons.B)]
    [InlineData(XboxButtons.X, XInputButtons.X)]
    [InlineData(XboxButtons.Y, XInputButtons.Y)]
    public void TryMap_EveryStandardButton_MapsToExactXInputBitmask(XboxButtons src, XInputButtons expected)
    {
        var mapper = new ControllerStateMapper();
        var snap = ControllerSnapshot.Neutral with { Sequence = 10, Buttons = src };

        var result = mapper.TryMap(snap);

        Assert.True(result.IsValid);
        Assert.Equal(expected, result.State.Buttons);
        Assert.Equal((ushort)expected, result.State.ToXUsbReport().Buttons);
    }

    [Fact]
    public void TryMap_SimultaneousMultiInputCombination_PreservesAllInputsAndContinuousTriggers()
    {
        var mapper = new ControllerStateMapper();
        var snap = new ControllerSnapshot(
            Sequence: 42,
            SessionId: 1234,
            MonotonicTimestampUs: 99_000,
            Buttons: XboxButtons.A | XboxButtons.LB | XboxButtons.RB | XboxButtons.DpadUp | XboxButtons.DpadRight | XboxButtons.L3,
            LeftStickX: -32768,
            LeftStickY: 32767,
            RightStickX: 16384,
            RightStickY: -16384,
            LeftTrigger: 128,
            RightTrigger: 191,
            GuidePressed: false);

        var result = mapper.TryMap(snap);

        Assert.True(result.IsValid);
        var s = result.State;
        Assert.Equal(
            XInputButtons.A | XInputButtons.LeftShoulder | XInputButtons.RightShoulder |
            XInputButtons.DpadUp | XInputButtons.DpadRight | XInputButtons.LeftThumb,
            s.Buttons);
        Assert.Equal("UP-RIGHT", s.DpadDirectionLabel());
        Assert.Equal((short)-32768, s.LeftStickX);
        Assert.Equal((short)32767, s.LeftStickY);
        Assert.Equal((short)16384, s.RightStickX);
        Assert.Equal((short)-16384, s.RightStickY);
        Assert.Equal((byte)128, s.LeftTrigger);
        Assert.Equal((byte)191, s.RightTrigger);
    }

    [Theory]
    [InlineData(0)]
    [InlineData(64)]
    [InlineData(128)]
    [InlineData(191)]
    [InlineData(255)]
    public void TryMap_AnalogTriggers_PreserveContinuousIntermediateValues(byte value)
    {
        var mapper = new ControllerStateMapper();
        var snap = ControllerSnapshot.Neutral with { LeftTrigger = value, RightTrigger = (byte)(255 - value) };

        var result = mapper.TryMap(snap);

        Assert.True(result.IsValid);
        Assert.Equal(value, result.State.LeftTrigger);
        Assert.Equal((byte)(255 - value), result.State.RightTrigger);
    }

    [Fact]
    public void TryMap_RadialDeadZone_ZeroesInsideAndRescalesSmoothlyOutside()
    {
        var mapper = new ControllerStateMapper(new ControllerMappingOptions(LeftStickDeadZone: 0.20));

        // Inside 20% dead zone -> snapped cleanly to (0, 0)
        var inside = mapper.TryMap(ControllerSnapshot.Neutral with { LeftStickX = 4000, LeftStickY = 2000 });
        Assert.True(inside.IsValid);
        Assert.Equal((short)0, inside.State.LeftStickX);
        Assert.Equal((short)0, inside.State.LeftStickY);

        // Just outside 20% dead zone (22%) -> small smooth output near 0, no step jump!
        var justOutside = mapper.TryMap(ControllerSnapshot.Neutral with { LeftStickX = (short)(32767 * 0.22), LeftStickY = 0 });
        Assert.True(justOutside.IsValid);
        Assert.InRange(justOutside.State.LeftStickX, (short)400, (short)1200);

        // Full deflection -> full 32767 preserved
        var full = mapper.TryMap(ControllerSnapshot.Neutral with { LeftStickX = 32767, LeftStickY = 0 });
        Assert.True(full.IsValid);
        Assert.Equal((short)32767, full.State.LeftStickX);
    }

    [Fact]
    public void TryMap_AxisInversion_SafelyInvertsMinAndMaxWithoutOverflow()
    {
        var mapper = new ControllerStateMapper(new ControllerMappingOptions(
            InvertLeftStickX: true,
            InvertLeftStickY: true,
            InvertRightStickX: true,
            InvertRightStickY: true));

        var snap = ControllerSnapshot.Neutral with
        {
            LeftStickX = short.MinValue,
            LeftStickY = short.MaxValue,
            RightStickX = 12000,
            RightStickY = -12000
        };

        var result = mapper.TryMap(snap);
        Assert.True(result.IsValid);
        Assert.Equal(short.MaxValue, result.State.LeftStickX);
        Assert.Equal((short)-32767, result.State.LeftStickY);
        Assert.Equal((short)-12000, result.State.RightStickX);
        Assert.Equal((short)12000, result.State.RightStickY);
    }

    [Fact]
    public void TryMap_GuideButton_KeptSeparateByDefaultAndForwardedOnlyWhenConfigured()
    {
        var defaultMapper = new ControllerStateMapper();
        var snap = ControllerSnapshot.Neutral with { GuidePressed = true };

        var resDefault = defaultMapper.TryMap(snap);
        Assert.True(resDefault.IsValid);
        Assert.True(resDefault.State.GuideRequested);
        Assert.False(resDefault.State.GuideForwardedToXUsb);
        Assert.False(resDefault.State.IsPressed(XInputButtons.Guide));

        var optInMapper = new ControllerStateMapper(new ControllerMappingOptions(ForwardGuideToXUsbBit: true));
        var resOptIn = optInMapper.TryMap(snap);
        Assert.True(resOptIn.IsValid);
        Assert.True(resOptIn.State.GuideRequested);
        Assert.True(resOptIn.State.GuideForwardedToXUsb);
        Assert.True(resOptIn.State.IsPressed(XInputButtons.Guide));
    }

    [Fact]
    public void TryMap_MalformedMasksOrContradictoryDpad_RejectedWithDiagnostics()
    {
        var mapper = new ControllerStateMapper();

        // Reserved unknown bit 0x0800
        var badMask = mapper.TryMap(ControllerSnapshot.Neutral with { Buttons = (XboxButtons)0x0800 });
        Assert.False(badMask.IsValid);
        Assert.Contains("malformed", badMask.ValidationError, StringComparison.OrdinalIgnoreCase);

        // Physically contradictory Up + Down
        var opposingDpad = mapper.TryMap(ControllerSnapshot.Neutral with { Buttons = XboxButtons.DpadUp | XboxButtons.DpadDown });
        Assert.False(opposingDpad.IsValid);
        Assert.Contains("contradictory", opposingDpad.ValidationError, StringComparison.OrdinalIgnoreCase);
    }
}
