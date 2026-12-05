using System.Buffers.Binary;
using PrismaticaBridge.Core.Media;
using Xunit.Abstractions;

namespace PrismaticaBridge.Tests;

/// <summary>Where the fixtures and FFmpeg are (FFmpeg: tools\ffmpeg-cache\dist, fetched by <c>build.ps1 -FfmpegOnly</c>).</summary>
internal static class MediaFixtures
{
    public static readonly string BridgeRoot = FindBridgeRoot();
    public static string FixturesRoot => Path.Combine(BridgeRoot, "tests", "fixtures");
    public static string MediaDir => Path.Combine(FixturesRoot, "media");
    public static string Media(string name) => Path.Combine(MediaDir, name);

    private static readonly Lazy<bool> Available = new(() =>
    {
        string dist = Path.Combine(BridgeRoot, "tools", "ffmpeg-cache", "dist");
        if (Directory.Exists(dist)) FfmpegLibrary.SearchPath = dist;
        return FfmpegLibrary.IsAvailable;
    });

    /// <summary>Skips the test when FFmpeg's libraries aren't fetched (run <c>pc-bridge\build.ps1 -FfmpegOnly</c>).</summary>
    public static void RequireFfmpeg() =>
        Skip.IfNot(Available.Value, "FFmpeg not in pc-bridge/tools/ffmpeg-cache/dist: run build.ps1 -FfmpegOnly");

    private static string FindBridgeRoot()
    {
        for (var d = new DirectoryInfo(AppContext.BaseDirectory); d != null; d = d.Parent)
            if (File.Exists(Path.Combine(d.FullName, "PrismaticaBridge.sln"))) return d.FullName;
        throw new DirectoryNotFoundException("pc-bridge not found above " + AppContext.BaseDirectory);
    }

    /// <summary>The fixtures' source: 16-bit stereo 48 kHz, as float.</summary>
    public static (float[] Pcm, int Channels, int Rate) Source()
    {
        byte[] b = File.ReadAllBytes(Media("source.wav"));
        int ch = BinaryPrimitives.ReadInt16LittleEndian(b.AsSpan(22));
        int rate = BinaryPrimitives.ReadInt32LittleEndian(b.AsSpan(24));
        int at = 12;
        while (at + 8 <= b.Length)
        {
            int size = BinaryPrimitives.ReadInt32LittleEndian(b.AsSpan(at + 4));
            if (b[at] == 'd' && b[at + 1] == 'a' && b[at + 2] == 't' && b[at + 3] == 'a')
            {
                var pcm = new float[size / 2];
                for (int i = 0; i < pcm.Length; i++) pcm[i] = BinaryPrimitives.ReadInt16LittleEndian(b.AsSpan(at + 8 + i * 2)) / 32768f;
                return (pcm, ch, rate);
            }
            at += 8 + size + (size & 1);
        }
        throw new InvalidDataException("no data chunk");
    }

    public static float[] ReadAll(Core.Library.IAudioFileDecoder d, int chunk = 4096)
    {
        var all = new List<float>();
        var buf = new float[chunk * d.Channels];
        int n;
        while ((n = d.Read(buf, chunk)) > 0) all.AddRange(buf.AsSpan(0, n * d.Channels).ToArray());
        return all.ToArray();
    }
}

/// <summary>
/// <see cref="FfmpegDecoder"/> on the fixtures in tests/fixtures/media (made from source.wav: see its README): totals,
/// frame 0 against the source, sample-accurate seeks, the decoder offset. Skipped without FFmpeg's libraries.
/// </summary>
public class MediaDecoderTests
{
    private const int SourceFrames = 120000;   // 2.5 s at 48 kHz
    private readonly ITestOutputHelper _out;

    public MediaDecoderTests(ITestOutputHelper output) => _out = output;

    public static IEnumerable<object[]> Files() => new[]
    {
        new object[] { "source.wav", true }, new object[] { "flac.flac", true }, new object[] { "opus.webm", false },
        new object[] { "aac.m4a", false }, new object[] { "mp3.mp3", false }, new object[] { "vorbis.ogg", false },
    };

    [SkippableTheory]
    [MemberData(nameof(Files))]
    public void OpensWithTheSourcesLengthAndFrameZero(string file, bool lossless)
    {
        MediaFixtures.RequireFfmpeg();
        var (src, _, _) = MediaFixtures.Source();
        using var d = FfmpegDecoder.Open(MediaFixtures.Media(file));
        Assert.Equal(48000, d.SampleRate);
        Assert.Equal(2, d.Channels);
        float[] all = MediaFixtures.ReadAll(d);
        long decoded = all.Length / 2;
        int lag = BestLag(src, all, 2, 2048);
        double err = MaxDiff(src, all, Math.Min(src.Length, all.Length));
        _out.WriteLine($"{file}: Frames {d.Frames}, decoded {decoded}, lag {lag}, max diff at lag 0 {err:0.0000}");

        // Every format here carries its gapless data (FLAC/WAV exact; Opus pre-skip and Matroska's DiscardPadding;
        // the MP4 edit list; LAME's delay and padding; Ogg's granules): FFmpeg gives the source's frames exactly.
        Assert.Equal(SourceFrames, d.Frames);
        Assert.Equal(d.Frames, decoded);
        Assert.Equal(0, lag);
        if (lossless) Assert.True(err < 1e-6, $"lossless differs by {err}");
    }

    /// <summary>
    /// How far a seek's samples may differ from the decode from the start once in place: none for FLAC, WAV, MP3 and
    /// Vorbis (their state settles within the pre-roll); Opus's SILK/CELT state converges but not to the bit; FFmpeg's
    /// AAC encoder uses PNS (noise substitution), whose decoder-side random generator restarts on a flush, so noise bands
    /// differ (the same file without PNS is bit-exact after a seek). The position itself must be exact for all.
    /// </summary>
    private static double SeekTolerance(string file) => file switch
    {
        "opus.webm" => 1e-3,
        // A different FFmpeg build rounds MP3's float path by up to one 16-bit step (1/32768) after a seek; the
        // position is still exact, and the app works in 16 bits where the samples agree.
        "mp3.mp3" => 1e-6 + 1.0 / 32768,
        "aac.m4a" => 0.08,
        _ => 1e-6,
    };

    [SkippableTheory]
    [MemberData(nameof(Files))]
    public void SeekEqualsDecodingFromTheStart(string file, bool lossless)
    {
        _ = lossless;
        MediaFixtures.RequireFfmpeg();
        float[] full;
        using (var d = FfmpegDecoder.Open(MediaFixtures.Media(file))) full = MediaFixtures.ReadAll(d);
        long frames = full.Length / 2;
        long[] targets = { 100000, 1, 30000, 0, 60001, 777, 47999, frames - 500, 90123, 30001 };

        // One decoder seeking around (from wherever the last read left it), and a fresh one per target (a seek right
        // after opening).
        using var s = FfmpegDecoder.Open(MediaFixtures.Media(file));
        foreach (bool fresh in new[] { false, true })
        {
            foreach (long target in targets)
            {
                FfmpegDecoder dec = fresh ? FfmpegDecoder.Open(MediaFixtures.Media(file)) : s;
                try
                {
                    dec.Seek(target);
                    int want = (int)Math.Min(4096, frames - target);
                    var buf = new float[want * 2];
                    int got = 0;
                    while (got < want)
                    {
                        int n = dec.Read(buf.AsSpan(got * 2), want - got);
                        if (n == 0) break;
                        got += n;
                    }
                    Assert.Equal(want, got);
                    var (lag, diff) = BestMatch(buf, full, target, 400);
                    _out.WriteLine($"{file} {(fresh ? "fresh" : "same")}: seek {target}: lag {lag}, max diff {diff:g3}");
                    Assert.Equal(0, lag);
                    Assert.True(diff <= SeekTolerance(file), $"{file}: seek {target} differs from the decode from the start by {diff}");
                }
                finally
                {
                    if (fresh) dec.Dispose();
                }
            }
        }
    }

    /// <summary>The shift of <paramref name="got"/> against <paramref name="full"/> at <paramref name="at"/> that fits best (left channel), and the error there.</summary>
    private static (int Lag, double MaxDiff) BestMatch(float[] got, float[] full, long at, int maxLag)
    {
        int n = got.Length / 2;
        int bestLag = 0;
        double best = double.MaxValue;
        for (int lag = -maxLag; lag <= maxLag; lag++)
        {
            long st = at + lag;
            if (st < 0 || st + n > full.Length / 2) continue;
            double e = 0;
            for (int i = 0; i < n * 2 && e < best; i++) e = Math.Max(e, Math.Abs(got[i] - full[st * 2 + i]));
            if (e < best) { best = e; bestLag = lag; }
        }
        return (bestLag, best);
    }

    [SkippableFact]
    public void DecoderOffsetDropsOrPads()
    {
        MediaFixtures.RequireFfmpeg();
        string path = MediaFixtures.Media("flac.flac");
        float[] full;
        using (var d = FfmpegDecoder.Open(path)) full = MediaFixtures.ReadAll(d);

        using (var drop = FfmpegDecoder.Open(path, 100))
        {
            Assert.Equal(SourceFrames - 100, drop.Frames);
            float[] got = MediaFixtures.ReadAll(drop);
            Assert.Equal(full.AsSpan(200).ToArray(), got);
            drop.Seek(50000);
            var b = new float[20];
            Assert.Equal(10, drop.Read(b, 10));
            Assert.Equal(full.AsSpan((50000 + 100) * 2, 20).ToArray(), b);
        }
        using (var pad = FfmpegDecoder.Open(path, -50))
        {
            Assert.Equal(SourceFrames + 50, pad.Frames);
            float[] got = MediaFixtures.ReadAll(pad, 37);
            Assert.All(got.AsSpan(0, 100).ToArray(), v => Assert.Equal(0f, v));
            Assert.Equal(full, got.AsSpan(100).ToArray());
            pad.Seek(10);
            var b = new float[100];
            Assert.Equal(50, pad.Read(b, 50));
            Assert.All(b.AsSpan(0, 80).ToArray(), v => Assert.Equal(0f, v));
            Assert.Equal(full.AsSpan(0, 20).ToArray(), b.AsSpan(80, 20).ToArray());
        }
    }

    [SkippableFact]
    public void ReadsPastTheEndGiveNothing()
    {
        MediaFixtures.RequireFfmpeg();
        using var d = FfmpegDecoder.Open(MediaFixtures.Media("opus.webm"));
        d.Seek(d.Frames + 1000);
        Assert.Equal(0, d.Read(new float[200], 100));
        d.Seek(d.Frames - 10);
        Assert.Equal(10, d.Read(new float[200], 100));
        Assert.Equal(0, d.Read(new float[200], 100));
    }

    [SkippableFact]
    public void FlacWithAnAttachedCoverDecodesTheAudioStreamExactly()
    {
        MediaFixtures.RequireFfmpeg();
        var (src, _, _) = MediaFixtures.Source();
        using var d = FfmpegDecoder.Open(MediaFixtures.Media("flac-cover.flac"));
        Assert.Equal(48000, d.SampleRate);
        Assert.Equal(2, d.Channels);
        Assert.Equal(SourceFrames, d.Frames);
        float[] all = MediaFixtures.ReadAll(d);
        Assert.Equal(SourceFrames, all.Length / 2);
        double err = MaxDiff(src, all, Math.Min(src.Length, all.Length));
        _out.WriteLine($"flac-cover: {d.Frames} frames, max diff {err:0.000000}");
        Assert.True(err < 1e-6, $"the audio stream differs from the source by {err}");
    }

    public static IEnumerable<object[]> BrokenWavs() => new[]
    {
        new object[] { "wav-broken-list.wav" },
        new object[] { "wav-odd-chunk.wav" },
        new object[] { "wav-truncated-data.wav" },
    };

    /// <summary>A malformed LIST, an odd chunk or an overrunning data size is walked defensively: the same samples.</summary>
    [SkippableTheory]
    [MemberData(nameof(BrokenWavs))]
    public void BrokenWavChunksStillDecodeTheSameSamples(string file)
    {
        float[] intact;
        using (var d = WavDecoder.Open(MediaFixtures.Media("wav-short.wav"))) intact = MediaFixtures.ReadAll(d);

        var opened = FfmpegDecoderFactory.Instance.Open(MediaFixtures.Media(file), 0);
        Assert.IsType<WavDecoder>(opened);
        using var decoded = opened;
        float[] got = MediaFixtures.ReadAll(decoded);
        _out.WriteLine($"{file}: {decoded.Frames} frames");
        Assert.Equal(intact.Length, got.Length);
        Assert.Equal(intact, got);
    }

    [SkippableFact]
    public void TheFactoryPrefersTheInHouseWavDecoder()
    {
        var (_, channels, rate) = MediaFixtures.Source();
        using var d = FfmpegDecoderFactory.Instance.Open(MediaFixtures.Media("source.wav"), 0);
        var wav = Assert.IsType<WavDecoder>(d);
        Assert.Equal(48000, wav.SampleRate);
        Assert.Equal(2, wav.Channels);
        Assert.Equal(SourceFrames, wav.Frames);
        Assert.Equal(channels, wav.Channels);
        Assert.Equal(rate, wav.SampleRate);
    }

    [SkippableTheory]
    [InlineData("wav-24bit.wav")]
    [InlineData("wav-float.wav")]
    public void OtherWavDepthsDecodeLikeTheSource(string file)
    {
        var (src, _, _) = MediaFixtures.Source();
        using var d = WavDecoder.Open(MediaFixtures.Media(file));
        Assert.Equal(SourceFrames, d.Frames);
        float[] all = MediaFixtures.ReadAll(d);
        Assert.Equal(src.Length, all.Length);
        double err = MaxDiff(src, all, src.Length);
        _out.WriteLine($"{file}: max diff {err:0.0000000}");
        Assert.True(err < 1e-6, $"{file} differs from the source by {err}");
    }

    [SkippableFact]
    public void WavDecoderSeeksAndAppliesTheOffset()
    {
        var (src, _, _) = MediaFixtures.Source();
        using var d = WavDecoder.Open(MediaFixtures.Media("wav-24bit.wav"));
        d.Seek(50000);
        var b = new float[40];
        Assert.Equal(20, d.Read(b, 20));
        double err = MaxDiff(src.AsSpan(50000 * 2, 40).ToArray(), b, 40);
        Assert.True(err < 1e-6, $"seek differs by {err}");

        using var drop = WavDecoder.Open(MediaFixtures.Media("wav-short.wav"), 100);
        Assert.Equal(9600 - 100, drop.Frames);
        drop.Seek(1000);
        var got = new float[20];
        Assert.Equal(10, drop.Read(got, 10));
        Assert.Equal(src.AsSpan((1000 + 100) * 2, 20).ToArray(), got);

        using var pad = WavDecoder.Open(MediaFixtures.Media("wav-short.wav"), -50);
        Assert.Equal(9600 + 50, pad.Frames);
        var zero = new float[100];
        Assert.Equal(50, pad.Read(zero, 50));
        Assert.All(zero, v => Assert.Equal(0f, v));
    }

    [SkippableFact]
    public void DamagedFlacPlaysTheGapAsSilenceAndKeepsTheTimeline()
    {
        MediaFixtures.RequireFfmpeg();
        float[] intact;
        using (var d = FfmpegDecoder.Open(MediaFixtures.Media("flac.flac"))) intact = MediaFixtures.ReadAll(d);

        using var dec = FfmpegDecoder.Open(MediaFixtures.Media("flac-damaged.flac"));
        float[] damaged = MediaFixtures.ReadAll(dec);
        _out.WriteLine($"damaged: {damaged.Length / 2} frames, unreadable {dec.UnreadableFrames} ({dec.UnreadableFraction:0.000}), severe {dec.SeverelyDamaged}");

        // The container's STREAMINFO count is the timeline, damage or not.
        Assert.Equal(SourceFrames, dec.Frames);
        Assert.Equal(intact.Length, damaged.Length);
        Assert.True(dec.IsDamaged);
        Assert.True(dec.UnreadableFrames > 0);
        Assert.False(dec.SeverelyDamaged, "the fixture's damage is small");

        int first = -1, last = -1;
        for (int i = 0; i < damaged.Length; i++)
        {
            if (damaged[i] == intact[i]) continue;
            if (first < 0) first = i;
            last = i;
        }
        Assert.True(first > 0 && last < damaged.Length - 1, "the damage is in the middle");
        _out.WriteLine($"damaged samples {first}..{last} (frames {first / 2}..{last / 2})");

        // Everything before and after the loss is the intact audio at the same index (nothing shifted).
        Assert.Equal(0.0, MaxDiff(intact.AsSpan(0, first).ToArray(), damaged.AsSpan(0, first).ToArray(), first));
        int after = damaged.Length - (last + 1);
        Assert.Equal(0.0, MaxDiff(intact.AsSpan(last + 1, after).ToArray(), damaged.AsSpan(last + 1, after).ToArray(), after));

        // The damaged stretch is silence, and it is exactly what the property counted.
        for (int i = first; i <= last; i++) Assert.Equal(0f, damaged[i]);
        Assert.Equal((last - first + 1) / 2, dec.UnreadableFrames);

        // Positions after the gap still land on the source: the timeline did not move.
        dec.Seek(70000);
        var buf = new float[40];
        Assert.Equal(20, dec.Read(buf, 20));
        Assert.Equal(0.0, MaxDiff(intact.AsSpan(70000 * 2, 40).ToArray(), buf, 40));
    }

    [SkippableFact]
    public void NotAudioThrowsAndDisposeIsSafe()
    {
        MediaFixtures.RequireFfmpeg();
        string junk = Path.Combine(Path.GetTempPath(), "prism-media-junk-" + Guid.NewGuid().ToString("N")[..8] + ".bin");
        File.WriteAllText(junk, "this is not audio at all, just some words in a file");
        try
        {
            Assert.Throws<InvalidDataException>(() => FfmpegDecoder.Open(junk));
            Assert.Throws<FileNotFoundException>(() => FfmpegDecoder.Open(junk + ".missing"));
            Assert.Throws<InvalidDataException>(() => FfmpegDecoderFactory.Instance.Open(junk, 0));
        }
        finally { File.Delete(junk); }

        var d = FfmpegDecoder.Open(MediaFixtures.Media("vorbis.ogg"));
        d.Dispose();
        d.Dispose();
        Assert.Throws<ObjectDisposedException>(() => d.Read(new float[4], 2));
    }

    [SkippableFact]
    public void ManyOpensDoNotLeak()
    {
        MediaFixtures.RequireFfmpeg();
        using var proc = System.Diagnostics.Process.GetCurrentProcess();
        void Round()
        {
            foreach (var f in new[] { "opus.webm", "aac.m4a", "mp3.mp3" })
            {
                using var d = FfmpegDecoder.Open(MediaFixtures.Media(f));
                d.Seek(60000);
                d.Read(new float[2048], 1024);
            }
        }
        for (int i = 0; i < 5; i++) Round();
        proc.Refresh();
        long before = proc.PrivateMemorySize64;
        for (int i = 0; i < 60; i++) Round();
        proc.Refresh();
        long grew = proc.PrivateMemorySize64 - before;
        _out.WriteLine($"private bytes grew {grew / 1024} KB over 180 opens");
        Assert.True(grew < 40L * 1024 * 1024, $"grew {grew / 1024} KB");
    }

    private static int BestLag(float[] a, float[] b, int ch, int maxLag)
    {
        int frames = Math.Min(a.Length, b.Length) / ch - 2 * maxLag;
        double best = double.NegativeInfinity;
        int bestLag = 0;
        for (int lag = -maxLag; lag <= maxLag; lag++)
        {
            double s = 0;
            for (int i = maxLag; i < frames; i += 3) s += (double)a[i * ch] * b[(i + lag) * ch];
            if (s > best) { best = s; bestLag = lag; }
        }
        return bestLag;
    }

    private static double MaxDiff(float[] a, float[] b, int n)
    {
        double m = 0;
        for (int i = 0; i < n; i++) m = Math.Max(m, Math.Abs(a[i] - b[i]));
        return m;
    }
}
