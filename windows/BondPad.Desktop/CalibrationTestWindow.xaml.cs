using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Threading;
using BondPad.Protocol;
using BondPad.VirtualGamepad;

namespace BondPad.Desktop;

public partial class CalibrationTestWindow : Window
{
    private readonly VirtualControllerEngine _engine;
    private readonly XInputReadbackVerifier _xinputVerifier;
    private readonly DispatcherTimer _pollTimer;
    private bool _updatingControls;

    public CalibrationTestWindow(VirtualControllerEngine engine, XInputReadbackVerifier xinputVerifier)
    {
        InitializeComponent();
        _engine = engine;
        _xinputVerifier = xinputVerifier;

        LoadOptionsToUi(_engine.Mapper.Options);

        // Select the backend's assigned XInput slot if already known.
        var assigned = _engine.CurrentBackend.GetBackendStatus().AssignedXInputUserIndex;
        if (assigned is >= 0 and <= 3)
        {
            CmbXInputSlot.SelectedIndex = assigned.Value;
        }

        _pollTimer = new DispatcherTimer
        {
            Interval = TimeSpan.FromMilliseconds(16) // ~60 Hz UI refresh + live XInput OS readback
        };
        _pollTimer.Tick += (_, _) => RefreshDiagnostics();
        _pollTimer.Start();

        Closed += (_, _) => _pollTimer.Stop();
        RefreshDiagnostics();
    }

    private void LoadOptionsToUi(ControllerMappingOptions opts)
    {
        _updatingControls = true;
        SldLeftDz.Value = Math.Round(opts.LeftStickDeadZone * 100.0);
        SldRightDz.Value = Math.Round(opts.RightStickDeadZone * 100.0);
        ValLeftDz.Text = $"{(int)SldLeftDz.Value}%";
        ValRightDz.Text = $"{(int)SldRightDz.Value}%";
        ChkInvLx.IsChecked = opts.InvertLeftStickX;
        ChkInvLy.IsChecked = opts.InvertLeftStickY;
        ChkInvRx.IsChecked = opts.InvertRightStickX;
        ChkInvRy.IsChecked = opts.InvertRightStickY;
        ChkForwardGuide.IsChecked = opts.ForwardGuideToXUsbBit;
        UpdateDeadZoneRing(RingLeftDz, opts.LeftStickDeadZone);
        UpdateDeadZoneRing(RingRightDz, opts.RightStickDeadZone);
        _updatingControls = false;
    }

    private void SliderCalibration_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        ApplyCalibrationOptions();
    }

    private void CalibrationControl_Changed(object sender, RoutedEventArgs e)
    {
        ApplyCalibrationOptions();
    }

    private void ApplyCalibrationOptions()
    {
        if (_updatingControls) return;

        double leftDz = SldLeftDz.Value / 100.0;
        double rightDz = SldRightDz.Value / 100.0;
        ValLeftDz.Text = $"{(int)SldLeftDz.Value}%";
        ValRightDz.Text = $"{(int)SldRightDz.Value}%";

        _engine.Mapper.Options = new ControllerMappingOptions(
            LeftStickDeadZone: leftDz,
            RightStickDeadZone: rightDz,
            InvertLeftStickX: ChkInvLx.IsChecked == true,
            InvertLeftStickY: ChkInvLy.IsChecked == true,
            InvertRightStickX: ChkInvRx.IsChecked == true,
            InvertRightStickY: ChkInvRy.IsChecked == true,
            ForwardGuideToXUsbBit: ChkForwardGuide.IsChecked == true);

        UpdateDeadZoneRing(RingLeftDz, leftDz);
        UpdateDeadZoneRing(RingRightDz, rightDz);
    }

    private void BtnResetCalibration_Click(object sender, RoutedEventArgs e)
    {
        _engine.Mapper.Options = ControllerMappingOptions.Default;
        LoadOptionsToUi(ControllerMappingOptions.Default);
    }

    private void BtnEmergencyRelease_Click(object sender, RoutedEventArgs e)
    {
        _engine.ReleaseAllControls("Emergency release from Calibration window");
        RefreshDiagnostics();
    }

    private void CmbXInputSlot_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        RefreshDiagnostics();
    }

    private void BtnOpenJoyCpl_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Process.Start(new ProcessStartInfo("joy.cpl") { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, $"Could not launch joy.cpl: {ex.Message}", "Windows Game Controllers", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private void BtnOpenBrowserDiag_Click(object sender, RoutedEventArgs e)
    {
        string? diagPath = LocateBrowserDiagnosticPage();
        if (diagPath is null)
        {
            MessageBox.Show(
                this,
                "Could not locate windows/gamepad-diagnostics/index.html relative to the executable. Open it manually in Chrome or Edge (see docs/PHASE3_SETUP.md).",
                "Browser Diagnostic Page",
                MessageBoxButton.OK,
                MessageBoxImage.Information);
            return;
        }

        try
        {
            Process.Start(new ProcessStartInfo(diagPath) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, $"Could not open browser diagnostic page: {ex.Message}", "Browser Diagnostics", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private void BtnClose_Click(object sender, RoutedEventArgs e)
    {
        Close();
    }

    private void RefreshDiagnostics()
    {
        var t = _engine.GetTelemetrySnapshot();
        var android = t.LatestAndroidSnapshot;
        var sub = t.LatestSubmittedState;

        int slotIndex = Math.Clamp(CmbXInputSlot.SelectedIndex, 0, 3);
        var xinput = _xinputVerifier.ReadSlot(slotIndex);

        // Stage 1: Raw Android USB
        ValStage1Status.Text = $"Seq #{android.Sequence} | Mask {android.BitmaskHex()}";
        CmpMaskA.Text = android.BitmaskHex();
        CmpBtnsA.Text = FormatAndroidButtons(android);
        CmpLtA.Text = $"{android.LeftTrigger} / 255";
        CmpRtA.Text = $"{android.RightTrigger} / 255";
        CmpLsA.Text = $"{android.LeftStickX}, {android.LeftStickY}";
        CmpRsA.Text = $"{android.RightStickX}, {android.RightStickY}";
        CmpGuideA.Text = android.GuidePressed ? "PRESSED" : "Released";

        // Stage 2: Submitted Virtual XUSB Report
        ValStage2Status.Text = t.Backend.ControllerCreated
            ? $"Tx #{t.LatestSubmittedSequence} | Mask {sub.BitmaskHex()}"
            : "Virtual controller not created";
        CmpMaskS.Text = t.Backend.ControllerCreated ? sub.BitmaskHex() : "—";
        CmpBtnsS.Text = t.Backend.ControllerCreated ? FormatXInputButtons(sub.Buttons) : "Not created";
        CmpLtS.Text = t.Backend.ControllerCreated ? $"{sub.LeftTrigger} / 255" : "—";
        CmpRtS.Text = t.Backend.ControllerCreated ? $"{sub.RightTrigger} / 255" : "—";
        CmpLsS.Text = t.Backend.ControllerCreated ? $"{sub.LeftStickX}, {sub.LeftStickY}" : "—";
        CmpRsS.Text = t.Backend.ControllerCreated ? $"{sub.RightStickX}, {sub.RightStickY}" : "—";
        CmpGuideS.Text = sub.GuideForwardedToXUsb ? "XUSB 0x0400 Sent" : (sub.GuideRequested ? "Held (not forwarded)" : "Released");

        // Stage 3: Independent Windows OS XInput Readback
        ValStage3Status.Text = xinput.StatusMessage;
        if (xinput.SlotConnected)
        {
            CmpMaskX.Text = $"0x{(ushort)xinput.Buttons:X4}";
            CmpBtnsX.Text = FormatXInputButtons(xinput.Buttons);
            CmpLtX.Text = $"{xinput.LeftTrigger} / 255";
            CmpRtX.Text = $"{xinput.RightTrigger} / 255";
            CmpLsX.Text = $"{xinput.LeftStickX}, {xinput.LeftStickY}";
            CmpRsX.Text = $"{xinput.RightStickX}, {xinput.RightStickY}";
            CmpGuideX.Text = xinput.IsPressed(XInputButtons.Guide) ? "Visible (0x0400)" : "OS Reserved / Released";
        }
        else
        {
            CmpMaskX.Text = "Not connected";
            CmpBtnsX.Text = "—";
            CmpLtX.Text = "—";
            CmpRtX.Text = "—";
            CmpLsX.Text = "—";
            CmpRsX.Text = "—";
            CmpGuideX.Text = "—";
        }

        // Counters & Validation Errors
        ValCounters.Text =
            $"Submitted: {t.SubmittedUpdates:N0} | Rejected: {t.RejectedSnapshots} | Stale: {t.DroppedStaleSnapshots} | Failsafe: {t.NeutralFailsafeCount}";
        ValLastValidationErr.Text = string.IsNullOrEmpty(t.LastValidationError)
            ? "Last validation error: None"
            : $"Last validation error: {t.LastValidationError}";

        // Stick Canvases
        PositionDot(DotSubLeft, sub.LeftStickX, sub.LeftStickY, halfDot: 8.0);
        PositionDot(DotSubRight, sub.RightStickX, sub.RightStickY, halfDot: 8.0);

        if (xinput.SlotConnected)
        {
            DotOsLeft.Visibility = Visibility.Visible;
            DotOsRight.Visibility = Visibility.Visible;
            PositionDot(DotOsLeft, xinput.LeftStickX, xinput.LeftStickY, halfDot: 5.0);
            PositionDot(DotOsRight, xinput.RightStickX, xinput.RightStickY, halfDot: 5.0);
        }
        else
        {
            DotOsLeft.Visibility = Visibility.Collapsed;
            DotOsRight.Visibility = Visibility.Collapsed;
        }
    }

    private static void PositionDot(UIElement dot, short axisX, short axisY, double halfDot)
    {
        double nx = axisX >= 0 ? axisX / 32767.0 : axisX / 32768.0;
        double ny = axisY >= 0 ? axisY / 32767.0 : axisY / 32768.0;
        const double center = 90.0;
        const double radius = 74.0;
        Canvas.SetLeft(dot, center + nx * radius - halfDot);
        Canvas.SetTop(dot, center - ny * radius - halfDot);
    }

    private static void UpdateDeadZoneRing(FrameworkElement ring, double deadZone)
    {
        const double center = 90.0;
        const double radius = 74.0;
        double r = deadZone * radius;
        ring.Width = r * 2.0;
        ring.Height = r * 2.0;
        Canvas.SetLeft(ring, center - r);
        Canvas.SetTop(ring, center - r);
    }

    private static string FormatAndroidButtons(ControllerSnapshot s)
    {
        var list = new List<string>(8);
        if (s.IsPressed(XboxButtons.A)) list.Add("A");
        if (s.IsPressed(XboxButtons.B)) list.Add("B");
        if (s.IsPressed(XboxButtons.X)) list.Add("X");
        if (s.IsPressed(XboxButtons.Y)) list.Add("Y");
        if (s.IsPressed(XboxButtons.LB)) list.Add("LB");
        if (s.IsPressed(XboxButtons.RB)) list.Add("RB");
        if (s.IsPressed(XboxButtons.L3)) list.Add("L3");
        if (s.IsPressed(XboxButtons.R3)) list.Add("R3");
        if (s.IsPressed(XboxButtons.View)) list.Add("View");
        if (s.IsPressed(XboxButtons.Menu)) list.Add("Menu");
        string dpad = s.DpadDirectionLabel();
        if (dpad != "NEUTRAL") list.Add($"D:{dpad}");
        return list.Count == 0 ? "None" : string.Join(" ", list);
    }

    private static string FormatXInputButtons(XInputButtons b)
    {
        var list = new List<string>(8);
        if ((b & XInputButtons.A) != 0) list.Add("A");
        if ((b & XInputButtons.B) != 0) list.Add("B");
        if ((b & XInputButtons.X) != 0) list.Add("X");
        if ((b & XInputButtons.Y) != 0) list.Add("Y");
        if ((b & XInputButtons.LeftShoulder) != 0) list.Add("LB");
        if ((b & XInputButtons.RightShoulder) != 0) list.Add("RB");
        if ((b & XInputButtons.LeftThumb) != 0) list.Add("L3");
        if ((b & XInputButtons.RightThumb) != 0) list.Add("R3");
        if ((b & XInputButtons.Back) != 0) list.Add("View");
        if ((b & XInputButtons.Start) != 0) list.Add("Menu");
        if ((b & XInputButtons.DpadUp) != 0) list.Add("Up");
        if ((b & XInputButtons.DpadDown) != 0) list.Add("Down");
        if ((b & XInputButtons.DpadLeft) != 0) list.Add("Left");
        if ((b & XInputButtons.DpadRight) != 0) list.Add("Right");
        return list.Count == 0 ? "None" : string.Join(" ", list);
    }

    private static string? LocateBrowserDiagnosticPage()
    {
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        for (int i = 0; i < 6 && dir is not null; i++)
        {
            string candidate = Path.Combine(dir.FullName, "gamepad-diagnostics", "index.html");
            if (File.Exists(candidate)) return candidate;
            string windowsCandidate = Path.Combine(dir.FullName, "windows", "gamepad-diagnostics", "index.html");
            if (File.Exists(windowsCandidate)) return windowsCandidate;
            dir = dir.Parent;
        }
        return null;
    }
}
