# Run against a published x64 Windows app with the .NET 8 SDK or later.
# All source images and cached files are generated under a private temporary root.
param([Parameter(Mandatory)][string] $AppDir)

$ErrorActionPreference = 'Stop'
$dll = Get-Item -LiteralPath (Join-Path $AppDir 'OpenUU.dll')
$tempRoot = [IO.Path]::GetFullPath([IO.Path]::GetTempPath())
$expected = Join-Path $tempRoot "OpenUU-wallpaper-$([guid]::NewGuid())"
$probe = New-Item -ItemType Directory -Path $expected
try {
    Copy-Item -LiteralPath $dll.FullName -Destination $probe.FullName
    $project = Join-Path $probe.FullName 'WallpaperProbe.csproj'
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
using System.IO;
using System.Linq;
using System.Reflection;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

static class WallpaperProbe
{
    static readonly Type Store = typeof(OpenUU.Host.ScreenCaptureEngine).Assembly
        .GetType("OpenUU.Host.PrivacyWallpaper", throwOnError: true);

    static object Open(string config) => Activator.CreateInstance(Store,
        BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance,
        null, new object[] { config }, null);
    static bool Exists(object store) => (bool)Store.GetProperty("Exists").GetValue(store);
    static long Revision(object store) => (long)Store.GetProperty("Revision").GetValue(store);
    static BitmapSource Load(object store) => (BitmapSource)Store.GetMethod("Load").Invoke(store, null);
    static BitmapSource Import(object store, string file) =>
        Store.GetMethod("Import").CreateDelegate<Func<string, BitmapSource>>(store)(file);
    static void Reset(object store) => Store.GetMethod("Reset").Invoke(store, null);

    static void Check(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }

    static void Generate(string path, BitmapEncoder encoder, int width, int height)
    {
        int stride = width * 4;
        byte[] pixels = new byte[stride * height];
        for (int y = 0; y < height; y++)
        for (int x = 0; x < width; x++)
        {
            int offset = y * stride + x * 4;
            pixels[offset + (x < width / 2 ? 2 : 0)] = 255;
            pixels[offset + 3] = 255;
        }
        var image = BitmapSource.Create(width, height, 96, 96, PixelFormats.Bgra32, null, pixels, stride);
        encoder.Frames.Add(BitmapFrame.Create(image));
        using var output = File.Create(path);
        encoder.Save(output);
    }

    static void VerifyImage(BitmapSource image, int width, int height)
    {
        Check(image != null, "Wallpaper missing");
        int w = image.PixelWidth, h = image.PixelHeight;
        Check(w > 0 && h > 0 && Math.Max(w, h) <= 3840, $"Invalid decoded size {w}x{h}");
        Check(Math.Abs((long)w * height - (long)h * width) <= Math.Max(width, height),
            $"Aspect ratio changed from {width}x{height} to {w}x{h}");
        var bgra = new FormatConvertedBitmap(image, PixelFormats.Bgra32, null, 0);
        byte[] sample = new byte[4];
        foreach (var (x, channel) in new[] { (w / 4, 2), (3 * w / 4, 0) })
        {
            bgra.CopyPixels(new Int32Rect(x, h / 2, 1, 1), sample, 4, 0);
            Check(sample[channel] > sample[2 - channel] + 100, "Wallpaper color bands lost");
        }
    }

    [STAThread]
    static void Main()
    {
        string root = Path.Combine(AppContext.BaseDirectory, "fixtures");
        string config = Directory.CreateDirectory(Path.Combine(root, "config")).FullName;
        string sentinel = Path.Combine(config, "unrelated.txt");
        File.WriteAllText(sentinel, "preserve");
        var store = Open(config);
        Check(!Exists(store) && Load(store) == null, "Fresh profile should have no wallpaper");
        foreach (var (filename, encoder, width, height) in new (string, BitmapEncoder, int, int)[] {
            ("landscape.jpg", new JpegBitmapEncoder(), 320, 180),
            ("portrait.bmp", new BmpBitmapEncoder(), 180, 320),
            ("wide.png", new PngBitmapEncoder(), 4608, 1152),
            ("tall.png", new PngBitmapEncoder(), 1152, 4608)
        })
        {
            string source = Path.Combine(root, filename);
            Generate(source, encoder, width, height);
            var preview = Import(store, source);
            using (File.Open(source, FileMode.Open, FileAccess.ReadWrite, FileShare.None)) { }
            File.Delete(source);
            VerifyImage(preview, width, height);
            var reopened = Open(config);
            Check(Exists(store) && Exists(reopened), "Missing cached image");
            Check(Revision(store) == Revision(reopened), "Inconsistent revision after reopen");
            var persisted = Load(reopened);
            VerifyImage(persisted, width, height);
            Console.WriteLine($"{filename} reloaded as {persisted.PixelWidth}x{persisted.PixelHeight}.");
        }

        string cache = Directory.EnumerateFiles(config, "*", SearchOption.AllDirectories)
            .Single(path => path != sentinel);
        var originalBytes = File.ReadAllBytes(cache);
        long revision = Revision(store);
        string invalid = Path.Combine(root, "invalid.png");
        File.WriteAllText(invalid, "invalid image");
        bool rejected;
        try { rejected = Import(store, invalid) == null; }
        catch (Exception e) when (e is InvalidDataException or IOException or FormatException
            or NotSupportedException or ArgumentException or InvalidOperationException
            or System.Runtime.InteropServices.COMException) { rejected = true; }
        Check(rejected, "Invalid input accepted");
        Check(Revision(store) == revision && File.ReadAllBytes(cache).SequenceEqual(originalBytes),
            "Invalid input replaced the current wallpaper");
        VerifyImage(Load(Open(config)), 1152, 4608);
        File.WriteAllText(cache, "corrupted");
        Check(Load(Open(config)) == null, "Corrupt cache did not fall back to the default background");
        Reset(store);
        Reset(store);
        Check(!File.Exists(cache) && !Exists(store) && Load(Open(config)) == null, "Reset failed");
        Check(File.ReadAllText(sentinel) == "preserve" && File.Exists(invalid), "Reset touched unrelated files");
        Console.WriteLine("Invalid input, corrupt cache, and isolated repeated reset passed.");
    }
}
'@ | Set-Content -LiteralPath (Join-Path $probe.FullName 'Program.cs') -Encoding utf8
    & dotnet run --project $project --configuration Release
    if ($LASTEXITCODE -ne 0) { throw "Wallpaper probe failed ($LASTEXITCODE)." }
} finally {
    $resolved = (Resolve-Path -LiteralPath $probe.FullName).Path
    if ($resolved -eq $expected -and $resolved.StartsWith($tempRoot, [StringComparison]::OrdinalIgnoreCase)) {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
