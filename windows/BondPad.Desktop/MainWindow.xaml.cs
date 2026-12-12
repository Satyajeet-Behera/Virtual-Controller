using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;
using BondPad.Bluetooth;
using BondPad.Networking;
using BondPad.Protocol;
using BondPad.VirtualGamepad;
using Microsoft.Win32;

namespace BondPad.Desktop;

public partial class MainWindow : Window
{
    private readonly CompanionSettingsStore _settingsStore = new();
    private CompanionSettings _settings;

    private readonly BondPadClient _client = new();
    private readonly UsbControllerTransport _usbTransport;
    private readonly WindowsBluetoothRfcommServer _bluetoothServer = new();
    private readonly DualTransportHub _transportHub;
    private readonly ViGEmVirtualGamepadBackend _vigemBackend = new();
    private readonly VhfFutureBackend _vhfBackend = new();
    private readonly VirtualControllerEngine _virtualEngine;
    private readonly XInputReadbackVerifier _xinputVerifier = new();

    // Decoupled 30 Hz UI rendering timer so diagnostic visuals never block or delay 120 Hz input forwarding.
    private readonly DispatcherTimer _uiRenderTimer;

    private ControllerSnapshot _latestRenderSnapshot = ControllerSnapshot.Neutral;
    private UsbAdapterCandidate? _discoveredAdapter;
    private CalibrationTestWindow? _calibrationWindow;
    private bool _suppressCalibrationEvents;
    private int _slowTickDivider;

    private readonly SolidColorBrush _activeBg = new(Color.FromRgb(0x1E, 0x4D, 0x2D));
    private readonly SolidColorBrush _activeBorder = new(Color.FromRgb(0x49, 0xD4, 0x72));
    private readonly SolidColorBrush _inactiveBg = new(Color.FromRgb(0x19, 0x1D, 0x24));
    private readonly SolidColorBrush _inactiveBorder = new(Color.FromRgb(0x2B, 0x31, 0x3C));
    private readonly SolidColorBrush _greenText = new(Color.FromRgb(0x5F, 0xE0, 0x87));
    private readonly SolidColorBrush _warnText = new(Color.FromRgb(0xEB, 0xC4, 0x6B));
    private readonly SolidColorBrush _dangerText = new(Color.FromRgb(0xF0, 0x8B, 0x84));
    private readonly SolidColorBrush _mutedText = new(Color.FromRgb(0x96, 0xA0, 0xB2));

    public MainWindow()
    {
        InitializeComponent();

        _settings = _settingsStore.Load();
        TxtSettingsFilePath.Text = $"Settings file: {_settingsStore.SettingsFilePath}";
        TxtPort.Text = _settings.DefaultUsbPort.ToString();

        _usbTransport = new UsbControllerTransport(_client);
        _transportHub = new DualTransportHub(_usbTransport, _bluetoothServer, _settings.PreferredTransport)
        {
            AutoFailoverEnabled = _settings.AutoFailoverEnabled
        };

        var mapper = new ControllerStateMapper(_settings.ToMappingOptions());
        _virtualEngine = new VirtualControllerEngine(
            initialBackend: _vigemBackend,
            mapper: mapper,
            usbClient: null,
            transportHub: _transportHub,
            usbPerfTracker: _client.PerformanceTracker,
            btPerfTracker: _bluetoothServer.SessionHandler.PerformanceTracker);

        // Lock-free snapshot handoff for 30 Hz UI rendering (zero per-packet Dispatcher.BeginInvoke storms!)
        _transportHub.ActiveControllerPacketReceived += snapshot => _latestRenderSnapshot = snapshot;
        _transportHub.ActiveTransportDisconnected += reason =>
        {
            _latestRenderSnapshot = ControllerSnapshot.Neutral;
            Dispatcher.BeginInvoke(() => TxtGlobalStatus.Text = reason);
        };

        ApplyCalibrationControlsFromMapper();
        ChkAutoFailover.IsChecked = _settings.AutoFailoverEnabled;

        _uiRenderTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(33) };
        _uiRenderTimer.Tick += OnUiRenderTick;
        _uiRenderTimer.Start();

        Loaded += async (_, _) =>
        {
            await _bluetoothServer.InspectAdapterAsync();
            _virtualEngine.RecheckDriverCompatibility();
            RefreshAllVisiblePanels(forceSlowRefresh: true);
        };

        Closing += async (_, _) =>
        {
            _uiRenderTimer.Stop();
            _calibrationWindow?.Close();
            _virtualEngine.Dispose();
            _transportHub.Dispose();
            _xinputVerifier.Dispose();
            await _bluetoothServer.DisposeAsync();
            await _usbTransport.DisposeAsync();
            await _client.DisposeAsync();
        };

        SelectSection("Dashboard");
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    // ==================== 7-SECTION NAVIGATION ====================

    private void NavSection_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button btn && btn.Tag is string tag)
        {
            SelectSection(tag);
        }
    }

    private void SelectSection(string name)
    {
        SectionDashboard.Visibility = name == "Dashboard" ? Visibility.Visible : Visibility.Collapsed;
        SectionConnection.Visibility = name == "Connection" ? Visibility.Visible : Visibility.Collapsed;
        SectionVirtualController.Visibility = name == "VirtualController" ? Visibility.Visible : Visibility.Collapsed;
        SectionCalibration.Visibility = name == "Calibration" ? Visibility.Visible : Visibility.Collapsed;
        SectionPerformance.Visibility = name == "Performance" ? Visibility.Visible : Visibility.Collapsed;
        SectionDiagnostics.Visibility = name == "Diagnostics" ? Visibility.Visible : Visibility.Collapsed;
        SectionSettings.Visibility = name == "Settings" ? Visibility.Visible : Visibility.Collapsed;

        var accent = (Style)FindResource("AccentButton");
        var dark = (Style)FindResource("DarkButton");

        NavDashboard.Style = name == "Dashboard" ? accent : dark;
        NavConnection.Style = name == "Connection" ? accent : dark;
        NavVirtualController.Style = name == "VirtualController" ? accent : dark;
        NavCalibration.Style = name == "Calibration" ? accent : dark;
        NavPerformance.Style = name == "Performance" ? accent : dark;
        NavDiagnostics.Style = name == "Diagnostics" ? accent : dark;
        NavSettings.Style = name == "Settings" ? accent : dark;

        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    // ==================== DECOUPLED 30 HZ UI RENDER LOOP ====================

    private void OnUiRenderTick(object? sender, EventArgs e)
    {
        _slowTickDivider++;
        bool slowTick = (_slowTickDivider % 10) == 0; // ~3 Hz for performance percentiles & slow status
        RefreshAllVisiblePanels(forceSlowRefresh: slowTick);
    }

    private void RefreshAllVisiblePanels(bool forceSlowRefresh)
    {
        if (SectionDiagnostics.Visibility == Visibility.Visible)
        {
            RenderControllerSnapshot(_latestRenderSnapshot);
        }

        if (!forceSlowRefresh) return;

        var hubSnap = _transportHub.GetSnapshot();
        var virtSnap = _virtualEngine.GetTelemetrySnapshot();
        var usbTel = _client.GetTelemetrySnapshot();
        var btTel = _bluetoothServer.GetBluetoothTelemetry();
        var usbPerf = _client.PerformanceTracker.GetSnapshot();
        var btPerf = _bluetoothServer.SessionHandler.PerformanceTracker.GetSnapshot();

        RenderHeaderAndDualTransport(hubSnap, virtSnap, usbPerf, btPerf);
        RenderVirtualTelemetry(virtSnap);
        RenderUsbTelemetry(usbTel);
        RenderBluetoothTelemetry(btTel);

        if (SectionPerformance.Visibility == Visibility.Visible)
        {
            RenderPerformanceDashboard(usbPerf, btPerf);
        }

        if (SectionDiagnostics.Visibility == Visibility.Visible)
        {
            int slot = virtSnap.Backend.AssignedXInputUserIndex ?? 0;
            var xRead = _xinputVerifier.ReadSlot(slot);
            TxtXInputLiveSummary.Text = xRead.SlotConnected
                ? $"Windows OS XInput Slot {slot + 1}: CONNECTED ({xRead.ApiLibraryName}) | Mask 0x{(ushort)xRead.Buttons:X4} | LT {xRead.LeftTrigger} RT {xRead.RightTrigger}"
                : $"Windows OS XInput Slot {slot + 1}: {xRead.StatusMessage}";
        }
    }

    // ==================== PHASE 5 CALIBRATION & SETTINGS ACTIONS ====================

    private void CalibrationSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_suppressCalibrationEvents || !IsLoaded) return;
        PushCalibrationToMapper();
    }

    private void CalibrationOption_Changed(object sender, RoutedEventArgs e)
    {
        if (_suppressCalibrationEvents || !IsLoaded) return;
        PushCalibrationToMapper();
    }

    private void PushCalibrationToMapper()
    {
        var current = _virtualEngine.Mapper.Options;
        var updated = current with
        {
            LeftStickDeadZone = SldLeftDeadZone.Value,
            RightStickDeadZone = SldRightDeadZone.Value,
            LeftStickSensitivity = SldLeftSensitivity.Value,
            RightStickSensitivity = SldRightSensitivity.Value,
            InvertLeftStickX = ChkInvertLeftX.IsChecked == true,
            InvertLeftStickY = ChkInvertLeftY.IsChecked == true,
            InvertRightStickX = ChkInvertRightX.IsChecked == true,
            InvertRightStickY = ChkInvertRightY.IsChecked == true,
            SmoothingEnabled = ChkSmoothingEnabled.IsChecked == true,
            SmoothingAlpha = SldSmoothAlpha.Value,
            ForwardGuideToXUsbBit = ChkForwardGuide.IsChecked == true
        };
        _virtualEngine.Mapper.Options = updated;
        _settings = _settings.WithMappingOptions(_virtualEngine.Mapper.Options);
        UpdateCalibrationLabels();
    }

    private void ApplyCalibrationControlsFromMapper()
    {
        _suppressCalibrationEvents = true;
        try
        {
            var o = _virtualEngine.Mapper.Options;
            SldLeftDeadZone.Value = o.LeftStickDeadZone;
            SldRightDeadZone.Value = o.RightStickDeadZone;
            SldLeftSensitivity.Value = o.LeftStickSensitivity;
            SldRightSensitivity.Value = o.RightStickSensitivity;
            ChkInvertLeftX.IsChecked = o.InvertLeftStickX;
            ChkInvertLeftY.IsChecked = o.InvertLeftStickY;
            ChkInvertRightX.IsChecked = o.InvertRightStickX;
            ChkInvertRightY.IsChecked = o.InvertRightStickY;
            ChkSmoothingEnabled.IsChecked = o.SmoothingEnabled;
            SldSmoothAlpha.Value = o.SmoothingAlpha;
            ChkForwardGuide.IsChecked = o.ForwardGuideToXUsbBit;
            UpdateCalibrationLabels();
        }
        finally
        {
            _suppressCalibrationEvents = false;
        }
    }

    private void UpdateCalibrationLabels()
    {
        var o = _virtualEngine.Mapper.Options;
        TxtCalLeftDz.Text = $"{o.LeftStickDeadZone * 100.0:0}%";
        TxtCalRightDz.Text = $"{o.RightStickDeadZone * 100.0:0}%";
        TxtCalLeftSens.Text = $"{o.LeftStickSensitivity:0.00}x";
        TxtCalRightSens.Text = $"{o.RightStickSensitivity:0.00}x";
        TxtCalLeftCenter.Text = $"Center Offset: X {o.LeftCenterOffsetX:+0.000;-0.000;+0.000}, Y {o.LeftCenterOffsetY:+0.000;-0.000;+0.000}";
        TxtCalRightCenter.Text = $"Center Offset: X {o.RightCenterOffsetX:+0.000;-0.000;+0.000}, Y {o.RightCenterOffsetY:+0.000;-0.000;+0.000}";
        TxtCalSmoothAlpha.Text = $"{o.SmoothingAlpha:0.00}";
    }

    private void BtnCalibrateLeftCenter_Click(object sender, RoutedEventArgs e)
    {
        var opts = _virtualEngine.Mapper.CalibrateCenterFromSnapshot(_latestRenderSnapshot, calibrateLeft: true, calibrateRight: false);
        _settings = _settings.WithMappingOptions(opts);
        UpdateCalibrationLabels();
        TxtGlobalStatus.Text = $"Left stick center calibrated ({opts.LeftCenterOffsetX:+0.000;-0.000}, {opts.LeftCenterOffsetY:+0.000;-0.000}).";
    }

    private void BtnClearLeftCenter_Click(object sender, RoutedEventArgs e)
    {
        _virtualEngine.Mapper.Options = _virtualEngine.Mapper.Options with { LeftCenterOffsetX = 0, LeftCenterOffsetY = 0 };
        _settings = _settings.WithMappingOptions(_virtualEngine.Mapper.Options);
        UpdateCalibrationLabels();
        TxtGlobalStatus.Text = "Left stick center offset cleared.";
    }

    private void BtnCalibrateRightCenter_Click(object sender, RoutedEventArgs e)
    {
        var opts = _virtualEngine.Mapper.CalibrateCenterFromSnapshot(_latestRenderSnapshot, calibrateLeft: false, calibrateRight: true);
        _settings = _settings.WithMappingOptions(opts);
        UpdateCalibrationLabels();
        TxtGlobalStatus.Text = $"Right stick center calibrated ({opts.RightCenterOffsetX:+0.000;-0.000}, {opts.RightCenterOffsetY:+0.000;-0.000}).";
    }

    private void BtnClearRightCenter_Click(object sender, RoutedEventArgs e)
    {
        _virtualEngine.Mapper.Options = _virtualEngine.Mapper.Options with { RightCenterOffsetX = 0, RightCenterOffsetY = 0 };
        _settings = _settings.WithMappingOptions(_virtualEngine.Mapper.Options);
        UpdateCalibrationLabels();
        TxtGlobalStatus.Text = "Right stick center offset cleared.";
    }

    private void BtnResetCalibration_Click(object sender, RoutedEventArgs e)
    {
        _virtualEngine.Mapper.Options = ControllerMappingOptions.Default;
        _virtualEngine.Mapper.ResetSmoothing();
        _settings = _settings.WithMappingOptions(ControllerMappingOptions.Default);
        ApplyCalibrationControlsFromMapper();
        TxtGlobalStatus.Text = "Stick calibration reset to exact linear low-latency defaults.";
    }

    private void BtnSaveSettings_Click(object sender, RoutedEventArgs e)
    {
        if (int.TryParse(TxtPort.Text.Trim(), out int port) && port is >= 1024 and <= 65535)
        {
            _settings = _settings with { DefaultUsbPort = port };
        }
        _settings = _settings with
        {
            PreferredTransport = _transportHub.ActiveTransport,
            AutoFailoverEnabled = _transportHub.AutoFailoverEnabled
        };
        var (_, msg) = _settingsStore.Save(_settings);
        TxtGlobalStatus.Text = msg;
    }

    private void BtnResetAllSettings_Click(object sender, RoutedEventArgs e)
    {
        _settings = new CompanionSettings();
        _virtualEngine.Mapper.Options = ControllerMappingOptions.Default;
        _transportHub.AutoFailoverEnabled = false;
        ChkAutoFailover.IsChecked = false;
        TxtPort.Text = _settings.DefaultUsbPort.ToString();
        ApplyCalibrationControlsFromMapper();
        var (_, msg) = _settingsStore.Save(_settings);
        TxtGlobalStatus.Text = $"All settings reset to defaults. {msg}";
    }

    // ==================== PHASE 5 PERFORMANCE EXPORT & BROWSER TEST ====================

    private void BtnExportPerfJson_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new SaveFileDialog
        {
            Title = "Export BOND PAD Performance Log (JSON)",
            Filter = "JSON Files (*.json)|*.json",
            FileName = $"bondpad-performance-{DateTime.Now:yyyyMMdd-HHmmss}.json"
        };
        if (dlg.ShowDialog(this) != true) return;

        string json = PerformanceMetricsTracker.BuildExportJson(
            _client.PerformanceTracker.GetSnapshot(),
            _bluetoothServer.SessionHandler.PerformanceTracker.GetSnapshot(),
            _transportHub.ActiveTransport.ToString(),
            _virtualEngine.GetTelemetrySnapshot().Backend.DeviceState.ToString());
        File.WriteAllText(dlg.FileName, json);
        TxtGlobalStatus.Text = $"Exported JSON performance log to {dlg.FileName}";
    }

    private void BtnExportPerfCsv_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new SaveFileDialog
        {
            Title = "Export BOND PAD Performance Log (CSV)",
            Filter = "CSV Files (*.csv)|*.csv",
            FileName = $"bondpad-performance-{DateTime.Now:yyyyMMdd-HHmmss}.csv"
        };
        if (dlg.ShowDialog(this) != true) return;

        string csv = PerformanceMetricsTracker.BuildExportCsv(
            _client.PerformanceTracker.GetSnapshot(),
            _bluetoothServer.SessionHandler.PerformanceTracker.GetSnapshot());
        File.WriteAllText(dlg.FileName, csv);
        TxtGlobalStatus.Text = $"Exported CSV performance log to {dlg.FileName}";
    }

    private void BtnResetPerf_Click(object sender, RoutedEventArgs e)
    {
        _client.PerformanceTracker.Reset();
        _bluetoothServer.SessionHandler.PerformanceTracker.Reset();
        TxtGlobalStatus.Text = "USB and Bluetooth performance counters reset.";
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    private void BtnOpenBrowserTest_Click(object sender, RoutedEventArgs e)
    {
        string? diagPath = FindBrowserDiagnosticHtmlPath();
        if (diagPath is null)
        {
            MessageBox.Show(
                this,
                "Could not locate windows\\gamepad-diagnostics\\index.html relative to the executable.",
                "Browser Diagnostic Not Found",
                MessageBoxButton.OK,
                MessageBoxImage.Information);
            return;
        }

        try
        {
            Process.Start(new ProcessStartInfo(diagPath) { UseShellExecute = true });
            TxtGlobalStatus.Text = $"Opened browser Gamepad API diagnostic ({diagPath}). Press a button on BOND PAD with the browser focused.";
        }
        catch (Exception ex)
        {
            TxtGlobalStatus.Text = $"Could not launch browser diagnostic: {ex.Message}";
        }
    }

    private static string? FindBrowserDiagnosticHtmlPath()
    {
        string baseDir = AppContext.BaseDirectory;
        string[] candidates =
        {
            Path.Combine(baseDir, "gamepad-diagnostics", "index.html"),
            Path.GetFullPath(Path.Combine(baseDir, "..", "..", "..", "..", "gamepad-diagnostics", "index.html")),
            Path.GetFullPath(Path.Combine(baseDir, "..", "..", "..", "gamepad-diagnostics", "index.html"))
        };
        return candidates.FirstOrDefault(File.Exists);
    }

    // ==================== PHASE 4 DUAL-TRANSPORT & BLUETOOTH ACTIONS ====================

    private async void BtnSwitchTransport_Click(object sender, RoutedEventArgs e)
    {
        var target = _transportHub.ActiveTransport == TransportKind.Usb
            ? TransportKind.Bluetooth
            : TransportKind.Usb;

        var (_, msg) = await _transportHub.SwitchActiveTransportAsync(target, disconnectPrevious: false);
        TxtGlobalStatus.Text = msg;
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    private void ChkAutoFailover_Changed(object sender, RoutedEventArgs e)
    {
        if (!IsLoaded) return;
        bool enabled = ChkAutoFailover.IsChecked == true;
        _transportHub.AutoFailoverEnabled = enabled;
        _settings = _settings with { AutoFailoverEnabled = enabled };
        TxtGlobalStatus.Text = enabled
            ? "Auto-failover enabled (opt-in): will neutralize and fail over only if standby transport is already authenticated."
            : "Auto-failover disabled: BOND PAD will never silently switch transports.";
    }

    private async void BtnStartBtService_Click(object sender, RoutedEventArgs e)
    {
        BtnStartBtService.IsEnabled = false;
        try
        {
            var (success, message) = await _bluetoothServer.StartServiceAsync();
            TxtGlobalStatus.Text = message;
            if (success && _transportHub.ActiveTransport != TransportKind.Bluetooth && !_client.IsConnected)
            {
                await _transportHub.SwitchActiveTransportAsync(TransportKind.Bluetooth, disconnectPrevious: false);
            }
            RefreshAllVisiblePanels(forceSlowRefresh: true);
        }
        finally
        {
            BtnStartBtService.IsEnabled = !_bluetoothServer.IsServiceRunning;
        }
    }

    private async void BtnStopBtService_Click(object sender, RoutedEventArgs e)
    {
        BtnStopBtService.IsEnabled = false;
        try
        {
            await _bluetoothServer.StopServiceAsync("Bluetooth RFCOMM service stopped by user.");
            TxtGlobalStatus.Text = "Bluetooth RFCOMM service stopped.";
            RefreshAllVisiblePanels(forceSlowRefresh: true);
        }
        finally
        {
            BtnStopBtService.IsEnabled = _bluetoothServer.IsServiceRunning;
        }
    }

    private async void BtnBtConnectStatus_Click(object sender, RoutedEventArgs e)
    {
        var (_, _, _, msg) = await _bluetoothServer.InspectAdapterAsync();
        var bt = _bluetoothServer.GetBluetoothTelemetry();
        TxtGlobalStatus.Text = bt.ClientConnected
            ? $"Bluetooth connected & authenticated: {bt.PeerName} ({bt.PeerAddress}) — {bt.PairingVerificationNote}"
            : $"{msg} | Service: {(bt.ServiceRunning ? "Running" : "Stopped")} | Advertising: {(bt.IsAdvertising ? "Yes (SPP)" : "No")}";
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    private async void BtnBtDisconnect_Click(object sender, RoutedEventArgs e)
    {
        await _bluetoothServer.DisconnectAsync("Bluetooth client disconnected by user");
        TxtGlobalStatus.Text = "Bluetooth client disconnected (controls neutralized).";
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    private void BtnRotateBtCode_Click(object sender, RoutedEventArgs e)
    {
        string code = _bluetoothServer.RotateSessionCode();
        TxtGlobalStatus.Text = $"Generated new Bluetooth session code: {code}";
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    // ==================== PHASE 3 VIRTUAL CONTROLLER ACTIONS ====================

    private void BtnCreateVirtual_Click(object sender, RoutedEventArgs e)
    {
        var currentStatus = _virtualEngine.CurrentBackend.GetBackendStatus();
        if (currentStatus.IsLegacyBackend && !currentStatus.UserConsentGranted)
        {
            TxtGlobalStatus.Text = "Legacy ViGEmBus requires explicit user consent. Opening Driver Details...";
            OpenDriverDetailsDialog();
            currentStatus = _virtualEngine.CurrentBackend.GetBackendStatus();
            if (!currentStatus.UserConsentGranted) return;
        }

        var result = _virtualEngine.CreateVirtualController();
        TxtGlobalStatus.Text = result.Message;
        if (!result.Success)
        {
            MessageBox.Show(
                this,
                $"{result.Message}\n\nOpen DRIVER DETAILS to inspect installation status, architecture match, and manual installation instructions.",
                "Virtual Controller Unavailable",
                MessageBoxButton.OK,
                MessageBoxImage.Warning);
        }
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    private void BtnDisconnectVirtual_Click(object sender, RoutedEventArgs e)
    {
        var result = _virtualEngine.DisconnectVirtualController();
        TxtGlobalStatus.Text = result.Message;
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    private void BtnReleaseAll_Click(object sender, RoutedEventArgs e)
    {
        _latestRenderSnapshot = ControllerSnapshot.Neutral;
        var result = _virtualEngine.ReleaseAllControls("Emergency RELEASE ALL CONTROLS pressed");
        RenderControllerSnapshot(ControllerSnapshot.Neutral);
        TxtGlobalStatus.Text = $"RELEASE ALL CONTROLS: {result.Message}";
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    private void BtnTestController_Click(object sender, RoutedEventArgs e)
    {
        if (_calibrationWindow is { IsVisible: true })
        {
            _calibrationWindow.Activate();
            return;
        }

        _calibrationWindow = new CalibrationTestWindow(_virtualEngine, _xinputVerifier) { Owner = this };
        _calibrationWindow.Closed += (_, _) =>
        {
            _calibrationWindow = null;
            ApplyCalibrationControlsFromMapper();
        };
        _calibrationWindow.Show();
    }

    private void BtnDriverDetails_Click(object sender, RoutedEventArgs e) => OpenDriverDetailsDialog();

    private void OpenDriverDetailsDialog()
    {
        var dialog = new DriverDetailsWindow(_virtualEngine, _vigemBackend, _vhfBackend) { Owner = this };
        dialog.ShowDialog();
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    // ==================== PHASE 2 USB CONNECTION ACTIONS ====================

    private async void BtnFindPhone_Click(object sender, RoutedEventArgs e)
    {
        if (!TryParsePort(out int port)) return;

        BtnFindPhone.IsEnabled = false;
        TxtGlobalStatus.Text = $"Scanning Windows USB tethering (RNDIS) adapters for BOND PAD on port {port}...";
        try
        {
            var result = await UsbTetherDiscovery.FindPhoneAsync(port);
            _discoveredAdapter = result.Adapter;
            if (!string.IsNullOrWhiteSpace(result.PhoneIp))
            {
                TxtPhoneIp.Text = result.PhoneIp;
            }
            ValAdapter.Text = result.Adapter?.AdapterDescription ?? "Not detected";
            ValPhoneIp.Text = string.IsNullOrWhiteSpace(result.PhoneIp) ? "—" : result.PhoneIp;
            TxtGlobalStatus.Text = result.Message;
        }
        finally
        {
            BtnFindPhone.IsEnabled = true;
        }
    }

    private async void BtnConnect_Click(object sender, RoutedEventArgs e) => await ConnectWithInputsAsync();

    private async void BtnReconnect_Click(object sender, RoutedEventArgs e)
    {
        await _client.DisconnectAsync("Reconnecting...");
        await ConnectWithInputsAsync();
    }

    private async void BtnDisconnect_Click(object sender, RoutedEventArgs e)
    {
        await _client.DisconnectAsync("Disconnected by user");
        RefreshAllVisiblePanels(forceSlowRefresh: true);
    }

    private void BtnStartDiagnostics_Click(object sender, RoutedEventArgs e)
    {
        _client.SetDiagnosticsEnabled(true);
        TxtGlobalStatus.Text = "USB round-trip RTT ping enabled.";
    }

    private void BtnStopDiagnostics_Click(object sender, RoutedEventArgs e)
    {
        _client.SetDiagnosticsEnabled(false);
        TxtGlobalStatus.Text = "USB RTT ping paused (controller forwarding remains active).";
    }

    private async Task ConnectWithInputsAsync()
    {
        if (!TryParsePort(out int port)) return;

        string ip = TxtPhoneIp.Text.Trim();
        string code = TxtPairingCode.Text.Trim();
        if (string.IsNullOrWhiteSpace(ip))
        {
            TxtGlobalStatus.Text = "Click 'Find Phone' or enter the Android phone IPv4 address manually.";
            return;
        }

        BtnConnect.IsEnabled = false;
        BtnReconnect.IsEnabled = false;
        try
        {
            var (ok, message) = await _client.ConnectAndPairAsync(ip, port, code, _discoveredAdapter);
            if (ok && _transportHub.ActiveTransport != TransportKind.Usb && !_bluetoothServer.IsConnected)
            {
                await _transportHub.SwitchActiveTransportAsync(TransportKind.Usb, disconnectPrevious: false);
            }
            TxtGlobalStatus.Text = message;
            RefreshAllVisiblePanels(forceSlowRefresh: true);
        }
        finally
        {
            BtnConnect.IsEnabled = true;
            BtnReconnect.IsEnabled = true;
        }
    }

    private bool TryParsePort(out int port)
    {
        if (!int.TryParse(TxtPort.Text.Trim(), out port) || port < 1024 || port > 65535)
        {
            TxtGlobalStatus.Text = "Invalid port. Enter a value between 1024 and 65535 (default 39421).";
            return false;
        }
        return true;
    }

    // ==================== RENDERING HELPERS ====================

    private void RenderHeaderAndDualTransport(
        DualTransportSnapshot snap,
        VirtualControllerTelemetry virt,
        TransportPerformanceSnapshot usbPerf,
        TransportPerformanceSnapshot btPerf)
    {
        bool isBt = snap.ActiveTransport == TransportKind.Bluetooth;
        string shortTag = isBt ? "BLUETOOTH" : "USB";
        string fullLabel = isBt ? "Bluetooth Classic (RFCOMM)" : "USB Tethering (TCP)";

        ValSelectedInputSource.Text = fullLabel;
        ValHubUsbStatus.Text = snap.UsbStatus.StateLabel;
        ValHubUsbStatus.Foreground = snap.UsbStatus.IsConnected ? _greenText : _mutedText;
        ValHubBtStatus.Text = snap.BluetoothStatus.StateLabel;
        ValHubBtStatus.Foreground = snap.BluetoothStatus.IsConnected
            ? _greenText
            : snap.BluetoothStatus.IsListeningOrAdvertising ? _warnText : _mutedText;

        TxtSidebarTransport.Text = $"Active: {shortTag}";
        TxtTransportHeaderBadge.Text = $"INPUT SOURCE: {shortTag} ({(snap.ActiveTransportConnected ? "CONNECTED" : "STANDBY")})";
        TxtTransportHeaderBadge.Foreground = snap.ActiveTransportConnected ? _greenText : _warnText;
        BadgeTransportHeader.BorderBrush = snap.ActiveTransportConnected ? _activeBorder : _inactiveBorder;
        TxtDiagTitle.Text = $"LIVE CONTROLLER INPUT DIAGNOSTICS (ACTIVE SOURCE: {shortTag})";

        // Dashboard summary cards
        DashActiveSource.Text = fullLabel;
        DashActiveDetail.Text = $"USB: {snap.UsbStatus.StateLabel}  •  Bluetooth: {snap.BluetoothStatus.StateLabel}";

        var activePerf = isBt ? btPerf : usbPerf;
        string rttStr = activePerf.LatestRttMs.HasValue ? $"{activePerf.LatestRttMs.Value:0.00} ms" : "— ms";
        DashRateSummary.Text = $"{virt.SubmissionRateHz:0.0} Hz  •  RTT {rttStr}";
        DashTimingSummary.Text = $"Parse: {activePerf.AvgParseTimeUs:0.0} µs  •  Map: {activePerf.AvgMappingTimeUs:0.0} µs  •  Submit: {activePerf.AvgSubmissionTimeUs:0.0} µs";
    }

    private void RenderPerformanceDashboard(TransportPerformanceSnapshot usb, TransportPerformanceSnapshot bt)
    {
        static string FmtMs(double? v) => v.HasValue ? $"{v.Value:0.00} ms" : "— ms";

        PerfUsbVirtRate.Text = $"{usb.VirtualUpdateRateHz:0.0} Hz";
        PerfUsbRxRate.Text = $"{usb.ReceivedPacketRateHz:0.0} Hz";
        PerfUsbSeqGaps.Text = usb.SequenceGaps.ToString("N0");
        PerfUsbParseUs.Text = $"{usb.AvgParseTimeUs:0.0} µs avg / {usb.MaxParseTimeUs:0.0} µs max";
        PerfUsbMapUs.Text = $"{usb.AvgMappingTimeUs:0.0} µs avg / {usb.MaxMappingTimeUs:0.0} µs max";
        PerfUsbSubmitUs.Text = $"{usb.AvgSubmissionTimeUs:0.0} µs avg / {usb.MaxSubmissionTimeUs:0.0} µs max";
        PerfUsbRttLatest.Text = FmtMs(usb.LatestRttMs);
        PerfUsbRttMin.Text = FmtMs(usb.MinRttMs);
        PerfUsbRttAvg.Text = FmtMs(usb.AvgRttMs);
        PerfUsbRttP95.Text = FmtMs(usb.P95RttMs);
        PerfUsbRttP99.Text = FmtMs(usb.P99RttMs);
        PerfUsbRttMax.Text = FmtMs(usb.MaxRttMs);
        PerfUsbJitter.Text = FmtMs(usb.JitterMs);
        PerfUsbReconnects.Text = usb.ReconnectionCount.ToString("N0");

        PerfBtVirtRate.Text = $"{bt.VirtualUpdateRateHz:0.0} Hz";
        PerfBtRxRate.Text = $"{bt.ReceivedPacketRateHz:0.0} Hz";
        PerfBtSeqGaps.Text = bt.SequenceGaps.ToString("N0");
        PerfBtParseUs.Text = $"{bt.AvgParseTimeUs:0.0} µs avg / {bt.MaxParseTimeUs:0.0} µs max";
        PerfBtMapUs.Text = $"{bt.AvgMappingTimeUs:0.0} µs avg / {bt.MaxMappingTimeUs:0.0} µs max";
        PerfBtSubmitUs.Text = $"{bt.AvgSubmissionTimeUs:0.0} µs avg / {bt.MaxSubmissionTimeUs:0.0} µs max";
        PerfBtRttLatest.Text = FmtMs(bt.LatestRttMs);
        PerfBtRttMin.Text = FmtMs(bt.MinRttMs);
        PerfBtRttAvg.Text = FmtMs(bt.AvgRttMs);
        PerfBtRttP95.Text = FmtMs(bt.P95RttMs);
        PerfBtRttP99.Text = FmtMs(bt.P99RttMs);
        PerfBtRttMax.Text = FmtMs(bt.MaxRttMs);
        PerfBtJitter.Text = FmtMs(bt.JitterMs);
        PerfBtReconnects.Text = bt.ReconnectionCount.ToString("N0");
    }

    private void RenderBluetoothTelemetry(BluetoothServerTelemetry bt)
    {
        ValBtSessionCode.Text = bt.SessionCode;
        ValBtCodeExpiry.Text = $"  ({bt.SessionCodeSecondsRemaining}s)";

        ValBtAdapter.Text = bt.AdapterAvailable
            ? (bt.AdapterEnabled ? $"Enabled — {bt.AdapterName}" : $"Disabled — {bt.AdapterName}")
            : bt.AdapterName;
        ValBtAdapter.Foreground = bt.AdapterAvailable
            ? (bt.AdapterEnabled ? _greenText : _warnText)
            : _dangerText;

        ValBtServiceState.Text = bt.ServiceRunning ? "Running (Secure RFCOMM)" : "Stopped";
        ValBtServiceState.Foreground = bt.ServiceRunning ? _greenText : _mutedText;

        ValBtAdvertising.Text = bt.IsAdvertising ? $"Active ({BondPadCodec.BluetoothSppUuid})" : "Not advertising";
        ValBtAdvertising.Foreground = bt.IsAdvertising ? _greenText : _mutedText;

        ValBtServiceBadge.Text = bt.ClientConnected ? "CONNECTED" : bt.IsAdvertising ? "ADVERTISING" : "STOPPED";
        ValBtServiceBadge.Foreground = bt.ClientConnected ? _greenText : bt.IsAdvertising ? _warnText : _mutedText;

        ValBtPeerName.Text = bt.PeerName;
        ValBtPeerAddr.Text = bt.PeerAddress;
        ValBtDuration.Text = $"{(int)bt.ConnectionDuration.TotalMinutes:00}:{bt.ConnectionDuration.Seconds:00}";
        ValBtPackets.Text = bt.ReceivedPacketCount.ToString("N0");
        ValBtRate.Text = $"{bt.PacketRateHz:0.0} Hz";
        ValBtLatestSeq.Text = bt.LatestSequence.ToString();
        ValBtValidation.Text = bt.ProtocolValidationStatus;
        ValBtValidation.Foreground = (bt.InvalidPackets == 0 && bt.SequenceErrors == 0) ? _greenText : _warnText;

        BtnStartBtService.IsEnabled = !bt.ServiceRunning;
        BtnStopBtService.IsEnabled = bt.ServiceRunning;
        BtnBtDisconnect.IsEnabled = bt.ClientConnected;
    }

    private void RenderVirtualTelemetry(VirtualControllerTelemetry v)
    {
        var b = v.Backend;
        bool connected = b.ControllerCreated && b.BusConnected && b.DeviceState == VirtualDeviceConnectionState.Connected;

        ValVirtDriver.Text = b.DriverName;
        TxtLegacyTag.Text = b.IsLegacyBackend ? "LEGACY OPTIONAL BACKEND" : "FUTURE ARCHITECTURE";

        ValVirtDriverAvail.Text = b.DriverStatus switch
        {
            DriverInstallStatus.Installed => b.UserConsentGranted ? "Installed & Approved" : "Installed (Consent Required)",
            DriverInstallStatus.NotInstalled => "Not Installed",
            DriverInstallStatus.NeedsRestart => "Needs Windows Restart",
            DriverInstallStatus.Unsupported => "Unsupported / Version Mismatch",
            _ => "Unavailable (Check Driver Details)"
        };
        ValVirtDriverAvail.Foreground = b.DriverStatus == DriverInstallStatus.Installed
            ? (b.UserConsentGranted ? _greenText : _warnText)
            : _dangerText;

        if (connected)
        {
            string slot = b.AssignedXInputUserIndex.HasValue
                ? $"Connected (XInput Slot {b.AssignedXInputUserIndex.Value + 1})"
                : "Connected (Virtual Xbox 360)";
            ValVirtStatus.Text = slot;
            ValVirtStatus.Foreground = _greenText;
            DashVirtStatus.Text = slot;
            DashVirtStatus.Foreground = _greenText;
            DashVirtDetail.Text = v.TransmissionStatusText;
            ValVirtDeviceConn.Text = "Attached in Windows";
            TxtVirtualHeaderBadge.Text = $"VIRTUAL CONTROLLER: {slot.ToUpperInvariant()}";
            TxtVirtualHeaderBadge.Foreground = _greenText;
            BadgeVirtualHeader.BorderBrush = _activeBorder;
        }
        else
        {
            ValVirtStatus.Text = b.DeviceState.ToString();
            ValVirtStatus.Foreground = b.DeviceState == VirtualDeviceConnectionState.Error ? _dangerText : _mutedText;
            DashVirtStatus.Text = b.DeviceState.ToString();
            DashVirtStatus.Foreground = _mutedText;
            DashVirtDetail.Text = b.StatusMessage;
            ValVirtDeviceConn.Text = "Not created";
            TxtVirtualHeaderBadge.Text = $"VIRTUAL CONTROLLER: {b.DeviceState.ToString().ToUpperInvariant()}";
            TxtVirtualHeaderBadge.Foreground = _mutedText;
            BadgeVirtualHeader.BorderBrush = _inactiveBorder;
        }

        ValVirtTransmission.Text = v.TransmissionStatusText;
        ValVirtRate.Text = $"{v.SubmissionRateHz:0.0} Hz";
        ValVirtLatestPkt.Text = $"Rx #{v.LatestReceivedSequence}  /  Tx #{v.LatestSubmittedSequence}";
        ValVirtLastTimestamp.Text = v.LastInputSubmittedUtc.HasValue
            ? v.LastInputSubmittedUtc.Value.ToLocalTime().ToString("HH:mm:ss.fff")
            : v.LastInputReceivedUtc.HasValue
                ? $"Rx {v.LastInputReceivedUtc.Value.ToLocalTime():HH:mm:ss.fff}"
                : "—";

        BtnCreateVirtual.IsEnabled = !connected;
        BtnDisconnectVirtual.IsEnabled = connected;
    }

    private void RenderUsbTelemetry(ConnectionTelemetry t)
    {
        ValAdapter.Text = t.AdapterDescription;
        ValPhoneIp.Text = t.PhoneIp;
        ValConnState.Text = t.ConnectionState.ToString();
        ValPairingState.Text = t.PairingState;
        ValDuration.Text = $"{(int)t.ConnectionDuration.TotalMinutes:00}:{t.ConnectionDuration.Seconds:00}";
        ValPackets.Text = t.ReceivedPacketCount.ToString("N0");
        ValRate.Text = $"{t.PacketRateHz:0.0} Hz";
        ValLatestSeq.Text = t.LatestSequence.ToString();
        ValSeqErrors.Text = t.SequenceErrors.ToString();
        ValInvalidPackets.Text = t.InvalidPackets.ToString();
        ValRtt.Text = t.RttMilliseconds.HasValue
            ? $"{t.RttMilliseconds.Value:0.00} ms (round-trip ping)"
            : "— ms (round-trip ping)";
    }

    private void RenderControllerSnapshot(ControllerSnapshot s)
    {
        ValBitmask.Text = $"MASK {s.BitmaskHex()}";

        SetIndicator(IndA, s.IsPressed(XboxButtons.A));
        SetIndicator(IndB, s.IsPressed(XboxButtons.B));
        SetIndicator(IndX, s.IsPressed(XboxButtons.X));
        SetIndicator(IndY, s.IsPressed(XboxButtons.Y));
        SetIndicator(IndLb, s.IsPressed(XboxButtons.LB));
        SetIndicator(IndRb, s.IsPressed(XboxButtons.RB));
        SetIndicator(IndL3, s.IsPressed(XboxButtons.L3));
        SetIndicator(IndR3, s.IsPressed(XboxButtons.R3));
        SetIndicator(IndView, s.IsPressed(XboxButtons.View));
        SetIndicator(IndMenu, s.IsPressed(XboxButtons.Menu));
        SetIndicator(IndGuide, s.GuidePressed);
        SetIndicator(IndDpadUp, s.IsPressed(XboxButtons.DpadUp));
        SetIndicator(IndDpadDown, s.IsPressed(XboxButtons.DpadDown));
        SetIndicator(IndDpadLeft, s.IsPressed(XboxButtons.DpadLeft));
        SetIndicator(IndDpadRight, s.IsPressed(XboxButtons.DpadRight));
        ValDpadDir.Text = $"D-PAD: {s.DpadDirectionLabel()}";

        BarLt.Value = s.LeftTrigger;
        ValLtNum.Text = $"{s.LeftTrigger} / 255";
        BarRt.Value = s.RightTrigger;
        ValRtNum.Text = $"{s.RightTrigger} / 255";

        ValLeftStickCoords.Text = $"X:{s.LeftStickX,7}   Y:{s.LeftStickY,7}";
        ValRightStickCoords.Text = $"X:{s.RightStickX,7}   Y:{s.RightStickY,7}";
        PositionStickDot(DotLeftStick, s.LeftStickX, s.LeftStickY);
        PositionStickDot(DotRightStick, s.RightStickX, s.RightStickY);
    }

    private void SetIndicator(Border indicator, bool active)
    {
        indicator.Background = active ? _activeBg : _inactiveBg;
        indicator.BorderBrush = active ? _activeBorder : _inactiveBorder;
    }

    private static void PositionStickDot(UIElement dot, short axisX, short axisY)
    {
        double nx = axisX >= 0 ? axisX / 32767.0 : axisX / 32768.0;
        double ny = axisY >= 0 ? axisY / 32767.0 : axisY / 32768.0;
        const double center = 70.0;
        const double radius = 56.0;
        const double halfDot = 9.0;

        Canvas.SetLeft(dot, center + nx * radius - halfDot);
        Canvas.SetTop(dot, center - ny * radius - halfDot);
    }
}
