using System.Globalization;
using System.Text.Json;
using PrismaticaBridge.Core.Dsp;
using Xunit.Abstractions;

namespace PrismaticaBridge.Tests;

/// <summary>
/// The C# ports in Core/Dsp against the phone's own processors: every case in pc-bridge/tests/fixtures/dsp/manifest.json
/// (written by app/src/test/java/com/prism/music/DspGoldenFixtures.kt), driven as the generator drove the Kotlin one —
/// settings from "setup" before configure, configure, flush, then per buffer of bufferFrames the events at its first
/// frame, the buffer, its output; then end of stream. Every sample within 1 LSB; Sonic's and EdgeSilence's frame counts
/// (per buffer and at end of stream) and EdgeSilence's dropped frames exactly.
/// </summary>
public sealed class DspGoldenTests
{
    private readonly ITestOutputHelper _out;

    public DspGoldenTests(ITestOutputHelper output) => _out = output;

    private static string FixtureDir
    {
        get
        {
            // Copied next to the test assembly by the csproj; else found from the repository.
            var copied = Path.Combine(AppContext.BaseDirectory, "fixtures", "dsp");
            if (File.Exists(Path.Combine(copied, "manifest.json"))) return copied;
            for (var d = new DirectoryInfo(AppContext.BaseDirectory); d != null; d = d.Parent)
            {
                var p = Path.Combine(d.FullName, "pc-bridge", "tests", "fixtures", "dsp");
                if (File.Exists(Path.Combine(p, "manifest.json"))) return p;
                p = Path.Combine(d.FullName, "tests", "fixtures", "dsp");
                if (File.Exists(Path.Combine(p, "manifest.json"))) return p;
            }
            throw new DirectoryNotFoundException("pc-bridge/tests/fixtures/dsp not found");
        }
    }

    private static readonly Lazy<JsonElement> Manifest = new(() =>
        JsonDocument.Parse(File.ReadAllText(Path.Combine(FixtureDir, "manifest.json"))).RootElement.Clone());

    public static IEnumerable<object[]> Cases() =>
        Manifest.Value.GetProperty("cases").EnumerateArray().Select(c => new object[] { c.GetProperty("name").GetString()! });

    private static short[] ReadPcm(string file)
    {
        var bytes = File.ReadAllBytes(Path.Combine(FixtureDir, file));
        var s = new short[bytes.Length / 2];
        for (int i = 0; i < s.Length; i++) s[i] = (short)(bytes[2 * i] | (bytes[2 * i + 1] << 8));
        return s;
    }

    // The manifest's numbers are the shortest decimal that reads back to the same float/double.
    private static float F(JsonElement e) => float.Parse(e.GetRawText(), NumberStyles.Float, CultureInfo.InvariantCulture);
    private static double D(JsonElement e) => double.Parse(e.GetRawText(), NumberStyles.Float, CultureInfo.InvariantCulture);

    private sealed record Ev(int Frame, JsonElement Json);

    private sealed class Run
    {
        public readonly List<short> Out = new();
        public readonly List<int> PerBuffer = new();
        public int EosFrames;
    }

    /// <summary>One buffer (starting at input frame <paramref name="frame"/>) through the processor: its output.</summary>
    private delegate short[] BufferStep(ReadOnlySpan<short> buffer, int frame);

    /// <summary>The generator's loop: events at a buffer's first frame, the buffer, its output (frames).</summary>
    private static Run Drive(short[] input, int bufferFrames, List<Ev> events, Action<Ev> apply,
                             BufferStep process, Func<short[]>? endOfStream = null)
    {
        var run = new Run();
        int frames = input.Length / 2;
        int ei = 0;
        foreach (var e in events) Assert.True(e.Frame % bufferFrames == 0 && e.Frame < frames, $"event at {e.Frame} isn't a buffer start");
        for (int f = 0; f < frames;)
        {
            while (ei < events.Count && events[ei].Frame == f) apply(events[ei++]);
            int n = Math.Min(bufferFrames, frames - f);
            var o = process(input.AsSpan(2 * f, 2 * n), f);
            run.Out.AddRange(o);
            run.PerBuffer.Add(o.Length / 2);
            f += n;
        }
        if (endOfStream != null)
        {
            var o = endOfStream();
            run.Out.AddRange(o);
            run.EosFrames = o.Length / 2;
        }
        return run;
    }

    private static EqProfile? Profile(JsonElement e)
    {
        if (e.ValueKind == JsonValueKind.Null) return null;
        var filters = e.GetProperty("filters").EnumerateArray().Select(f => new EqFilter(
            f.GetProperty("type").GetString() switch
            {
                "PEAK" => EqFilterType.Peak,
                "LOW_SHELF" => EqFilterType.LowShelf,
                "HIGH_SHELF" => EqFilterType.HighShelf,
                "LOW_PASS" => EqFilterType.LowPass,
                "HIGH_PASS" => EqFilterType.HighPass,
                var t => throw new InvalidDataException(t),
            },
            D(f.GetProperty("hz")), D(f.GetProperty("gainDb")), D(f.GetProperty("q")))).ToList();
        return new EqProfile(e.GetProperty("name").GetString()!, D(e.GetProperty("preampDb")), filters);
    }

    private static BridgeEqSettings Eq(JsonElement e) => new()
    {
        Enabled = e.GetProperty("enabled").GetBoolean(),
        Bands = e.GetProperty("bands").EnumerateArray().Select(F).ToArray(),
        BassBoost = e.GetProperty("bassBoost").GetInt32(),
        LoudnessGainMb = e.GetProperty("loudnessGainMb").GetInt32(),
        PreampDb = F(e.GetProperty("preampDb")),
    };

    [Theory]
    [MemberData(nameof(Cases))]
    public void PortMatchesThePhone(string name)
    {
        var c = Manifest.Value.GetProperty("cases").EnumerateArray().First(x => x.GetProperty("name").GetString() == name);
        string processor = c.GetProperty("processor").GetString()!;
        int rate = c.GetProperty("sampleRate").GetInt32();
        int channels = c.GetProperty("channels").GetInt32();
        Assert.Equal(2, channels);
        int buffer = c.GetProperty("bufferFrames").GetInt32();
        var inputs = c.GetProperty("inputs");
        var input = ReadPcm(inputs.GetProperty("input").GetProperty("file").GetString()!);
        Assert.Equal(inputs.GetProperty("input").GetProperty("frames").GetInt32(), input.Length / 2);
        var outInfo = c.GetProperty("output");
        var expected = ReadPcm(outInfo.GetProperty("file").GetString()!);
        Assert.Equal(outInfo.GetProperty("frames").GetInt32(), expected.Length / 2);
        var setup = c.GetProperty("setup");
        var events = c.GetProperty("events").EnumerateArray().Select(e => new Ev(e.GetProperty("frame").GetInt32(), e))
            .OrderBy(e => e.Frame).ToList();
        var results = c.GetProperty("results");

        Run run;
        long? skipped = null;
        switch (processor)
        {
            case "NormalizerProcessor":
            {
                var p = new Normalizer
                {
                    AppVolume = F(setup.GetProperty("appVolume")),
                    FadeVolume = F(setup.GetProperty("fadeVolume")),
                    SleepVolume = F(setup.GetProperty("sleepVolume")),
                };
                var g = setup.GetProperty("setGainDb");
                if (g.ValueKind != JsonValueKind.Null) p.SetGainDb(F(g.GetProperty("db")), F(g.GetProperty("glideSec")));
                p.Configure(rate, channels);
                p.Flush();
                run = Drive(input, buffer, events, e =>
                {
                    var j = e.Json;
                    switch (j.GetProperty("action").GetString())
                    {
                        case "setGainDb": p.SetGainDb(F(j.GetProperty("db")), F(j.GetProperty("glideSec"))); break;
                        case "flush": p.Flush(); break;
                        case "appVolume": p.AppVolume = F(j.GetProperty("value")); break;
                        case "fadeVolume": p.FadeVolume = F(j.GetProperty("value")); break;
                        case "sleepVolume": p.SleepVolume = F(j.GetProperty("value")); break;
                        case var a: throw new InvalidDataException(a);
                    }
                }, (b, _) => { var o = new short[b.Length]; p.Process(b, o); return o; });
                break;
            }
            case "SpatialAudioProcessor":
            {
                var p = new Spatial();
                p.SetAmount(setup.GetProperty("enabled").GetBoolean(), F(setup.GetProperty("amount")));
                Assert.True(p.Configure(rate, channels));
                p.Flush();
                run = Drive(input, buffer, events, e =>
                {
                    var j = e.Json;
                    switch (j.GetProperty("action").GetString())
                    {
                        case "configure": p.SetAmount(j.GetProperty("enabled").GetBoolean(), F(j.GetProperty("amount"))); break;
                        case "flush": p.Flush(); break;
                        case var a: throw new InvalidDataException(a);
                    }
                }, (b, _) => { var o = new short[b.Length]; p.Process(b, o); return o; });
                break;
            }
            case "ParametricEqProcessor":
            {
                var p = new ParametricEq();
                p.SetProfile(Profile(setup.GetProperty("profile")), F(setup.GetProperty("strength")));
                p.Configure(rate, channels);
                p.Flush();
                run = Drive(input, buffer, events, e =>
                {
                    var j = e.Json;
                    Assert.Equal("configure", j.GetProperty("action").GetString());
                    p.SetProfile(Profile(j.GetProperty("profile")), F(j.GetProperty("strength")));
                }, (b, _) => { var o = new short[b.Length]; p.Process(b, o); return o; });
                break;
            }
            case "BridgeEffectsProcessor":
            {
                var p = new BridgeEffects { Routing = setup.GetProperty("routing").GetBoolean(), Settings = Eq(setup) };
                p.Configure(rate, channels);
                p.Flush();
                run = Drive(input, buffer, events, e =>
                {
                    Assert.Equal("settings", e.Json.GetProperty("action").GetString());
                    p.Settings = Eq(e.Json);
                }, (b, _) => { var o = new short[b.Length]; p.Process(b, o); return o; });
                break;
            }
            case "SonicAudioProcessor":
            {
                Assert.Equal("unchanged", setup.GetProperty("outputSampleRate").GetString());
                var p = new SonicProcessor();
                p.SetSpeed(F(setup.GetProperty("speed")));
                p.SetPitch(F(setup.GetProperty("pitch")));
                p.Configure(rate, channels);
                p.Flush();
                Assert.True(p.IsActive);
                run = Drive(input, buffer, events, _ => throw new InvalidDataException("no Sonic events"),
                    (b, _) => { p.QueueInput(b); return p.GetOutput(); },
                    () =>
                    {
                        p.QueueEndOfStream();
                        var all = new List<short>();
                        for (int guard = 0; !p.IsEnded && guard < 1000; guard++) all.AddRange(p.GetOutput());
                        all.AddRange(p.GetOutput());
                        Assert.True(p.IsEnded);
                        return all.ToArray();
                    });
                break;
            }
            case "EdgeSilenceProcessor":
            {
                var flush = c.GetProperty("flush");
                var songs = flush.GetProperty("timeline").EnumerateArray()
                    .Select(s => new EdgeSong(s.GetProperty("periodUid").GetString()!, s.GetProperty("durationUs").GetInt64())).ToList();
                Assert.Equal("OFF", setup.GetProperty("repeatMode").GetString());
                Assert.False(setup.GetProperty("shuffle").GetBoolean());
                var p = new EdgeSilence { Enabled = setup.GetProperty("enabled").GetBoolean() };
                p.Configure(rate, channels);
                var uid = flush.GetProperty("periodUid").GetString();
                p.Flush(songs, songs.FindIndex(s => s.Id == uid), flush.GetProperty("positionOffsetUs").GetInt64());
                run = Drive(input, buffer, events, _ => throw new InvalidDataException("no EdgeSilence events"),
                    (b, _) =>
                    {
                        var o = new short[p.MaxOutputSamples(b.Length)];
                        int n = p.Process(b, o);
                        return o[..n];
                    },
                    () => { p.QueueEndOfStream(); return Array.Empty<short>(); });
                skipped = p.SkippedFrames;
                break;
            }
            case "VocalStemProcessor":
            {
                var vocals = ReadPcm(inputs.GetProperty("vocals").GetProperty("file").GetString()!);
                Assert.Equal(input.Length, vocals.Length);
                Assert.Equal(0, setup.GetProperty("lagFrames").GetInt32());
                var p = new SingMix { Level = F(setup.GetProperty("level")) };
                p.Configure(rate, channels);
                p.Restart();
                run = Drive(input, buffer, events, e =>
                {
                    Assert.Equal("level", e.Json.GetProperty("action").GetString());
                    p.Level = F(e.Json.GetProperty("value"));
                }, (b, f) => { var o = new short[b.Length]; p.Process(b, vocals.AsSpan(2 * f, b.Length), o); return o; });
                break;
            }
            default:
                throw new InvalidDataException(processor);
        }

        // Frame counts.
        Assert.Equal(expected.Length / 2, run.Out.Count / 2);
        if (results.TryGetProperty("outputFramesPerBuffer", out var per))
            Assert.Equal(per.EnumerateArray().Select(x => x.GetInt32()).ToList(), run.PerBuffer);
        if (results.TryGetProperty("eosOutputFrames", out var eos))
            Assert.Equal(eos.GetInt32(), run.EosFrames);
        if (results.TryGetProperty("droppedFrames", out var dropped))
        {
            Assert.Equal(dropped.GetInt64(), input.Length / 2 - run.Out.Count / 2);
            Assert.Equal(results.GetProperty("skippedFrames").GetInt64(), skipped);
        }

        // Samples.
        int maxDiff = 0, diffs = 0, firstAt = -1;
        for (int i = 0; i < expected.Length; i++)
        {
            int d = Math.Abs(expected[i] - run.Out[i]);
            if (d > 0) { diffs++; if (firstAt < 0) firstAt = i; }
            maxDiff = Math.Max(maxDiff, d);
        }
        _out.WriteLine($"DSPGOLDEN {name}: frames {run.Out.Count / 2}, max diff {maxDiff} LSB, {diffs} samples differ" +
                       (firstAt >= 0 ? $" (first at sample {firstAt})" : ""));
        Assert.True(maxDiff <= 1, $"{name}: max difference {maxDiff} LSB (first differing sample {firstAt}, {diffs} differ)");
    }
}
