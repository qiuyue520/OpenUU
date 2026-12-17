namespace OpenUU.Shared;

/// <summary>
/// Keep the host reachable during idle time. Display power always follows Windows.
/// Acquire and release on the same host dispatcher thread.
/// </summary>
public sealed class SleepPreventer : IDisposable
{
    private bool _isActive;

    public void SetEnabled(bool enabled)
    {
        if (enabled == _isActive) return;
        uint flags = Win32Interop.ES_CONTINUOUS;
        if (enabled) flags |= Win32Interop.ES_SYSTEM_REQUIRED;
        if (Win32Interop.SetThreadExecutionState(flags) != 0)
            _isActive = enabled;
        else
            OpenUULogger.Shared.Warn("POWER", $"Could not update idle sleep prevention (enabled={enabled}).");
    }

    public void Dispose() => SetEnabled(false);
}
