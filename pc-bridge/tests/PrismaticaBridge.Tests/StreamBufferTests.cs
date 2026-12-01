using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Tests;

/// <summary>The stream state machine with an injected "device": Render N frames, then advance the clock.</summary>
public class StreamBufferTests
{
    // 1000 Hz mono: 1 frame = 1 ms; threshold 100 ms = 100 frames; gain ramp = 10 frames.
    private static StreamBuffer Make(uint thresholdMs = 100, float gain = 1f, int maxSeconds = 60) =>
        new(1, 1000, 1, 16, thresholdMs, gain, maxSeconds);

    /// <summary>A clock the test moves by hand.</summary>
    private sealed class ManualClock { public long Ms = 1_000_000; }

    private static StreamBuffer Timed(ManualClock clock, uint thresholdMs = 100) =>
        new(1, 1000, 1, 16, thresholdMs, 1f, 60, () => clock.Ms);

    /// <summary>Feeds <paramref name="frames"/> spread over <paramref name="ms"/> (in 50 ms steps): a link of that speed.</summary>
    private static void FeedOver(StreamBuffer b, ManualClock clock, int frames, long ms)
    {
        int steps = (int)Math.Max(1, ms / 50);
        int fed = 0;
        for (int i = 1; i <= steps; i++)
        {
            clock.Ms += ms / steps;
            int n = frames * i / steps - fed;
            if (n > 0) Feed(b, n);
            fed += n;
        }
    }

    [Fact]
    public void ArrivingSlowerThanRealTime_WaitsForFourThresholds()
    {
        var clock = new ManualClock();
        // As the phone asks: a 1 s threshold (1 frame = 1 ms here).
        var b = Timed(clock, thresholdMs: 1000);
        b.Play();
        // 0.25x: 1.2 s of audio over 4.8 s. Past the threshold, but the link can't keep up.
        FeedOver(b, clock, 1200, 4800);
        Assert.Equal(StreamState.Buffering, b.State);
        FeedOver(b, clock, 2799, 11196);
        Assert.Equal(StreamState.Buffering, b.State);
        FeedOver(b, clock, 1, 50);
        Assert.Equal(StreamState.Playing, b.State); // 4000 frames = four thresholds
    }

    [Fact]
    public void ArrivingFasterThanRealTime_StartsAtTheThreshold()
    {
        var clock = new ManualClock();
        var b = Timed(clock, thresholdMs: 1000);
        b.Play();
        // 1.5x for a second and a bit: the threshold (1000 frames) is reached with the link keeping up.
        FeedOver(b, clock, 900, 600);
        Assert.Equal(StreamState.Buffering, b.State);
        FeedOver(b, clock, 750, 500);
        Assert.Equal(StreamState.Playing, b.State);
    }

    [Fact]
    public void ArrivingAtRealTime_WaitsForFourThresholds()
    {
        var clock = new ManualClock();
        var b = Timed(clock, thresholdMs: 1000);
        b.Play();
        // About 1.0x: keeping up but no room to spare (seen: started on 1 s, ran dry a few seconds in).
        FeedOver(b, clock, 1100, 1100);
        Assert.Equal(StreamState.Buffering, b.State); // past one threshold with the rate known
        FeedOver(b, clock, 2899, 2899);
        Assert.Equal(StreamState.Buffering, b.State);
        Feed(b, 1);
        Assert.Equal(StreamState.Playing, b.State); // 4000 frames = four thresholds
    }

    [Fact]
    public void UnknownRate_WaitsForFourThresholds()
    {
        var clock = new ManualClock();
        var b = Timed(clock);
        b.Play();
        // Under a second of history: the rate isn't known, which counts as no room.
        FeedOver(b, clock, 399, 500);
        Assert.Equal(StreamState.Buffering, b.State);
        Feed(b, 1);
        Assert.Equal(StreamState.Playing, b.State);

        // All at once (no time passes at all): the same.
        var c = Timed(new ManualClock());
        c.Play();
        Feed(c, 399);
        Assert.Equal(StreamState.Buffering, c.State);
        Feed(c, 1);
        Assert.Equal(StreamState.Playing, c.State);
    }

    [Fact]
    public void ProvenFast_StartsOnOneThreshold_UnknownDoesNot()
    {
        var clock = new ManualClock();
        // A 2 s threshold, so the rate (known after 1 s) is proven before one threshold is buffered.
        var b = Timed(clock, thresholdMs: 2000);
        b.Play();
        FeedOver(b, clock, 1999, 1333); // 1.5x
        Assert.Equal(StreamState.Buffering, b.State);
        Feed(b, 1);
        Assert.Equal(StreamState.Playing, b.State);
    }

    [Fact]
    public void ALinkThatWentQuietCountsAsSlow()
    {
        var clock = new ManualClock();
        var b = Timed(clock, thresholdMs: 2000);
        FeedOver(b, clock, 1500, 1000); // 1.5x: fast so far
        clock.Ms += 2000;               // then nothing for 2 s
        Feed(b, 600);                   // 2100 frames: past the threshold, but the last 2 s brought 0.3 s of audio
        b.Play();
        Assert.Equal(StreamState.Buffering, b.State);

        // The same without the quiet spell starts.
        var clock2 = new ManualClock();
        var c = Timed(clock2, thresholdMs: 2000);
        FeedOver(c, clock2, 1500, 1000);
        FeedOver(c, clock2, 600, 400);
        c.Play();
        Assert.Equal(StreamState.Playing, c.State);
    }

    [Fact]
    public void UnderrunsRaiseTheThresholdUpToFourTimes()
    {
        var clock = new ManualClock();
        // Arriving at 1.5x throughout, so only the underruns raise what's required. A 2 s threshold keeps the first
        // round's threshold above what has arrived by the time the rate is known.
        var b = Timed(clock, thresholdMs: 2000);
        var dev = new FakeDevice(b);
        b.Play();
        for (int round = 1; round <= 5; round++)
        {
            long required = 2000 * Math.Min(round, 4);
            FeedOver(b, clock, (int)required - 1, (required - 1) * 2 / 3);
            Assert.NotEqual(StreamState.Playing, b.State);
            Feed(b, 1);
            Assert.Equal(StreamState.Playing, b.State);
            dev.Render((int)required + 10); // runs dry: one more underrun
            dev.PlayAll();
            Assert.Equal((uint)round, b.GetStatus().Underruns);
        }
    }

    private sealed class FakeDevice
    {
        private readonly StreamBuffer _b;
        private readonly int _epoch;
        public long Written;
        public FakeDevice(StreamBuffer b) { _b = b; _epoch = b.BeginOutput(); }

        public float[] Render(int frames)
        {
            var dst = new float[frames * _b.Channels];
            _b.Render(_epoch, dst);
            Written += frames;
            return dst;
        }

        /// <summary>The device plays everything written so far.</summary>
        public void PlayAll() => _b.UpdateDeviceClock(_epoch, Written);
        public void PlayUpTo(long pos) => _b.UpdateDeviceClock(_epoch, pos);
    }


    /// <summary>Appends frames whose values are their frame index / 1e6 (distinct, exact in float).</summary>
    private static void Feed(StreamBuffer b, int frames)
    {
        var st = b.GetStatus();
        long first = (long)st.ReceivedFrames;
        var data = new float[frames * b.Channels];
        for (int i = 0; i < frames; i++)
            for (int c = 0; c < b.Channels; c++) data[i * b.Channels + c] = Value(first + i);
        b.Append(first, data);
    }

    private static float Value(long frame) => (frame + 1) / 65536f;

    [Fact]
    public void StartsPaused_AndWaitsForThreshold()
    {
        // Fed at once, so the arrival rate is unknown: four thresholds (400 frames).
        var b = Make();
        Feed(b, 400);
        Assert.Equal(StreamState.Buffering, b.State);
        Assert.False(b.OutputShouldRun);
        b.Play();
        Assert.Equal(StreamState.Playing, b.State);

        var c = Make();
        c.Play();
        Feed(c, 399);
        Assert.Equal(StreamState.Buffering, c.State);
        Assert.False(c.OutputShouldRun);
        Feed(c, 1);
        Assert.Equal(StreamState.Playing, c.State);
        Assert.True(c.OutputShouldRun);
    }

    [Fact]
    public void PlayedFollowsTheDeviceClock_NotWhatWasHanded()
    {
        var b = Make();
        var dev = new FakeDevice(b);
        Feed(b, 500);
        b.Play();
        var out1 = dev.Render(300);
        for (int i = 0; i < 300; i++) Assert.Equal(Value(i), out1[i]);
        Assert.Equal(0UL, b.GetStatus().PlayedFrames);
        dev.PlayUpTo(120);
        Assert.Equal(120UL, b.GetStatus().PlayedFrames);
        dev.PlayAll();
        Assert.Equal(300UL, b.GetStatus().PlayedFrames);
        Assert.Equal(500UL, b.GetStatus().ReceivedFrames);
    }

    [Fact]
    public void Pause_KeepsBuffer_PlayContinues()
    {
        var b = Make();
        var dev = new FakeDevice(b);
        Feed(b, 400);
        b.Play();
        dev.Render(100);
        dev.PlayAll();
        b.Pause();
        Assert.Equal(StreamState.Paused, b.State);
        Assert.False(b.OutputShouldRun);
        var silent = dev.Render(50); // a device that still pulls gets silence
        Assert.All(silent, v => Assert.Equal(0f, v));
        dev.PlayAll();
        Assert.Equal(100UL, b.GetStatus().PlayedFrames);
        Assert.Equal(0u, b.GetStatus().Underruns);

        b.Play();
        Assert.Equal(StreamState.Playing, b.State); // no threshold wait after a pause
        var more = dev.Render(10);
        Assert.Equal(Value(100), more[0]);
    }

    [Fact]
    public void Starve_PlaysSilence_CountsUnderrun_RebuffersToTwiceTheThreshold()
    {
        // Arriving at 1.5x throughout (a 2 s threshold = 2000 frames), so only the underrun raises what's required.
        var clock = new ManualClock();
        var b = Timed(clock, thresholdMs: 2000);
        var dev = new FakeDevice(b);
        FeedOver(b, clock, 3000, 2000);
        b.Play();
        Assert.Equal(StreamState.Playing, b.State);
        var o = dev.Render(3050); // 3000 real + 50 silence
        Assert.Equal(Value(2999), o[2999]);
        Assert.All(o[3000..], v => Assert.Equal(0f, v));
        Assert.Equal(1u, b.GetStatus().Underruns);
        Assert.Equal(StreamState.Starved, b.State);
        Assert.True(b.OutputShouldRun);

        dev.Render(100); // still dry: silence, no extra underrun while already starved
        dev.PlayAll();
        Assert.Equal(3000UL, b.GetStatus().PlayedFrames); // silence never counts

        FeedOver(b, clock, 1200, 800);
        Assert.Equal(StreamState.Starved, b.State);
        FeedOver(b, clock, 800, 533);
        // One underrun already: it waits for two thresholds this time, so the next hiccup doesn't empty it at once.
        Assert.Equal(StreamState.Starved, b.State);
        FeedOver(b, clock, 1999, 1333);
        Assert.Equal(StreamState.Starved, b.State);
        Feed(b, 1);
        Assert.Equal(StreamState.Playing, b.State);
        var after = dev.Render(10);
        Assert.Equal(Value(3000), after[0]);
        dev.PlayAll();
        Assert.Equal(3010UL, b.GetStatus().PlayedFrames);
        Assert.Equal(1u, b.GetStatus().Underruns);
    }

    [Fact]
    public void Drain_StartsBelowThreshold_EndsOnlyAfterLastFramePlayed()
    {
        var b = Make();
        var dev = new FakeDevice(b);
        Feed(b, 30);
        b.Play();
        Assert.Equal(StreamState.Buffering, b.State);
        b.Drain();
        Assert.Equal(StreamState.Playing, b.State);
        dev.Render(50); // 30 real + 20 silence: drained, so no underrun
        Assert.Equal(0u, b.GetStatus().Underruns);
        Assert.Equal(StreamState.Playing, b.State);
        dev.PlayUpTo(29);
        Assert.Equal(StreamState.Playing, b.State);
        dev.PlayUpTo(30);
        Assert.Equal(StreamState.Ended, b.State);
        Assert.False(b.OutputShouldRun);
        Assert.Throws<ProtocolException>(() => b.Append(30, new float[1]));
    }

    [Fact]
    public void Drain_WhilePaused_WaitsForPlay()
    {
        var b = Make();
        Feed(b, 30);
        b.Drain();
        Assert.Equal(StreamState.Buffering, b.State);
        b.Play();
        Assert.Equal(StreamState.Playing, b.State);
    }

    [Fact]
    public void EmptyDrainedStream_IsEnded()
    {
        var b = Make();
        b.Drain();
        Assert.Equal(StreamState.Ended, b.State);
    }

    [Fact]
    public void GainRamp_IsLinearOver10ms()
    {
        var b = Make(thresholdMs: 0);
        var dev = new FakeDevice(b);
        b.Append(0, Enumerable.Repeat(0.5f, 100).ToArray());
        b.Play();
        Assert.All(dev.Render(10), v => Assert.Equal(0.5f, v)); // gain 1: untouched
        b.SetGain(0f);
        var ramp = dev.Render(20);
        for (int i = 0; i < 10; i++) Assert.Equal(0.5f * (1f - (i + 1) / 10f), ramp[i], 5);
        Assert.All(ramp[10..], v => Assert.Equal(0f, v));
        b.SetGain(1f);
        var up = dev.Render(15);
        Assert.Equal(0.05f, up[0], 5);
        Assert.Equal(0.5f, up[9], 5);
        Assert.All(up[10..], v => Assert.Equal(0.5f, v));
    }

    [Fact]
    public void InitialGain_And_Sanitizing()
    {
        var b = Make(thresholdMs: 0, gain: 0.5f);
        var dev = new FakeDevice(b);
        b.Append(0, Enumerable.Repeat(0.5f, 40).ToArray());
        b.Play();
        Assert.All(dev.Render(10), v => Assert.Equal(0.25f, v));
        b.SetGain(float.NaN); // ignored
        Assert.All(dev.Render(10), v => Assert.Equal(0.25f, v));
        b.SetGain(-3f); // clamped to 0
        dev.Render(10);
        Assert.All(dev.Render(10), v => Assert.Equal(0f, v));
    }

    [Fact]
    public void PlayedNeverExceedsReceived()
    {
        var b = Make(thresholdMs: 0);
        var dev = new FakeDevice(b);
        Feed(b, 50);
        b.Play();
        dev.Render(500);
        dev.PlayUpTo(10_000); // a clock beyond what was written
        var s = b.GetStatus();
        Assert.Equal(50UL, s.PlayedFrames);
        Assert.True(s.PlayedFrames <= s.ReceivedFrames);
    }

    [Fact]
    public void NewOutput_RestartsFromLastPlayedFrame_KeepingCounters()
    {
        var b = Make(thresholdMs: 0);
        var dev = new FakeDevice(b);
        Feed(b, 300);
        b.Play();
        dev.Render(100);
        dev.PlayUpTo(40);
        var dev2 = new FakeDevice(b); // device change
        dev.PlayAll(); // the old device's late clock is ignored
        Assert.Equal(40UL, b.GetStatus().PlayedFrames);
        var o = dev2.Render(10);
        Assert.Equal(Value(40), o[0]);
        dev2.PlayAll();
        Assert.Equal(50UL, b.GetStatus().PlayedFrames);
    }

    [Fact]
    public void Gap_Overflow_AreProtocolErrors()
    {
        var b = Make(maxSeconds: 2);
        Feed(b, 100);
        Assert.Throws<ProtocolException>(() => b.Append(150, new float[10]));
        Assert.Throws<ProtocolException>(() => b.Append(100, new float[2000]));
        b.Append(100, new float[1900]); // exactly 2 s
    }

    [Fact]
    public void RingGrows_AndWrapsCorrectly()
    {
        var b = new StreamBuffer(1, 1000, 2, 16, 0, 1f, 60);
        var dev = new FakeDevice(b);
        b.Play();
        long fed = 0, checkedFrames = 0;
        var rnd = new Random(1);
        for (int round = 0; round < 50; round++)
        {
            int n = rnd.Next(1, 3000);
            var data = new float[n * 2];
            for (int i = 0; i < n; i++) { data[2 * i] = Value(fed + i); data[2 * i + 1] = -Value(fed + i); }
            b.Append(fed, data);
            fed += n;
            int r = (int)Math.Min(rnd.Next(1, 3000), fed - checkedFrames);
            var o = dev.Render(r);
            for (int i = 0; i < r; i++)
            {
                Assert.Equal(Value(checkedFrames + i), o[2 * i]);
                Assert.Equal(-Value(checkedFrames + i), o[2 * i + 1]);
            }
            checkedFrames += r;
            dev.PlayAll();
        }
        Assert.Equal((ulong)checkedFrames, b.GetStatus().PlayedFrames);
    }

    [Fact]
    public void Closed_RendersSilence()
    {
        var b = Make(thresholdMs: 0);
        var dev = new FakeDevice(b);
        Feed(b, 10);
        b.Play();
        b.Close();
        Assert.All(dev.Render(10), v => Assert.Equal(0f, v));
        Assert.False(b.OutputShouldRun);
    }

    [Fact]
    public void ChannelMasks_DefaultsAndValidation()
    {
        Assert.Equal(0x3u, ChannelMasks.Resolve(0, 2));
        Assert.Equal(0x63Fu, ChannelMasks.Resolve(0, 8));
        Assert.Equal(0x37u, ChannelMasks.Resolve(0x60F, 5)); // 6 speakers named for 5 channels: default
        Assert.Equal(0x60Fu, ChannelMasks.Resolve(0x60F, 6));
        Assert.Equal(0x3u, ChannelMasks.Resolve(0x7, 2)); // 3 speakers named for 2 channels: default
    }
}
