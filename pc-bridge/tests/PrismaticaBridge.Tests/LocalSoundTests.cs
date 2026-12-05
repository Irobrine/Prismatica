using PrismaticaBridge.Core.Dsp;
using PrismaticaBridge.Local;

namespace PrismaticaBridge.Tests;

public class LocalSoundTests
{
    [Theory]
    [InlineData(0)]
    [InlineData(1)]
    [InlineData(2)]
    [InlineData(3)]
    public void Every_curve_goes_from_the_outgoing_song_to_the_incoming_one(int which)
    {
        var curve = (CrossfadeCurve)which;
        var (in0, out0) = CrossfadeCurves.Gains(curve, 0f);
        var (in1, out1) = CrossfadeCurves.Gains(curve, 1f);
        Assert.Equal(0f, in0, 5);
        Assert.Equal(1f, out0, 5);
        Assert.Equal(1f, in1, 5);
        Assert.Equal(0f, out1, 5);
        float lastIn = -1;
        for (int i = 0; i <= 100; i++)
        {
            var (gIn, _) = CrossfadeCurves.Gains(curve, i / 100f);
            Assert.True(gIn >= lastIn - 1e-6f);
            lastIn = gIn;
        }
    }

    [Fact]
    public void Equal_power_keeps_the_power()
    {
        for (int i = 0; i <= 20; i++)
        {
            var (gIn, gOut) = CrossfadeCurves.Gains(CrossfadeCurve.EqualPower, i / 20f);
            Assert.Equal(1f, gIn * gIn + gOut * gOut, 4);
        }
        var (mIn, mOut) = CrossfadeCurves.Gains(CrossfadeCurve.EqualPower, 0.5f);
        Assert.Equal(MathF.Sqrt(0.5f), mIn, 4);
        Assert.Equal(MathF.Sqrt(0.5f), mOut, 4);
    }

    [Fact]
    public void Linear_and_dj_cut_as_the_phone_has_them()
    {
        Assert.Equal((0.25f, 0.75f), CrossfadeCurves.Gains(CrossfadeCurve.Linear, 0.25f));
        // DJ cut: both at full until 42 %, crossed by 58 %.
        Assert.Equal((0f, 1f), CrossfadeCurves.Gains(CrossfadeCurve.DjCut, 0.4f));
        var (dIn, dOut) = CrossfadeCurves.Gains(CrossfadeCurve.DjCut, 0.6f);
        Assert.Equal(1f, dIn, 5);
        Assert.Equal(0f, dOut, 5);
        Assert.Equal(CrossfadeCurve.SCurve, CrossfadeCurves.Parse("S_CURVE"));
        Assert.Equal(CrossfadeCurve.EqualPower, CrossfadeCurves.Parse("SOMETHING_NEW"));
    }

    [Fact]
    public void Reads_the_phones_sound_settings()
    {
        const string json = """
            {"schema":1,"eq":{"on":true,"preset":"Rock","preampDb":-2.5,"bands":[1,2,3,4,5],"bassBoost":300,"virtualizer":0,"loudnessGainMb":100},
             "spatial":{"on":true,"amount":0.4},"normalization":{"on":true,"targetLufs":-11,"albums":true},"pauseFade":true,
             "crossfade":{"on":true,"seconds":8,"auto":false,"curve":"LINEAR","beatMatch":false},"skipSilence":{"songs":true,"episodes":false},
             "speed":1.25,"pitch":0.9}
            """;
        var s = LocalSound.Parse(json);
        Assert.True(s.Normalize);
        Assert.Equal(-11f, s.TargetLufs);
        Assert.True(s.NormalizeAlbums);
        Assert.True(s.Crossfade);
        Assert.Equal(8f, s.CrossfadeSeconds);
        Assert.Equal(CrossfadeCurve.Linear, s.Curve);
        Assert.True(s.SkipSilence);
        Assert.Equal(1.25f, s.Speed);
        Assert.Equal(0.9f, s.Pitch, 5);
        Assert.Equal(0.4f, s.Spatial, 5);
        Assert.NotNull(s.Eq);
        Assert.True(s.Eq!.On);
        Assert.Equal(-2.5f, s.Eq.PreampDb);
        Assert.Equal(new float[] { 1, 2, 3, 4, 5 }, s.Eq.Bands);
        Assert.Equal(300f, s.Eq.Bass);
    }

    [Fact]
    public void Broken_or_missing_settings_are_the_defaults()
    {
        Assert.Same(LocalSound.Default, LocalSound.Parse(null));
        Assert.Same(LocalSound.Default, LocalSound.Parse("{not json"));
        var s = LocalSound.Parse("""{"schema":1,"speed":-3}""");
        Assert.Equal(1f, s.Speed);
        Assert.True(s.Normalize);
        Assert.Equal(-14f, s.TargetLufs);
        Assert.False(s.Crossfade);
    }

    [Fact]
    public void Normalization_gain_from_the_stored_loudness()
    {
        var sound = LocalSound.Default with { TargetLufs = -14f };
        var quiet = new LocalTrack("a", "f", "t", "", "", "al", 1000, Lufs: -20f, PeakDb: -6f);
        Assert.Equal(GainFor.Compute(-14f, -20f, -6f), LocalLoudness.GainDb(quiet, sound));
        Assert.Equal(6f, LocalLoudness.GainDb(quiet, sound), 4);
        // Lifted only as far as the peaks have room (plus what the limiter may take).
        var peaky = quiet with { PeakDb = 2f };
        Assert.Equal(3f, LocalLoudness.GainDb(peaky, sound), 4);
        var loud = quiet with { Lufs = -8f };
        Assert.Equal(-6f, LocalLoudness.GainDb(loud, sound), 4);
        // Unknown loudness or normalization off: no gain.
        Assert.Equal(0f, LocalLoudness.GainDb(quiet with { Lufs = float.NaN }, sound));
        Assert.Equal(0f, LocalLoudness.GainDb(quiet, sound with { Normalize = false }));
        // Album mode: the album's figures.
        var inAlbum = quiet with { AlbumLufs = -10f, AlbumPeakDb = -1f };
        Assert.Equal(6f, LocalLoudness.GainDb(inAlbum, sound), 4);
        Assert.Equal(-4f, LocalLoudness.GainDb(inAlbum, sound with { NormalizeAlbums = true }), 4);
    }

    [Fact]
    public void An_albums_loudness_is_its_songs_energy_average()
    {
        var (lufs, peak) = LocalLoudness.Album(new[] { (-10f, -1f), (-10f, -3f), (float.NaN, 0.5f) });
        Assert.Equal(-10f, lufs, 4);
        Assert.Equal(0.5f, peak);
        var (two, _) = LocalLoudness.Album(new[] { (-10f, float.NaN), (-20f, float.NaN) });
        Assert.Equal((float)(10 * Math.Log10((0.1 + 0.01) / 2)), two, 4);
        Assert.True(float.IsNaN(LocalLoudness.Album(Array.Empty<(float, float)>()).Lufs));
    }
}
