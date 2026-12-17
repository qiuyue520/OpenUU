using System.Runtime.InteropServices;
using OpenUU.Shared;

namespace OpenUU.Host;

/// <summary>
/// Suppresses physical keyboard and mouse events while a privacy cover is active.
/// Injected input remains available to the authenticated remote session.
/// </summary>
internal sealed class LocalInputGuard : IDisposable
{
    private const int WhKeyboardLl = 13;
    private const int WhMouseLl = 14;
    private const int WmKeydown = 0x0100;
    private const int WmKeyup = 0x0101;
    private const int WmSyskeydown = 0x0104;
    private const int WmSyskeyup = 0x0105;
    private const uint LlkhfInjected = 0x00000010;
    private const uint LlmhfInjected = 0x00000001;
    private const int VkControl = 0x11;
    private const int VkMenu = 0x12;
    private const int VkShift = 0x10;
    private const int VkLcontrol = 0xA2;
    private const int VkRcontrol = 0xA3;
    private const int VkLmenu = 0xA4;
    private const int VkRmenu = 0xA5;
    private const int VkLshift = 0xA0;
    private const int VkRshift = 0xA1;
    private const int VkF12 = 0x7B;
    private readonly object _sync = new();
    private readonly HashSet<uint> _physicalModifiers = new(9);
    private readonly NativeMethods.HookProc _keyboardCallback;
    private readonly NativeMethods.HookProc _mouseCallback;
    private Action? _onEmergencyExit;
    private Action<Exception>? _onFailure;
    private IntPtr _keyboardHook;
    private IntPtr _mouseHook;
    private bool _enabled;
    private bool _emergencyDown;

    internal LocalInputGuard(NativeMethods.Api? native = null)
    {
        Native = native ?? new NativeMethods.Win32Api();
        _keyboardCallback = KeyboardHook;
        _mouseCallback = MouseHook;
    }

    internal NativeMethods.Api Native { get; }
    internal bool IsEnabled => _enabled;
    internal bool HasEmergencyKeyDown => _emergencyDown;

    public void Start(Action onEmergencyExit, Action<Exception> onFailure)
    {
        lock (_sync)
        {
            if (_enabled) return;
            _onEmergencyExit = onEmergencyExit ?? throw new ArgumentNullException(nameof(onEmergencyExit));
            _onFailure = onFailure ?? throw new ArgumentNullException(nameof(onFailure));
            _emergencyDown = false;
            try
            {
                // Install both hooks before covering the desktop. Failure closes the cover.
                _keyboardHook = Native.SetWindowsHookEx(WhKeyboardLl, _keyboardCallback, IntPtr.Zero, 0);
                if (_keyboardHook == IntPtr.Zero)
                    throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
                _mouseHook = Native.SetWindowsHookEx(WhMouseLl, _mouseCallback, IntPtr.Zero, 0);
                if (_mouseHook == IntPtr.Zero)
                    throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
                _enabled = true;
            }
            catch
            {
                RemoveHooks();
                _onEmergencyExit = null;
                _onFailure = null;
                throw;
            }
        }
    }

    public void Stop()
    {
        lock (_sync)
        {
            RemoveHooks();
            _enabled = false;
            _physicalModifiers.Clear();
            _emergencyDown = false;
            _onEmergencyExit = null;
            _onFailure = null;
        }
    }

    public void Dispose() => Stop();

    private void RemoveHooks()
    {
        if (_keyboardHook != IntPtr.Zero)
        {
            if (!Native.UnhookWindowsHookEx(_keyboardHook))
                OpenUULogger.Shared.Warn("PRIVACY", $"Could not remove keyboard hook: {Marshal.GetLastWin32Error()}");
            _keyboardHook = IntPtr.Zero;
        }
        if (_mouseHook != IntPtr.Zero)
        {
            if (!Native.UnhookWindowsHookEx(_mouseHook))
                OpenUULogger.Shared.Warn("PRIVACY", $"Could not remove mouse hook: {Marshal.GetLastWin32Error()}");
            _mouseHook = IntPtr.Zero;
        }
    }

    private IntPtr KeyboardHook(int code, IntPtr wParam, IntPtr lParam)
    {
        if (code < 0 || !_enabled) return Native.CallNextHookEx(_keyboardHook, code, wParam, lParam);
        var data = Marshal.PtrToStructure<NativeMethods.Kbdllhookstruct>(lParam);
        // Windows sets LLKHF_INJECTED for SendInput, including remote Ctrl/Shift state.
        if ((data.Flags & LlkhfInjected) != 0)
            return Native.CallNextHookEx(_keyboardHook, code, wParam, lParam);

        bool down = wParam == (IntPtr)WmKeydown || wParam == (IntPtr)WmSyskeydown;
        bool up = wParam == (IntPtr)WmKeyup || wParam == (IntPtr)WmSyskeyup;
        // Suppressed keystrokes can be absent from GetAsyncKeyState. Track the
        // physical modifiers here, keeping the two sides independent.
        if (data.VkCode is VkControl or VkLcontrol or VkRcontrol
            or VkMenu or VkLmenu or VkRmenu or VkShift or VkLshift or VkRshift)
        {
            if (down) _physicalModifiers.Add(data.VkCode);
            if (up) _physicalModifiers.Remove(data.VkCode);
        }
        if (down && data.VkCode == VkF12 && ModifierDown(VkControl, VkLcontrol, VkRcontrol)
            && ModifierDown(VkMenu, VkLmenu, VkRmenu) && ModifierDown(VkShift, VkLshift, VkRshift)
            && !_emergencyDown)
        {
            _emergencyDown = true;
            InvokeHandler(_onEmergencyExit);
            // The handler removes the hooks synchronously. Ignore this key's tail.
            return (IntPtr)1;
        }
        if (up && data.VkCode == VkF12) _emergencyDown = false;
        return (IntPtr)1;
    }

    private IntPtr MouseHook(int code, IntPtr wParam, IntPtr lParam)
    {
        if (code < 0 || !_enabled) return Native.CallNextHookEx(_mouseHook, code, wParam, lParam);
        var data = Marshal.PtrToStructure<NativeMethods.Msllhookstruct>(lParam);
        // LLMHF_INJECTED is 0x01. It differs from LLKHF_INJECTED (0x10).
        if ((data.Flags & LlmhfInjected) != 0)
            return Native.CallNextHookEx(_mouseHook, code, wParam, lParam);
        // Suppress movement as well as buttons and wheel, not merely hit testing.
        return (IntPtr)1;
    }

    private bool ModifierDown(uint generic, uint left, uint right) =>
        _physicalModifiers.Contains(generic) || _physicalModifiers.Contains(left) || _physicalModifiers.Contains(right);

    private void InvokeHandler(Action? handler)
    {
        try { handler?.Invoke(); }
        catch (Exception ex)
        {
            try { _onFailure?.Invoke(ex); } catch { }
            // An exception must not leave a locked-out desktop behind.
            Stop();
        }
    }

    internal static class NativeMethods
    {
        internal delegate IntPtr HookProc(int code, IntPtr wParam, IntPtr lParam);

        internal interface Api
        {
            IntPtr SetWindowsHookEx(int idHook, HookProc callback, IntPtr module, uint threadId);
            bool UnhookWindowsHookEx(IntPtr hook);
            IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr wParam, IntPtr lParam);
        }

        internal sealed class Win32Api : Api
        {
            public IntPtr SetWindowsHookEx(int idHook, HookProc callback, IntPtr module, uint threadId) =>
                SetWindowsHookExNative(idHook, callback, module, threadId);
            public bool UnhookWindowsHookEx(IntPtr hook) => UnhookWindowsHookExNative(hook);
            public IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr wParam, IntPtr lParam) =>
                CallNextHookExNative(hook, code, wParam, lParam);

            [DllImport("user32.dll", EntryPoint = "SetWindowsHookExW", SetLastError = true)]
            private static extern IntPtr SetWindowsHookExNative(int idHook, HookProc callback, IntPtr module, uint threadId);
            [DllImport("user32.dll", EntryPoint = "UnhookWindowsHookEx", SetLastError = true)]
            private static extern bool UnhookWindowsHookExNative(IntPtr hook);
            [DllImport("user32.dll", EntryPoint = "CallNextHookEx")]
            private static extern IntPtr CallNextHookExNative(IntPtr hook, int code, IntPtr wParam, IntPtr lParam);
        }

        [StructLayout(LayoutKind.Sequential)]
        internal struct Kbdllhookstruct
        {
            internal uint VkCode;
            internal uint ScanCode;
            internal uint Flags;
            internal uint Time;
            internal UIntPtr DwExtraInfo;
        }

        [StructLayout(LayoutKind.Sequential)]
        internal struct Msllhookstruct
        {
            internal Win32Interop.POINT Point;
            internal uint MouseData;
            internal uint Flags;
            internal uint Time;
            internal UIntPtr DwExtraInfo;
        }
    }
}
