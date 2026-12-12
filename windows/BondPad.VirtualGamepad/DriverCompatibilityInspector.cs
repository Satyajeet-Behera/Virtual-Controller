using System.Diagnostics;
using System.Runtime.InteropServices;

namespace BondPad.VirtualGamepad;

/// <summary>
/// Inspects Windows OS environment, architecture, ViGEmBus driver installation, driver version,
/// pending-reboot hints, and ViGEmClient.dll availability without elevation, external NuGet
/// dependencies, or silent downloads.
/// </summary>
public static class DriverCompatibilityInspector
{
    public const string ViGEmOfficialRepoUrl = "https://github.com/nefarius/ViGEmBus";
    public const string ViGEmBackendId = "vigembus-x360-legacy";
    public const string ViGEmDisplayName = "ViGEmBus (Legacy Optional Xbox 360 Backend)";

    public const string VhfBackendId = "microsoft-vhf-future";
    public const string VhfDisplayName = "Microsoft Virtual HID Framework (VHF — Future KMDF Backend)";

    private static readonly IntPtr HKeyLocalMachine = new(unchecked((int)0x80000002));
    private const uint KeyRead = 0x20019;
    private const int ErrorSuccess = 0;

    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern int RegOpenKeyExW(
        IntPtr hKey,
        string subKey,
        uint ulOptions,
        uint samDesired,
        out IntPtr phkResult);

    [DllImport("advapi32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern int RegQueryValueExW(
        IntPtr hKey,
        string? valueName,
        IntPtr reserved,
        out uint type,
        byte[]? data,
        ref uint dataLength);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern int RegCloseKey(IntPtr hKey);

    public static DriverCompatibilityReport InspectViGEm(bool userConsentGranted)
    {
        string osDesc = RuntimeInformation.OSDescription.Trim();
        string procArch = RuntimeInformation.ProcessArchitecture.ToString();
        string osArch = RuntimeInformation.OSArchitecture.ToString();

        if (!OperatingSystem.IsWindows())
        {
            return new DriverCompatibilityReport(
                DriverName: ViGEmDisplayName,
                BackendId: ViGEmBackendId,
                IsLegacyDiscontinued: true,
                OfficialSourceUrl: ViGEmOfficialRepoUrl,
                OsDescription: osDesc,
                ProcessArchitecture: procArch,
                OsArchitecture: osArch,
                InstallStatus: DriverInstallStatus.Unsupported,
                DriverServiceFound: false,
                DriverDeviceInterfacePresent: false,
                DriverVersion: "N/A",
                ClientLibraryPresent: false,
                ClientLibraryPath: string.Empty,
                ClientLibraryStatus: "Windows-only native library (ViGEmClient.dll).",
                RequiresExplicitUserConsent: true,
                UserConsentGranted: userConsentGranted,
                IsCompatible: false,
                CanCreateVirtualController: false,
                CompatibilitySummary: "Virtual Xbox controller emulation requires Windows 10 or Windows 11.",
                RecommendedAction: "Run BOND PAD Companion on a Windows 10/11 PC.");
        }

        // 1. Inspect ViGEmBus kernel service & driver binary metadata via read-only Registry / System32 lookup.
        var driverProbe = ProbeWindowsViGEmDriver();

        // 2. Inspect ViGEmClient.dll availability & matching process architecture.
        var (nativeLib, resolvedLibPath, libStatus) = ViGEmNativeLibrary.TryLoad();
        bool clientLibPresent = nativeLib is not null;

        // 3. If ViGEmClient.dll loaded, perform a non-destructive bus connect probe to verify
        //    the kernel bus device interface is active and responds without version mismatch.
        bool busDeviceResponding = false;
        string? busProbeError = null;
        bool versionMismatch = false;

        if (nativeLib is not null)
        {
            using (nativeLib)
            {
                IntPtr probeHandle = nativeLib.Alloc();
                if (probeHandle != IntPtr.Zero)
                {
                    try
                    {
                        var err = nativeLib.Connect(probeHandle);
                        if (ViGEmNativeLibrary.IsSuccess(err))
                        {
                            busDeviceResponding = true;
                            nativeLib.Disconnect(probeHandle);
                        }
                        else if (err == VigemError.BusVersionMismatch)
                        {
                            versionMismatch = true;
                            busProbeError = ViGEmNativeLibrary.DescribeError(err);
                        }
                        else
                        {
                            busProbeError = ViGEmNativeLibrary.DescribeError(err);
                        }
                    }
                    finally
                    {
                        nativeLib.Free(probeHandle);
                    }
                }
            }
        }

        DriverInstallStatus installStatus;
        string summary;
        string action;

        if (versionMismatch)
        {
            installStatus = DriverInstallStatus.Unsupported;
            summary = busProbeError ?? "ViGEmBus driver version mismatch with ViGEmClient.dll.";
            action = "Install matching official ViGEmBus v1.22.0 and ViGEmClient.dll, then click Recheck Compatibility.";
        }
        else if (busDeviceResponding)
        {
            installStatus = DriverInstallStatus.Installed;
            summary = userConsentGranted
                ? $"ViGEmBus driver ({driverProbe.Version}) and ViGEmClient.dll ({procArch}) are active and ready."
                : $"ViGEmBus driver ({driverProbe.Version}) and ViGEmClient.dll ({procArch}) detected. Explicit user consent is required to enable this archived legacy backend.";
            action = userConsentGranted
                ? "Click CREATE VIRTUAL CONTROLLER to attach a virtual Xbox 360 gamepad."
                : "Open DRIVER DETAILS and approve the legacy ViGEmBus disclaimer before creating a virtual controller.";
        }
        else if (driverProbe.ServiceFound && !clientLibPresent)
        {
            installStatus = DriverInstallStatus.Unavailable;
            summary = $"ViGEmBus driver ({driverProbe.Version}) is installed in Windows, but ViGEmClient.dll ({procArch}) is missing.";
            action = $"Place the official {procArch} ViGEmClient.dll beside BondPad.Companion.exe (see docs/DRIVER_INSTALLATION.md), then recheck.";
        }
        else if (driverProbe.ServiceFound && clientLibPresent && !busDeviceResponding)
        {
            installStatus = driverProbe.PendingReboot ? DriverInstallStatus.NeedsRestart : DriverInstallStatus.Unavailable;
            summary = driverProbe.PendingReboot
                ? "ViGEmBus driver registry service exists, but Windows reports a pending restart before the bus device becomes active."
                : $"ViGEmBus service exists ({driverProbe.Version}), but the bus device did not respond: {busProbeError ?? "Bus unavailable."}";
            action = driverProbe.PendingReboot
                ? "Restart Windows to finish activating the ViGEmBus kernel driver, then recheck."
                : "Verify 'Nefarius Virtual Gamepad Emulation Bus' is enabled in Device Manager under System devices, or reboot Windows.";
        }
        else
        {
            installStatus = DriverInstallStatus.NotInstalled;
            summary = clientLibPresent
                ? "ViGEmClient.dll is present, but the ViGEmBus kernel driver is not installed on Windows."
                : "Neither the ViGEmBus kernel driver nor ViGEmClient.dll is installed on this PC.";
            action = $"Install ViGEmBus manually from {ViGEmOfficialRepoUrl} (administrator approval required), place {procArch} ViGEmClient.dll beside the app, and recheck.";
        }

        bool isCompatible = installStatus == DriverInstallStatus.Installed && clientLibPresent && busDeviceResponding;
        bool canCreate = isCompatible && userConsentGranted;

        return new DriverCompatibilityReport(
            DriverName: ViGEmDisplayName,
            BackendId: ViGEmBackendId,
            IsLegacyDiscontinued: true,
            OfficialSourceUrl: ViGEmOfficialRepoUrl,
            OsDescription: osDesc,
            ProcessArchitecture: procArch,
            OsArchitecture: osArch,
            InstallStatus: installStatus,
            DriverServiceFound: driverProbe.ServiceFound,
            DriverDeviceInterfacePresent: busDeviceResponding,
            DriverVersion: driverProbe.Version,
            ClientLibraryPresent: clientLibPresent,
            ClientLibraryPath: resolvedLibPath,
            ClientLibraryStatus: libStatus,
            RequiresExplicitUserConsent: true,
            UserConsentGranted: userConsentGranted,
            IsCompatible: isCompatible,
            CanCreateVirtualController: canCreate,
            CompatibilitySummary: summary,
            RecommendedAction: action);
    }

    public static DriverCompatibilityReport InspectVhfFuture()
    {
        return new DriverCompatibilityReport(
            DriverName: VhfDisplayName,
            BackendId: VhfBackendId,
            IsLegacyDiscontinued: false,
            OfficialSourceUrl: "https://learn.microsoft.com/en-us/windows-hardware/drivers/hid/virtual-hid-framework--vhf-",
            OsDescription: RuntimeInformation.OSDescription.Trim(),
            ProcessArchitecture: RuntimeInformation.ProcessArchitecture.ToString(),
            OsArchitecture: RuntimeInformation.OSArchitecture.ToString(),
            InstallStatus: DriverInstallStatus.NotInstalled,
            DriverServiceFound: false,
            DriverDeviceInterfacePresent: false,
            DriverVersion: "Not implemented (requires signed KMDF driver)",
            ClientLibraryPresent: false,
            ClientLibraryPath: string.Empty,
            ClientLibraryStatus: "Requires a future WHQL/EV-signed custom KMDF VHF HID source driver.",
            RequiresExplicitUserConsent: false,
            UserConsentGranted: false,
            IsCompatible: false,
            CanCreateVirtualController: false,
            CompatibilitySummary: "Architectural future backend placeholder. Microsoft VHF requires authoring, EV-signing, and WHQL-attestation of a kernel-mode driver.",
            RecommendedAction: "Select the legacy optional ViGEmBus backend for Phase 3 testing on Windows 10/11.");
    }

    private static (bool ServiceFound, string Version, bool PendingReboot) ProbeWindowsViGEmDriver()
    {
        bool serviceFound = false;
        string version = "Not installed";
        bool pendingReboot = false;

        try
        {
            if (TryOpenLocalMachineKey(@"SYSTEM\CurrentControlSet\Services\ViGEmBus", out IntPtr serviceKey))
            {
                serviceFound = true;
                try
                {
                    string? imagePath = TryReadRegistryString(serviceKey, "ImagePath");
                    string? resolvedSys = ResolveDriverSysPath(imagePath);
                    if (!string.IsNullOrEmpty(resolvedSys) && File.Exists(resolvedSys))
                    {
                        var fvi = FileVersionInfo.GetVersionInfo(resolvedSys);
                        if (!string.IsNullOrWhiteSpace(fvi.FileVersion))
                        {
                            version = fvi.FileVersion.Trim();
                        }
                        else if (!string.IsNullOrWhiteSpace(fvi.ProductVersion))
                        {
                            version = fvi.ProductVersion.Trim();
                        }
                    }

                    if (version == "Not installed")
                    {
                        version = "Installed (version metadata unavailable)";
                    }
                }
                finally
                {
                    RegCloseKey(serviceKey);
                }
            }

            if (TryOpenLocalMachineKey(
                @"SOFTWARE\Microsoft\Windows\CurrentVersion\Component Based Servicing\RebootPending",
                out IntPtr rebootKey))
            {
                pendingReboot = true;
                RegCloseKey(rebootKey);
            }
            else if (TryOpenLocalMachineKey(
                @"SYSTEM\CurrentControlSet\Control\Session Manager",
                out IntPtr smKey))
            {
                try
                {
                    uint size = 0;
                    if (RegQueryValueExW(smKey, "PendingFileRenameOperations", IntPtr.Zero, out _, null, ref size) == ErrorSuccess && size > 4)
                    {
                        pendingReboot = true;
                    }
                }
                finally
                {
                    RegCloseKey(smKey);
                }
            }
        }
        catch
        {
            // Never crash on restricted registry environments; report honestly.
        }

        return (serviceFound, version, pendingReboot);
    }

    private static bool TryOpenLocalMachineKey(string subKey, out IntPtr handle)
    {
        int rc = RegOpenKeyExW(HKeyLocalMachine, subKey, 0, KeyRead, out handle);
        return rc == ErrorSuccess && handle != IntPtr.Zero;
    }

    private static string? TryReadRegistryString(IntPtr keyHandle, string valueName)
    {
        uint size = 0;
        int rc = RegQueryValueExW(keyHandle, valueName, IntPtr.Zero, out uint type, null, ref size);
        if (rc != ErrorSuccess || size == 0 || (type != 1 && type != 2)) // REG_SZ or REG_EXPAND_SZ
        {
            return null;
        }

        byte[] buffer = new byte[size];
        rc = RegQueryValueExW(keyHandle, valueName, IntPtr.Zero, out _, buffer, ref size);
        if (rc != ErrorSuccess)
        {
            return null;
        }

        return System.Text.Encoding.Unicode.GetString(buffer, 0, (int)size).TrimEnd('\0');
    }

    private static string? ResolveDriverSysPath(string? imagePath)
    {
        if (string.IsNullOrWhiteSpace(imagePath))
        {
            string fallback = Path.Combine(Environment.SystemDirectory, "drivers", "ViGEmBus.sys");
            return File.Exists(fallback) ? fallback : null;
        }

        string cleaned = imagePath.Trim();
        if (cleaned.StartsWith(@"\SystemRoot\", StringComparison.OrdinalIgnoreCase))
        {
            string winDir = Environment.GetFolderPath(Environment.SpecialFolder.Windows);
            cleaned = Path.Combine(winDir, cleaned.Substring(@"\SystemRoot\".Length));
        }
        else if (cleaned.StartsWith("System32", StringComparison.OrdinalIgnoreCase))
        {
            string winDir = Environment.GetFolderPath(Environment.SpecialFolder.Windows);
            cleaned = Path.Combine(winDir, cleaned);
        }

        return cleaned;
    }
}
