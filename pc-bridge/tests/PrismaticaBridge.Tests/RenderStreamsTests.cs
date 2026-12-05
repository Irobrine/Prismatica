using System.Diagnostics;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Render;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Tests;

internal sealed class FakeExtensionLink : IExtensionLink
{
    public List<BridgeMessage> Sent { get; } = new();
    public int Id { get; init; } = 1;
    public string PhoneName => "phone";
    public ushort PhoneFlags => ProtocolConstants.FlagLibrary;
    public bool IsWired => true;
    public bool Send(BridgeMessage message) { lock (Sent) Sent.Add(message); return true; }
    public long QueuedBytes => 0;
    public bool IsClosed => false;
    public long LastReceive = 1000;
    public long LastReceiveMs => Interlocked.Read(ref LastReceive);
    public T[] Of<T>() { lock (Sent) return Sent.OfType<T>().ToArray(); }
}

public class RenderStreamsTests
{
    private const uint Id = 3;
    private const int Rate = 48000;

    private sealed class Rig : IDisposable
    {
        public readonly FakeFormSource Source = new();
        public readonly MemoryDecoderFactory Decoders = new();
        public readonly FakeAudio Audio = new();
        public readonly FakeExtensionLink Link = new();
        public long Now = 1000;
        public readonly RenderStreams Streams;

        public Rig()
        {
            Streams = new RenderStreams(new RenderPipelineFactory(Source, Decoders), Audio, nowMs: () => Interlocked.Read(ref Now));
            Streams.OnWelcome(Link);
        }

        public bool Send(BridgeMessage m) => Streams.OnMessage(Link, m);

        public void Open(uint threshold = 250) =>
            Assert.True(Send(new RstreamOpenMessage(Id, Rate, 2, 0, threshold, 1f, Array.Empty<RenderFx>())));

        public void Dispose() => Streams.Dispose();
    }

    private static void WaitFor(Func<bool> condition, string what, int timeoutMs = 5000)
    {
        var sw = Stopwatch.StartNew();
        while (!condition())
        {
            if (sw.ElapsedMilliseconds > timeoutMs) Assert.Fail($"timed out waiting for {what}");
            Thread.Sleep(5);
        }
    }

    [Fact]
    public void StatusReceivedIsTheGrantAndRenderingStaysAheadOfPlayedOnly()
    {
        using var r = new Rig();
        r.Open();
        Assert.True(r.Send(new RstreamPieceMessage(Id, 0, RenderPieceKind.Silence)));
        Assert.True(r.Send(new RstreamGrantMessage(Id, 96000)));
        var status = Assert.Single(r.Streams.StreamStatus(r.Link));
        Assert.Equal(Id, status.StreamId);
        Assert.Equal(96000UL, status.ReceivedFrames);
        Assert.Equal(0UL, status.PlayedFrames);

        var buffer = r.Streams.Buffer(Id)!;
        WaitFor(() => buffer.GetStatus().ReceivedFrames >= 24000, "half a second rendered");
        Thread.Sleep(100);
        // Nothing played: rendered about 0.5 s ahead, never the whole grant.
        Assert.InRange(buffer.GetStatus().ReceivedFrames, 24000UL, 24000UL + 2048);
        Assert.Single(r.Audio.Outputs);
        Assert.Same(buffer, r.Audio.Outputs[0].Buffer);

        // Started on 250 ms once PLAY comes.
        Assert.True(r.Send(new StreamPlayMessage(Id)));
        Assert.Equal(StreamState.Playing, buffer.State);
        Assert.True(r.Streams.AnyStreamActive(r.Link));
        Assert.True(r.Streams.AnyStreamPlaying(r.Link));

        // DRAIN: the rest of the grant is rendered at once, exactly, and the buffer is drained.
        Assert.True(r.Send(new StreamDrainMessage(Id)));
        WaitFor(() => buffer.GetStatus().ReceivedFrames == 96000, "the whole grant rendered");
        Thread.Sleep(50);
        Assert.Equal(96000UL, buffer.GetStatus().ReceivedFrames);
        Assert.Equal(96000UL, r.Streams.StreamStatus(r.Link)[0].ReceivedFrames);
    }

    [Fact]
    public void StartThresholdIsAQuarterForTheBuffersFourThresholdRule()
    {
        using var r = new Rig();
        r.Open(250);
        var buffer = r.Streams.Buffer(Id)!;
        Assert.Equal(Rate * 63 / 1000, buffer.ThresholdFrames);
        r.Send(new RstreamPieceMessage(Id, 0, RenderPieceKind.Silence));
        r.Send(new StreamPlayMessage(Id));
        r.Send(new RstreamGrantMessage(Id, 12000)); // exactly 250 ms
        WaitFor(() => buffer.GetStatus().ReceivedFrames == 12000, "250 ms rendered");
        Assert.Equal(StreamState.Buffering, buffer.State); // 4 × 3024 = 12096 frames: just over 250 ms
        r.Send(new RstreamGrantMessage(Id, 12096));
        WaitFor(() => buffer.State == StreamState.Playing, "the start");
    }

    [Fact]
    public void MissGoesToThePhoneOnce()
    {
        using var r = new Rig();
        r.Open();
        r.Send(new RstreamPieceMessage(Id, 0, RenderPieceKind.Copy, "unknown", "s", 0));
        r.Send(new RstreamPieceMessage(Id, 4800, RenderPieceKind.Copy, "unknown", "s", 9600));
        r.Send(new RstreamGrantMessage(Id, 9600));
        WaitFor(() => r.Streams.Buffer(Id)!.GetStatus().ReceivedFrames == 9600, "rendered");
        Assert.Equal(new[] { new RstreamMissMessage(Id, "unknown", RenderMissReason.NotHeld) }, r.Link.Of<RstreamMissMessage>());
    }

    [Fact]
    public void InlineAudioArrivesAsFlacFrames()
    {
        using var r = new Rig();
        r.Open();
        r.Send(new RstreamPieceMessage(Id, 0, RenderPieceKind.Inline));
        var pcm = RenderTestSignal.Shorts(1000, 2);
        var left = new long[1000];
        var right = new long[1000];
        for (int i = 0; i < 1000; i++) { left[i] = pcm[2 * i]; right[i] = pcm[2 * i + 1]; }
        var frame = TestFlacEncoder.Encode(new[] { left, right }, new[] { new SubframeSpec(SubKind.Verbatim), new SubframeSpec(SubKind.Verbatim) },
            16, Rate, 1, true, 0);
        Assert.True(r.Send(new StreamAudioMessage(Id, 0, 1000, frame)));
        r.Send(new RstreamGrantMessage(Id, 1000));
        r.Send(new StreamDrainMessage(Id));
        var buffer = r.Streams.Buffer(Id)!;
        WaitFor(() => buffer.GetStatus().ReceivedFrames == 1000, "the inline audio");
        // Played out through the buffer: the same samples.
        r.Send(new StreamPlayMessage(Id));
        int epoch = buffer.BeginOutput();
        var dest = new float[1000 * 2];
        buffer.Render(epoch, dest);
        Assert.Equal(pcm, RenderTestSignal.ToShorts(dest));
    }

    [Fact]
    public void StreamControlsForOtherIdsAreLeftToTheServer()
    {
        using var r = new Rig();
        Assert.False(r.Send(new StreamPlayMessage(99)));
        Assert.False(r.Send(new StreamCloseMessage(99)));
        Assert.False(r.Send(new StreamAudioMessage(99, 0, 0, Array.Empty<byte>())));
        Assert.False(r.Send(new RstreamGrantMessage(99, 10)));
        Assert.False(r.Send(new PingMessage(1)));
        Assert.Empty(r.Streams.StreamStatus(r.Link));
        Assert.False(r.Streams.AnyStreamActive(r.Link));
        // Another connection's messages aren't this one's.
        Assert.False(r.Streams.OnMessage(new FakeExtensionLink { Id = 2 }, new RstreamOpenMessage(Id, Rate, 2, 0, 250, 1f, Array.Empty<RenderFx>())));
    }

    [Fact]
    public void CloseAndTheConnectionsEndStopStreams()
    {
        using var r = new Rig();
        r.Open();
        Assert.Throws<ProtocolException>(() => r.Open());
        Assert.True(r.Send(new StreamCloseMessage(Id)));
        Assert.Equal(0, r.Streams.Count);
        Assert.True(r.Audio.Outputs[0].Disposed);
        r.Open();
        r.Streams.OnClosed(r.Link);
        Assert.Equal(0, r.Streams.Count);
        Assert.True(r.Audio.Outputs[1].Disposed);
    }

    [Fact]
    public void ALinkStallHoldsPlayout()
    {
        using var r = new Rig();
        r.Open();
        r.Send(new RstreamPieceMessage(Id, 0, RenderPieceKind.Silence));
        r.Send(new RstreamGrantMessage(Id, 48000));
        r.Send(new StreamPlayMessage(Id));
        var buffer = r.Streams.Buffer(Id)!;
        WaitFor(() => buffer.State == StreamState.Playing, "playing");
        r.Streams.OnTick(r.Link, 1000 + 4000);
        Assert.Equal(StreamState.Playing, buffer.State);
        r.Streams.OnTick(r.Link, 1000 + 5000);
        Assert.Equal(StreamState.Starved, buffer.State);
        Assert.Equal(0u, buffer.GetStatus().Underruns);
        // A message: playout continues at once (and the next tick agrees).
        Interlocked.Exchange(ref r.Link.LastReceive, 6000);
        r.Send(new RstreamGrantMessage(Id, 48001));
        Assert.Equal(StreamState.Playing, buffer.State);
        r.Streams.OnTick(r.Link, 6020);
        Assert.Equal(StreamState.Playing, buffer.State);
    }

    [Fact]
    public void InlineAudioReachesRenderStreamsThroughTheServer()
    {
        var audio = new FakeAudio();
        var clock = new ManualClock { NowMs = 1000 };
        using var server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, audio, clock);
        var source = new FakeFormSource();
        using var render = new RenderStreams(new RenderPipelineFactory(source, new MemoryDecoderFactory()), audio);
        server.AddExtension(render);
        using var phone = new TestPhone(server);
        phone.Send(new HelloMessage(1, ProtocolConstants.FlagLibrary, "Pixel", "9.9"));
        phone.Expect<WelcomeMessage>();
        phone.Expect<OutputMessage>();

        phone.Send(new RstreamOpenMessage(Id, Rate, 2, 0, 250, 1f, Array.Empty<RenderFx>()));
        phone.Send(new RstreamPieceMessage(Id, 0, RenderPieceKind.Inline));
        var pcm = RenderTestSignal.Shorts(1000, 5);
        var left = new long[1000];
        var right = new long[1000];
        for (int i = 0; i < 1000; i++) { left[i] = pcm[2 * i]; right[i] = pcm[2 * i + 1]; }
        var frame = TestFlacEncoder.Encode(new[] { left, right }, new[] { new SubframeSpec(SubKind.Verbatim), new SubframeSpec(SubKind.Verbatim) },
            16, Rate, 1, true, 0);
        phone.Send(new StreamAudioMessage(Id, 0, 1000, frame));
        phone.Send(new RstreamGrantMessage(Id, 1000));
        phone.Send(new StreamDrainMessage(Id));
        phone.Send(new StreamPlayMessage(Id));

        WaitFor(() => render.Buffer(Id) is { } b && b.GetStatus().ReceivedFrames == 1000, "the inline audio through the server");
        var buffer = render.Buffer(Id)!;
        Assert.Equal(StreamState.Playing, buffer.State);
        int epoch = buffer.BeginOutput();
        var dest = new float[1000 * 2];
        buffer.Render(epoch, dest);
        Assert.Equal(pcm, RenderTestSignal.ToShorts(dest));

        // The server's STATUS carries the render stream: received = granted.
        clock.NowMs += 200;
        server.Tick();
        var status = Assert.Single(phone.Expect<StatusMessage>().Streams);
        Assert.Equal(Id, status.StreamId);
        Assert.Equal(1000UL, status.ReceivedFrames);
    }
}
