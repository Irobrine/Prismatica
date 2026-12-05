using PrismaticaBridge.Core.Dsp;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Media;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Render;

namespace PrismaticaBridge.Tests;

/// <summary>Forms and stems for render tests, in memory.</summary>
internal sealed class FakeFormSource : IRenderFormSource
{
    public Dictionary<string, StoredForm> Forms { get; } = new();
    public Dictionary<string, byte[]> Vocals { get; } = new();
    public HashSet<string> NotCopyable { get; } = new();

    public void Add(string formId, string path, FormState state = FormState.Complete, long offset = 0) =>
        Forms[formId] = new StoredForm(formId, path, "audio/flac", 0, Array.Empty<byte>(), "", 48000, 2, 0, offset, state, 0);

    public StoredForm? Form(string formId) => Forms.TryGetValue(formId, out var f) ? f : null;
    public bool IsCopyable(string formId) => !NotCopyable.Contains(formId);
    public bool HasVocals(string formId) => Vocals.ContainsKey(formId);
    public Stream? OpenVocals(string formId) => Vocals.TryGetValue(formId, out var b) ? new MemoryStream(b, false) : null;
}

/// <summary>"Files" of float PCM by path.</summary>
internal sealed class MemoryDecoderFactory : IAudioFileDecoderFactory
{
    public Dictionary<string, float[]> Files { get; } = new();
    public int Channels { get; init; } = 2;
    public int Rate { get; init; } = 48000;
    public int Opened;

    public IAudioFileDecoder Open(string path, long decoderOffset)
    {
        if (!Files.TryGetValue(path, out var pcm)) throw new InvalidDataException("no such file");
        Opened++;
        return new MemoryDecoder(pcm, Channels, Rate);
    }

    private sealed class MemoryDecoder : IAudioFileDecoder
    {
        private readonly float[] _pcm;
        private long _next;
        public MemoryDecoder(float[] pcm, int channels, int rate) { _pcm = pcm; Channels = channels; SampleRate = rate; }
        public int SampleRate { get; }
        public int Channels { get; }
        public long Frames => _pcm.Length / Channels;
        public long DecoderOffset => 0;
        public void Seek(long frame) => _next = frame;
        public int Read(Span<float> destination, int frames)
        {
            int n = (int)Math.Max(0, Math.Min(frames, Frames - _next));
            _pcm.AsSpan((int)(_next * Channels), n * Channels).CopyTo(destination);
            _next += n;
            return n;
        }
        public void Dispose() { }
    }
}

internal static class RenderTestSignal
{
    /// <summary>A deterministic 16-bit stereo signal under half scale (so the headphone EQ's post-flush fade keeps it exact).</summary>
    public static short[] Shorts(int frames, int seed = 0, int channels = 2)
    {
        var s = new short[frames * channels];
        for (int i = 0; i < frames; i++)
            for (int c = 0; c < channels; c++)
                s[i * channels + c] = (short)((i * (37 + seed) + c * 1000 + seed * 7919) % 30000 - 15000);
        return s;
    }

    public static float[] Floats(short[] s) => s.Select(x => x / 32768f).ToArray();

    public static short[] ToShorts(ReadOnlySpan<float> f)
    {
        var s = new short[f.Length];
        for (int i = 0; i < f.Length; i++) s[i] = (short)Math.Round(f[i] * 32768f);
        return s;
    }

    /// <summary>Renders until <paramref name="frames"/> or nothing more comes, in calls of <paramref name="chunk"/>.</summary>
    public static short[] Render(IRenderPipeline p, int frames, int chunk = 1 << 20)
    {
        var all = new List<short>();
        var buf = new float[Math.Min(chunk, frames) * p.Channels];
        while (all.Count < frames * p.Channels)
        {
            int want = Math.Min(chunk, frames - all.Count / p.Channels);
            int n = p.Render(buf, want);
            if (n == 0) break;
            all.AddRange(ToShorts(buf.AsSpan(0, n * p.Channels)));
        }
        return all.ToArray();
    }
}

public class RenderPipelineTests
{
    private const uint Id = 7;
    private const int Rate = 48000;

    private static RstreamOpenMessage Open(params RenderFx[] fx) => new(Id, Rate, 2, 0, 250, 1f, fx);

    private static (RenderPipeline P, FakeFormSource Src, MemoryDecoderFactory Dec, List<RstreamMissMessage> Misses) Make(params RenderFx[] fx)
    {
        var src = new FakeFormSource();
        var dec = new MemoryDecoderFactory();
        var p = new RenderPipeline(Open(fx), src, dec);
        var misses = new List<RstreamMissMessage>();
        p.Miss += m => { lock (misses) misses.Add(m); };
        return (p, src, dec, misses);
    }

    private static short[] AddForm(FakeFormSource src, MemoryDecoderFactory dec, string formId, int frames, int seed = 0)
    {
        var s = RenderTestSignal.Shorts(frames, seed);
        src.Add(formId, "mem:" + formId);
        dec.Files["mem:" + formId] = RenderTestSignal.Floats(s);
        return s;
    }

    private static RstreamPieceMessage Copy(ulong at, string form, ulong source) => new(Id, at, RenderPieceKind.Copy, form, "song:" + form, source);
    private static RstreamPieceMessage Silence(ulong at) => new(Id, at, RenderPieceKind.Silence);
    private static RstreamPieceMessage Inline(ulong at) => new(Id, at, RenderPieceKind.Inline);

    [Fact]
    public void NeverRendersPastTheGrant()
    {
        var (p, _, _, _) = Make();
        p.AddPiece(Silence(0));
        var buf = new float[10000 * 2];
        Assert.Equal(0, p.Render(buf, 5000));
        p.Grant(1000);
        Assert.Equal(1000, p.Render(buf, 5000));
        Assert.Equal(0, p.Render(buf, 5000));
        p.Grant(800); // a smaller grant never takes back
        Assert.Equal(1000UL, p.Granted);
        p.Grant(1500);
        Assert.Equal(300, p.Render(buf, 300));
        Assert.Equal(200, p.Render(buf, 5000));
        Assert.Equal(1500UL, p.Rendered);
        Assert.Equal(1500UL, p.Granted);
    }

    [Fact]
    public void DrainPadsToTheGrant()
    {
        var (p, _, _, _) = Make();
        p.AddPiece(Inline(0));
        var pcm = RenderTestSignal.Shorts(300, 3);
        p.AddInline(0, RenderTestSignal.Floats(pcm), 300);
        p.Grant(1000);
        var first = RenderTestSignal.Render(p, 1000);
        Assert.Equal(300 * 2, first.Length); // waits for more inline audio
        Assert.False(p.IsFinished);
        p.Drain();
        var rest = RenderTestSignal.Render(p, 1000);
        Assert.Equal(700 * 2, rest.Length);
        Assert.All(rest, s => Assert.Equal(0, s));
        Assert.Equal(pcm, first);
        Assert.Equal(1000UL, p.Rendered);
        Assert.True(p.IsFinished);
    }

    [Fact]
    public void DrainTrimsToTheGrantWithSonicHoldingOutput()
    {
        var (p, src, dec, _) = Make(new SpeedPitchFx(1.25f, 1.1f));
        AddForm(src, dec, "a", 48000);
        p.AddPiece(Copy(0, "a", 0));
        p.Grant(10000);
        p.Drain();
        var all = RenderTestSignal.Render(p, 50000, 777);
        Assert.Equal(10000 * 2, all.Length);
        Assert.Equal(10000UL, p.Rendered);
        Assert.True(p.IsFinished);
        Assert.Equal(0, p.Render(new float[200], 100));
    }

    [Fact]
    public void PiecesSwitchAtTheirExactFrames()
    {
        var (p, src, dec, misses) = Make();
        var a = AddForm(src, dec, "a", 10000, 1);
        var inline = RenderTestSignal.Shorts(500, 9);
        p.AddPiece(Copy(0, "a", 100));
        p.AddPiece(Inline(1000));
        p.AddInline(1000, RenderTestSignal.Floats(inline), 500);
        p.AddPiece(Silence(1500));
        p.AddPiece(Copy(2000, "a", 5000));
        p.Grant(3000);
        var got = RenderTestSignal.Render(p, 3000, 700);
        Assert.Empty(misses);
        Assert.Equal(3000 * 2, got.Length);
        Assert.Equal(a.AsSpan(100 * 2, 1000 * 2).ToArray(), got.AsSpan(0, 1000 * 2).ToArray());
        Assert.Equal(inline, got.AsSpan(1000 * 2, 500 * 2).ToArray());
        Assert.All(got.AsSpan(1500 * 2, 500 * 2).ToArray(), s => Assert.Equal(0, s));
        Assert.Equal(a.AsSpan(5000 * 2, 1000 * 2).ToArray(), got.AsSpan(2000 * 2, 1000 * 2).ToArray());
        Assert.Equal(1, dec.Opened); // one decoder for the form, sought
    }

    [Fact]
    public void AnEmptyFormIdPlaysInline()
    {
        var (p, _, _, misses) = Make();
        var inline = RenderTestSignal.Shorts(400, 4);
        p.AddPiece(new RstreamPieceMessage(Id, 0, RenderPieceKind.Copy, "", "", 0));
        p.AddInline(0, RenderTestSignal.Floats(inline), 400);
        p.Grant(400);
        Assert.Equal(inline, RenderTestSignal.Render(p, 400));
        Assert.Empty(misses);
    }

    /// <summary>The chain as the phone runs it (the ports directly), in the same buffers.</summary>
    private sealed class DirectChain
    {
        public readonly ParametricEq Peq = new();
        public readonly Spatial Spatial = new();
        public readonly Normalizer Norm = new();
        public readonly BridgeEffects Fx = new();
        public DirectChain()
        {
            Peq.Configure(Rate, 2); Spatial.Configure(Rate, 2); Norm.Configure(Rate, 2); Fx.Configure(Rate, 2);
        }
        public void Flush() { Peq.Flush(); Spatial.Flush(); Norm.Flush(); Fx.Flush(); }
        public void Run(Span<short> b) { Peq.Process(b, b); Spatial.Process(b, b); Norm.Process(b, b); Fx.Process(b, b); }
    }

    [Fact]
    public void AnEffectAtAFrameSplitsTheBuffer()
    {
        var (p, src, dec, _) = Make();
        var a = AddForm(src, dec, "a", 4000, 2);
        p.AddPiece(Copy(0, "a", 0));
        p.ApplyFx(1000, new RenderFx[] { new ChainVolumeFx(0.5f) });
        p.Grant(3000);
        var got = RenderTestSignal.Render(p, 3000);

        var d = new DirectChain();
        d.Flush();
        var exp = a.AsSpan(0, 3000 * 2).ToArray();
        d.Run(exp.AsSpan(0, 1000 * 2));
        d.Norm.AppVolume = 0.5f;
        d.Run(exp.AsSpan(1000 * 2));
        Assert.Equal(exp, got);
        Assert.Equal(a.AsSpan(0, 1000 * 2).ToArray(), got.AsSpan(0, 1000 * 2).ToArray()); // neutral before the frame
        Assert.NotEqual(a.AsSpan(2000 * 2, 100).ToArray(), got.AsSpan(2000 * 2, 100).ToArray());
    }

    [Fact]
    public void WithEffectsItEqualsTheDspPortsRunDirectly()
    {
        var bands = new float[] { 3, 0, -2, 0, 1.5f, 0, 0, -4, 0, 2 };
        var hp = new HeadphoneEqFx(new[] { new HeadphoneFilter(1, 105, 4, 0.7f), new HeadphoneFilter(0, 3000, -3, 2f) }, 0.7f, -2.5f);
        var (p, src, dec, _) = Make(new SongGainFx(-3f, 0.1f), new ChainVolumeFx(0.8f), new EqFx(true, -1f, bands, 400, 150), hp, new SpatialFx(0.6f));
        var a = AddForm(src, dec, "a", 5000, 5);
        p.AddPiece(Copy(0, "a", 0));
        var bands2 = new float[] { 0, 0, 0, 0, 0, 0, 6, 0, 0, 0 };
        p.ApplyFx(2000, new RenderFx[] { new SpatialFx(0.2f), new EqFx(true, 0f, bands2, 0, 0), new SongGainFx(2f, 0.5f) });
        p.Grant(4000);
        var got = RenderTestSignal.Render(p, 4000);

        var d = new DirectChain();
        d.Norm.SetGainDb(-3f, 0.1f);
        d.Norm.AppVolume = 0.8f;
        d.Fx.Settings = new BridgeEqSettings { Enabled = true, PreampDb = -1f, Bands = bands, BassBoost = 400, LoudnessGainMb = 150 };
        d.Peq.SetProfile(new EqProfile("", -2.5f, new[] { new EqFilter(EqFilterType.LowShelf, 105, 4, 0.7f), new EqFilter(EqFilterType.Peak, 3000, -3, 2f) }), 0.7f);
        d.Spatial.SetAmount(true, 0.6f);
        d.Flush();
        var exp = a.AsSpan(0, 4000 * 2).ToArray();
        d.Run(exp.AsSpan(0, 2000 * 2));
        d.Spatial.SetAmount(true, 0.2f);
        d.Fx.Settings = new BridgeEqSettings { Enabled = true, PreampDb = 0f, Bands = bands2 };
        d.Norm.SetGainDb(2f, 0.5f);
        d.Run(exp.AsSpan(2000 * 2));
        Assert.Equal(exp, got);
    }

    [Fact]
    public void SingSubtractsThePcsStems()
    {
        var (p, src, dec, misses) = Make(new SingFx(true, 0.2f, SingSource.SongVocals));
        var a = AddForm(src, dec, "a", 3000, 6);
        var vocals = RenderTestSignal.Shorts(3000, 11);
        var bytes = new byte[vocals.Length * 2];
        Buffer.BlockCopy(vocals, 0, bytes, 0, bytes.Length);
        src.Vocals["a"] = bytes;
        p.AddPiece(Copy(0, "a", 500));
        p.Grant(2000);
        var got = RenderTestSignal.Render(p, 2000);
        Assert.Empty(misses);

        var sing = new SingMix();
        sing.Configure(Rate, 2);
        sing.Level = 0.2f;
        var exp = a.AsSpan(500 * 2, 2000 * 2).ToArray();
        sing.Process(exp, vocals.AsSpan(500 * 2, 2000 * 2), exp);
        var d = new DirectChain();
        d.Flush();
        d.Run(exp);
        Assert.Equal(exp, got);
    }

    [Fact]
    public void MissGoesOncePerFormWithItsReason()
    {
        var (p, src, dec, misses) = Make();
        src.Add("partial", "mem:partial", FormState.Partial);
        src.Add("bad", "mem:bad", FormState.Undecodable);
        AddForm(src, dec, "unplaced", 1000);
        src.NotCopyable.Add("unplaced");
        p.AddPiece(Copy(0, "nope", 0));
        p.AddPiece(Copy(100, "nope", 100000));
        p.AddPiece(Copy(200, "partial", 0));
        p.AddPiece(Copy(300, "bad", 0));
        p.AddPiece(Copy(400, "unplaced", 0));
        p.Grant(500);
        var got = RenderTestSignal.Render(p, 500);
        Assert.All(got, s => Assert.Equal(0, s)); // nothing to play: silence until the phone seeks
        Assert.Equal(new[]
        {
            new RstreamMissMessage(Id, "nope", RenderMissReason.NotHeld),
            new RstreamMissMessage(Id, "partial", RenderMissReason.NotHeld),
            new RstreamMissMessage(Id, "bad", RenderMissReason.CantDecode),
            new RstreamMissMessage(Id, "unplaced", RenderMissReason.CantDecode),
        }, misses);
    }

    [Fact]
    public void SingWithoutStemsSendsMiss3()
    {
        var (p, src, dec, misses) = Make(new SingFx(true, 0f, SingSource.SongVocals));
        AddForm(src, dec, "a", 1000);
        p.AddPiece(Copy(0, "a", 0));
        Assert.Equal(new[] { new RstreamMissMessage(Id, "a", RenderMissReason.NoStems) }, misses);
        p.Grant(500);
        RenderTestSignal.Render(p, 500);
        Assert.Single(misses);
    }

    [Fact]
    public void SpeedChangeFrameCountsFollowSonic()
    {
        const int total = 48000, change = 4800, granted = 30000;
        var (p, _, _, _) = Make();
        var pcm = RenderTestSignal.Shorts(total, 8);
        p.AddPiece(Inline(0));
        p.AddInline(0, RenderTestSignal.Floats(pcm), total);
        p.ApplyFx(change, new RenderFx[] { new SpeedPitchFx(1.5f, 1.2f) });
        p.Grant(granted);
        var got = RenderTestSignal.Render(p, granted);
        Assert.Equal(granted * 2, got.Length);
        long fed = p.PreSonicFrames;
        Assert.True(fed > change);

        // Sonic directly: pass-through to the change, drained, new parameters, flushed, then the same input.
        var sonic = new SonicProcessor();
        sonic.Configure(Rate, 2);
        sonic.Flush();
        var output = new List<short>();
        sonic.QueueInput(pcm.AsSpan(0, change * 2));
        output.AddRange(sonic.GetOutput());
        sonic.QueueEndOfStream();
        output.AddRange(sonic.GetOutput());
        sonic.SetSpeed(1.5f);
        sonic.SetPitch(1.2f);
        sonic.Flush();
        sonic.QueueInput(pcm.AsSpan(change * 2, (int)(fed - change) * 2));
        output.AddRange(sonic.GetOutput());

        Assert.Equal(output.Count / 2, p.ProducedFrames);
        Assert.Equal(output.Take(granted * 2).ToArray(), got);
        Assert.Equal((1.5f, 1.2f), p.SpeedPitch);
    }

    [SkippableFact]
    public void ACopyOfTheFlacFixtureIsTheDecodedFileBitForBit()
    {
        MediaFixtures.RequireFfmpeg();
        var (source, ch, rate) = MediaFixtures.Source();
        Assert.Equal(2, ch);
        Assert.Equal(Rate, rate);
        var expected = RenderTestSignal.ToShorts(source);
        int frames = expected.Length / 2;

        var src = new FakeFormSource();
        src.Add("flac", MediaFixtures.Media("flac.flac"));
        using var p = new RenderPipeline(Open(), src, FfmpegDecoderFactory.Instance);
        var misses = new List<RstreamMissMessage>();
        p.Miss += misses.Add;
        p.AddPiece(Copy(0, "flac", 0));
        p.AddPiece(Copy(60000, "flac", 30000)); // a jump back: a seek
        p.Grant((ulong)frames);
        p.Drain();
        var got = RenderTestSignal.Render(p, frames, 1024);
        Assert.Empty(misses);
        Assert.Equal(frames * 2, got.Length);

        var want = expected.AsSpan(0, 60000 * 2).ToArray().Concat(expected.AsSpan(30000 * 2, (frames - 60000) * 2).ToArray()).ToArray();
        // The headphone EQ's 20 ms fade after a flush rounds through ×32767 on the phone too: within 1 LSB there, exact after.
        int fade = Rate / 50 * 2;
        for (int i = 0; i < want.Length; i++)
        {
            if (i < fade) Assert.InRange(got[i] - want[i], -1, 1);
            else if (got[i] != want[i]) Assert.Fail($"sample {i} (frame {i / 2}): {got[i]} != {want[i]}");
        }
    }
}
