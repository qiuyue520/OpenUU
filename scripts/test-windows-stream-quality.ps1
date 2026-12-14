# Run against a published x64 Windows app with the .NET 8 SDK or later.
# This exercises policy and timer code only. It never starts screen capture.
param([Parameter(Mandatory)][string] $AppDir)

$ErrorActionPreference = 'Stop'
$dll = Get-Item -LiteralPath (Join-Path $AppDir 'OpenUU.dll')
$tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
$probe = New-Item -ItemType Directory -Path (Join-Path $tempRoot "OpenUU-quality-$([guid]::NewGuid())")
try {
    Copy-Item -LiteralPath $dll.FullName -Destination $probe.FullName
    $project = Join-Path $probe.FullName 'StreamQuality.csproj'
    @'
<Project Sdk="Microsoft.NET.Sdk">
  <PropertyGroup>
    <OutputType>Exe</OutputType>
    <TargetFramework>net8.0-windows</TargetFramework>
    <PlatformTarget>x64</PlatformTarget>
    <UseWPF>true</UseWPF>
    <DisableWinExeOutputInference>true</DisableWinExeOutputInference>
    <NuGetAudit>false</NuGetAudit>
  </PropertyGroup>
  <ItemGroup>
    <Reference Include="OpenUU"><HintPath>OpenUU.dll</HintPath></Reference>
  </ItemGroup>
</Project>
'@ | Set-Content -LiteralPath $project -Encoding utf8
    @'
using System;
using System.Diagnostics;
using System.Reflection;
using System.Threading;
using OpenUU.Host;
using OpenUU.Shared;

static void Check(bool condition, string message)
{
    if (!condition) throw new InvalidOperationException(message);
}

using var engine = new ScreenCaptureEngine();
var host = typeof(ScreenCaptureEngine);
var dimensions = host.GetMethod("ComputeDimensions", BindingFlags.Instance | BindingFlags.NonPublic);
var fps = host.GetMethod("EffectiveFps", BindingFlags.Static | BindingFlags.NonPublic)
    .CreateDelegate<Func<int, int, ClientStreamQualityConfig, int>>();
var bitrate = host.GetMethod("ComputeBitrate", BindingFlags.Static | BindingFlags.NonPublic)
    .CreateDelegate<Func<int, int, int, int, ClientStreamQualityConfig, int>>();
var customRate = host.GetMethod("CustomBitrate", BindingFlags.Static | BindingFlags.NonPublic)
    .CreateDelegate<Func<int, int, int, int>>();
var custom = new ClientStreamQualityConfig(MaxFps: 144, MaxBitrateKbps: 500_000);
var original = custom with { Mode = 6, MaxBitrateKbps = 30_000 };
var budget = Activator.CreateInstance(host.Assembly.GetType("OpenUU.Host.RelayStreamBudget", throwOnError: true),
    1600, 25, 3200);
foreach (var tier in Enum.GetValues<StreamNetworkTier>())
{
    foreach (var q in new[] { custom, original })
    {
        var size = ((int, int, ushort, ushort))dimensions.Invoke(engine,
            new object[] { 3840f, 2160f, 3840, 2160, tier, true, 280u, 0, q, null });
        Check(size.Item1 == 3840 && size.Item2 == 2160, $"{tier} reduced resolution for {q}");
        Check(fps(45, 0, q) == 144, $"Unexpected FPS for {q}");
        Check(bitrate(3840, 2160, 144, 0, q) == q.MaxBitrateKbps * 1000, $"Unexpected bitrate for {q}");
    }
    Console.WriteLine($"{tier} at 280 ms RTT passed native 4K, 144 FPS and 30/500 Mbps settings.");
}
var automatic = new ClientStreamQualityConfig(MaxFps: 144);
var relaySize = ((int, int, ushort, ushort))dimensions.Invoke(engine,
    new object[] { 3840f, 2160f, 3840, 2160, StreamNetworkTier.WanRelay, true, 0u, 0, automatic, budget });
Check(relaySize.Item1 == 1600 && relaySize.Item2 == 900, "Auto relay resolution ignored its live budget");
var directSize = ((int, int, ushort, ushort))dimensions.Invoke(engine,
    new object[] { 3840f, 2160f, 3840, 2160, StreamNetworkTier.WanDirect, true, 20u, 0, automatic, null });
Check(directSize.Item1 > 1600 && directSize.Item2 > 900 && directSize.Item1 * 9 == directSize.Item2 * 16,
    "Direct migration retained a stale relay budget");
Console.WriteLine("Auto relay budgets reduce quality without overriding manual high-quality settings.");

foreach (int target in new[] {30, 60, 90, 144})
    Check(fps(45, 0, custom with { MaxFps = target }) == target, $"FPS selection failed for {target}");
foreach (var (kbps, bps) in new[] { (1, 1_000_000), (1_000, 1_000_000), (31_000, 31_000_000),
                                    (500_000, 500_000_000), (int.MaxValue, 500_000_000) })
    Check(bitrate(1920, 1080, 144, 0, custom with { MaxBitrateKbps = kbps }) == bps, $"Failed {kbps} kbps");
var reduced = bitrate(1920, 1080, 144, 1, custom);
Check(reduced > 0 && reduced < 500_000_000, "Missing congestion backoff");
Check(customRate(500_000_000, 100_000_000, 0) == 100_000_000, "Device maximum ignored");
Check(customRate(500_000_000, 100_000_000, 1) == 50_000_000, "Backoff must start at negotiated bitrate");
Check(customRate(500_000_000, 800_000_000, 0) == 500_000_000, "User maximum ignored");
Check(customRate(1_000_000, 100_000_000, 9) == 500_000, "Backoff fell below encoder minimum");
Console.WriteLine("FPS selection, bitrate bounds, device negotiation and congestion backoff passed.");

var clockType = host.Assembly.GetType("OpenUU.Host.CaptureFrameClock", throwOnError: true);
using var clock = (IDisposable)Activator.CreateInstance(clockType, nonPublic: true);
var wait = clockType.GetMethod("WaitForNextFrame").CreateDelegate<Action<long, int, CancellationToken>>(clock);
wait(Stopwatch.GetTimestamp(), 144, CancellationToken.None);
var timer = Stopwatch.StartNew();
for (int i = 0; i < 144; ++i)
    wait(Stopwatch.GetTimestamp(), 144, CancellationToken.None);
double ticksPerSecond = 144 / timer.Elapsed.TotalSeconds;
Console.WriteLine($"Timer only, 144 requested, {ticksPerSecond:F1} ticks/s measured.");
Check(ticksPerSecond > 80 && ticksPerSecond < 180, "Timer outside expected range. Retest on an idle machine.");
'@ | Set-Content -LiteralPath (Join-Path $probe.FullName 'Program.cs') -Encoding utf8
    & dotnet run --project $project --configuration Release
    if ($LASTEXITCODE -ne 0) { throw "Stream quality probe failed ($LASTEXITCODE)." }
} finally {
    $resolved = (Resolve-Path -LiteralPath $probe.FullName).Path
    if ($resolved -eq $probe.FullName -and $resolved.StartsWith($tempRoot, [StringComparison]::OrdinalIgnoreCase)) {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
