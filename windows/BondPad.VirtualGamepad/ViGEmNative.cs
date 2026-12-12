using System.Runtime.InteropServices;

namespace BondPad.VirtualGamepad;

/// <summary>
/// Verified native C API bindings for official nefarius/ViGEmClient (ViGEmClient.dll).
///
/// Reference headers:
///   https://github.com/nefarius/ViGEmClient/blob/master/include/ViGEm/Common.h
///   https://github.com/nefarius/ViGEmClient/blob/master/include/ViGEm/Client.h
///
/// Uses explicit NativeLibrary.TryLoad + TryGetExport rather than static [DllImport]
/// so a missing, wrong-architecture, or incompatible ViGEmClient.dll is reported cleanly
/// as a compatibility diagnostic instead of crashing the companion app.
/// </summary>
public enum VigemError : uint
{
    None = 0x20000000,
    BusNotFound = 0xE0000001,
    NoFreeSlot = 0xE0000002,
    InvalidTarget = 0xE0000003,
    RemovalFailed = 0xE0000004,
    AlreadyConnected = 0xE0000005,
    TargetUninitialized = 0xE0000006,
    TargetNotPluggedIn = 0xE0000007,
    BusVersionMismatch = 0xE0000008,
    BusAccessFailed = 0xE0000009,
    CallbackAlreadyRegistered = 0xE0000010,
    CallbackNotFound = 0xE0000011,
    BusAlreadyConnected = 0xE0000012,
    BusInvalidHandle = 0xE0000013,
    XUsbUserIndexOutOfRange = 0xE0000014,
    InvalidParameter = 0xE0000015,
    NotSupported = 0xE0000016,
    WinApi = 0xE0000017,
    TimedOut = 0xE0000018,
    IsDisposing = 0xE0000019
}

internal sealed class ViGEmNativeLibrary : IDisposable
{
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate IntPtr VigemAllocDelegate();

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate void VigemFreeDelegate(IntPtr vigem);

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate VigemError VigemConnectDelegate(IntPtr vigem);

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate void VigemDisconnectDelegate(IntPtr vigem);

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate IntPtr VigemTargetX360AllocDelegate();

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate void VigemTargetFreeDelegate(IntPtr target);

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate VigemError VigemTargetAddDelegate(IntPtr vigem, IntPtr target);

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate VigemError VigemTargetRemoveDelegate(IntPtr vigem, IntPtr target);

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate VigemError VigemTargetX360UpdateDelegate(IntPtr vigem, IntPtr target, XUsbReport report);

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    internal delegate VigemError VigemTargetX360GetUserIndexDelegate(IntPtr vigem, IntPtr target, out uint index);

    private IntPtr _libraryHandle;
    private bool _disposed;

    public string LoadedPath { get; }
    public VigemAllocDelegate Alloc { get; }
    public VigemFreeDelegate Free { get; }
    public VigemConnectDelegate Connect { get; }
    public VigemDisconnectDelegate Disconnect { get; }
    public VigemTargetX360AllocDelegate TargetX360Alloc { get; }
    public VigemTargetFreeDelegate TargetFree { get; }
    public VigemTargetAddDelegate TargetAdd { get; }
    public VigemTargetRemoveDelegate TargetRemove { get; }
    public VigemTargetX360UpdateDelegate TargetX360Update { get; }
    public VigemTargetX360GetUserIndexDelegate? TargetX360GetUserIndex { get; }

    private ViGEmNativeLibrary(
        IntPtr libraryHandle,
        string loadedPath,
        VigemAllocDelegate alloc,
        VigemFreeDelegate free,
        VigemConnectDelegate connect,
        VigemDisconnectDelegate disconnect,
        VigemTargetX360AllocDelegate targetX360Alloc,
        VigemTargetFreeDelegate targetFree,
        VigemTargetAddDelegate targetAdd,
        VigemTargetRemoveDelegate targetRemove,
        VigemTargetX360UpdateDelegate targetX360Update,
        VigemTargetX360GetUserIndexDelegate? targetX360GetUserIndex)
    {
        _libraryHandle = libraryHandle;
        LoadedPath = loadedPath;
        Alloc = alloc;
        Free = free;
        Connect = connect;
        Disconnect = disconnect;
        TargetX360Alloc = targetX360Alloc;
        TargetFree = targetFree;
        TargetAdd = targetAdd;
        TargetRemove = targetRemove;
        TargetX360Update = targetX360Update;
        TargetX360GetUserIndex = targetX360GetUserIndex;
    }

    public static bool IsSuccess(VigemError err) => err == VigemError.None;

    public static string DescribeError(VigemError err) => err switch
    {
        VigemError.None => "Success (VIGEM_ERROR_NONE)",
        VigemError.BusNotFound => "ViGEmBus kernel driver is not installed or its bus device is not running (VIGEM_ERROR_BUS_NOT_FOUND).",
        VigemError.NoFreeSlot => "No free virtual controller slot is available on ViGEmBus (VIGEM_ERROR_NO_FREE_SLOT).",
        VigemError.InvalidTarget => "Invalid virtual controller target handle (VIGEM_ERROR_INVALID_TARGET).",
        VigemError.RemovalFailed => "Failed to remove virtual controller target (VIGEM_ERROR_REMOVAL_FAILED).",
        VigemError.AlreadyConnected => "Virtual controller target is already attached (VIGEM_ERROR_ALREADY_CONNECTED).",
        VigemError.TargetUninitialized => "Virtual controller target is uninitialized (VIGEM_ERROR_TARGET_UNINITIALIZED).",
        VigemError.TargetNotPluggedIn => "Virtual controller target is not plugged in (VIGEM_ERROR_TARGET_NOT_PLUGGED_IN).",
        VigemError.BusVersionMismatch => "Installed ViGEmBus driver version does not match ViGEmClient.dll (VIGEM_ERROR_BUS_VERSION_MISMATCH).",
        VigemError.BusAccessFailed => "Access to ViGEmBus driver failed — check driver status or reboot Windows (VIGEM_ERROR_BUS_ACCESS_FAILED).",
        VigemError.BusAlreadyConnected => "Client handle is already connected to ViGEmBus (VIGEM_ERROR_BUS_ALREADY_CONNECTED).",
        VigemError.BusInvalidHandle => "Invalid ViGEmBus handle (VIGEM_ERROR_BUS_INVALID_HANDLE).",
        VigemError.XUsbUserIndexOutOfRange => "XInput user index out of range (0..3) (VIGEM_ERROR_XUSB_USERINDEX_OUT_OF_RANGE).",
        VigemError.NotSupported => "Operation not supported by installed ViGEmBus version (VIGEM_ERROR_NOT_SUPPORTED).",
        VigemError.TimedOut => "Timed out waiting for ViGEmBus response (VIGEM_ERROR_TIMED_OUT).",
        _ => $"ViGEmClient returned error 0x{(uint)err:X8} ({err})."
    };

    /// <summary>
    /// Searches standard application-local native paths first, then default Windows DLL search path.
    /// Never downloads or extracts native binaries automatically.
    /// </summary>
    public static IReadOnlyList<string> GetCandidateLibraryPaths()
    {
        string baseDir = AppContext.BaseDirectory;
        string archFolder = RuntimeInformation.ProcessArchitecture switch
        {
            Architecture.X64 => "win-x64",
            Architecture.X86 => "win-x86",
            Architecture.Arm64 => "win-arm64",
            _ => "win-x64"
        };

        return
        [
            Path.Combine(baseDir, "ViGEmClient.dll"),
            Path.Combine(baseDir, "native", archFolder, "ViGEmClient.dll"),
            Path.Combine(baseDir, "runtimes", archFolder, "native", "ViGEmClient.dll"),
            "ViGEmClient.dll"
        ];
    }

    public static (ViGEmNativeLibrary? Library, string ResolvedPath, string DiagnosticMessage) TryLoad()
    {
        if (!OperatingSystem.IsWindows())
        {
            return (null, string.Empty, "ViGEmClient.dll is Windows-only and cannot be loaded on this operating system.");
        }

        string? lastFailure = null;
        foreach (string candidate in GetCandidateLibraryPaths())
        {
            bool isAbsolute = Path.IsPathRooted(candidate);
            if (isAbsolute && !File.Exists(candidate))
            {
                continue;
            }

            try
            {
                if (NativeLibrary.TryLoad(candidate, out IntPtr handle))
                {
                    if (!TryBindExports(handle, candidate, out var lib, out string exportError))
                    {
                        NativeLibrary.Free(handle);
                        return (null, candidate, exportError);
                    }

                    return (lib, candidate, $"Loaded ViGEmClient.dll ({RuntimeInformation.ProcessArchitecture}) from '{candidate}'.");
                }
            }
            catch (BadImageFormatException)
            {
                lastFailure =
                    $"Found '{candidate}', but its CPU architecture does not match this process ({RuntimeInformation.ProcessArchitecture}). " +
                    $"Place the {RuntimeInformation.ProcessArchitecture} build of ViGEmClient.dll beside BondPad.Companion.exe.";
            }
            catch (Exception ex)
            {
                lastFailure = $"Failed to load '{candidate}': {ex.Message}";
            }
        }

        string missingMsg = lastFailure ??
            $"ViGEmClient.dll ({RuntimeInformation.ProcessArchitecture}) was not found beside BondPad.Companion.exe or on the Windows DLL search path.";
        return (null, string.Empty, missingMsg);
    }

    private static bool TryBindExports(
        IntPtr handle,
        string path,
        out ViGEmNativeLibrary? library,
        out string error)
    {
        library = null;
        if (!TryGetDelegate<VigemAllocDelegate>(handle, "vigem_alloc", out var alloc, out error) ||
            !TryGetDelegate<VigemFreeDelegate>(handle, "vigem_free", out var free, out error) ||
            !TryGetDelegate<VigemConnectDelegate>(handle, "vigem_connect", out var connect, out error) ||
            !TryGetDelegate<VigemDisconnectDelegate>(handle, "vigem_disconnect", out var disconnect, out error) ||
            !TryGetDelegate<VigemTargetX360AllocDelegate>(handle, "vigem_target_x360_alloc", out var x360Alloc, out error) ||
            !TryGetDelegate<VigemTargetFreeDelegate>(handle, "vigem_target_free", out var targetFree, out error) ||
            !TryGetDelegate<VigemTargetAddDelegate>(handle, "vigem_target_add", out var targetAdd, out error) ||
            !TryGetDelegate<VigemTargetRemoveDelegate>(handle, "vigem_target_remove", out var targetRemove, out error) ||
            !TryGetDelegate<VigemTargetX360UpdateDelegate>(handle, "vigem_target_x360_update", out var x360Update, out error))
        {
            return false;
        }

        // Optional export introduced in newer ViGEmClient releases.
        VigemTargetX360GetUserIndexDelegate? getUserIndex = null;
        if (NativeLibrary.TryGetExport(handle, "vigem_target_x360_get_user_index", out IntPtr idxPtr))
        {
            getUserIndex = Marshal.GetDelegateForFunctionPointer<VigemTargetX360GetUserIndexDelegate>(idxPtr);
        }

        library = new ViGEmNativeLibrary(
            handle,
            path,
            alloc!,
            free!,
            connect!,
            disconnect!,
            x360Alloc!,
            targetFree!,
            targetAdd!,
            targetRemove!,
            x360Update!,
            getUserIndex);
        error = string.Empty;
        return true;
    }

    private static bool TryGetDelegate<TDelegate>(
        IntPtr handle,
        string exportName,
        out TDelegate? result,
        out string error) where TDelegate : Delegate
    {
        if (NativeLibrary.TryGetExport(handle, exportName, out IntPtr ptr))
        {
            result = Marshal.GetDelegateForFunctionPointer<TDelegate>(ptr);
            error = string.Empty;
            return true;
        }

        result = null;
        error = $"ViGEmClient.dll is missing required C export '{exportName}'. Use an official ViGEmClient v1.17+ binary.";
        return false;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        if (_libraryHandle != IntPtr.Zero)
        {
            NativeLibrary.Free(_libraryHandle);
            _libraryHandle = IntPtr.Zero;
        }
    }
}
