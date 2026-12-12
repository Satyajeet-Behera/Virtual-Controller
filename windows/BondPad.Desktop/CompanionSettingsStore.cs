using System.IO;
using System.Text.Json;
using BondPad.Networking;
using BondPad.VirtualGamepad;

namespace BondPad.Desktop;

public sealed record CompanionSettings(
    TransportKind PreferredTransport = TransportKind.Usb,
    bool AutoFailoverEnabled = false,
    bool AutoReconnectUsb = false,
    int DefaultUsbPort = 39421,
    double LeftStickDeadZone = 0.0,
    double RightStickDeadZone = 0.0,
    double LeftStickSensitivity = 1.0,
    double RightStickSensitivity = 1.0,
    double LeftCenterOffsetX = 0.0,
    double LeftCenterOffsetY = 0.0,
    double RightCenterOffsetX = 0.0,
    double RightCenterOffsetY = 0.0,
    bool InvertLeftStickX = false,
    bool InvertLeftStickY = false,
    bool InvertRightStickX = false,
    bool InvertRightStickY = false,
    bool SmoothingEnabled = false,
    double SmoothingAlpha = 0.35,
    bool ForwardGuideToXUsbBit = false)
{
    public ControllerMappingOptions ToMappingOptions() => new(
        LeftStickDeadZone: LeftStickDeadZone,
        RightStickDeadZone: RightStickDeadZone,
        InvertLeftStickX: InvertLeftStickX,
        InvertLeftStickY: InvertLeftStickY,
        InvertRightStickX: InvertRightStickX,
        InvertRightStickY: InvertRightStickY,
        ForwardGuideToXUsbBit: ForwardGuideToXUsbBit,
        LeftStickSensitivity: LeftStickSensitivity,
        RightStickSensitivity: RightStickSensitivity,
        LeftCenterOffsetX: LeftCenterOffsetX,
        LeftCenterOffsetY: LeftCenterOffsetY,
        RightCenterOffsetX: RightCenterOffsetX,
        RightCenterOffsetY: RightCenterOffsetY,
        SmoothingEnabled: SmoothingEnabled,
        SmoothingAlpha: SmoothingAlpha);

    public CompanionSettings WithMappingOptions(ControllerMappingOptions m) => this with
    {
        LeftStickDeadZone = m.LeftStickDeadZone,
        RightStickDeadZone = m.RightStickDeadZone,
        InvertLeftStickX = m.InvertLeftStickX,
        InvertLeftStickY = m.InvertLeftStickY,
        InvertRightStickX = m.InvertRightStickX,
        InvertRightStickY = m.InvertRightStickY,
        ForwardGuideToXUsbBit = m.ForwardGuideToXUsbBit,
        LeftStickSensitivity = m.LeftStickSensitivity,
        RightStickSensitivity = m.RightStickSensitivity,
        LeftCenterOffsetX = m.LeftCenterOffsetX,
        LeftCenterOffsetY = m.LeftCenterOffsetY,
        RightCenterOffsetX = m.RightCenterOffsetX,
        RightCenterOffsetY = m.RightCenterOffsetY,
        SmoothingEnabled = m.SmoothingEnabled,
        SmoothingAlpha = m.SmoothingAlpha
    };
}

/// <summary>
/// Persists BOND PAD Companion calibration and connection preferences safely in
/// %LocalAppData%\BondPad\settings.json (never stores pairing codes or secrets).
/// </summary>
public sealed class CompanionSettingsStore
{
    private static readonly JsonSerializerOptions JsonOptions = new() { WriteIndented = true };

    public string SettingsFilePath { get; }

    public CompanionSettingsStore(string? customDirectory = null)
    {
        string baseDir = customDirectory
            ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "BondPad");
        SettingsFilePath = Path.Combine(baseDir, "settings.json");
    }

    public CompanionSettings Load()
    {
        try
        {
            if (!File.Exists(SettingsFilePath)) return new CompanionSettings();
            string json = File.ReadAllText(SettingsFilePath);
            return JsonSerializer.Deserialize<CompanionSettings>(json) ?? new CompanionSettings();
        }
        catch
        {
            return new CompanionSettings();
        }
    }

    public (bool Saved, string Message) Save(CompanionSettings settings)
    {
        try
        {
            string? dir = Path.GetDirectoryName(SettingsFilePath);
            if (!string.IsNullOrWhiteSpace(dir))
            {
                Directory.CreateDirectory(dir);
            }
            string json = JsonSerializer.Serialize(settings, JsonOptions);
            File.WriteAllText(SettingsFilePath, json);
            return (true, $"Settings saved to {SettingsFilePath}");
        }
        catch (Exception ex)
        {
            return (false, $"Failed to save settings: {ex.Message}");
        }
    }
}
