using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Threading;
using OpenUU.Shared;
using Screen = System.Windows.Forms.Screen;
using Media = System.Windows.Media;
using Wpf = System.Windows.Controls;

namespace OpenUU.Host;

/// <summary>
/// Desktop-only privacy covers for an authenticated session. All operations run
/// on the host dispatcher. Physical input is blocked without changing Winlogon.
/// </summary>
internal sealed class PrivacyScreen
{
    private const uint ExcludeFromCapture = 0x11;
    private const int EmergencyKeyId = 0x4151;
    private readonly List<Window> _covers = new();
    private readonly LocalInputGuard _inputGuard;
    private readonly PrivacyWallpaper _wallpaper;
    private long _wallpaperRevision;
    private Media.ImageSource? _image;
    private readonly DispatcherTimer _monitor = new() { Interval = TimeSpan.FromSeconds(1) };
    private OpenUUBridge? _session;
    private bool _allowed;
    private bool _dismissed;
    private bool _waitingForDesktop;
    private string _message = "";
    private IntPtr _hotkeyHwnd;
    private System.Drawing.Rectangle[] _bounds = [];
    private static bool Supported => OperatingSystem.IsWindowsVersionAtLeast(10, 0, 19041);

    public PrivacyScreen(PrivacyWallpaper wallpaper, LocalInputGuard? inputGuard = null)
    {
        _wallpaper = wallpaper;
        _inputGuard = inputGuard ?? new LocalInputGuard();
        _monitor.Tick += (_, _) => RefreshDesktop();
    }

    private void LoadWallpaper()
    {
        _wallpaperRevision = _wallpaper.Revision;
        _image = _wallpaper.Load();
    }

    private void RefreshContent()
    {
        // Keep the same opaque windows and display affinities during edits.
        foreach (var cover in _covers) cover.Content = CreateContent();
    }

    public void UpdateSettings(bool allowed, string message)
    {
        if (_allowed == allowed && _message == message) return;
        _allowed = allowed;
        _message = message;
        if (!allowed) CloseAll();
        else RefreshContent();
        Publish();
    }

    public void Connected(OpenUUBridge bridge)
    {
        // A second client can replace a session without a disconnect notification.
        Disconnected();
        _session = bridge;
        _dismissed = false;
        Publish();
    }

    public void Disconnected()
    {
        _session = null;
        CloseAll();
    }

    internal bool IsActive => !_waitingForDesktop && _covers.Count != 0;

    private void Publish(bool failed = false)
    {
        _session?.SendHostScreenPowerState(Supported, _allowed && !_dismissed, false, IsActive,
            failed ? "privacy.failed" : _dismissed ? "privacy.local" :
            _waitingForDesktop ? "privacy.waiting" : IsActive ? "privacy.active" : "privacy.ready");
    }

    public void Request(bool enable)
    {
        if (_session == null) return;
        if (!enable || !Supported || !_allowed || _dismissed)
        {
            CloseAll();
            Publish();
            return;
        }
        RefreshDesktop(acknowledge: true);
    }

    private void RefreshDesktop(bool acknowledge = false)
    {
        if (_session == null || !_allowed || _dismissed || (!acknowledge && !_monitor.IsEnabled))
            return;
        try
        {
            // Never attach to Winlogon. Keep an existing cover on Default through a
            // lock or UAC prompt. A new request waits without installing input hooks.
            int desktop = Win32Interop.GetInputDesktopState(out _);
            if (desktop is 1 or 2)
            {
                if (!_waitingForDesktop)
                {
                    _waitingForDesktop = true;
                    _monitor.Interval = TimeSpan.FromMilliseconds(200);
                    _monitor.Start();
                    acknowledge = true;
                }
                if (acknowledge) Publish();
                return;
            }
            if (desktop != 0)
            {
                // A transient lookup failure during a desktop switch must not
                // remove the cover or cancel an already accepted request.
                if (_monitor.IsEnabled)
                {
                    if (acknowledge) Publish();
                    return;
                }
                throw new InvalidOperationException("Could not determine the active desktop.");
            }

            if (_waitingForDesktop)
            {
                _waitingForDesktop = false;
                _monitor.Interval = TimeSpan.FromSeconds(1);
                acknowledge = true;
            }
            var displays = Screen.AllScreens.Select(screen => screen.Bounds).ToArray();
            if (_covers.Count != 0 && _bounds.SequenceEqual(displays))
            {
                if (_wallpaperRevision != _wallpaper.Revision)
                {
                    LoadWallpaper();
                    RefreshContent();
                }
                if (acknowledge) Publish();
                return;
            }
            CloseAll();
            _bounds = displays;
            if (_bounds.Length == 0) throw new InvalidOperationException("No display available.");
            LoadWallpaper();
            _inputGuard.Start(DismissLocally, OnInputGuardFailure);
            foreach (var bounds in _bounds)
            {
                var cover = CreateCover();
                _covers.Add(cover);
                var hwnd = new WindowInteropHelper(cover).EnsureHandle();
                var styles = Win32Interop.GetWindowLong(hwnd, Win32Interop.GWL_EXSTYLE);
                // Keep the visible cover out of application focus and pointer hit testing.
                Win32Interop.SetWindowLong(hwnd, Win32Interop.GWL_EXSTYLE,
                    styles | Win32Interop.WS_EX_TOOLWINDOW | Win32Interop.WS_EX_NOACTIVATE |
                    Win32Interop.WS_EX_TRANSPARENT | Win32Interop.WS_EX_LAYERED);
                if (!SetWindowDisplayAffinity(hwnd, ExcludeFromCapture))
                    throw new InvalidOperationException("Display affinity unavailable.");
                if (_hotkeyHwnd == IntPtr.Zero)
                {
                    HwndSource.FromHwnd(hwnd)!.AddHook(HandleMessage);
                    // Ctrl+Alt+Shift+F12. Do not cover anything without a working local exit.
                    if (!RegisterHotKey(hwnd, EmergencyKeyId, 0x4007, 0x7B))
                        throw new InvalidOperationException("Local emergency shortcut unavailable.");
                    _hotkeyHwnd = hwnd;
                }
                cover.Show();
                if (!Win32Interop.SetWindowPos(hwnd, Win32Interop.HWND_TOPMOST,
                    bounds.X, bounds.Y, bounds.Width, bounds.Height, Win32Interop.SWP_NOACTIVATE)
                    || !GetWindowDisplayAffinity(hwnd, out uint affinity) || affinity != ExcludeFromCapture)
                    throw new InvalidOperationException("Could not position or verify the privacy screen.");
                cover.Closed += OnCoverClosed;
            }
            _monitor.Start();
            Publish();
        }
        catch (Exception e)
        {
            CloseAll();
            OpenUULogger.Shared.Warn("PRIVACY", e.Message);
            Publish(failed: true);
        }
    }

    private Wpf.Grid CreateContent()
    {
        var grid = new Wpf.Grid
        {
            Background = _image == null ? Media.Brushes.Black :
                new Media.ImageBrush(_image) { Stretch = Media.Stretch.UniformToFill }
        };
        // Leave the wallpaper unobstructed. Only the local user's own message
        // belongs in the center. Keep the session notice and exit visible below.
        var backing = _image == null ? null : new Media.SolidColorBrush(Media.Color.FromArgb(205, 12, 15, 20));
        if (!string.IsNullOrWhiteSpace(_message))
        {
            grid.Children.Add(new Wpf.Border
            {
                HorizontalAlignment = System.Windows.HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
                MaxWidth = 560, Margin = new Thickness(18, 8, 18, 80),
                CornerRadius = new CornerRadius(12), Background = backing, Padding = new Thickness(20, 12, 20, 12),
                Child = new Wpf.TextBlock
                {
                    Text = _message, FontSize = 18, Foreground = Media.Brushes.Gainsboro,
                    TextWrapping = TextWrapping.Wrap, TextAlignment = TextAlignment.Center
                }
            });
        }
        var caption = new Wpf.TextBlock
        {
            TextAlignment = TextAlignment.Center, TextWrapping = TextWrapping.Wrap,
            Foreground = new Media.SolidColorBrush(Media.Color.FromRgb(163, 174, 188)),
            FontSize = 13, LineHeight = 21
        };
        caption.Inlines.Add(new System.Windows.Documents.Run("OpenUU  ·  " + L10n.T("privacy.connected"))
        {
            FontSize = 14, Foreground = Media.Brushes.LightGray
        });
        caption.Inlines.Add(new System.Windows.Documents.LineBreak());
        caption.Inlines.Add(L10n.T("privacy.dismiss"));
        grid.Children.Add(new Wpf.Border
        {
            HorizontalAlignment = System.Windows.HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Bottom, Margin = new Thickness(12, 0, 12, 24),
            Padding = new Thickness(18, 8, 18, 8), CornerRadius = new CornerRadius(10),
            Background = backing, Child = caption
        });
        return grid;
    }

    private Window CreateCover()
    {
        return new Window
        {
            Title = "OpenUU  ·  " + L10n.T("privacy.connected"),
            WindowStyle = WindowStyle.None, ResizeMode = ResizeMode.NoResize,
            WindowStartupLocation = WindowStartupLocation.Manual, Left = -32000, Top = -32000,
            Width = 1, Height = 1, Topmost = true, AllowsTransparency = true,
            ShowActivated = false, ShowInTaskbar = false, Focusable = false, IsHitTestVisible = false,
            Background = Media.Brushes.Black,
            Content = CreateContent()
        };
    }

    private void DismissLocally()
    {
        _dismissed = true;
        CloseAll();
        Publish();
    }

    private void OnInputGuardFailure(Exception error)
    {
        CloseAll();
        OpenUULogger.Shared.Warn("PRIVACY", $"Input guard closed the privacy screen: {error.Message}");
        Publish(failed: true);
    }

    private IntPtr HandleMessage(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg != 0x0312 || wParam.ToInt32() != EmergencyKeyId) return IntPtr.Zero;
        handled = true;
        DismissLocally();
        return IntPtr.Zero;
    }

    private void OnCoverClosed(object? sender, EventArgs args)
    {
        if (sender is Window cover)
        {
            cover.Closed -= OnCoverClosed;
            _covers.Remove(cover);
        }
        // A failed or replaced secondary display must not release input or the
        // remaining privacy covers.
        if (_covers.Count > 0)
        {
            Publish();
            return;
        }
        _dismissed = true;
        CloseAll();
        Publish();
    }

    private void CloseAll()
    {
        // Unhook first so a partially closed cover cannot leave physical input blocked.
        _inputGuard.Stop();
        _monitor.Stop();
        _waitingForDesktop = false;
        _monitor.Interval = TimeSpan.FromSeconds(1);
        if (_hotkeyHwnd != IntPtr.Zero)
        {
            UnregisterHotKey(_hotkeyHwnd, EmergencyKeyId);
            _hotkeyHwnd = IntPtr.Zero;
        }
        foreach (var cover in _covers)
        {
            cover.Closed -= OnCoverClosed;
            cover.Close();
        }
        _covers.Clear();
        _image = null;
    }

    [DllImport("user32.dll")]
    private static extern bool SetWindowDisplayAffinity(IntPtr hwnd, uint affinity);
    [DllImport("user32.dll")]
    private static extern bool GetWindowDisplayAffinity(IntPtr hwnd, out uint affinity);
    [DllImport("user32.dll")]
    private static extern bool RegisterHotKey(IntPtr hwnd, int id, uint modifiers, uint key);
    [DllImport("user32.dll")]
    private static extern bool UnregisterHotKey(IntPtr hwnd, int id);
}
