using System.IO;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace OpenUU.Host;

/// <summary>
/// The local picker decodes the selected file once. The service only reads bounded
/// RGB pixels from a fixed location, never a client-provided path or image decoder.
/// </summary>
internal sealed class PrivacyWallpaper(string configDir)
{
    private const int MaxEdge = 3840;
    private const int MaxFileBytes = 32 * 1024 * 1024;
    private const int Signature = 0x3157554F; // OUW1
    private readonly string _file = Path.Combine(configDir, "privacy-wallpaper.rgb");

    public bool Exists => File.Exists(_file);

    public long Revision
    {
        get
        {
            try { return Exists ? File.GetLastWriteTimeUtc(_file).Ticks : 0; }
            catch (IOException) { return 0; }
            catch (UnauthorizedAccessException) { return 0; }
        }
    }

    public BitmapSource Import(string filename)
    {
        using var input = new FileStream(filename, FileMode.Open, FileAccess.Read, FileShare.Read);
        if (input.Length is < 8 or > MaxFileBytes) throw new InvalidDataException();
        Span<byte> header = stackalloc byte[8];
        input.ReadExactly(header);
        input.Position = 0;
        const BitmapCreateOptions options = BitmapCreateOptions.IgnoreColorProfile;
        const BitmapCacheOption cache = BitmapCacheOption.None;
        BitmapDecoder decoder = header switch
        {
            [0xFF, 0xD8, 0xFF, ..] => new JpegBitmapDecoder(input, options, cache),
            [137, 80, 78, 71, 13, 10, 26, 10] => new PngBitmapDecoder(input, options, cache),
            [66, 77, ..] => new BmpBitmapDecoder(input, options, cache),
            _ => throw new InvalidDataException()
        };
        var frame = decoder.Frames[0];
        int w = frame.PixelWidth, h = frame.PixelHeight;
        if (w <= 0 || h <= 0 || (long)w * h > 64_000_000 || Math.Max(w, h) > 32768)
            throw new InvalidDataException();

        // Account for phone photos stored sideways. Ignore absent or invalid EXIF.
        int orientation = 1;
        if (decoder is JpegBitmapDecoder)
        {
            try
            {
                if (frame.Metadata is BitmapMetadata md && md.GetQuery("/app1/ifd/{ushort=274}") is ushort tag)
                    orientation = tag;
            }
            catch (NotSupportedException) { }
        }
        var transform = new TransformGroup();
        double scale = Math.Min(1d, (double)MaxEdge / Math.Max(w, h));
        transform.Children.Add(new ScaleTransform(
            orientation is 2 or 5 ? -scale : scale, orientation is 4 or 7 ? -scale : scale));
        transform.Children.Add(new RotateTransform(orientation switch
        {
            3 => 180, 6 => 90, 5 or 7 or 8 => 270, _ => 0
        }));
        BitmapSource transformed = scale == 1 && orientation == 1 ? frame : new TransformedBitmap(frame, transform);
        var rgb = new FormatConvertedBitmap(transformed, PixelFormats.Bgr24, null, 0);
        w = rgb.PixelWidth;
        h = rgb.PixelHeight;
        ValidateDimensions(w, h);
        byte[] pixels = new byte[w * h * 3];
        rgb.CopyPixels(pixels, w * 3, 0);
        var preview = FromPixels(w, h, pixels);
        Directory.CreateDirectory(Path.GetDirectoryName(_file)!);
        string temporary = _file + "." + Guid.NewGuid().ToString("N") + ".tmp";
        try
        {
            using (var writer = new BinaryWriter(new FileStream(temporary, FileMode.CreateNew, FileAccess.Write)))
            {
                writer.Write(Signature);
                writer.Write(w);
                writer.Write(h);
                writer.Write(pixels);
            }
            File.Move(temporary, _file, overwrite: true);
        }
        finally { File.Delete(temporary); }
        return preview;
    }

    public void Reset()
    {
        if (Directory.Exists(Path.GetDirectoryName(_file))) File.Delete(_file);
    }

    public BitmapSource? Load()
    {
        try
        {
            if (!Exists || File.GetAttributes(_file).HasFlag(FileAttributes.ReparsePoint)) return null;
            using var stream = new FileStream(_file, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete);
            using var reader = new BinaryReader(stream);
            if (reader.ReadInt32() != Signature) return null;
            int w = reader.ReadInt32(), h = reader.ReadInt32();
            ValidateDimensions(w, h);
            int size = w * h * 3;
            if (stream.Length != 12L + size) return null;
            var pixels = new byte[size];
            stream.ReadExactly(pixels);
            return FromPixels(w, h, pixels);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or InvalidDataException)
        {
            return null;
        }
    }

    private static void ValidateDimensions(int width, int height)
    {
        if (width is < 1 or > MaxEdge || height is < 1 or > MaxEdge)
            throw new InvalidDataException();
    }

    private static BitmapSource FromPixels(int w, int h, byte[] pixels)
    {
        var result = BitmapSource.Create(w, h, 96, 96, PixelFormats.Bgr24, null, pixels, w * 3);
        result.Freeze();
        return result;
    }
}
