using System.Runtime.InteropServices;

namespace BondPad.VirtualGamepad;

/// <summary>
/// Independent OS-level Windows XInput reader using xinput1_4.dll (fallback xinput9_1_0.dll).
///
/// Used in the Calibration & Diagnostic UI to verify what Windows XInput ACTUALLY observes
/// in player slots 0..3 — completely independent of the Android TCP stream or backend submission.
/// </summary>
public sealed class XInputReadbackVerifier : IDisposable
{
    private const uint ErrorSuccess = 0;
    private const uint ErrorDeviceNotConnected = 1167;

    [StructLayout(LayoutKind.Sequential)]
    private struct NativeXInputState
    {
        public uint PacketNumber;
        public XUsbReport Gamepad;
    }

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    private delegate uint XInputGetStateDelegate(uint dwUserIndex, out NativeXInputState pState);

    private IntPtr _libHandle;
    private XInputGetStateDelegate? _getState;
    private bool _disposed;

    public bool IsAvailable => _getState is not null;
    public string LibraryName { get; private set; } = "Unavailable";

    public XInputReadbackVerifier()
    {
        if (!OperatingSystem.IsWindows())
        {
            LibraryName = "Non-Windows OS";
            return;
        }

        string[] candidates = ["xinput1_4.dll", "xinput9_1_0.dll", "xinput1_3.dll"];
        foreach (string dll in candidates)
        {
            if (NativeLibrary.TryLoad(dll, out IntPtr handle))
            {
                if (NativeLibrary.TryGetExport(handle, "XInputGetState", out IntPtr fnPtr))
                {
                    _libHandle = handle;
                    _getState = Marshal.GetDelegateForFunctionPointer<XInputGetStateDelegate>(fnPtr);
                    LibraryName = dll;
                    return;
                }
                NativeLibrary.Free(handle);
            }
        }
    }

    /// <summary>
    /// Reads live OS-level XInput state for a specific user slot (0..3).
    /// </summary>
    public XInputReadbackSnapshot ReadSlot(int userIndex)
    {
        if (userIndex is < 0 or > 3)
        {
            return XInputReadbackSnapshot.Unavailable(userIndex, "XInput user index must be 0..3.");
        }

        if (_disposed || _getState is null)
        {
            return XInputReadbackSnapshot.Unavailable(
                userIndex,
                OperatingSystem.IsWindows()
                    ? "Windows XInput DLL (xinput1_4.dll / xinput9_1_0.dll) could not be loaded."
                    : "XInput readback requires Windows 10/11.");
        }

        uint rc = _getState((uint)userIndex, out var state);
        if (rc == ErrorDeviceNotConnected)
        {
            return new XInputReadbackSnapshot(
                ApiAvailable: true,
                ApiLibraryName: LibraryName,
                UserIndex: userIndex,
                SlotConnected: false,
                PacketNumber: 0,
                Buttons: XInputButtons.None,
                LeftTrigger: 0,
                RightTrigger: 0,
                LeftStickX: 0,
                LeftStickY: 0,
                RightStickX: 0,
                RightStickY: 0,
                StatusMessage: $"XInput Slot {userIndex + 1}: Not connected");
        }

        if (rc != ErrorSuccess)
        {
            return XInputReadbackSnapshot.Unavailable(userIndex, $"XInputGetState returned Win32 error {rc}.");
        }

        return new XInputReadbackSnapshot(
            ApiAvailable: true,
            ApiLibraryName: LibraryName,
            UserIndex: userIndex,
            SlotConnected: true,
            PacketNumber: state.PacketNumber,
            Buttons: (XInputButtons)state.Gamepad.Buttons,
            LeftTrigger: state.Gamepad.LeftTrigger,
            RightTrigger: state.Gamepad.RightTrigger,
            LeftStickX: state.Gamepad.ThumbLX,
            LeftStickY: state.Gamepad.ThumbLY,
            RightStickX: state.Gamepad.ThumbRX,
            RightStickY: state.Gamepad.ThumbRY,
            StatusMessage: $"XInput Slot {userIndex + 1}: Active ({LibraryName}, pkt #{state.PacketNumber})");
    }

    /// <summary>
    /// Scans slots 0..3 and returns all currently connected Windows XInput slots.
    /// </summary>
    public IReadOnlyList<int> GetConnectedSlots()
    {
        var connected = new List<int>(4);
        for (int i = 0; i < 4; i++)
        {
            if (ReadSlot(i).SlotConnected)
            {
                connected.Add(i);
            }
        }
        return connected;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _getState = null;
        if (_libHandle != IntPtr.Zero)
        {
            NativeLibrary.Free(_libHandle);
            _libHandle = IntPtr.Zero;
        }
    }
}
