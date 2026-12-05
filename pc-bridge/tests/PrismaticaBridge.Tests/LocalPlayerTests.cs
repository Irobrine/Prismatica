using PrismaticaBridge.Core.Dsp;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Streams;
using PrismaticaBridge.Local;

namespace PrismaticaBridge.Tests;

/// <summary>Plays a local player's output buffer as a device would, collecting what it hears.</summary>
internal sealed class TestSpeaker
{
    private readonly LocalPlayer _player;
    private StreamBuffer? _buffer;
    private int _epoch;
    private long _device;
    public readonly List<float> Left = new();

    public TestSpeaker(LocalPlayer player) => _player = player;

    /// <summary>Renders what the player has due, then plays <paramref name="frames"/> (silence where there's nothing).</summary>
    public void Play(int frames, int step = 480)
    {
        for (int done = 0; done < frames; done += step)
        {
            while (_player.Pump()) { }
            var b = _player.Buffer;
            if (b is null) { _buffer = null; continue; }
            if (!ReferenceEquals(b, _buffer))
            {
                _buffer = b;
                _epoch = b.BeginOutput();
                _device = 0;
            }
            int n = Math.Min(step, frames - done);
            var pcm = new float[n * b.Channels];
            long before = (long)b.GetStatus().PlayedFrames;
            b.Render(_epoch, pcm);
            _device += n;
            b.UpdateDeviceClock(_epoch, _device);
            // Only the stream's own frames (not the silence while buffering, paused or after the end).
            long real = (long)b.GetStatus().PlayedFrames - before;
            for (int i = 0; i < real; i++) Left.Add(pcm[i * b.Channels]);
        }
    }
}

public class LocalPlayerTests
{
    private const int Rate = 48000;

    private static float[] Constant(int frames, float value, int silenceBefore = 0, int silenceAfter = 0)
    {
        int total = silenceBefore + frames + silenceAfter;
        var pcm = new float[total * 2];
        for (int f = silenceBefore; f < silenceBefore + frames; f++) pcm[2 * f] = pcm[2 * f + 1] = value;
        return pcm;
    }

    private static (LocalPlayer Player, FakeFormSource Forms, MemoryDecoderFactory Files, FakeAudio Audio) Make(LocalSound? sound = null)
    {
        var forms = new FakeFormSource();
        var files = new MemoryDecoderFactory();
        var audio = new FakeAudio();
        var player = new LocalPlayer(forms, files, audio, options: new LocalPlayerOptions { StartThread = false, Random = new Random(1) })
        {
            // No normalization gain: the levels heard are the files'.
            Sound = sound ?? LocalSound.Default with { Normalize = false },
        };
        return (player, forms, files, audio);
    }

    private static LocalTrack Add(FakeFormSource forms, MemoryDecoderFactory files, string id, float[] pcm)
    {
        string path = "mem:" + id;
        files.Files[path] = pcm;
        forms.Add("f-" + id, path);
        return new LocalTrack(id, "f-" + id, "Title " + id, "Artist", "Album", "", (uint)(pcm.Length / 2 * 1000L / Rate));
    }

    [Fact]
    public void Plays_songs_one_after_the_other_without_a_gap_and_follows_them()
    {
        var (player, forms, files, _) = Make();
        var a = Add(forms, files, "a", Constant(Rate, 0.25f));
        var b = Add(forms, files, "b", Constant(Rate, 0.5f));
        Assert.True(player.PlayTracks(new[] { a, b }, 0));
        var speaker = new TestSpeaker(player);

        speaker.Play(Rate / 2);
        var state = player.State();
        Assert.True(state.Playing);
        Assert.Equal("a", state.CurrentEntry!.Track.SongId);
        Assert.InRange(state.PositionMs, 400, 600);

        speaker.Play(Rate);
        state = player.State();
        Assert.Equal("b", state.CurrentEntry!.Track.SongId);
        Assert.Equal(1, state.Current);
        Assert.InRange(state.PositionMs, 400, 600);

        speaker.Play(Rate);
        var heard = speaker.Left;
        // a then b, back to back: exactly one second of each.
        Assert.Equal(2 * Rate, heard.Count);
        Assert.All(heard.Take(Rate), v => Assert.Equal(0.25f, v, 3));
        Assert.All(heard.Skip(Rate), v => Assert.Equal(0.5f, v, 3));

        // The end of the queue: stopped on the last song.
        state = player.State();
        Assert.False(state.Playing);
        Assert.Equal("b", state.CurrentEntry!.Track.SongId);
        Assert.Null(player.Buffer);
    }

    [Fact]
    public void Crossfade_blends_the_next_song_in_over_the_end()
    {
        var sound = LocalSound.Default with { Normalize = false, Crossfade = true, CrossfadeSeconds = 0.5f, Curve = CrossfadeCurve.Linear };
        var (player, forms, files, _) = Make(sound);
        var a = Add(forms, files, "a", Constant(Rate, 0.25f));
        var b = Add(forms, files, "b", Constant(Rate, 0.5f));
        player.PlayTracks(new[] { a, b }, 0);
        var speaker = new TestSpeaker(player);
        speaker.Play(3 * Rate);
        var heard = speaker.Left;

        // About half a second shorter than the two songs back to back (the blend starts on a render chunk's edge).
        Assert.InRange(heard.Count, (int)(1.5 * Rate) - 2048, (int)(1.5 * Rate) + 1);
        Assert.Equal(0.25f, heard[1000], 3);
        Assert.Equal(0.5f, heard[^1000], 3);
        int start = heard.FindIndex(v => v > 0.26f);
        // (The first frame audibly above a's level: a little after the blend's start.)
        Assert.InRange(start, Rate / 2 - 2048, Rate / 2 + 2048);
        // Linear: halfway through the blend, half of each.
        int mid = (start + Rate) / 2;
        Assert.Equal(0.375f, heard[mid], 2);
        for (int i = start + 1; i < Rate; i++) Assert.True(heard[i] >= heard[i - 1] - 1e-4f);
    }

    [Fact]
    public void Skip_silence_leaves_out_the_silence_at_both_ends()
    {
        var (player, forms, files, _) = Make(LocalSound.Default with { Normalize = false, SkipSilence = true });
        var a = Add(forms, files, "a", Constant(Rate, 0.25f, silenceBefore: Rate / 2, silenceAfter: Rate / 2));
        player.PlayTracks(new[] { a }, 0);
        var speaker = new TestSpeaker(player);
        speaker.Play(3 * Rate);
        Assert.Equal(Rate, speaker.Left.Count);
        Assert.All(speaker.Left, v => Assert.Equal(0.25f, v, 3));
    }

    [Fact]
    public void Without_skip_silence_the_whole_file_plays()
    {
        var (player, forms, files, _) = Make();
        var a = Add(forms, files, "a", Constant(Rate, 0.25f, silenceBefore: Rate / 2, silenceAfter: Rate / 2));
        player.PlayTracks(new[] { a }, 0);
        var speaker = new TestSpeaker(player);
        speaker.Play(3 * Rate);
        Assert.Equal(2 * Rate, speaker.Left.Count);
    }

    [Fact]
    public void Seek_next_previous_and_pause()
    {
        var (player, forms, files, _) = Make();
        var a = Add(forms, files, "a", Constant(2 * Rate, 0.25f));
        var b = Add(forms, files, "b", Constant(2 * Rate, 0.5f));
        player.PlayTracks(new[] { a, b }, 0);
        var speaker = new TestSpeaker(player);
        speaker.Play(Rate / 10);

        Assert.True(player.SeekTo(1500));
        speaker.Play(Rate / 10);
        Assert.InRange(player.State().PositionMs, 1500, 1650);

        Assert.True(player.Pause());
        long paused = player.State().PositionMs;
        speaker.Play(Rate / 2);
        var state = player.State();
        Assert.False(state.Playing);
        Assert.Equal(paused, state.PositionMs);

        Assert.True(player.Play());
        speaker.Play(Rate / 10);
        Assert.True(player.State().PositionMs > paused);

        Assert.True(player.Next());
        speaker.Play(Rate / 10);
        Assert.Equal("b", player.State().CurrentEntry!.Track.SongId);
        Assert.False(player.State().HasNext);
        Assert.False(player.Next());

        // Within the first 3 s: the song before.
        Assert.True(player.Previous());
        Assert.Equal("a", player.State().CurrentEntry!.Track.SongId);
        Assert.InRange(player.State().PositionMs, 0, 100);
    }

    [Fact]
    public void Repeat_one_plays_the_song_again()
    {
        var (player, forms, files, _) = Make();
        var a = Add(forms, files, "a", Constant(Rate / 2, 0.25f));
        var b = Add(forms, files, "b", Constant(Rate / 2, 0.5f));
        player.PlayTracks(new[] { a, b }, 0);
        player.CycleRepeat();
        player.CycleRepeat();
        Assert.Equal(RepeatMode.One, player.State().Repeat);
        var speaker = new TestSpeaker(player);
        speaker.Play(Rate + Rate / 4);
        Assert.Equal("a", player.State().CurrentEntry!.Track.SongId);
        Assert.All(speaker.Left, v => Assert.Equal(0.25f, v, 3));
    }

    [Fact]
    public void A_song_without_its_audio_here_is_passed_over()
    {
        var (player, forms, files, _) = Make();
        string? notice = null;
        player.Notice += t => notice = t;
        var missing = new LocalTrack("x", "f-x", "Missing", "", "", "", 1000);
        var b = Add(forms, files, "b", Constant(Rate / 2, 0.5f));
        Assert.True(player.PlayTracks(new[] { missing, b }, 0));
        player.Pump();
        Assert.Equal("b", player.State().CurrentEntry!.Track.SongId);
        Assert.Contains("Missing", notice);
    }

    [Fact]
    public void Queue_commands_reach_the_queue()
    {
        var (player, forms, files, _) = Make();
        var tracks = Enumerable.Range(0, 4).Select(i => Add(forms, files, "s" + i, Constant(Rate / 10, 0.1f))).ToList();
        player.PlayTracks(tracks, 0);
        player.PlayNext(new[] { Add(forms, files, "n", Constant(Rate / 10, 0.1f)) });
        player.AddToQueue(new[] { Add(forms, files, "e", Constant(Rate / 10, 0.1f)) });
        var ids = player.State().Queue.Select(e => e.Track.SongId).ToArray();
        Assert.Equal(new[] { "s0", "n", "s1", "s2", "s3", "e" }, ids);
        Assert.True(player.MoveQueued(5, 1));
        Assert.True(player.RemoveQueued(player.State().Queue[2].Uid));
        Assert.Equal(new[] { "s0", "e", "s1", "s2", "s3" }, player.State().Queue.Select(e => e.Track.SongId));
        var uid = player.State().Queue[3].Uid;
        Assert.True(player.PlayQueued(uid, 3));
        Assert.Equal("s2", player.State().CurrentEntry!.Track.SongId);
        Assert.True(player.ClearQueue());
        Assert.Equal(4, player.State().Queue.Count);
        Assert.True(player.ToggleShuffle());
        Assert.True(player.State().Shuffle);
    }

    [Fact]
    public void Sing_needs_the_stems_here()
    {
        var (player, forms, files, _) = Make();
        var a = Add(forms, files, "a", Constant(Rate, 0.25f));
        player.PlayTracks(new[] { a }, 0);
        Assert.False(player.State().SingAvailable);
        Assert.False(player.SetSing(true));
        forms.Vocals["f-a"] = new byte[Rate * 4];
        Assert.True(player.State().SingAvailable);
        Assert.True(player.SetSing(true));
        Assert.True(player.State().SingOn);
        Assert.True(player.SetSingLevel(40));
        Assert.Equal(40, player.State().SingLevel);
    }
}

public class LocalEdgesTests
{
    private const int Rate = 8000;

    /// <summary>What <see cref="EdgeSilence"/> lets through of a whole song, as the phone plays it.</summary>
    private static short[] ThroughEdgeSilence(short[] pcm)
    {
        var e = new EdgeSilence { Enabled = true };
        e.Configure(Rate, 1);
        e.Flush(new[] { new EdgeSong("a", pcm.Length * 1_000_000L / Rate) }, 0, 0);
        var output = new List<short>();
        for (int at = 0; at < pcm.Length; at += 1000)
        {
            var input = pcm.AsSpan(at, Math.Min(1000, pcm.Length - at));
            var buf = new short[e.MaxOutputSamples(input.Length)];
            int n = e.Process(input, buf);
            output.AddRange(buf.Take(n));
        }
        e.QueueEndOfStream();
        return output.ToArray();
    }

    private static short[] Song(int seconds, params (double From, double To)[] sound)
    {
        var pcm = new short[seconds * Rate];
        foreach (var (from, to) in sound)
            for (int i = (int)(from * Rate); i < (int)(to * Rate); i++) pcm[i] = (short)(3000 + i % 200);
        return pcm;
    }

    [Theory]
    [InlineData(25, 1.0, 12.0, 16.0, 16.5)] // a pause before the last 10 s plays, the silence after the last sound goes
    [InlineData(25, 1.0, 13.0, 0, 0)]       // silence from 13 s: what's before the last 10 s plays
    [InlineData(25, 11.0, 20.0, 0, 0)]      // the first sound after 10 s: nothing left out at the start
    [InlineData(6, 0.5, 5.0, 0, 0)]         // a short song
    public void Finds_what_edge_silence_lets_through(int seconds, double from, double to, double blipFrom, double blipTo)
    {
        var parts = new List<(double, double)> { (from, to) };
        if (blipTo > blipFrom) parts.Add((blipFrom, blipTo));
        var pcm = Song(seconds, parts.ToArray());
        var expected = ThroughEdgeSilence(pcm);

        var factory = new MemoryDecoderFactory { Channels = 1, Rate = Rate };
        factory.Files["s"] = pcm.Select(s => s / 32768f).ToArray();
        using var decoder = factory.Open("s", 0);
        var (start, end) = LocalEdges.Find(decoder, pcm.Length);
        Assert.Equal(expected.Length, (int)(end - start));
        Assert.Equal(expected, pcm.AsSpan((int)start, (int)(end - start)).ToArray());
    }
}
