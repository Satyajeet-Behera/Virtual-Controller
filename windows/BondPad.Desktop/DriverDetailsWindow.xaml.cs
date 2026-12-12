using System.Diagnostics;
using System.Windows;
using System.Windows.Media;
using BondPad.VirtualGamepad;

namespace BondPad.Desktop;

public partial class DriverDetailsWindow : Window
{
    private readonly VirtualControllerEngine _engine;
    private readonly ViGEmVirtualGamepadBackend _vigemBackend;
    private readonly VhfFutureBackend _vhfBackend;
    private bool _initializing = true;
    private string _activeSourceUrl = DriverCompatibilityInspector.ViGEmOfficialRepoUrl;

    private readonly SolidColorBrush _greenBrush = new(Color.FromRgb(0x5F, 0xE0, 0x87));
    private readonly SolidColorBrush _warnBrush = new(Color.FromRgb(0xEB, 0xC4, 0x6B));
    private readonly SolidColorBrush _dangerBrush = new(Color.FromRgb(0xF0, 0x8B, 0x84));

    public DriverDetailsWindow(
        VirtualControllerEngine engine,
        ViGEmVirtualGamepadBackend vigemBackend,
        VhfFutureBackend vhfBackend)
    {
        InitializeComponent();
        _engine = engine;
        _vigemBackend = vigemBackend;
        _vhfBackend = vhfBackend;

        RadViGEm.IsChecked = _engine.CurrentBackend.BackendId == _vigemBackend.BackendId;
        RadVhf.IsChecked = _engine.CurrentBackend.BackendId == _vhfBackend.BackendId;
        ChkApproveLegacy.IsChecked = _vigemBackend.UserConsentGranted;

        _initializing = false;
        RefreshReport();
    }

    private void BackendRadio_Changed(object sender, RoutedEventArgs e)
    {
        if (_initializing) return;
        if (RadViGEm.IsChecked == true)
        {
            _engine.SwitchBackend(_vigemBackend);
        }
        else if (RadVhf.IsChecked == true)
        {
            _engine.SwitchBackend(_vhfBackend);
        }
        RefreshReport();
    }

    private void ChkApproveLegacy_Changed(object sender, RoutedEventArgs e)
    {
        if (_initializing) return;
        _engine.SetLegacyUserConsent(ChkApproveLegacy.IsChecked == true);
        RefreshReport();
    }

    private void BtnRecheck_Click(object sender, RoutedEventArgs e)
    {
        RefreshReport();
    }

    private void BtnOpenRepo_Click(object sender, RoutedEventArgs e)
    {
        if (!Uri.TryCreate(_activeSourceUrl, UriKind.Absolute, out var uri) ||
            (uri.Scheme != Uri.UriSchemeHttps && uri.Scheme != Uri.UriSchemeHttp))
        {
            return;
        }

        try
        {
            Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, $"Could not open browser: {ex.Message}", "Open URL", MessageBoxButton.OK, MessageBoxImage.Information);
        }
    }

    private void BtnClose_Click(object sender, RoutedEventArgs e)
    {
        Close();
    }

    private void RefreshReport()
    {
        var report = _engine.RecheckDriverCompatibility();
        var status = _engine.CurrentBackend.GetBackendStatus();
        _activeSourceUrl = report.OfficialSourceUrl;

        ValDriverName.Text = report.DriverName;
        ValInstallStatus.Text = report.InstallStatus.ToString();
        ValInstallStatus.Foreground = report.InstallStatus == DriverInstallStatus.Installed ? _greenBrush : _dangerBrush;

        ValDriverVersion.Text = report.DriverVersion;
        ValArchitecture.Text = $"{report.OsDescription} | App: {report.ProcessArchitecture} | OS: {report.OsArchitecture}";
        ValClientDll.Text = report.ClientLibraryPresent
            ? $"Loaded ({report.ClientLibraryPath})"
            : report.ClientLibraryStatus;

        ValCompatStatus.Text = report.CanCreateVirtualController
            ? "Compatible & Approved"
            : report.IsCompatible
                ? "Compatible (Consent Required)"
                : "Not Ready";
        ValCompatStatus.Foreground = report.CanCreateVirtualController
            ? _greenBrush
            : report.IsCompatible ? _warnBrush : _dangerBrush;

        ValDeviceStatus.Text = status.ControllerCreated
            ? $"Connected{(status.AssignedXInputUserIndex.HasValue ? $" (XInput Slot {status.AssignedXInputUserIndex.Value + 1})" : "")}"
            : status.DeviceState.ToString();

        ValSourceUrl.Text = report.OfficialSourceUrl;
        ValSummary.Text = report.CompatibilitySummary;
        ValNextStep.Text = report.RecommendedAction;

        PanelConsent.Visibility = report.RequiresExplicitUserConsent ? Visibility.Visible : Visibility.Collapsed;
    }
}
