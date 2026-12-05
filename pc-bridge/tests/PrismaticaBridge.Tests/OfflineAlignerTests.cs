using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Security.Cryptography;
using Microsoft.Data.Sqlite;
using PrismaticaBridge.Core.Enhance;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Media;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Tests;

public sealed class OfflineAlignerTests : IDisposable
{
    private static readonly DateTimeOffset T0 = new(2026, 12, 4, 12, 0, 0, TimeSpan.Zero);
    private static readonly TimeSpan Wait = TimeSpan.FromSeconds(10);

    private readonly string _root = Path.Combine(Path.GetTempPath(), "prism-offline-" + Guid.NewGuid().ToString("N"));
    private readonly LibraryStore _store;
    private readonly OfflineFakeEngine _engine = new();
    private readonly OfflineFakeDecoders _decoders = new();
    private volatile bool _phoneBusy;
    private OfflineAligner? _aligner;

    public OfflineAlignerTests()
    {
        _store = new LibraryStore(Path.Combine(_root, "library"), _ => 100UL * 1024 * 1024 * 1024);
    }

    public void Dispose()
    {
        _aligner?.Dispose();
        _store.Dispose();
        SqliteConnection.ClearAllPools();
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    private string Work => Path.Combine(_root, "work");

    private OfflineAligner Aligner(IAudioFileDecoderFactory? decoders = null) =>
        _aligner ??= new OfflineAligner(_store, _engine, Work, () => _phoneBusy, null, decoders ?? _decoders, () => T0, start: false);

    // ---- Fixtures

    private StoredForm AddSong(string songId, LibAlignWants wants, uint rate = 16000, string lyricsHash = "h1", uint planHash = 7,
        DecodeCheck check = DecodeCheck.OffsetFound, IReadOnlyList<LibPlanPiece>? plan = null, byte[]? file = null)
    {
        string formId = "form-" + songId;
        _store.UpsertSong(new LibSongMessage(songId, formId, 1, "Title " + songId, new[] { new LibArtist("A", "a") }, "Album", "al", 2000,
            LibSongFlags.None, -14f, -1f, 2));
        byte[] data = file ?? System.Text.Encoding.UTF8.GetBytes("audio of " + songId);
        StoredForm part = _store.BeginForm(new LibFileMessage(1, songId, formId, "audio/webm", "webm", (ulong)data.Length, SHA256.HashData(data), 2000, Array.Empty<float>()));
        File.WriteAllBytes(part.Path, data);
        _store.FormReceived(formId, (ulong)data.Length);
        StoredForm form = _store.CompleteForm(formId, "stored-fp", rate, 2, 32000, 0, FormState.Complete, check);
        _store.UpsertLyrics(Lyrics(songId, wants, lyricsHash, planHash, plan));
        return form;
    }

    private static LibLyricsMessage Lyrics(string songId, LibAlignWants wants, string hash = "h1", uint planHash = 7, IReadOnlyList<LibPlanPiece>? plan = null) =>
        new(songId, new byte[] { 1 }, ReadOnlyMemory<byte>.Empty, hash, "key-" + songId, "ja", wants, planHash, plan ?? PlainPlan);

    private static readonly LibPlanPiece[] PlainPlan =
    {
        new(0, 1000, new[] { new LibPlanUnit("a", "", 0, 0, 1, 0), new LibPlanUnit("b", "", 0, 1, 2, 1) }),
        new(1000, 2000, new[] { new LibPlanUnit("c", "", 1, 0, 1, 0) }),
    };

    private static readonly LibPlanPiece[] ReadingsPlan =
    {
        new(0, 2000, new[] { new LibPlanUnit("か", "", 0, 0, 1, 0), new LibPlanUnit("かさ", "傘", 0, 1, 2, 1) }),
    };

    // ---- Queue

    [Fact]
    public void OnlySongsThatWantTimingAndDecodeAreQueued()
    {
        AddSong("s1", LibAlignWants.Align);
        AddSong("s2", LibAlignWants.No);
        AddSong("s3", LibAlignWants.Align, check: DecodeCheck.NotPlaced);
        var a = Aligner();
        Assert.False(a.RunOnce()); // nothing is timed until the listener asks
        Assert.Empty(_engine.Calls);
        a.EnqueueAll();
        Assert.Equal(1, a.QueuedCount);

        Assert.True(a.RunOnce());
        Assert.Equal(new[] { "s1" }, _engine.AlignedSongs(_store));
        Assert.NotNull(_store.WaitingResult("s1"));
        Assert.Null(_store.WaitingResult("s2"));
        Assert.Null(_store.WaitingResult("s3"));

        // Nothing left: the result covers s1's keys.
        Assert.False(a.RunOnce());
        Assert.Equal(OfflineAlignerState.Idle, a.Snapshot.State);
        Assert.Equal(0, a.Snapshot.Waiting);
        Assert.Equal(1, a.Snapshot.Done);
        Assert.Equal(0, a.QueuedCount);
        Assert.Equal(0, a.Snapshot.CanTime); // s1 has its result now; s2 and s3 never qualified
    }

    [Fact]
    public void NothingIsTimedUntilItIsQueued()
    {
        AddSong("s1", LibAlignWants.Align);
        var a = Aligner();

        Assert.False(a.RunOnce());
        Assert.Empty(_engine.Calls);
        Assert.Null(_store.WaitingResult("s1"));
        Assert.Equal(OfflineAlignerState.Idle, a.Snapshot.State);
        Assert.Equal(1, a.Snapshot.CanTime);
        Assert.Contains("1 can be timed here", a.Snapshot.Describe());

        Assert.True(a.Enqueue("s1"));
        Assert.True(a.RunOnce());
        Assert.NotNull(_store.WaitingResult("s1"));
    }

    [Fact]
    public void EnqueueSkipsASongThatDoesNotNeedTiming()
    {
        AddSong("s1", LibAlignWants.No);
        var a = Aligner();
        Assert.False(a.Enqueue("s1"));
        Assert.Equal(0, a.QueuedCount);
        Assert.False(a.Enqueue("no-such-song"));
        Assert.Equal(0, a.QueuedCount);
    }

    [Fact]
    public void NewLyricsQueueTheSongAgain()
    {
        AddSong("s1", LibAlignWants.Align);
        var a = Aligner();
        a.EnqueueAll();
        Assert.True(a.RunOnce());
        Assert.False(a.RunOnce());

        _store.UpsertLyrics(Lyrics("s1", LibAlignWants.Align, hash: "h2"));
        a.Enqueue("s1");
        Assert.True(a.RunOnce());
        Assert.Equal("h2", _store.WaitingResult("s1")!.LyricsHash);
    }

    [Fact]
    public void APrioritizedSongGoesFirst()
    {
        AddSong("s1", LibAlignWants.Align);
        AddSong("s2", LibAlignWants.Align);
        AddSong("s3", LibAlignWants.Align);
        var a = Aligner();
        a.EnqueueAll();
        a.Prioritize("s3");

        Assert.True(a.RunOnce());
        Assert.NotNull(_store.WaitingResult("s3"));
        Assert.Null(_store.WaitingResult("s1"));
        Assert.True(a.RunOnce());
        Assert.NotNull(_store.WaitingResult("s1"));
        Assert.True(a.RunOnce());
        Assert.NotNull(_store.WaitingResult("s2"));
    }

    [Fact]
    public void AFailedSongIsNotTriedAgainForTheSameKeys()
    {
        AddSong("s1", LibAlignWants.Align);
        AddSong("s2", LibAlignWants.Align);
        _engine.FailAlign = "out of memory";
        var a = Aligner();
        a.EnqueueAll();

        Assert.True(a.RunOnce());
        Assert.Contains("out of memory", a.Snapshot.LastProblem);
        _engine.FailAlign = null;
        Assert.True(a.RunOnce());
        Assert.NotNull(_store.WaitingResult("s2"));
        Assert.Null(_store.WaitingResult("s1"));
        Assert.False(a.RunOnce());

        // Resuming forgets failures (the listener may have fixed the engine).
        a.Pause();
        a.Resume();
        Assert.True(a.RunOnce());
        Assert.NotNull(_store.WaitingResult("s1"));
        Assert.Empty(Directory.EnumerateFiles(Work));
    }

    [Fact]
    public void AnInvalidPlanFails()
    {
        AddSong("s1", LibAlignWants.Align, plan: new[] { new LibPlanPiece(1000, 1000, new[] { new LibPlanUnit("a", "", 0, 0, 1, 0) }) });
        var a = Aligner();
        a.Enqueue("s1");
        Assert.True(a.RunOnce());
        Assert.Empty(_engine.Calls);
        Assert.Null(_store.WaitingResult("s1"));
        Assert.Contains("empty", a.Snapshot.LastProblem);
    }

    [Fact]
    public void AQueuedSongThatNoLongerNeedsTimingIsSkipped()
    {
        AddSong("s1", LibAlignWants.Align);
        var a = Aligner();
        Assert.True(a.Enqueue("s1"));
        _store.UpsertLyrics(Lyrics("s1", LibAlignWants.No));

        Assert.False(a.RunOnce());
        Assert.Empty(_engine.Calls);
        Assert.Equal(0, a.QueuedCount);
        Assert.Null(_store.WaitingResult("s1"));
    }

    [Fact]
    public void AQueuedSongWhoseKeysChangedIsCheckedAgain()
    {
        AddSong("s1", LibAlignWants.Align);
        var a = Aligner();
        Assert.True(a.Enqueue("s1"));
        _store.UpsertLyrics(Lyrics("s1", LibAlignWants.Align, hash: "h2"));

        Assert.True(a.RunOnce());
        Assert.Equal("h2", _store.WaitingResult("s1")!.LyricsHash);
        Assert.Equal(0, a.QueuedCount);
    }

    [Fact]
    public async Task ClearQueueStopsTheStepAndWritesNothing()
    {
        AddSong("s1", LibAlignWants.Align);
        AddSong("s2", LibAlignWants.Align);
        var a = Aligner();
        a.EnqueueAll();
        _engine.Block = true;
        var run = Task.Run(a.RunOnce);
        Assert.True(_engine.Entered.Wait(Wait));
        Assert.Equal(OfflineAlignerState.Working, a.Snapshot.State);

        a.ClearQueue();
        Assert.True(await run.WaitAsync(Wait));
        Assert.True(_engine.WasCancelled);
        Assert.Equal(0, a.QueuedCount);
        Assert.Equal(0, a.Snapshot.Waiting);
        Assert.Null(_store.WaitingResult("s1"));
        Assert.Null(_store.WaitingResult("s2"));
        Assert.False(a.RunOnce());
        Assert.Equal(OfflineAlignerState.Idle, a.Snapshot.State);
    }

    [Fact]
    public void TheQueueSurvivesARestart()
    {
        AddSong("s1", LibAlignWants.Align);
        var first = Aligner();
        Assert.True(first.Enqueue("s1"));
        Assert.Equal(1, first.QueuedCount);
        Assert.True(File.Exists(Path.Combine(_store.Root, OfflineAligner.QueueFileName)));
        first.Dispose();

        using var second = new OfflineAligner(_store, _engine, Work, () => _phoneBusy, null, _decoders, () => T0, start: false);
        Assert.Equal(1, second.QueuedCount);
        Assert.True(second.RunOnce());
        Assert.NotNull(_store.WaitingResult("s1"));
        Assert.Equal(0, second.QueuedCount);
    }

    [Fact]
    public void AClearedQueueStaysClearedAfterARestart()
    {
        AddSong("s1", LibAlignWants.Align);
        var first = Aligner();
        Assert.True(first.Enqueue("s1"));
        first.ClearQueue();
        first.Dispose();

        using var second = new OfflineAligner(_store, _engine, Work, () => _phoneBusy, null, _decoders, () => T0, start: false);
        Assert.Equal(0, second.QueuedCount);
        Assert.False(second.RunOnce());
        Assert.Empty(_engine.Calls);
    }

    // ---- The phone first, the engine, pause

    [Fact]
    public void NothingStartsWhileThePhoneHasAJob()
    {
        AddSong("s1", LibAlignWants.Align);
        _phoneBusy = true;
        var a = Aligner();
        a.Enqueue("s1");
        Assert.False(a.RunOnce());
        Assert.Equal(OfflineAlignerState.WaitingForPhone, a.Snapshot.State);
        Assert.Equal(1, a.Snapshot.Waiting);
        Assert.Empty(_engine.Calls);

        _phoneBusy = false;
        Assert.True(a.RunOnce());
        Assert.NotNull(_store.WaitingResult("s1"));
    }

    [Fact]
    public void NothingStartsWithoutTheEngine()
    {
        AddSong("s1", LibAlignWants.Align);
        _engine.SetStatus(EngineStatus.NotSetUp);
        var a = Aligner();
        a.Enqueue("s1");
        Assert.False(a.RunOnce());
        Assert.Equal(OfflineAlignerState.NoEngine, a.Snapshot.State);
        Assert.Empty(_engine.Calls);
    }

    [Fact]
    public async Task AStepGivesWayToAPhoneJob()
    {
        AddSong("s1", LibAlignWants.Align);
        var a = Aligner();
        a.Enqueue("s1");
        _engine.Block = true;
        var run = Task.Run(a.RunOnce);
        Assert.True(_engine.Entered.Wait(Wait));
        Assert.Equal(OfflineAlignerState.Working, a.Snapshot.State);
        Assert.Equal(OfflineStep.Aligning, a.Snapshot.Step);

        _phoneBusy = true; // a JOB came
        Assert.True(await run.WaitAsync(Wait));
        Assert.True(_engine.WasCancelled);
        Assert.Null(_store.WaitingResult("s1"));
        Assert.Equal("", a.Snapshot.LastProblem);
        Assert.False(a.RunOnce());
        Assert.Equal(OfflineAlignerState.WaitingForPhone, a.Snapshot.State);

        // Put back, not failed: it's timed once the phone's work is over.
        _phoneBusy = false;
        _engine.Block = false;
        Assert.True(a.RunOnce());
        Assert.NotNull(_store.WaitingResult("s1"));
    }

    [Fact]
    public async Task PauseStopsAStepAndResumeDoesItAgain()
    {
        AddSong("s1", LibAlignWants.Align);
        var a = Aligner();
        a.Enqueue("s1");
        int changes = 0;
        a.Changed += () => Interlocked.Increment(ref changes);
        _engine.Block = true;
        var run = Task.Run(a.RunOnce);
        Assert.True(_engine.Entered.Wait(Wait));

        a.Pause();
        Assert.True(a.IsPaused);
        Assert.True(await run.WaitAsync(Wait));
        Assert.Null(_store.WaitingResult("s1"));
        Assert.False(a.RunOnce());
        Assert.Equal(OfflineAlignerState.Paused, a.Snapshot.State);
        Assert.Contains("paused", a.Snapshot.Describe());

        _engine.Block = false;
        a.Resume();
        Assert.True(a.RunOnce());
        Assert.NotNull(_store.WaitingResult("s1"));
        Assert.True(changes > 0);
    }

    [Fact]
    public void TheWorkerTimesSongsOnItsOwn()
    {
        AddSong("s1", LibAlignWants.Align);
        var done = new ManualResetEventSlim();
        _store.Changed += () => { if (_store.Usage().ResultsWaiting > 0) done.Set(); };
        using var a = new OfflineAligner(_store, _engine, Work, () => _phoneBusy, null, _decoders, () => T0, poll: TimeSpan.FromMilliseconds(50));
        a.Enqueue("s1");
        Assert.True(done.Wait(Wait));
        Assert.NotNull(_store.WaitingResult("s1"));
    }

    // ---- What's aligned and kept

    [Fact]
    public void TheResultCarriesTheKeysTheRmsAndTheAnswers()
    {
        StoredForm form = AddSong("s1", LibAlignWants.Align);
        var a = Aligner();
        a.Enqueue("s1");
        Assert.True(a.RunOnce());

        LibResultMessage r = _store.WaitingResult("s1")!;
        Assert.Equal("h1", r.LyricsHash);
        Assert.Equal("key-s1", r.AudioKey);
        Assert.Equal("ja", r.Language);
        Assert.Equal(7u, r.PlanHash);
        Assert.False(r.UsedVocals);
        Assert.Equal(Fingerprint.Of(form.Path), r.Fingerprint);
        Assert.Equal("aligner-1", r.Aligner);
        Assert.Equal("", r.Separator);
        Assert.Equal((ulong)T0.ToUnixTimeMilliseconds(), r.CreatedUnixMs);
        Assert.Equal(_engine.AnswerFor(OfflineEngineSteps.SpokenPieces(PlainPlan)), r.ByReadings);
        Assert.Null(r.AsWritten);
        Assert.Equal(ExpectedRms(OfflineFakeDecoders.Signal(16000, 1)), r.Rms);

        // The engine got the plan's spoken units, 16 kHz mono, as the phone sends them.
        var call = Assert.Single(_engine.Calls);
        Assert.Equal("align", call.Op);
        Assert.Equal(16000, call.Rate);
        Assert.Equal(1, call.Channels);
        Assert.Equal(new[] { "a", "b" }, call.Pieces![0].Units);
        Assert.Equal(Quantized(OfflineFakeDecoders.Signal(16000, 1)), call.Pcm);
    }

    [Fact]
    public void ReadingsAreAlsoAlignedAsWritten()
    {
        AddSong("s1", LibAlignWants.Align, plan: ReadingsPlan);
        _engine.WithCertainty = true;
        var a = Aligner();
        a.Enqueue("s1");
        Assert.True(a.RunOnce());

        Assert.Equal(2, _engine.Calls.Count);
        Assert.Equal(new[] { "か", "かさ" }, _engine.Calls[0].Pieces![0].Units);
        Assert.Equal(new[] { "か", "傘" }, _engine.Calls[1].Pieces![0].Units);
        LibResultMessage r = _store.WaitingResult("s1")!;
        Assert.NotNull(r.AsWritten);
        Assert.Equal(_engine.AnswerFor(_engine.Calls[1].Pieces!), r.AsWritten);
    }

    [Fact]
    public void AsWrittenNeedsTheEnginesCertainty()
    {
        AddSong("s1", LibAlignWants.Align, plan: ReadingsPlan);
        var a = Aligner();
        a.Enqueue("s1");
        Assert.True(a.RunOnce());
        Assert.Single(_engine.Calls);
        Assert.Null(_store.WaitingResult("s1")!.AsWritten);
    }

    [Fact]
    public void AFailedAsWrittenKeepsTheReadings()
    {
        AddSong("s1", LibAlignWants.Align, plan: ReadingsPlan);
        _engine.WithCertainty = true;
        _engine.FailSecondAlign = true;
        var a = Aligner();
        a.Enqueue("s1");
        Assert.True(a.RunOnce());
        LibResultMessage r = _store.WaitingResult("s1")!;
        Assert.Null(r.AsWritten);
        Assert.Single(r.ByReadings);
    }

    [Fact]
    public void WantsTwoSeparatesThenAlignsTheVocals()
    {
        StoredForm form = AddSong("s1", LibAlignWants.AlignOnVocals, rate: 16000);
        var a = Aligner();
        a.Enqueue("s1");
        Assert.True(a.RunOnce());

        Assert.Equal(new[] { "separate", "align" }, _engine.Calls.Select(c => c.Op));
        var sep = _engine.Calls[0];
        Assert.Equal(16000, sep.Rate);
        Assert.Equal(2, sep.Channels);
        // The separator got the song as 16-bit stereo (mono doubled).
        float[] mono = OfflineFakeDecoders.Signal(16000, 1);
        Assert.Equal(Quantized(mono).SelectMany(s => new[] { s, s }), sep.Pcm);

        // The vocals (the fake's: half the mix) were kept in the store, and that's what was aligned and measured.
        Assert.True(_store.HasStems(form.FormId));
        string v = _store.StemsPath(form.FormId, vocals: true);
        Assert.True(File.Exists(v));
        Assert.True(File.Exists(_store.StemsPath(form.FormId, vocals: false)));
        Assert.Equal(sep.Pcm!.Length * 2, new FileInfo(v).Length);
        short[] vocals = ReadPcm(v);
        short[] expectedAligned = vocals.Where((_, i) => i % 2 == 0).Select((s, i) => OfflinePcm.ToPcm16((s / 32768f + vocals[2 * i + 1] / 32768f) * 0.5f)).ToArray();
        Assert.Equal(expectedAligned, _engine.Calls[1].Pcm);

        LibResultMessage r = _store.WaitingResult("s1")!;
        Assert.True(r.UsedVocals);
        Assert.Equal("separator-1", r.Separator);
        Assert.Equal(ExpectedRms(expectedAligned.Select(s => s / 32768f).ToArray(), alreadyQuantized: true), r.Rms);
        Assert.NotEqual(ExpectedRms(mono), r.Rms);
    }

    [Fact]
    public void KeptStemsAreReused()
    {
        AddSong("s1", LibAlignWants.AlignOnVocals);
        var a = Aligner();
        a.Enqueue("s1");
        Assert.True(a.RunOnce());
        _store.UpsertLyrics(Lyrics("s1", LibAlignWants.AlignOnVocals, hash: "h2"));
        _engine.Calls.Clear();
        a.Enqueue("s1");
        Assert.True(a.RunOnce());
        Assert.Equal(new[] { "align" }, _engine.Calls.Select(c => c.Op));
        Assert.True(_store.WaitingResult("s1")!.UsedVocals);
    }

    [Fact]
    public void LyricsChangedWhileTimingDropTheResult()
    {
        AddSong("s1", LibAlignWants.Align);
        var a = Aligner();
        a.Enqueue("s1");
        _engine.OnAlign = () => _store.UpsertLyrics(Lyrics("s1", LibAlignWants.Align, hash: "h2"));
        Assert.True(a.RunOnce());
        Assert.Null(_store.WaitingResult("s1"));
        _engine.OnAlign = null;
        Assert.True(a.RunOnce());
        Assert.Equal("h2", _store.WaitingResult("s1")!.LyricsHash);
    }

    [Fact]
    public void TheDecoderOffsetIsApplied()
    {
        StoredForm form = AddSong("s1", LibAlignWants.Align);
        _store.CompleteForm(form.FormId, "fp", 16000, 2, 32000, 123, FormState.Complete, DecodeCheck.OffsetFound);
        var a = Aligner();
        a.Enqueue("s1");
        Assert.True(a.RunOnce());
        Assert.Equal(123, _decoders.LastOffset);
    }

    [SkippableFact]
    public void ARealFileIsDecodedAndResampledTo16k()
    {
        MediaFixtures.RequireFfmpeg();
        byte[] flac = File.ReadAllBytes(MediaFixtures.Media("flac.flac"));
        AddSong("s1", LibAlignWants.Align, rate: 48000, file: flac);
        var a = Aligner(FfmpegDecoderFactory.Instance);
        a.Enqueue("s1");
        Assert.True(a.RunOnce());

        using var d = FfmpegDecoderFactory.Instance.Open(_store.Form("form-s1")!.Path, 0);
        long expected = (long)Math.Ceiling(d.Frames * 16000.0 / d.SampleRate);
        var call = Assert.Single(_engine.Calls);
        Assert.InRange(call.Pcm!.Length, expected - 2, expected + 2);
        LibResultMessage r = _store.WaitingResult("s1")!;
        Assert.Equal(call.Pcm.Length / 320, r.Rms.Count);
        Assert.Contains(r.Rms, x => x > 0.01f);
    }

    // ---- RMS and the resampler

    [Fact]
    public void RmsFramesAreExactOnAKnownSignal()
    {
        // Frame k: a square wave of amplitude (k + 1) / 10, then a partial frame that's left out.
        var x = new float[320 * 5 + 100];
        for (int i = 0; i < x.Length; i++) x[i] = (i / 320 + 1) / 10f * (i % 2 == 0 ? 1 : -1);
        float[] rms = OfflinePcm.RmsFrames(x);
        Assert.Equal(5, rms.Length);
        for (int k = 0; k < 5; k++) Assert.Equal((k + 1) / 10f, rms[k], 6);

        var silence = OfflinePcm.RmsFrames(new float[319]);
        Assert.Empty(silence);
        Assert.Equal(new[] { 0.5f }, OfflinePcm.RmsFrames(Enumerable.Repeat(0.5f, 320).ToArray()));
    }

    [Fact]
    public void SixteenBitRoundsAsThePhone()
    {
        Assert.Equal(32767, OfflinePcm.ToPcm16(1.5f));
        Assert.Equal(-32767, OfflinePcm.ToPcm16(-1.5f));
        Assert.Equal(0, OfflinePcm.ToPcm16(0f));
        // Java's Math.round: floor(x + 0.5), also below zero.
        Assert.Equal(8192, OfflinePcm.ToPcm16(0.25f));
        Assert.Equal(-8192, OfflinePcm.ToPcm16(-0.25f));
        Assert.Equal(16384, OfflinePcm.ToPcm16(0.5f));
    }

    [Fact]
    public void TheResamplerKeepsLengthAndLevel()
    {
        const int from = 44100;
        var dc = Enumerable.Repeat(0.25f, from * 2 * 2).ToArray(); // 2 s stereo
        float[] out16 = OfflineResampler.Convert(dc, 2, from, 16000);
        Assert.InRange(out16.Length / 2, 31_999, 32_001);
        for (int i = 2000; i < out16.Length - 2000; i++) Assert.Equal(0.25f, out16[i], 4);

        // Streaming in pieces gives the same samples as all at once.
        var r = new OfflineResampler(2, from, 16000);
        var pieces = new List<float>();
        for (int at = 0; at < dc.Length; at += 2 * 1000) pieces.AddRange(r.Push(dc.AsSpan(at, Math.Min(2000, dc.Length - at)).ToArray()));
        pieces.AddRange(r.Finish());
        Assert.Equal(out16, pieces.ToArray());

        float[] same = new[] { 0.1f, 0.2f };
        Assert.Same(same, new OfflineResampler(2, 16000, 16000).Push(same));
    }

    [Fact]
    public void TheSnapshotDescribesTheWork()
    {
        Assert.Equal("Lyrics timing on this PC: nothing to do", OfflineAlignerSnapshot.Initial.Describe());
        var s = new OfflineAlignerSnapshot(OfflineAlignerState.Working, 3, "s1", "Song", OfflineStep.Separating, 0.4);
        Assert.Equal("Timing lyrics on this PC: Song — separating the vocals, 40% (2 more waiting)", s.Describe());
        Assert.Equal(0.4, s.Bar);
        Assert.Null((s with { State = OfflineAlignerState.WaitingForPhone }).Bar);
        Assert.Contains("phone's jobs (3 songs waiting)", (s with { State = OfflineAlignerState.WaitingForPhone }).Describe());
    }

    // ---- Helpers

    private static short[] Quantized(float[] mono) => mono.Select(OfflinePcm.ToPcm16).ToArray();

    private static float[] ExpectedRms(float[] signal, bool alreadyQuantized = false)
    {
        float[] x = alreadyQuantized ? signal : Quantized(signal).Select(s => s / 32768f).ToArray();
        int n = x.Length / 320;
        var rms = new float[n];
        for (int i = 0; i < n; i++)
        {
            double sum = 0;
            for (int k = i * 320; k < (i + 1) * 320; k++) sum += x[k] * x[k];
            rms[i] = (float)Math.Sqrt(sum / 320);
        }
        return rms;
    }

    internal static short[] ReadPcm(string path)
    {
        byte[] b = File.ReadAllBytes(path);
        var s = new short[b.Length / 2];
        for (int i = 0; i < s.Length; i++) s[i] = BinaryPrimitives.ReadInt16LittleEndian(b.AsSpan(i * 2));
        return s;
    }
}

/// <summary>"Decodes" any file as a known signal at the form's rate: 2 s of a sine whose level steps every 20 ms.</summary>
internal sealed class OfflineFakeDecoders : IAudioFileDecoderFactory
{
    public volatile int Rate = 16000;
    public long LastOffset;

    public static float[] Signal(int rate, int channels)
    {
        int frames = rate * 2;
        var pcm = new float[frames * channels];
        for (int f = 0; f < frames; f++)
        {
            float level = 0.05f + 0.1f * (f / (rate / 50) % 8);
            float v = level * MathF.Sin(2 * MathF.PI * 440 * f / rate);
            for (int c = 0; c < channels; c++) pcm[f * channels + c] = v;
        }
        return pcm;
    }

    public IAudioFileDecoder Open(string path, long decoderOffset)
    {
        LastOffset = decoderOffset;
        return new Decoder(Signal(Rate, 1), Rate, 1, decoderOffset);
    }

    private sealed class Decoder(float[] pcm, int rate, int channels, long offset) : IAudioFileDecoder
    {
        private long _at;
        public int SampleRate => rate;
        public int Channels => channels;
        public long Frames => pcm.Length / channels;
        public long DecoderOffset => offset;
        public void Seek(long frame) => _at = frame;

        public int Read(Span<float> destination, int frames)
        {
            int n = (int)Math.Min(frames, Frames - _at);
            if (n <= 0) return 0;
            pcm.AsSpan((int)(_at * channels), n * channels).CopyTo(destination);
            _at += n;
            return n;
        }

        public void Dispose() { }
    }
}

/// <summary>
/// The engine without a GPU: separation writes the input at half level as the vocals and the rest as the
/// instrumental; alignment gives each unit 100 ms. It records what it was given (its input files are read when called).
/// </summary>
internal sealed class OfflineFakeEngine : IEnhanceEngine
{
    public sealed record Call(string Op, int Rate, int Channels, short[]? Pcm, IReadOnlyList<AlignPiece>? Pieces);

    private EngineStatus _status = new(EngineState.Ready, "separator-1", "aligner-1", "Fake GPU");
    public readonly List<Call> Calls = new();
    public volatile bool Block;
    public volatile bool WasCancelled;
    public volatile bool WithCertainty;
    public volatile bool FailSecondAlign;
    public volatile string? FailAlign;
    public Action? OnAlign;
    public readonly ManualResetEventSlim Entered = new();
    /// <summary>Only calls on the offline aligner's work files wait (a phone job's go through).</summary>
    public volatile bool BlockOffline;
    /// <summary>Each call takes this long (ms), so overlapping calls would show.</summary>
    public volatile int DelayMs;
    private int _aligns;
    private int _inFlight;
    private int _maxInFlight;

    /// <summary>The most engine calls that ran at once.</summary>
    public int MaxInFlight => Volatile.Read(ref _maxInFlight);

    public EngineStatus Status => _status;
    public event Action? StatusChanged;

    public void SetStatus(EngineStatus s)
    {
        _status = s;
        StatusChanged?.Invoke();
    }

    public Task EnsureStartedAsync(CancellationToken token) => Task.CompletedTask;

    public async Task SeparateAsync(SeparateRequest r, IProgress<float> progress, CancellationToken token)
    {
        short[] input = OfflineAlignerTests.ReadPcm(r.Input);
        lock (Calls) Calls.Add(new Call("separate", r.SampleRate, r.Channels, input, null));
        using var busy = Busy();
        await Gate(token, r.Input);
        var v = new byte[input.Length * 2];
        var i = new byte[input.Length * 2];
        for (int k = 0; k < input.Length; k++)
        {
            short half = (short)(input[k] / 2);
            BinaryPrimitives.WriteInt16LittleEndian(v.AsSpan(k * 2), half);
            BinaryPrimitives.WriteInt16LittleEndian(i.AsSpan(k * 2), (short)(input[k] - half));
        }
        progress.Report(1);
        File.WriteAllBytes(r.Vocals, v);
        File.WriteAllBytes(r.Instrumental, i);
    }

    public async Task<IReadOnlyList<AlignedPiece>> AlignAsync(AlignRequest r, IProgress<float> progress, CancellationToken token)
    {
        lock (Calls) Calls.Add(new Call("align", r.SampleRate, r.Channels, OfflineAlignerTests.ReadPcm(r.Input), r.Pieces));
        int n = Interlocked.Increment(ref _aligns);
        OnAlign?.Invoke();
        using var busy = Busy();
        await Gate(token, r.Input);
        if (FailAlign is { } why) throw new InvalidOperationException(why);
        if (FailSecondAlign && n % 2 == 0) throw new InvalidOperationException("as written failed");
        progress.Report(0.5f);
        return AnswerFor(r.Pieces);
    }

    public IReadOnlyList<AlignedPiece> AnswerFor(IReadOnlyList<AlignPiece> pieces) =>
        pieces.Select(p => new AlignedPiece(0.8f,
            p.Units.Select((_, k) => new UnitTime(p.FromMs + (uint)k * 100, p.FromMs + (uint)k * 100 + 90)).ToArray(),
            WithCertainty ? p.Units.Select(u => (byte)(u.Length * 10)).ToArray() : null)).ToArray();

    private IDisposable Busy()
    {
        int now = Interlocked.Increment(ref _inFlight);
        int max;
        while (now > (max = Volatile.Read(ref _maxInFlight)) && Interlocked.CompareExchange(ref _maxInFlight, now, max) != max) { }
        return new Done(() => Interlocked.Decrement(ref _inFlight));
    }

    private sealed class Done(Action a) : IDisposable { public void Dispose() => a(); }

    private async Task Gate(CancellationToken token, string input)
    {
        bool offline = Path.GetFileName(input).StartsWith("offline", StringComparison.Ordinal);
        Entered.Set();
        try
        {
            while (Block || (BlockOffline && offline))
            {
                token.ThrowIfCancellationRequested();
                await Task.Delay(10, CancellationToken.None);
            }
            for (int waited = 0; waited < DelayMs; waited += 5)
            {
                token.ThrowIfCancellationRequested();
                await Task.Delay(5, CancellationToken.None);
            }
        }
        catch (OperationCanceledException)
        {
            WasCancelled = true;
            throw;
        }
    }

    /// <summary>The songs a result was stored for (in the store's order).</summary>
    public IReadOnlyList<string> AlignedSongs(LibraryStore store) =>
        new[] { "s1", "s2", "s3" }.Where(s => store.WaitingResult(s) is not null).ToArray();
}
