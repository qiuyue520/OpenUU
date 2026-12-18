extern alias host;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using OpenUU.Host;
using OpenUU.Shared;
using host::OpenUU.Service;
using SleepPreventer = host::OpenUU.Shared.SleepPreventer;

// dotnet run --project apps/windows/Tests/DisplayPolicy -c Release
// Only the test thread makes a power request. No windows are shown, no
// input hooks are installed, and the running service is never contacted.
internal static class Program
{
    [DllImport("kernel32.dll")]
    private static extern uint SetThreadExecutionState(uint flags);
    private const uint Continuous = 0x80000000;

    private static void Check(bool pass, string reason)
    {
        if (!pass) throw new InvalidOperationException(reason);
    }

    private static void Power()
    {
        // Setting ES_CONTINUOUS alone returns the previous flags and clears them.
        // Use a fresh instance for each check, all on this single test thread.
        using (var host = new SleepPreventer())
        {
            host.SetEnabled(true);
            host.SetEnabled(true);
            uint previous = SetThreadExecutionState(Continuous);
            Check(previous == (Continuous | 1), $"Expected SYSTEM only, got 0x{previous:X}");
        }
        using (var host = new SleepPreventer())
        {
            host.SetEnabled(true);
            host.SetEnabled(false);
            Check(SetThreadExecutionState(Continuous) == Continuous, "Disable did not clear the request");
            host.SetEnabled(true);
        }
        Check(SetThreadExecutionState(Continuous) == Continuous, "Dispose did not clear the request");
        var old = JsonSerializer.Deserialize<ServiceHostConfigModel>("""{"PreventDisplaySleep":false}""")!;
        Check(!old.PreventSystemSleep, "Lost disabled preference during upgrade");
        var patch = JsonSerializer.Deserialize<ServiceHostConfigPatch>("""{"prevent_sleep":true}""")!;
        Check(patch.PreventSystemSleep == true, "Service cannot receive the new setting");
        var status = new ServiceHostStatusDto { PreventSystemSleep = false };
        Check(JsonSerializer.Serialize(status).Contains("\"prevent_sleep\":false"), "Missing sleep status");
        Console.WriteLine("PASS power request 0x80000001, release, legacy settings and service status");
    }

    private static void DesktopPointer()
    {
        var pixel = typeof(host::OpenUU.Host.InputInjector)
            .GetMethod("PrimaryScreenPixel", BindingFlags.Static | BindingFlags.NonPublic)!
            .CreateDelegate<Func<float, double, int, int>>();
        Check(pixel(-1f, 1, 1920) == 0, "Negative coordinate crossed the left edge");
        Check(pixel(768f, 1.25, 1920) == 960, "Incorrect scaling at 125% DPI");
        Check(pixel(1536f, 1.25, 1920) == 1919, "Right edge escaped the primary display");
        Check(pixel(719.9f, 1.5, 1080) == 1079, "Rounding crossed the bottom edge");
        Check(pixel(2048f, 2, 3840) == 3839, "Out-of-range input was not clamped");
        Check(pixel(50f, 1, 0) == 0, "Display switch reported an invalid size");
        Console.WriteLine("PASS primary desktop pointer edges and DPI conversion");
    }

    [STAThread]
    public static void Main()
    {
        Power();
        DesktopPointer();
        var guard = new LocalInputGuard();
        var cover = new PrivacyScreen(new PrivacyWallpaper(AppContext.BaseDirectory), guard);
        var client = new OpenUUBridge();
        const BindingFlags flags = BindingFlags.NonPublic | BindingFlags.Instance;
        void Tick() => typeof(PrivacyScreen).GetMethod("RefreshDesktop", flags)!.Invoke(cover, [false]);
        Grid Content() => (Grid)typeof(PrivacyScreen).GetMethod("CreateContent", flags)!.Invoke(cover, null)!;
        var grid = Content();
        Check(grid.Background == System.Windows.Media.Brushes.Black && grid.Children.Count == 1,
            "Default privacy background should be black with only the local status");
        var footer = (Border)grid.Children[0];
        var caption = (TextBlock)footer.Child;
        var text = new System.Windows.Documents.TextRange(caption.ContentStart, caption.ContentEnd).Text;
        Check(footer.VerticalAlignment == VerticalAlignment.Bottom && text.Contains("F12") && text.Contains("OpenUU"),
            $"Local exit instructions missing ({footer.VerticalAlignment}, {text})");
        cover.Connected(client);
        Win32Interop.Desktop = 1;
        cover.Request(true);
        Check(!client.Allowed && !cover.IsActive, "Host permission ignored");
        cover.UpdateSettings(true, "Local message");
        Check(Content().Children.Count == 2, "Custom message missing");
        foreach (int locked in new[] { 1, 2 })
        {
            Win32Interop.Desktop = locked;
            cover.Request(true);
            Check(client.Hint == "privacy.waiting" && !client.Active && client.Allowed, "Incorrect lock state");
            int count = client.Count;
            Tick();
            Check(client.Count == count, "Duplicate waiting event");
            cover.Request(false);
            Win32Interop.Desktop = 0;
            Tick();
            Check(client.Hint == "privacy.ready" && guard.Attempts == 0, "Cancel did not clear request");
        }
        Win32Interop.Desktop = 1;
        cover.Request(true);
        cover.Disconnected();
        Win32Interop.Desktop = 0;
        Tick();
        Check(guard.Attempts == 0, "Request survived disconnect");
        cover.Connected(client);
        Win32Interop.Desktop = 1;
        cover.Request(true);
        cover.UpdateSettings(false, "");
        cover.UpdateSettings(true, "");
        Win32Interop.Desktop = 0;
        Tick();
        Check(guard.Attempts == 0, "Request survived permission revocation");
        Win32Interop.Desktop = 2;
        cover.Request(true);
        cover.Connected(client);
        Win32Interop.Desktop = 0;
        Tick();
        Check(guard.Attempts == 0, "Request leaked into replacement session");
        Win32Interop.Desktop = 1;
        cover.Request(true);
        Win32Interop.Desktop = -1;
        Tick();
        Check(guard.Attempts == 0 && client.Hint == "privacy.waiting", "Transient desktop switch lost request");
        Win32Interop.Desktop = 0;
        Tick();
        Tick();
        Check(guard.Attempts == 1 && client.Hint == "privacy.failed" && !client.Active,
            "Unlock should attempt exactly once and report a failed guard honestly");
        cover.Disconnected();
        Console.WriteLine("PASS privacy layout, authorization, lock, cancel, disconnect, replacement and unlock");
    }
}

namespace OpenUU.Host
{
    internal sealed class LocalInputGuard
    {
        internal int Attempts;
        public void Start(Action dismiss, Action<Exception> error)
        {
            Attempts++;
            throw new InvalidOperationException("Simulated guard failure before showing a window");
        }
        public void Stop() { }
    }
}

namespace OpenUU.Shared
{
    internal sealed class OpenUUBridge
    {
        internal string Hint = "";
        internal int Count;
        internal bool Active, Allowed;
        public void SendHostScreenPowerState(bool supported, bool allowed, bool lan, bool active, string hint)
        {
            Count++;
            (Hint, Active, Allowed) = (hint, active, allowed);
        }
    }
    internal static class L10n
    {
        internal static string T(string key) => host::OpenUU.Shared.L10n.T(key);
    }
    internal class OpenUULogger
    {
        internal static readonly OpenUULogger Shared = new();
        public void Warn(string category, string message) => Console.WriteLine(message);
    }
    internal static class Win32Interop
    {
        internal static int Desktop;
        internal static int GetInputDesktopState(out string name) { name = ""; return Desktop; }
        internal const int GWL_EXSTYLE = -20;
        internal const uint WS_EX_TOOLWINDOW = 0, WS_EX_NOACTIVATE = 0, WS_EX_TRANSPARENT = 0,
            WS_EX_LAYERED = 0, SWP_NOACTIVATE = 0;
        internal static readonly IntPtr HWND_TOPMOST = IntPtr.Zero;
        internal static uint GetWindowLong(IntPtr h, int i) => throw new NotSupportedException();
        internal static int SetWindowLong(IntPtr h, int i, uint v) => throw new NotSupportedException();
        internal static bool SetWindowPos(IntPtr h, IntPtr a, int x, int y, int w, int b, uint f)
            => throw new NotSupportedException();
    }
}
