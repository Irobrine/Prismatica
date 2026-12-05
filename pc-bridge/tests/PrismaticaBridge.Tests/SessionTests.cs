using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class SessionTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly FakeAudio _audio = new();
    private readonly BridgeServer _server;

    public SessionTests()
    {
        _server = new BridgeServer(new BridgeServerOptions { PcName = "TESTPC", AppVersion = "1.2.3", TickIntervalMs = 0 }, _audio, _clock);
    }

    public void Dispose() => _server.Shutdown(TimeSpan.FromMilliseconds(200));

    private static void Eventually(Func<bool> condition, string what)
    {
        var sw = System.Diagnostics.Stopwatch.StartNew();
        while (!condition())
        {
            if (sw.ElapsedMilliseconds > 5000) Assert.Fail("timed out waiting for " + what);
            Thread.Sleep(5);
        }
    }

    private static byte[] Frame16Stereo(int frames, ulong first, int seed = 1)
    {
        var rnd = new Random(seed);
        var l = Enumerable.Range(0, frames).Select(_ => (long)rnd.Next(-3000, 3000)).ToArray();
        var r = Enumerable.Range(0, frames).Select(_ => (long)rnd.Next(-3000, 3000)).ToArray();
        return TestFlacEncoder.Encode(new[] { l, r }, new[] { new SubframeSpec(SubKind.Verbatim), new SubframeSpec(SubKind.Fixed, 1) },
            16, 44100, 1, true, first);
    }

    [Fact]
    public void Handshake_WelcomeThenOutput()
    {
        using var phone = new TestPhone(_server);
        phone.Send(new HelloMessage(1, 0, "Pixel 9", "4.0"));
        var w = phone.Expect<WelcomeMessage>();
        Assert.Equal(1, w.Version);
        Assert.Equal(8000u, w.MaxBufferMs);
        Assert.Equal("TESTPC", w.PcName);
        Assert.Equal("1.2.3", w.AppVersion);
        var o = phone.Expect<OutputMessage>();
        Assert.Equal(new OutputMessage("Test Speakers", 48000, 2, 32), o);
        Eventually(() => _server.GetSnapshot().Connected, "connected");
        Assert.Equal("Pixel 9", _server.GetSnapshot().PhoneName);
    }

    [Fact]
    public void UnsupportedVersion_GetsBye3_AndClose()
    {
        using var phone = new TestPhone(_server);
        phone.Send(new HelloMessage(2, 0, "", ""));
        var bye = phone.Expect<ByeMessage>();
        Assert.Equal(ByeReason.UnsupportedVersion, bye.Reason);
        phone.ExpectEnd();
        Assert.False(_server.GetSnapshot().Connected);
    }

    [Fact]
    public void MessageBeforeHello_Closes()
    {
        using var phone = new TestPhone(_server);
        phone.Send(new StreamPlayMessage(1));
        phone.ExpectEnd();
    }

    [Fact]
    public void PingPong_AndUnknownTypesSkipped()
    {
        using var phone = new TestPhone(_server);
        phone.SendRaw(new byte[] { 0x7F, 2, 0, 0, 0, 1, 2 }); // unknown before HELLO: skipped
        phone.Hello();
        phone.SendRaw(new byte[] { 0x7D, 0, 0, 0, 0 }); // a type no version has (0x55 became LIB_FILE_DONE)
        phone.Send(new PingMessage(123456789));
        Assert.Equal(new PongMessage(123456789), phone.Next());
    }

    [Fact]
    public void NewerConnection_ReplacesOlder_WithBye2_AndDiscardsItsStreams()
    {
        using var a = new TestPhone(_server, "A");
        a.Hello("A");
        a.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        a.ExpectNothingQueued();
        Assert.Single(_audio.Outputs);

        using var b = new TestPhone(_server, "B");
        b.Hello("B");
        var bye = a.Expect<ByeMessage>();
        Assert.Equal(ByeReason.Replaced, bye.Reason);
        a.ExpectEnd();
        Assert.True(_audio.Outputs[0].Disposed);
        Assert.Equal("B", _server.GetSnapshot().PhoneName);
        Assert.Empty(_server.GetSnapshot().Streams);
        b.ExpectNothingQueued();
    }

    [Fact]
    public void PendingConnection_WithoutHello_DoesNotDisturbCurrent()
    {
        using var a = new TestPhone(_server, "A");
        a.Hello("A");
        using var b = new TestPhone(_server, "B");
        a.ExpectNothingQueued();
        Assert.Equal("A", _server.GetSnapshot().PhoneName);
    }

    [Fact]
    public void ReceiveTimeout_15s()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.ExpectNothingQueued(1); // last receive at t=0
        _clock.NowMs = 15000;
        _server.Tick();
        phone.ExpectNothingQueued(2); // still open; last receive now 15000
        _clock.NowMs = 30000;
        _server.Tick();
        phone.ExpectNothingQueued(3);
        _clock.NowMs = 45001;
        _server.Tick();
        phone.ExpectEnd();
        Eventually(() => !_server.IsConnected, "disconnect");
        _server.EndSwitchGrace(_clock); // kept a few seconds for the phone to come back on another link
        Assert.False(_server.GetSnapshot().Connected);
    }

    [Fact]
    public void Timeout_AppliesToConnectionsThatNeverSayHello()
    {
        using var phone = new TestPhone(_server);
        Thread.Sleep(50);
        _clock.NowMs = 15001;
        _server.Tick();
        phone.ExpectEnd();
    }

    private void TickAt(long t) { _clock.NowMs = t; _server.Tick(); }

    [Fact]
    public void StatusCadence_EveryTick_OnlyWhileAStreamIsActive_OtherwiseOnChange_PlusOneFinal()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        // No streams: no STATUS at all, ever.
        for (int t = 0; t <= 3000; t += 100) TickAt(t);
        phone.ExpectNothingQueued(1);

        // Opened, not played: one STATUS for the change, then silence.
        phone.Send(new StreamOpenMessage(5, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        phone.ExpectNothingQueued(2);
        TickAt(3000);
        Assert.Equal(new StreamStatusEntry(5, 0, 0, StreamState.Buffering, 0), Assert.Single(phone.Expect<StatusMessage>().Streams));
        TickAt(3100);
        TickAt(3200);
        phone.ExpectNothingQueued(3);

        // PLAY (still buffering): active, every 100 ms even though nothing changes.
        phone.Send(new StreamPlayMessage(5));
        phone.ExpectNothingQueued(4);
        TickAt(3300);
        phone.Expect<StatusMessage>();
        TickAt(3350);
        phone.ExpectNothingQueued(5);
        TickAt(3400);
        phone.Expect<StatusMessage>();
        TickAt(3499);
        phone.ExpectNothingQueued(6);
        TickAt(3500);
        phone.Expect<StatusMessage>();

        // PAUSE: not active. Unchanged content: nothing; received frames growing: one STATUS per change.
        phone.Send(new StreamPauseMessage(5));
        phone.ExpectNothingQueued(7);
        TickAt(3600);
        TickAt(3700);
        phone.ExpectNothingQueued(8);
        phone.Send(new StreamAudioMessage(5, 0, 100, Frame16Stereo(100, 0)));
        phone.ExpectNothingQueued(9);
        TickAt(3800);
        Assert.Equal(100UL, Assert.Single(phone.Expect<StatusMessage>().Streams).ReceivedFrames);
        for (int t = 3900; t <= 6000; t += 100) TickAt(t);
        phone.ExpectNothingQueued(10);

        phone.Send(new StreamCloseMessage(5));
        var final = phone.Expect<StatusMessage>(); // the one after the last stream closes
        Assert.Empty(final.Streams);
        for (int t = 6100; t <= 9000; t += 100) TickAt(t);
        phone.ExpectNothingQueued(11);
    }

    [Fact]
    public void LinkStall_HoldsPlayout_ReportsStarvedWithoutUnderrun_ThenContinues()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 0, 1f));
        phone.Send(new StreamAudioMessage(1, 0, 1000, Frame16Stereo(1000, 0)));
        phone.Send(new StreamPlayMessage(1));
        phone.ExpectNothingQueued(1); // last receive at t=0
        var buffer = Assert.Single(_audio.Outputs).Buffer;
        int epoch = buffer.BeginOutput();
        var block = new float[2 * 100];
        buffer.Render(epoch, block);
        Assert.Contains(block, v => v != 0f);

        TickAt(4900);
        Assert.Equal(StreamState.Playing, Assert.Single(phone.Expect<StatusMessage>().Streams).State);
        TickAt(5000); // 5 s of silence from the phone while playing
        var stalled = Assert.Single(phone.Expect<StatusMessage>().Streams);
        Assert.Equal(StreamState.Starved, stalled.State);
        Assert.Equal(0u, stalled.Underruns);
        buffer.Render(epoch, block);
        Assert.All(block, v => Assert.Equal(0f, v)); // held: silence, buffer not consumed
        buffer.UpdateDeviceClock(epoch, 200);
        Assert.Equal(100UL, buffer.GetStatus().PlayedFrames); // the silence doesn't count

        _clock.NowMs = 5050;
        phone.Send(new PingMessage(7)); // anything arriving ends the stall
        Assert.Equal(new PongMessage(7), phone.Next());
        TickAt(5100);
        var resumed = Assert.Single(phone.Expect<StatusMessage>().Streams);
        Assert.Equal(StreamState.Playing, resumed.State);
        Assert.Equal(0u, resumed.Underruns);
        buffer.Render(epoch, block);
        Assert.Contains(block, v => v != 0f);
    }

    [Fact]
    public void LinkStall_NotTriggeredWhenNothingPlays()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 0, 1f));
        phone.Send(new StreamAudioMessage(1, 0, 1000, Frame16Stereo(1000, 0)));
        phone.ExpectNothingQueued(1);
        TickAt(100);
        phone.Expect<StatusMessage>();
        TickAt(6000);
        TickAt(9000);
        phone.ExpectNothingQueued(2); // paused stream: no change, no STATUS, no stall
        Assert.Equal(StreamState.Buffering, Assert.Single(_audio.Outputs).Buffer.State);
    }

    [Fact]
    public void Audio_IsDecoded_AndCounted()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        // 5 ms = 220 frames; four thresholds (880) while the arrival rate isn't known yet.
        phone.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 5, 1f));
        phone.Send(new StreamAudioMessage(1, 0, 1000, Frame16Stereo(1000, 0)));
        phone.Send(new StreamAudioMessage(1, 1000, 500, Frame16Stereo(500, 1000, 2)));
        phone.Send(new StreamPlayMessage(1));
        phone.Send(new StreamGainMessage(1, 0.5f));
        phone.ExpectNothingQueued();
        _clock.NowMs = 1;
        _server.Tick();
        var st = Assert.Single(phone.Expect<StatusMessage>().Streams);
        Assert.Equal(1500UL, st.ReceivedFrames);
        Assert.Equal(StreamState.Playing, st.State);
        var output = Assert.Single(_audio.Outputs);
        Assert.Equal(0x3u, output.Mask);

        phone.Send(new StreamPauseMessage(1));
        phone.Send(new StreamDrainMessage(1));
        phone.ExpectNothingQueued();
        Assert.Equal(StreamState.Paused, output.Buffer.State);
    }

    [Theory]
    [InlineData("gap")]
    [InlineData("count")]
    [InlineData("crc")]
    [InlineData("format")]
    [InlineData("trailing")]
    [InlineData("duplicate")]
    [InlineData("codec")]
    public void BrokenStreams_CloseTheConnection(string kind)
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        var frame = Frame16Stereo(100, 0);
        switch (kind)
        {
            case "gap": phone.Send(new StreamAudioMessage(1, 5, 100, frame)); break;
            case "count": phone.Send(new StreamAudioMessage(1, 0, 99, frame)); break;
            case "crc":
                frame[frame.Length / 2] ^= 1;
                phone.Send(new StreamAudioMessage(1, 0, 100, frame));
                break;
            case "format":
                phone.Send(new StreamOpenMessage(2, StreamCodec.Flac, 48000, 2, 16, 0, 1000, 1f));
                phone.Send(new StreamAudioMessage(2, 0, 100, frame));
                break;
            case "trailing": phone.Send(new StreamAudioMessage(1, 0, 100, frame.Concat(new byte[] { 0 }).ToArray())); break;
            case "duplicate": phone.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f)); break;
            case "codec": phone.Send(new StreamOpenMessage(3, (StreamCodec)9, 44100, 2, 16, 0, 1000, 1f)); break;
        }
        phone.ExpectEnd();
        Eventually(() => _audio.Outputs.All(o => o.Disposed), "streams discarded");
    }

    [Fact]
    public void UnknownStreamIds_AreIgnored()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new StreamPlayMessage(42));
        phone.Send(new StreamCloseMessage(42));
        phone.Send(new StreamAudioMessage(42, 0, 100, Frame16Stereo(100, 0)));
        phone.ExpectNothingQueued();
    }

    private static NowPlayingMessage Song(bool playing, uint durationMs = 200_000, uint positionMs = 10_000) =>
        new("Title", "Artist", "Album", playing ? NowPlayingFlags.Playing | NowPlayingFlags.HasNext : NowPlayingFlags.HasNext,
            RepeatMode.All, durationMs, positionMs);

    /// <summary>Waits until the PC has handled everything sent so far (STATUS from ticks may come first).</summary>
    private static void Sync(TestPhone phone, ulong token)
    {
        phone.Send(new PingMessage(token));
        while (phone.Next() is not PongMessage pong || pong.Token != token) { }
    }

    /// <summary>Stream 1 with 1000 frames and PLAY: PLAYING at once (threshold 0), or with a 5 ms threshold (880 frames needed).</summary>
    private FakeOutput PlayStream(TestPhone phone, uint thresholdMs = 0)
    {
        phone.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, thresholdMs, 1f));
        phone.Send(new StreamAudioMessage(1, 0, 1000, Frame16Stereo(1000, 0)));
        phone.Send(new StreamPlayMessage(1));
        Sync(phone, 500);
        var output = Assert.Single(_audio.Outputs);
        Assert.Equal(StreamState.Playing, output.Buffer.State);
        return output;
    }

    private long PositionAt(long t)
    {
        TickAt(t);
        return _server.GetSnapshot().NowPlaying!.PositionMs;
    }

    [Fact]
    public void NowPlaying_KeptInSnapshot_AndHeldWithoutStreams()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        Assert.Null(_server.GetSnapshot().NowPlaying);
        _clock.NowMs = 1000;
        phone.Send(Song(playing: true));
        phone.ExpectNothingQueued(); // handled, nothing answered
        var np = _server.GetSnapshot().NowPlaying;
        Assert.NotNull(np);
        Assert.Equal(Song(playing: true), np!.Message);
        Assert.Equal(10_000, np.PositionMs);
        // The phone says playing, but nothing plays on the PC: the clock holds.
        Assert.Equal(10_000, PositionAt(4000));
        Assert.False(_server.GetSnapshot().NowPlaying!.Advancing);
    }

    [Fact]
    public void NowPlaying_NoAdvance_WhileBuffering()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        phone.Send(new StreamPlayMessage(1)); // play asked for, nothing buffered
        phone.Send(Song(playing: true));
        Sync(phone, 1);
        Assert.Equal(StreamState.Buffering, Assert.Single(_audio.Outputs).Buffer.State);
        for (int t = 100; t <= 3000; t += 100) TickAt(t);
        var np = _server.GetSnapshot().NowPlaying!;
        Assert.Equal(10_000, np.PositionMs);
        Assert.False(np.Advancing);
    }

    [Fact]
    public void NowPlaying_Advances_WhilePlaying_AndHoldsWhilePaused()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        PlayStream(phone);
        phone.Send(Song(playing: true));
        Sync(phone, 1);
        Assert.Equal(11_500, PositionAt(1500));
        Assert.Equal(13_000, PositionAt(3000));
        Assert.True(_server.GetSnapshot().NowPlaying!.Advancing);

        _clock.NowMs = 3000;
        phone.Send(new StreamPauseMessage(1));
        Sync(phone, 2);
        Assert.Equal(13_000, PositionAt(4000));
        Assert.Equal(13_000, PositionAt(4500));
        Assert.False(_server.GetSnapshot().NowPlaying!.Advancing);
    }

    [Fact]
    public void NowPlaying_Holds_DuringALinkStall()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        PlayStream(phone);
        phone.Send(Song(playing: true));
        Sync(phone, 1); // last receive at t=0
        Assert.Equal(13_000, PositionAt(3000));
        Assert.Equal(15_000, PositionAt(5000)); // this tick finds 5 s of silence: playout held from here
        Assert.Equal(StreamState.Starved, Assert.Single(_audio.Outputs).Buffer.State);
        Assert.Equal(15_000, PositionAt(6000));
        Assert.Equal(15_000, PositionAt(8000));

        _clock.NowMs = 8000;
        Sync(phone, 2); // data again: the stall ends
        Assert.Equal(15_000, PositionAt(8100)); // picked up one sample late, never early
        Assert.Equal(15_900, PositionAt(9000));
    }

    [Fact]
    public void NowPlaying_Holds_WhileStarved()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        var output = PlayStream(phone, thresholdMs: 5);
        phone.Send(Song(playing: true));
        Sync(phone, 1);
        Assert.Equal(11_000, PositionAt(1000));

        // The device plays everything buffered and more: the stream runs dry.
        var buffer = output.Buffer;
        int epoch = buffer.BeginOutput();
        buffer.Render(epoch, new float[2 * 1500]);
        Assert.Equal(StreamState.Starved, buffer.State);
        Assert.Equal(11_000, PositionAt(2000));
        Assert.Equal(11_000, PositionAt(4000));
    }

    [Fact]
    public void NowPlaying_StopsAtDuration_AndANewOneStartsOver()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        PlayStream(phone);
        phone.Send(Song(playing: true, durationMs: 200_000, positionMs: 198_000));
        Sync(phone, 1);
        Assert.Equal(199_500, PositionAt(1500));
        Assert.Equal(200_000, PositionAt(3000));
        Assert.Equal(200_000, PositionAt(4500));

        _clock.NowMs = 4500;
        phone.Send(Song(playing: true, positionMs: 50_000));
        Sync(phone, 2);
        Assert.Equal(50_000, _server.GetSnapshot().NowPlaying!.PositionMs);
        Assert.Equal(51_000, PositionAt(5500));
    }

    [Fact]
    public void NowPlaying_UnknownDuration_RunsOn()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        PlayStream(phone);
        phone.Send(Song(playing: true, durationMs: 0, positionMs: 59_000));
        Sync(phone, 1);
        Assert.Equal(63_000, PositionAt(4000));
    }

    [Fact]
    public void NowPlaying_ClearedWhenTheConnectionEnds_AndNotCarriedToTheNext()
    {
        var a = new TestPhone(_server, "A");
        a.Hello("A");
        a.Send(Song(playing: true));
        a.ExpectNothingQueued();
        Assert.NotNull(_server.GetSnapshot().NowPlaying);
        a.Dispose();
        Eventually(() => !_server.IsConnected, "disconnect");
        _server.EndSwitchGrace(_clock); // kept a few seconds for the phone to come back on another link
        Assert.False(_server.GetSnapshot().Connected);
        Assert.Null(_server.GetSnapshot().NowPlaying);

        using var b = new TestPhone(_server, "B");
        b.Hello("B");
        Assert.Null(_server.GetSnapshot().NowPlaying);
    }

    [Fact]
    public void NowPlaying_OfAReplacedConnection_IsGone()
    {
        using var a = new TestPhone(_server, "A");
        a.Hello("A");
        a.Send(Song(playing: true));
        a.ExpectNothingQueued();
        using var b = new TestPhone(_server, "B");
        b.Hello("B");
        a.Expect<ByeMessage>();
        Assert.Null(_server.GetSnapshot().NowPlaying);
    }

    [Fact]
    public void SendCommand_GoesToTheCurrentPhone()
    {
        Assert.False(_server.SendCommand(BridgeCommand.PlayPause)); // nobody connected: nothing to do
        using var phone = new TestPhone(_server);
        Assert.False(_server.SendCommand(BridgeCommand.PlayPause)); // connected but no HELLO yet
        phone.Hello();
        Assert.True(_server.SendCommand(BridgeCommand.Next));
        Assert.Equal(new CommandMessage(BridgeCommand.Next), phone.Next());
        Assert.True(_server.SendCommand(BridgeCommand.SeekTo, 83_000));
        Assert.Equal(new CommandMessage(BridgeCommand.SeekTo, 83_000), phone.Next());
        Assert.True(_server.SendCommand(BridgeCommand.SeekBy, -5000));
        Assert.Equal(new CommandMessage(BridgeCommand.SeekBy, -5000), phone.Next());
        Assert.True(_server.SendCommand(BridgeCommand.Next, 123)); // an argument only goes with the seeks
        Assert.Equal(new CommandMessage(BridgeCommand.Next), phone.Next());

        // From several threads at once: each arrives whole.
        Parallel.For(0, 20, i => _server.SendCommand(i % 2 == 0 ? BridgeCommand.Shuffle : BridgeCommand.Repeat));
        var got = Enumerable.Range(0, 20).Select(_ => Assert.IsType<CommandMessage>(phone.Next()).Command).ToList();
        Assert.Equal(10, got.Count(c => c == BridgeCommand.Shuffle));
        Assert.Equal(10, got.Count(c => c == BridgeCommand.Repeat));

        _server.Disconnect(ByeReason.DisconnectedByUser, "bye");
        phone.Expect<ByeMessage>();
        Assert.False(_server.SendCommand(BridgeCommand.PlayPause));
    }

    [Fact]
    public void PhoneBye_EndsSession_AndDiscardsStreams()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        phone.ExpectNothingQueued();
        phone.Send(new ByeMessage(ByeReason.Normal, "bye"));
        phone.ExpectEnd();
        Eventually(() => _audio.Outputs[0].Disposed && !_server.IsConnected, "session end");
        _server.EndSwitchGrace(_clock); // kept a few seconds for the phone to come back on another link
        Assert.False(_server.GetSnapshot().Connected);
    }

    [Fact]
    public void LinkLoss_DiscardsStreams()
    {
        var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        phone.ExpectNothingQueued();
        phone.Dispose();
        Eventually(() => _audio.Outputs[0].Disposed && !_server.IsConnected, "streams discarded");
        _server.EndSwitchGrace(_clock); // kept a few seconds for the phone to come back on another link
        Assert.False(_server.GetSnapshot().Connected);
    }

    [Fact]
    public void DisconnectOnPc_SendsBye1_AndKeepsAccepting()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        _server.Disconnect(ByeReason.DisconnectedByUser, "disconnected on the PC");
        var bye = phone.Expect<ByeMessage>();
        Assert.Equal(ByeReason.DisconnectedByUser, bye.Reason);
        Assert.Equal("disconnected on the PC", bye.Message);
        phone.ExpectEnd();
        using var again = new TestPhone(_server);
        again.Hello();
    }

    [Fact]
    public void Shutdown_SendsBye4()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        _server.Shutdown(TimeSpan.FromSeconds(2));
        var bye = phone.Expect<ByeMessage>();
        Assert.Equal(ByeReason.ShuttingDown, bye.Reason);
        phone.ExpectEnd();
    }

    [Fact]
    public void OutputChange_SendsOutput()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        _audio.CurrentOutput = new OutputDeviceInfo("Headphones", 96000, 2, 32);
        _server.NotifyOutputChanged();
        Assert.Equal(new OutputMessage("Headphones", 96000, 2, 32), phone.Next());
    }

    [Fact]
    public void SecondHello_IsAProtocolError()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new HelloMessage(1, 0, "x", "y"));
        phone.ExpectEnd();
    }

    [Fact]
    public void BrokenLength_ClosesConnection()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.SendRaw(new byte[] { 0x11, 0xFF, 0xFF, 0xFF, 0x7F });
        phone.ExpectEnd();
    }

    [Fact]
    public void TcpTransport_EndToEnd()
    {
        using var server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, _audio, _clock);
        using var listener = new TcpBridgeListener(System.Net.IPAddress.Loopback, 0);
        using var host = new ListenerHost("TCP", () => listener, server, NullBridgeLog.Instance);
        // Port 0: read the actual port from the description.
        int port = int.Parse(listener.Description.Split(':').Last());
        host.Start();
        using var client = new System.Net.Sockets.TcpClient("127.0.0.1", port);
        var s = client.GetStream();
        var hello = MessageCodec.Encode(new HelloMessage(1, 0, "tcp", "1"));
        s.Write(hello);
        var reader = new MessageReader(s);
        Assert.IsType<WelcomeMessage>(reader.Read());
        Assert.IsType<OutputMessage>(reader.Read());
        server.Shutdown(TimeSpan.FromSeconds(2));
        var bye = Assert.IsType<ByeMessage>(reader.Read());
        Assert.Equal(ByeReason.ShuttingDown, bye.Reason);
        Assert.Null(reader.Read());
    }
}
