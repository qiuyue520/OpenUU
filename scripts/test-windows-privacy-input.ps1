# Run with the .NET 8 SDK. Tests the input policy with fake Win32 hooks.
# Does not send input to the desktop or cover the physical displays.
$ErrorActionPreference = 'Stop'
$probe = Join-Path ([IO.Path]::GetFullPath([IO.Path]::GetTempPath())) "OpenUU-input-$([guid]::NewGuid())"
New-Item -ItemType Directory -Path $probe | Out-Null
try {
    $project = Join-Path $probe 'PrivacyInput.csproj'
    @'
<Project Sdk="Microsoft.NET.Sdk">
  <PropertyGroup>
    <OutputType>Exe</OutputType>
    <TargetFramework>net8.0-windows</TargetFramework>
    <PlatformTarget>x64</PlatformTarget>
    <UseWPF>true</UseWPF>
    <UseWindowsForms>true</UseWindowsForms>
    <ImplicitUsings>enable</ImplicitUsings>
    <Nullable>enable</Nullable>
    <DisableWinExeOutputInference>true</DisableWinExeOutputInference>
    <NuGetAudit>false</NuGetAudit>
    <EnableDefaultCompileItems>false</EnableDefaultCompileItems>
  </PropertyGroup>
  <ItemGroup>
    <Compile Include="LocalInputGuard.cs" />
    <Compile Include="Program.cs" />
  </ItemGroup>
</Project>
'@ | Set-Content -LiteralPath $project -Encoding utf8
    Copy-Item -LiteralPath 'apps/windows/OpenUUApp/Host/LocalInputGuard.cs' -Destination $probe
    @'
using System.Runtime.InteropServices;
using OpenUU.Shared;
using OpenUU.Host;
using Native = OpenUU.Host.LocalInputGuard.NativeMethods;

namespace OpenUU.Shared {
    internal static class Win32Interop {
        internal struct POINT { internal int X; internal int Y; }
    }
    internal sealed class OpenUULogger {
        internal static OpenUULogger Shared { get; } = new();
        internal readonly List<string> Warnings = new();
        internal void Warn(string category, string message) => Warnings.Add($"{category}: {message}");
    }
}

internal sealed class FakeNative : Native.Api {
    internal readonly Dictionary<IntPtr, Native.HookProc> Hooks = new();
    internal int Installs;
    internal int Uninstalls;
    internal int CallsNext;
    internal int FailAt = -1;
    internal bool FailUnhook;
    public IntPtr SetWindowsHookEx(int id, Native.HookProc callback, IntPtr module, uint thread) {
        Installs++;
        if (Installs == FailAt) { Marshal.SetLastPInvokeError(5); return IntPtr.Zero; }
        var handle = new IntPtr(id);
        Hooks[handle] = callback;
        return handle;
    }
    public bool UnhookWindowsHookEx(IntPtr hook) {
        Uninstalls++;
        Hooks.Remove(hook);
        return !FailUnhook;
    }
    public IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr wParam, IntPtr lParam) {
        CallsNext++;
        return new IntPtr(0x1234);
    }
}

internal static class Program {
    private static void Check(bool value, string message) {
        if (!value) throw new InvalidOperationException(message);
    }
    private static IntPtr Callback(FakeNative native, int id, IntPtr wParam, uint key, uint flags, int code = 0) {
        var keyboard = new Native.Kbdllhookstruct { VkCode = key, Flags = flags };
        var mouse = new Native.Msllhookstruct { Flags = flags, Point = new() { X = 23, Y = 54 } };
        IntPtr memory = Marshal.AllocHGlobal(id == 13 ? Marshal.SizeOf(keyboard) : Marshal.SizeOf(mouse));
        try {
            Marshal.StructureToPtr(id == 13 ? keyboard : mouse, memory, false);
            return native.Hooks[new IntPtr(id)](code, wParam, memory);
        } finally { Marshal.FreeHGlobal(memory); }
    }
    private static void Physical(FakeNative native, int id, uint key = 0) {
        Check(Callback(native, id, new IntPtr(0x100), key, 0) == (IntPtr)1, $"Physical hook {id} was not suppressed");
    }
    private static void Injected(FakeNative native, int id, uint key = 0) {
        uint flags = id == 13 ? 0x10u : 0x01u;
        Check(Callback(native, id, new IntPtr(0x100), key, flags) == new IntPtr(0x1234), $"Injected hook {id} was blocked");
    }
    private static void Down(FakeNative native, uint key, bool system = false) {
        Check(Callback(native, 13, new IntPtr(system ? 0x104 : 0x100), key, 0) == (IntPtr)1, "Physical key down was not suppressed");
    }
    private static void Up(FakeNative native, uint key, bool system = false) {
        Check(Callback(native, 13, new IntPtr(system ? 0x105 : 0x101), key, 0x80) == (IntPtr)1, "Physical key up was not suppressed");
    }
    public static void Main() {
        foreach (int failure in new[] { 1, 2 }) {
            var native = new FakeNative { FailAt = failure };
            using var guard = new LocalInputGuard(native);
            try { guard.Start(() => { }, _ => { }); throw new Exception("Expected installation failure"); }
            catch (System.ComponentModel.Win32Exception) { }
            Check(native.Hooks.Count == 0 && !guard.IsEnabled, "Partial installation was not rolled back");
        }
        var api = new FakeNative();
        var guard2 = new LocalInputGuard(api);
        int exits = 0, failures = 0;
        void Exit() { exits++; guard2.Stop(); }
        guard2.Start(Exit, _ => failures++);
        guard2.Start(() => throw new Exception("Duplicate callback"), _ => { });
        Check(api.Installs == 2 && api.Hooks.Count == 2, "Start is not idempotent");
        foreach (int id in new[] { 13, 14 }) { Physical(api, id); }
        Injected(api, 13);
        Check(Callback(api, 14, new IntPtr(0x200), 0, 0x01) == new IntPtr(0x1234), "Injected remote mouse was blocked");
        Check(Callback(api, 14, new IntPtr(0x200), 0, 0x10) == (IntPtr)1, "Keyboard injection flag incorrectly bypassed the mouse hook");
        Check(api.CallsNext == 2, "Injected input did not pass through both hooks");
        Check(Callback(api, 13, IntPtr.Zero, 0, 0, -1) == new IntPtr(0x1234), "Negative code was swallowed");
        Check(Callback(api, 14, IntPtr.Zero, 0, 0, -1) == new IntPtr(0x1234), "Negative mouse code was swallowed");
        Down(api, 0xA2); Down(api, 0xA4, true); Down(api, 0xA1);
        Injected(api, 13, 0x7B);
        Check(exits == 0, "Injected F12 dismissed the guard");
        Up(api, 0xA4, true);
        Injected(api, 13, 0xA4);
        Down(api, 0x7B); Up(api, 0x7B);
        Check(exits == 0, "Released or injected Alt counted as a physical modifier");
        Down(api, 0xA4, true); Down(api, 0x7B, true);
        Check(exits == 1 && failures == 0, "Physical emergency exit failed");
        Check(api.Hooks.Count == 0 && !guard2.IsEnabled, "Emergency exit retained hooks");
        guard2.Start(Exit, _ => failures++);
        Physical(api, 14);
        Check(Callback(api, 14, new IntPtr(0x200), 0, 0x01) == new IntPtr(0x1234), "Injected mouse was blocked after restart");
        Down(api, 0x7B); Up(api, 0x7B);
        Check(exits == 1, "Stale modifiers survived a guard restart");
        Down(api, 0x11); Down(api, 0x12); Down(api, 0x10); Down(api, 0x7B);
        Check(exits == 2, "Generic modifier fallback failed");
        guard2.Start(() => exits++, _ => failures++);
        Down(api, 0xA3); Down(api, 0xA2); Up(api, 0xA2);
        Down(api, 0xA5, true); Down(api, 0xA0); Down(api, 0xA0); Up(api, 0xA0);
        Down(api, 0x7B); Up(api, 0x7B);
        Check(exits == 2, "Repeated Shift remained active after key up");
        Down(api, 0xA1);
        Check(Callback(api, 13, new IntPtr(0x101), 0xA3, 0x90) == new IntPtr(0x1234), "Injected key up was blocked");
        Down(api, 0x7B, true); Down(api, 0x7B, true);
        Check(exits == 3 && guard2.HasEmergencyKeyDown, "Right modifiers, opposite-side release or repeat handling failed");
        Up(api, 0x7B, true);
        Check(!guard2.HasEmergencyKeyDown, "System F12 release was not consumed");
        Down(api, 0x7B); Up(api, 0x7B);
        Check(exits == 4 && !guard2.HasEmergencyKeyDown, "Second physical F12 press was not rearmed");
        guard2.Stop();
        guard2.Start(() => throw new InvalidOperationException("Probe failure"), _ => { failures++; throw new Exception(); });
        Down(api, 0x11); Down(api, 0x12); Down(api, 0x10); Down(api, 0x7B);
        Check(failures == 1 && !guard2.IsEnabled && api.Hooks.Count == 0, "Failure did not release input");
        guard2.Dispose();
        Check(OpenUULogger.Shared.Warnings.Count == 0, "Unexpected warning during hook operations");
        var unhookFailure = new FakeNative { FailUnhook = true };
        var guard3 = new LocalInputGuard(unhookFailure);
        guard3.Start(() => { }, _ => { });
        guard3.Stop();
        Check(!guard3.IsEnabled && unhookFailure.Hooks.Count == 0, "Failed unhook remained enabled");
        Check(OpenUULogger.Shared.Warnings.Count == 2, "Unhook failures were not reported for both hooks");
        Console.WriteLine("PASS: physical keyboard/mouse blocked, injected remote input passed, rollback and emergency exits verified.");
    }
}
'@ | Set-Content -LiteralPath (Join-Path $probe 'Program.cs') -Encoding utf8
    & dotnet run --project $project --configuration Release
    if ($LASTEXITCODE -ne 0) { throw "Privacy input probe failed ($LASTEXITCODE)." }
} finally {
    $resolved = (Resolve-Path -LiteralPath $probe).Path
    $tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
    if ($resolved.StartsWith($tempRoot, [StringComparison]::OrdinalIgnoreCase)) {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
