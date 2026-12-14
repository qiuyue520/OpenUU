using System.Diagnostics;

namespace OpenUU.Host;

using OpenUU.Shared;

/// <summary>
/// Captures a single Windows <c>HWND</c> (via DWM composition surface <c>PrintWindow(PW_RENDERFULLCONTENT)</c>)
/// or the primary monitor (via DXGI <c>IDXGIOutputDuplication</c> with GDI fallback), skips unchanged idle frames,
/// and encodes into low-latency Annex-B H.264 / HEVC via <c>openuu_win_media.dll</c>.
/// </summary>
public sealed record ClientStreamQualityConfig(
    uint Mode = 0, // 0=Auto or custom bitrate, 1=High, 2=Balanced, 3=Smooth, 4=Low, 5=Ultra, 6=Original
    int MaxLongEdge = 0,
    int MaxFps = 0,
    int MaxBitrateKbps = 0,
    bool PreferHevc = false,
    bool HevcUnsupported = false
)
{
    public bool IsCustom => Mode == 0 && MaxBitrateKbps > 0;
}

// Host-local relay limits. Client preferences survive both budget changes and P2P upgrades.
internal sealed record RelayStreamBudget(int MaxLongEdge, int MaxFps, int MaxBitrateKbps)
{
    public static RelayStreamBudget? FromEvent(ControlEventMessage evt)
    {
        uint edge = evt.MaxLongEdge ?? 0;
        uint fps = evt.MaxFps ?? 0;
        uint kbps = evt.MaxBitrateKbps ?? 0;
        if (edge == 0 || fps == 0 || kbps == 0) return null;
        return new((int)Math.Min(edge, 65534u), (int)Math.Min(fps, 60u), (int)Math.Min(kbps, 9500u));
    }
}

public sealed unsafe class ScreenCaptureEngine : IDisposable
{
    public delegate void EncodedFrameHandler(
        byte codec,
        byte flags,
        uint windowId,
        ulong ptsUs,
        ushort reportedWidth,
        ushort reportedHeight,
        ReadOnlySpan<byte> annexBData
    );

    public EncodedFrameHandler? OnEncodedFrame { get; set; }
    public Action? OnSecureDesktopBlocked { get; set; }

    private readonly object _sync = new();
    private CancellationTokenSource? _cts;
    private Task? _loopTask;

    private IntPtr _targetHwnd;
    private uint _targetWindowId;
    private bool _isFullDesktop;
    private bool _isFloatingPopover;

    private float _logicalWidth;
    private float _logicalHeight;
    private int _physicalWidth;
    private int _physicalHeight;
    private volatile int _baseFps = 45;
    private volatile bool _dynamicResolutionEnabled = true;
    private volatile StreamNetworkTier _networkTier = StreamNetworkTier.Lan;
    private volatile uint _linkRttMs;
    private volatile ClientStreamQualityConfig _clientQuality = new();
    private volatile RelayStreamBudget? _relayBudget;
    private volatile int _congestionLevel;
    private long _lastCongestionTickMs;
    private int _relayRecoveryPending;
    private const int RelayRecoveryCooldownMs = 3000;
    private volatile bool _streamPaused;
    private volatile bool _forceKeyframe = true;
    private volatile bool _reconfigRequested;

    public bool IsFloatingPopover => _isFloatingPopover;

    public void SetStreamPaused(bool paused)
    {
        bool wasPaused = _streamPaused;
        _streamPaused = paused;
        if (wasPaused && !paused)
            _forceKeyframe = true;
    }

    public uint LinkRttMs
    {
        get => _linkRttMs;
        // Auto dimensions are re-evaluated each frame. A change in RTT alone
        // must not restart an encoder with unchanged settings.
        set => _linkRttMs = value;
    }

    public ClientStreamQualityConfig ClientQuality
    {
        get => _clientQuality;
        set
        {
            if (_clientQuality != value)
            {
                if (_clientQuality.IsCustom != value.IsCustom)
                    _congestionLevel = Math.Min(_congestionLevel, 3);
                _clientQuality = value;
                _reconfigRequested = true;
                if (_relayBudget == null) _forceKeyframe = true;
            }
        }
    }

    internal RelayStreamBudget? RelayBudget
    {
        get => _relayBudget;
        set
        {
            if (_networkTier != StreamNetworkTier.WanRelay || _relayBudget == value) return;
            if (value != null) _congestionLevel = 0;
            _relayBudget = value;
        }
    }

    public void HandleCongestion()
    {
        bool relay = _networkTier == StreamNetworkTier.WanRelay;
        int maxLevel = _clientQuality.IsCustom ? 9 : 3;
        if (_relayBudget == null && !_isFloatingPopover && _congestionLevel < maxLevel)
        {
            _congestionLevel = Math.Min(maxLevel, _congestionLevel + 1);
        }
        long now = Environment.TickCount64;
        Interlocked.Exchange(ref _lastCongestionTickMs, now);
        // A dropped P-frame breaks the reference chain. Keep the request until we emit an IDR,
        // even when the desktop is static and no more congestion hints arrive.
        if (relay)
            Interlocked.Exchange(ref _relayRecoveryPending, 1);
        else
            _forceKeyframe = true;
    }

    public bool DynamicResolutionEnabled
    {
        get => _dynamicResolutionEnabled;
        set
        {
            if (_dynamicResolutionEnabled != value)
            {
                _dynamicResolutionEnabled = value;
                _reconfigRequested = true;
            }
        }
    }

    public StreamNetworkTier NetworkTier
    {
        get => _networkTier;
        set
        {
            if (_networkTier != value)
            {
                _networkTier = value;
                if (value != StreamNetworkTier.WanRelay) _relayBudget = null;
                _reconfigRequested = true;
            }
        }
    }

    public void SetTargetFps(int fps)
    {
        int clamped = Math.Clamp(fps, 24, 144);
        if (_baseFps != clamped)
        {
            _baseFps = clamped;
            _reconfigRequested = true;
        }
    }

    public void RequestKeyframe() => _forceKeyframe = true;

    public void UpdateWindowLogicalSize(float logicalW, float logicalH, int physicalW = 0, int physicalH = 0)
    {
        lock (_sync)
        {
            bool logChanged = MathF.Abs(logicalW - _logicalWidth) > 2f || MathF.Abs(logicalH - _logicalHeight) > 2f;
            bool physChanged = physicalW >= 48 && physicalH >= 32 &&
                               (Math.Abs(physicalW - _physicalWidth) > 2 || Math.Abs(physicalH - _physicalHeight) > 2);
            if (logChanged || physChanged)
            {
                _logicalWidth = MathF.Max(48f, logicalW);
                _logicalHeight = MathF.Max(32f, logicalH);
                if (physicalW >= 48 && physicalH >= 32)
                {
                    _physicalWidth = physicalW;
                    _physicalHeight = physicalH;
                }
                _reconfigRequested = true;
            }
        }
    }

    public void StartWindowCapture(ShareableWindowItem item, int fps)
    {
        Stop();
        lock (_sync)
        {
            _targetHwnd = item.Hwnd;
            _targetWindowId = item.WindowId;
            _isFullDesktop = false;
            _isFloatingPopover = item.IsPopup;
            _logicalWidth = MathF.Max(48f, item.LogicalWidth);
            _logicalHeight = MathF.Max(32f, item.LogicalHeight);
            _physicalWidth = Math.Max(64, item.PhysicalBounds.Width);
            _physicalHeight = Math.Max(48, item.PhysicalBounds.Height);
            _baseFps = Math.Clamp(fps, 24, 144);
            _forceKeyframe = true;
            _reconfigRequested = false;

            _cts = new CancellationTokenSource();
            var token = _cts.Token;
            _loopTask = Task.Factory.StartNew(
                () => CaptureLoop(token),
                token,
                TaskCreationOptions.LongRunning,
                TaskScheduler.Default
            );
        }
    }

    public (int ScreenW, int ScreenH) StartDesktopCapture(uint windowId, int fps)
    {
        Stop();
        int screenW = Math.Max(640, Win32Interop.GetSystemMetrics(Win32Interop.SM_CXSCREEN));
        int screenH = Math.Max(480, Win32Interop.GetSystemMetrics(Win32Interop.SM_CYSCREEN));
        double dpiScale = Win32Interop.GetDpiScale(IntPtr.Zero);
        if (dpiScale <= 0.1) dpiScale = 1.0;

        lock (_sync)
        {
            _targetHwnd = IntPtr.Zero;
            _targetWindowId = windowId;
            _isFullDesktop = true;
            _isFloatingPopover = false;
            _physicalWidth = screenW;
            _physicalHeight = screenH;
            _logicalWidth = (float)(screenW / dpiScale);
            _logicalHeight = (float)(screenH / dpiScale);
            _baseFps = Math.Clamp(fps, 24, 144);
            _forceKeyframe = true;
            _reconfigRequested = false;

            _cts = new CancellationTokenSource();
            var token = _cts.Token;
            _loopTask = Task.Factory.StartNew(
                () => CaptureLoop(token),
                token,
                TaskCreationOptions.LongRunning,
                TaskScheduler.Default
            );
        }

        return ((int)_logicalWidth, (int)_logicalHeight);
    }

    public void Stop()
    {
        CancellationTokenSource? cts;
        Task? task;
        lock (_sync)
        {
            cts = _cts;
            task = _loopTask;
            _cts = null;
            _loopTask = null;
        }
        if (cts != null)
        {
            cts.Cancel();
            try { task?.Wait(TimeSpan.FromMilliseconds(800)); }
            catch { }
            cts.Dispose();
        }
    }

    public void Dispose() => Stop();

    private (int EncW, int EncH, ushort ReportedW, ushort ReportedH) ComputeDimensions(
        float logW,
        float logH,
        int physW,
        int physH,
        StreamNetworkTier tier,
        bool dynRes,
        uint rttMs,
        int congLevel,
        ClientStreamQualityConfig q,
        RelayStreamBudget? budget
    )
    {
        int reportedW = Math.Max(2, ((int)MathF.Round(logW * 2.0f)) & ~1);
        int reportedH = Math.Max(2, ((int)MathF.Round(logH * 2.0f)) & ~1);

        int nativeW = Math.Max(64, (physW > 0 ? physW : (int)MathF.Round(logW)) & ~1);
        int nativeH = Math.Max(64, (physH > 0 ? physH : (int)MathF.Round(logH)) & ~1);

        int encW = nativeW;
        int encH = nativeH;
        float targetMaxPx = float.PositiveInfinity;

        if (_isFloatingPopover)
        {
            if (encW < 128 || encH < 128)
            {
                float popScale = MathF.Max(128f / encW, 128f / encH);
                encW = Math.Max(128, ((int)MathF.Ceiling(encW * popScale)) & ~1);
                encH = Math.Max(128, ((int)MathF.Ceiling(encH * popScale)) & ~1);
            }
        }
        else
        {
            // Only Auto chooses a starting resolution from the connection.
            // Explicit quality uses the same dimensions on LAN, direct WAN and relay.
            float nativeLongEdge = MathF.Max(nativeW, nativeH);
            targetMaxPx = q.Mode switch
            {
                0 when q.IsCustom => nativeLongEdge,
                1 => 2560f,
                2 => 1920f,
                3 => 1280f,
                4 => 960f,
                5 => 3840f,
                6 => nativeLongEdge,
                _ when !dynRes => nativeLongEdge,
                _ when congLevel >= 2 => 1280f,
                _ when congLevel == 1 => 1600f,
                _ => tier switch
                {
                    StreamNetworkTier.Lan => 3200f,
                    StreamNetworkTier.WanDirect => rttMs >= 140 ? 1280f : rttMs >= 65 ? 1600f : 2560f,
                    StreamNetworkTier.WanRelay => rttMs >= 260 ? 1280f : rttMs >= 160 ? 1600f : 1920f,
                    _ => 2560f
                }
            };

            if (q.MaxLongEdge > 0)
                targetMaxPx = MathF.Min(targetMaxPx, Math.Max(640, q.MaxLongEdge));
        }

        if (budget != null)
            targetMaxPx = MathF.Min(targetMaxPx, budget.MaxLongEdge);
        float maxPhysEdge = Math.Max(encW, encH);
        if (maxPhysEdge > targetMaxPx)
        {
            float scale = targetMaxPx / maxPhysEdge;
            encW = Math.Max(64, ((int)MathF.Round(encW * scale)) & ~1);
            encH = Math.Max(64, ((int)MathF.Round(encH * scale)) & ~1);
        }

        return (encW, encH, (ushort)Math.Min(65534, reportedW), (ushort)Math.Min(65534, reportedH));
    }

    private static int EffectiveFps(int baseFps, int congLevel, ClientStreamQualityConfig q)
    {
        if (q.MaxFps > 0)
            return Math.Clamp(q.MaxFps, 15, 144);

        // Legacy clients do not specify a frame rate independently of quality.
        int fps = Math.Clamp(baseFps, 15, 144);
        return q.Mode switch
        {
            1 => Math.Min(fps, 60),
            2 => Math.Min(fps, 45),
            3 => Math.Min(fps, 30),
            4 => Math.Min(fps, 24),
            _ => congLevel >= 2 ? Math.Min(fps, 24) : fps
        };
    }

    private static int CustomBitrate(int requestedBps, int deviceLimitBps, int congLevel)
    {
        // Start congestion backoff at the negotiated rate, even when a device
        // accepts a higher requested value than it can actually deliver.
        int usable = Math.Min(requestedBps, deviceLimitBps);
        return Math.Max(500_000, usable >> Math.Clamp(congLevel, 0, 9));
    }

    private static int ComputeBitrate(int width, int height, int fps, int congLevel, ClientStreamQualityConfig q)
    {
        // Bound the wire value before converting kbps to signed 32-bit bits/s.
        // Manual targets bypass the automatic pixels-per-frame estimate.
        int requested = StreamBitrateOptions.NormalizeKbps(q.MaxBitrateKbps) * 1000;
        if (q.IsCustom)
            return CustomBitrate(requested, int.MaxValue, congLevel);

        int bps = q.Mode switch
        {
            1 => 8_000_000,
            2 => 3_400_000,
            3 => 1_500_000,
            4 => 780_000,
            5 => 14_000_000,
            6 => 30_000_000,
            _ => (int)Math.Clamp((double)width * height * 4.2 * fps / 60.0, 1_500_000, 30_000_000)
        };
        if (q.MaxBitrateKbps > 0)
            bps = Math.Min(bps, requested);
        double factor = congLevel switch { <= 0 => 1.0, 1 => 0.78, 2 => 0.58, _ => 0.42 };
        return Math.Max(500_000, (int)(bps * factor));
    }

    private void CaptureLoop(CancellationToken ct)
    {
        OpenUUNativeMethods.openuu_media_startup();

        IntPtr encoder = IntPtr.Zero;
        IntPtr dxgiCap = IntPtr.Zero;
        byte actualCodec = 1;
        int activeEncW = 0;
        int activeEncH = 0;
        int activeFps = 30;
        int activeTargetBps = 0;
        int deviceLimitBps = int.MaxValue;
        uint relayRttMs = 0;
        long nextRelayRecoveryMs = 0;
        int appliedCongestion = 0;
        ushort reportedW = 0;
        ushort reportedH = 0;

        byte[] bgraBuf = Array.Empty<byte>();
        const int maxFrameBytes = 16 * 1024 * 1024; // Rust MAX_VIDEO_FRAME_LEN
        byte[] annexBBuf = new byte[8 * 1024 * 1024];
        ulong lastHash = 0;
        long sentFramesAfterStart = 0;
        bool hasValidBgraForActiveSize = false;
        var sw = Stopwatch.StartNew();
        using var clock = new CaptureFrameClock();
        long lastSentTickMs = 0;
        long lastSecureDeskWarnMs = -60_000;
        bool wasCaptureBlocked = false;
        bool needsIdleRefine = false;

        try
        {
            if (_isFullDesktop)
            {
                dxgiCap = OpenUUNativeMethods.openuu_dxgi_capturer_create(out int scrW, out int scrH);
                if (scrW > 0 && scrH > 0)
                {
                    double dpi = Win32Interop.GetDpiScale(IntPtr.Zero);
                    if (dpi <= 0.1) dpi = 1.0;
                    lock (_sync)
                    {
                        _physicalWidth = scrW;
                        _physicalHeight = scrH;
                        _logicalWidth = (float)(scrW / dpi);
                        _logicalHeight = (float)(scrH / dpi);
                    }
                }
            }

            while (!ct.IsCancellationRequested)
            {
                if (_streamPaused)
                {
                    Thread.Sleep(35);
                    continue;
                }
                long frameStart = Stopwatch.GetTimestamp();
                long frameStartMs = sw.ElapsedMilliseconds;

                if (!_isFullDesktop && _targetHwnd != IntPtr.Zero)
                {
                    if (!Win32Interop.IsWindow(_targetHwnd))
                        break;

                    if (!Win32Interop.IsIconic(_targetHwnd))
                    {
                        var vis = Win32Interop.GetVisibleWindowBounds(_targetHwnd);
                        double scale = Win32Interop.GetDpiScale(_targetHwnd);
                        float curLogW = (float)(vis.Width / scale);
                        float curLogH = (float)(vis.Height / scale);
                        if (curLogW >= 44f && curLogH >= 28f && vis.Width >= 48 && vis.Height >= 32)
                        {
                            lock (_sync)
                            {
                                if (MathF.Abs(curLogW - _logicalWidth) > 2f ||
                                    MathF.Abs(curLogH - _logicalHeight) > 2f ||
                                    Math.Abs(vis.Width - _physicalWidth) > 2 ||
                                    Math.Abs(vis.Height - _physicalHeight) > 2)
                                {
                                    _logicalWidth = curLogW;
                                    _logicalHeight = curLogH;
                                    _physicalWidth = vis.Width;
                                    _physicalHeight = vis.Height;
                                    _reconfigRequested = true;
                                }
                            }
                        }
                    }
                }

                float snapLogW, snapLogH;
                int snapPhysW, snapPhysH;
                lock (_sync)
                {
                    snapLogW = _logicalWidth;
                    snapLogH = _logicalHeight;
                    snapPhysW = _physicalWidth;
                    snapPhysH = _physicalHeight;
                }
                long decayMs = _networkTier == StreamNetworkTier.WanRelay ? 10_000 : 8_000;
                if (_congestionLevel > 0 && Environment.TickCount64 - Interlocked.Read(ref _lastCongestionTickMs) >= decayMs)
                {
                    _congestionLevel = Math.Max(0, _congestionLevel - 1);
                    Interlocked.Exchange(ref _lastCongestionTickMs, Environment.TickCount64);
                }

                var tier = _networkTier;
                bool relay = tier == StreamNetworkTier.WanRelay;
                var budget = relay ? _relayBudget : null;
                var q = _clientQuality;
                // Relay feedback controls automatic quality. Explicit client limits
                // remain preferences; congestion can still lower them temporarily.
                bool applyBudget = budget != null && q.Mode == 0 && !q.IsCustom;
                // With a live budget the core has already reacted to queue delay and RTT.
                // Keep legacy adaptation available for sessions without budget feedback.
                uint rtt = applyBudget ? 0 : _linkRttMs;
                // React immediately to a worsening link. Require 15 ms of headroom before
                // crossing each quality threshold back up, including the FPS and size thresholds.
                if (relay && !applyBudget && rtt < relayRttMs)
                    rtt += Math.Min(15u, relayRttMs - rtt);
                relayRttMs = relay ? rtt : 0;

                if (!relay) nextRelayRecoveryMs = 0;
                bool coolingDown = frameStartMs < nextRelayRecoveryMs;
                bool recoveryDue = !coolingDown && Volatile.Read(ref _relayRecoveryPending) != 0;
                int cong = applyBudget ? 0 : _congestionLevel;
                // A reconfiguration emits its own IDR. Coalesce repeated congestion steps
                // with the pending recovery instead of bypassing the cooldown on every hint.
                if (coolingDown)
                    cong = Math.Min(cong, appliedCongestion);
                appliedCongestion = cong;
                int effFps = EffectiveFps(_baseFps, cong, q);
                if (applyBudget) effFps = Math.Min(effFps, budget!.MaxFps);
                var dims = ComputeDimensions(snapLogW, snapLogH, snapPhysW, snapPhysH,
                    tier, _dynamicResolutionEnabled, rtt, cong, q, applyBudget ? budget : null);

                bool rebuild = encoder == IntPtr.Zero || _reconfigRequested ||
                    dims.EncW != activeEncW || dims.EncH != activeEncH || effFps != activeFps;
                if (rebuild)
                    deviceLimitBps = int.MaxValue;
                int requestedBps = ComputeBitrate(dims.EncW, dims.EncH, effFps, 0, q);
                int targetBps = q.IsCustom
                    ? CustomBitrate(requestedBps, deviceLimitBps, cong)
                    : Math.Min(deviceLimitBps, ComputeBitrate(dims.EncW, dims.EncH, effFps, cong, q));
                if (applyBudget)
                    targetBps = Math.Min(targetBps, budget!.MaxBitrateKbps * 1000);
                if (!rebuild && activeTargetBps != targetBps)
                {
                    // Congestion changes usually only require a rate update.
                    rebuild = OpenUUNativeMethods.openuu_encoder_set_bitrate(encoder, targetBps, effFps) != 0;
                    if (!rebuild)
                        activeTargetBps = targetBps;
                }
                if (rebuild)
                {
                    _reconfigRequested = false;
                    if (encoder != IntPtr.Zero)
                    {
                        OpenUUNativeMethods.openuu_encoder_destroy(encoder);
                        encoder = IntPtr.Zero;
                    }
                    if (dims.EncW != activeEncW || dims.EncH != activeEncH)
                    {
                        hasValidBgraForActiveSize = false;
                    }
                    activeEncW = dims.EncW;
                    activeEncH = dims.EncH;
                    activeFps = effFps;
                    reportedW = dims.ReportedW;
                    reportedH = dims.ReportedH;

                    int bitrate = targetBps;
                    bool wantHevc = !q.HevcUnsupported && !_isFloatingPopover && (tier.PrefersHevc() || q.PreferHevc || q.Mode is 3 or 4);
                    byte preferredCodec = wantHevc ? (byte)2 : (byte)1;
                    byte isHardware;
                    while (true)
                    {
                        encoder = OpenUUNativeMethods.openuu_encoder_create(
                            activeEncW, activeEncH, activeFps, bitrate, preferredCodec,
                            out actualCodec, out isHardware
                        );
                        if (encoder != IntPtr.Zero || !q.IsCustom || bitrate <= 8_000_000 || ct.IsCancellationRequested)
                            break;
                        // Older MFTs may reject a high target outright. Try lower rates
                        // only after an actual failure, independent of the network tier.
                        bitrate = Math.Max(8_000_000, bitrate / 2);
                    }
                    if (encoder == IntPtr.Zero)
                    {
                        OpenUULogger.Shared.Warn("CAPTURE", $"encoder_create failed win={_targetWindowId} {activeEncW}x{activeEncH}@{activeFps} target={targetBps}");
                        ct.WaitHandle.WaitOne(100);
                        continue;
                    }

                    deviceLimitBps = OpenUUNativeMethods.openuu_encoder_bitrate_limit(encoder);
                    if (bitrate < targetBps)
                        deviceLimitBps = Math.Min(deviceLimitBps, bitrate);
                    activeTargetBps = Math.Min(bitrate, deviceLimitBps);
                    OpenUULogger.Shared.Info("CAPTURE", $"encoder win={_targetWindowId} {activeEncW}x{activeEncH}@{activeFps} requested={requestedBps} configured={activeTargetBps} codec={actualCodec} hw={isHardware}");
                    int neededBgra = checked(activeEncW * activeEncH * 4);
                    if (bgraBuf.Length < neededBgra)
                        bgraBuf = new byte[neededBgra];

                    _forceKeyframe = true;
                    lastHash = 0;
                    sentFramesAfterStart = 0;
                }

                bool wantForceIdr = _forceKeyframe || recoveryDue;
                if (wantForceIdr)
                    sentFramesAfterStart = 0;
                int capRc;
                ulong curHash = 0;

                fixed (byte* pBgra = bgraBuf)
                {
                    if (_isFullDesktop)
                    {
                        capRc = OpenUUNativeMethods.openuu_dxgi_capturer_grab_bgra(
                            dxgiCap,
                            activeEncW,
                            activeEncH,
                            pBgra,
                            activeEncW * 4,
                            out curHash
                        );
                    }
                    else
                    {
                        capRc = OpenUUNativeMethods.openuu_capture_hwnd_bgra(
                            _targetHwnd,
                            activeEncW,
                            activeEncH,
                            pBgra,
                            activeEncW * 4,
                            out curHash
                        );
                    }
                }

                // Handle Secure Desktop (Winlogon / UAC) access denied cleanly when running without SYSTEM service:
                // never encode/transmit an all-black frame, and immediately recover once unlocked.
                if (capRc == -10)
                {
                    wasCaptureBlocked = true;
                    if (frameStartMs - lastSecureDeskWarnMs >= 8000)
                    {
                        lastSecureDeskWarnMs = frameStartMs;
                        OpenUULogger.Shared.Warn("CAPTURE", "Secure desktop (Winlogon/UAC) blocked desktop capture; install OpenUU Windows Service for lock-screen unlock support");
                        OnSecureDesktopBlocked?.Invoke();
                    }
                    ct.WaitHandle.WaitOne(120);
                    continue;
                }
                if (capRc < 0)
                {
                    wasCaptureBlocked = true;
                    ct.WaitHandle.WaitOne(50);
                    continue;
                }
                if (capRc == 1)
                {
                    hasValidBgraForActiveSize = true;
                }
                if (wasCaptureBlocked && capRc == 1)
                {
                    wasCaptureBlocked = false;
                    wantForceIdr = true;
                    lastHash = 0;
                }

                // Always emit an initial burst of 14 frames on stream start / keyframe request so any H.264/HEVC
                // decoder DPB flushes immediately even on static windows, followed by a fast 140ms post-scroll
                // quality refinement P-frame and lightweight 250ms keep-fresh (~30B).
                bool isSameContent = (capRc == 0 || (capRc == 1 && curHash != 0 && curHash == lastHash));
                bool isInitialWarmup = sentFramesAfterStart < 14;
                int idleHoldMs = needsIdleRefine ? 140 : 250;
                bool isUnchanged = !wantForceIdr &&
                                   !isInitialWarmup &&
                                   isSameContent &&
                                   (frameStartMs - lastSentTickMs < idleHoldMs);

                // Note: If DXGI AcquireNextFrame returned 0 (desktop unchanged) during initial warmup, keyframe request,
                // or keep-fresh, bgraBuf already holds the latest valid desktop frame at activeEncW x activeEncH, so encode it!
                bool hasValidPixels = capRc == 1 || (capRc == 0 && hasValidBgraForActiveSize);
                if (hasValidPixels && !isUnchanged)
                {
                    if (wantForceIdr)
                    {
                        _forceKeyframe = false;
                        if (recoveryDue && relay)
                            nextRelayRecoveryMs = frameStartMs + RelayRecoveryCooldownMs;
                        OpenUUNativeMethods.openuu_encoder_force_keyframe(encoder);
                    }

                    ulong ptsUs = (ulong)(sw.Elapsed.TotalMicroseconds);
                    int encodedBytes;
                    byte isKey;
                    fixed (byte* pBgra = bgraBuf)
                    fixed (byte* pOut = annexBBuf)
                    {
                        encodedBytes = OpenUUNativeMethods.openuu_encoder_encode_bgra(
                            encoder,
                            pBgra,
                            activeEncW * 4,
                            ptsUs,
                            pOut,
                            annexBBuf.Length,
                            out isKey
                        );
                    }

                    if (encodedBytes == -6)
                    {
                        // A large keyframe may exceed the initial scratch buffer.
                        // The dropped reference frame must be replaced by a new IDR.
                        if (annexBBuf.Length < maxFrameBytes)
                            annexBBuf = new byte[maxFrameBytes];
                        else
                            HandleCongestion();
                        _forceKeyframe = true;
                    }
                    else if (encodedBytes > 0)
                    {
                        if (isKey != 0 && Interlocked.Exchange(ref _relayRecoveryPending, 0) != 0 && relay)
                            nextRelayRecoveryMs = frameStartMs + RelayRecoveryCooldownMs;
                        if (isSameContent)
                        {
                            needsIdleRefine = false;
                        }
                        else
                        {
                            needsIdleRefine = true;
                            if (capRc == 1)
                                lastHash = curHash;
                        }
                        sentFramesAfterStart++;
                        if (sentFramesAfterStart == 1)
                        {
                            OpenUULogger.Shared.Debug("CAPTURE", $"first_frame win={_targetWindowId} {activeEncW}x{activeEncH} bytes={encodedBytes}");
                        }
                        lastSentTickMs = frameStartMs;
                        byte flags = isKey != 0 ? (byte)0x01 : (byte)0x00;
                        OnEncodedFrame?.Invoke(
                            actualCodec,
                            flags,
                            _targetWindowId,
                            ptsUs,
                            reportedW,
                            reportedH,
                            annexBBuf.AsSpan(0, encodedBytes)
                        );
                    }
                }

                clock.WaitForNextFrame(frameStart, activeFps, ct);
            }
        }
        catch (Exception ex)
        {
            OpenUULogger.Shared.Error("CAPTURE", $"CaptureLoop exception win={_targetWindowId}: {ex}");
        }
        finally
        {
            if (encoder != IntPtr.Zero)
                OpenUUNativeMethods.openuu_encoder_destroy(encoder);
            if (dxgiCap != IntPtr.Zero)
                OpenUUNativeMethods.openuu_dxgi_capturer_destroy(dxgiCap);
        }
    }
}
