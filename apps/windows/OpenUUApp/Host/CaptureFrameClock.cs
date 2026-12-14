using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace OpenUU.Host;

/// <summary>Keep fractional frame periods without spinning or changing the system timer resolution.</summary>
internal sealed class CaptureFrameClock : WaitHandle
{
    private long _deadline;

    public CaptureFrameClock()
    {
        const uint highResolution = 0x2;
        const uint synchronizeAndModify = 0x00100002;
        SafeWaitHandle = CreateWaitableTimerExW(IntPtr.Zero, IntPtr.Zero, highResolution, synchronizeAndModify);
    }

    public void WaitForNextFrame(long frameStart, int fps, CancellationToken ct)
    {
        long period = (Stopwatch.Frequency + fps / 2) / fps;
        // Reset after stalls, pauses or expensive frames instead of sending a catch-up burst.
        if (_deadline == 0 || frameStart - _deadline >= period)
            _deadline = frameStart;
        _deadline += period;
        long remaining = _deadline - Stopwatch.GetTimestamp();
        if (remaining <= 0 || ct.IsCancellationRequested)
        {
            _deadline = 0;
            return;
        }

        // A negative due time is relative, in 100 ns units. The wait is bounded by one frame.
        long dueTime = -Math.Max(1L, remaining * TimeSpan.TicksPerSecond / Stopwatch.Frequency);
        if (!SafeWaitHandle.IsInvalid &&
            SetWaitableTimer(SafeWaitHandle, ref dueTime, 0, IntPtr.Zero, IntPtr.Zero, false))
        {
            WaitOne();
        }
        else
        {
            // Older Windows versions do not support CREATE_WAITABLE_TIMER_HIGH_RESOLUTION.
            ct.WaitHandle.WaitOne(Math.Max(1, (int)(remaining * 1000 / Stopwatch.Frequency)));
        }
    }

    [DllImport("kernel32.dll", ExactSpelling = true)]
    private static extern SafeWaitHandle CreateWaitableTimerExW(IntPtr attributes, IntPtr name, uint flags, uint access);

    [DllImport("kernel32.dll", ExactSpelling = true)]
    private static extern bool SetWaitableTimer(SafeWaitHandle timer, ref long dueTime, int period,
        IntPtr completion, IntPtr argument, bool resume);
}
