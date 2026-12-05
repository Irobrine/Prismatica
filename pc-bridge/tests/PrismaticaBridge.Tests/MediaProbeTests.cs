using PrismaticaBridge.Core.Media;
using Xunit.Abstractions;

namespace PrismaticaBridge.Tests;

/// <summary>
/// <see cref="DecodeProbe"/>: the phone's first-second envelope (here: made from the fixtures' source, shifted by a
/// known amount, as a phone whose decoder places frame 0 elsewhere would send it) places FFmpeg's frame 0.
/// </summary>
public class MediaProbeTests
{
    private readonly ITestOutputHelper _out;

    public MediaProbeTests(ITestOutputHelper output) => _out = output;

    /// <summary>The phone's envelope when its frame j is the source's frame j + <paramref name="shift"/>.</summary>
    private static float[] PhoneEnvelope(float[] src, int ch, int rate, int shift)
    {
        int frames = src.Length / ch;
        var shifted = new float[frames * ch];
        for (int j = 0; j < frames; j++)
        {
            long s = j + shift;
            if (s < 0 || s >= frames) continue;
            for (int c = 0; c < ch; c++) shifted[j * ch + c] = src[s * ch + c];
        }
        return DecodeProbe.Envelope(shifted, ch, rate, 100);
    }

    [SkippableTheory]
    [InlineData("flac.flac", 0)]
    [InlineData("flac.flac", 137)]
    [InlineData("flac.flac", -211)]
    [InlineData("flac.flac", 2112)]
    [InlineData("opus.webm", 312)]
    [InlineData("opus.webm", 0)]
    [InlineData("aac.m4a", 1024)]
    [InlineData("aac.m4a", -1024)]
    [InlineData("mp3.mp3", 1105)]
    [InlineData("mp3.mp3", -529)]
    [InlineData("vorbis.ogg", -77)]
    public void FindsAKnownShift(string file, int shift)
    {
        MediaFixtures.RequireFfmpeg();
        var (src, ch, rate) = MediaFixtures.Source();
        var r = DecodeProbe.Run(MediaFixtures.Media(file), PhoneEnvelope(src, ch, rate, shift));
        _out.WriteLine($"{file} shift {shift}: {r}");
        Assert.Equal(DecodeProbeStatus.Ok, r.Status);
        Assert.Equal(48000, r.SampleRate);
        Assert.Equal(2, r.Channels);
        Assert.Equal(120000, r.Frames);
        if (file == "flac.flac")
        {
            // Lossless: the PC's decode is the phone's byte for byte, so frame 0 is placed at 0 without correlating.
            Assert.Equal(0, r.DecoderOffset);
            Assert.Equal(1.0, r.Confidence);
            return;
        }
        // Lossy: the codec's own smearing of the envelope moves the peak by a few frames at most.
        Assert.InRange(r.DecoderOffset, shift - 8, shift + 8);
        Assert.True(r.Confidence >= DecodeProbe.MinCorrelation);
    }

    [SkippableFact]
    public void LosslessIsPlacedEvenWhenTheFirstSecondIsSilent()
    {
        MediaFixtures.RequireFfmpeg();
        // The fixture's first 2 s are silent: correlation can't place them, but a lossless decode needs none.
        var silent = DecodeProbe.Run(MediaFixtures.Media("silent-start.flac"), new float[100]);
        _out.WriteLine(silent.ToString());
        Assert.Equal(DecodeProbeStatus.Ok, silent.Status);
        Assert.Equal(0, silent.DecoderOffset);
        Assert.Equal(120000, silent.Frames);

        var none = DecodeProbe.Run(MediaFixtures.Media("silent-start.flac"), Array.Empty<float>());
        Assert.Equal(DecodeProbeStatus.Ok, none.Status);
        Assert.Equal(0, none.DecoderOffset);
    }

    [SkippableFact]
    public void DamagedLosslessStillPlacesFrameZero()
    {
        MediaFixtures.RequireFfmpeg();
        // The mid-file damage is in the first 2 s: the probe's head decode meets it, silences it and still places 0.
        var r = DecodeProbe.Run(MediaFixtures.Media("flac-damaged.flac"), new float[100]);
        _out.WriteLine(r.ToString());
        Assert.Equal(DecodeProbeStatus.Ok, r.Status);
        Assert.Equal(0, r.DecoderOffset);
        Assert.Equal(120000, r.Frames);
    }

    [SkippableFact]
    public void ShiftBeyondTheSearchIsNotFound()
    {
        MediaFixtures.RequireFfmpeg();
        var (src, ch, rate) = MediaFixtures.Source();
        var r = DecodeProbe.Run(MediaFixtures.Media("aac.m4a"), PhoneEnvelope(src, ch, rate, 4000));
        _out.WriteLine(r.ToString());
        Assert.Equal(DecodeProbeStatus.OffsetNotFound, r.Status);
        Assert.Equal(120000, r.Frames);
    }

    [SkippableFact]
    public void SilentOrMissingEnvelopeIsNotFoundForLossy()
    {
        MediaFixtures.RequireFfmpeg();
        var silent = DecodeProbe.Run(MediaFixtures.Media("aac.m4a"), new float[100]);
        Assert.Equal(DecodeProbeStatus.OffsetNotFound, silent.Status);
        Assert.Equal(48000, silent.SampleRate);
        var none = DecodeProbe.Run(MediaFixtures.Media("aac.m4a"), Array.Empty<float>());
        Assert.Equal(DecodeProbeStatus.OffsetNotFound, none.Status);
        var flat = DecodeProbe.Run(MediaFixtures.Media("aac.m4a"), Enumerable.Repeat(0.1f, 100).ToArray());
        Assert.Equal(DecodeProbeStatus.OffsetNotFound, flat.Status);
    }

    [SkippableFact]
    public void UndecodableIsReported()
    {
        MediaFixtures.RequireFfmpeg();
        string junk = Path.Combine(Path.GetTempPath(), "prism-probe-junk-" + Guid.NewGuid().ToString("N")[..8] + ".webm");
        File.WriteAllBytes(junk, new byte[5000]);
        try
        {
            var r = DecodeProbe.Run(junk, new float[100]);
            _out.WriteLine(r.ToString());
            Assert.Equal(DecodeProbeStatus.CantDecode, r.Status);
            Assert.False(string.IsNullOrEmpty(r.Detail));
        }
        finally { File.Delete(junk); }
    }

    [Fact]
    public void EnvelopeIsTheMeanSquarePer10Ms()
    {
        var pcm = new float[480 * 2 * 3];
        for (int i = 0; i < 480 * 2; i++) pcm[i] = 0.5f;          // window 0: 0.25
        for (int i = 480 * 2; i < 480 * 4; i += 2) pcm[i] = 1f;   // window 1: left 1, right 0 → 0.5
        var env = DecodeProbe.Envelope(pcm, 2, 48000);
        Assert.Equal(new[] { 0.25f, 0.5f, 0f }, env);
        Assert.Equal(2, DecodeProbe.Envelope(new float[441 * 2 + 10], 1, 44100).Length);
    }

    [Fact]
    public void FindOffsetOnSyntheticPcm()
    {
        // Bursts of noise: sharp edges, so the shift is exact.
        int rate = 48000;
        var pcm = new float[rate * 2];
        var rng = new Random(7);
        for (int i = 0; i < pcm.Length; i++) pcm[i] = (i / 1700 % 3 == 0) ? (float)(rng.NextDouble() * 2 - 1) * 0.5f : 0.01f * (float)(rng.NextDouble() - 0.5);
        foreach (int shift in new[] { 0, 1, -1, 333, -999, 2399 })
        {
            var phone = new float[pcm.Length];
            for (int j = 0; j < pcm.Length; j++) { long s = j + shift; if (s >= 0 && s < pcm.Length) phone[j] = pcm[s]; }
            var (status, offset, conf, _) = DecodeProbe.FindOffset(pcm, 1, rate, DecodeProbe.Envelope(phone, 1, rate));
            Assert.Equal(DecodeProbeStatus.Ok, status);
            Assert.Equal(shift, offset);
            Assert.True(conf > 0.99);
        }
    }
}
