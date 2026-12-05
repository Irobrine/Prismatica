using System.Security.Cryptography;
using Microsoft.Data.Sqlite;
using PrismaticaBridge.Core.Enhance;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

/// <summary>The phone's jobs and the offline aligner share one engine through <see cref="EngineGate"/>.</summary>
public sealed class OfflineAlignerGateTests : IDisposable
{
    private static readonly TimeSpan Wait = TimeSpan.FromSeconds(15);

    private readonly string _root = Path.Combine(Path.GetTempPath(), "prism-gate-" + Guid.NewGuid().ToString("N"));
    private readonly LibraryStore _store;
    private readonly OfflineFakeEngine _engine = new();
    private readonly EnhanceJobs _jobs;
    private readonly GateLink _link = new();

    public OfflineAlignerGateTests()
    {
        _store = new LibraryStore(Path.Combine(_root, "library"), _ => 100UL * 1024 * 1024 * 1024);
        _jobs = new EnhanceJobs(_engine, Path.Combine(_root, "jobs"), NullBridgeLog.Instance);
    }

    public void Dispose()
    {
        _jobs.Dispose();
        _store.Dispose();
        SqliteConnection.ClearAllPools();
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    // The aligner is told nothing about the phone's jobs but the gate: only the gate keeps them apart here.
    private OfflineAligner Aligner(bool start = false) =>
        new(_store, _engine, Path.Combine(_root, "work"), () => false, null, new OfflineFakeDecoders(), null,
            start: start, poll: TimeSpan.FromMilliseconds(20), gate: _jobs.Gate);

    private void AddSong(string songId, LibAlignWants wants = LibAlignWants.Align)
    {
        string formId = "form-" + songId;
        _store.UpsertSong(new LibSongMessage(songId, formId, 1, songId, new[] { new LibArtist("A", "a") }, "Al", "al", 2000, LibSongFlags.None, -14f, -1f, 2));
        byte[] data = System.Text.Encoding.UTF8.GetBytes("audio " + songId);
        StoredForm part = _store.BeginForm(new LibFileMessage(1, songId, formId, "audio/webm", "webm", (ulong)data.Length, SHA256.HashData(data), 2000, Array.Empty<float>()));
        File.WriteAllBytes(part.Path, data);
        _store.FormReceived(formId, (ulong)data.Length);
        _store.CompleteForm(formId, "fp", 16000, 2, 32000, 0, FormState.Complete);
        _store.UpsertLyrics(new LibLyricsMessage(songId, new byte[] { 1 }, ReadOnlyMemory<byte>.Empty, "h", "k", "ja", wants, 1,
            new[] { new LibPlanPiece(0, 1000, new[] { new LibPlanUnit("a", "", 0, 0, 1, 0) }) }));
    }

    private void PhoneAlignJob(uint id)
    {
        _jobs.OnJob(_link, new JobMessage(id, JobKind.Align, 16000, 1, 1600, new[] { new AlignPiece(0, 100, new[] { "x" }) }), wired: true);
        _jobs.OnAudio(_link, new JobAudioMessage(id, 0, new byte[3200]));
    }

    [Fact]
    public async Task APhoneJobTakesTheEngineFromTheAligner()
    {
        AddSong("s1");
        using var aligner = Aligner();
        aligner.Enqueue("s1");
        _engine.BlockOffline = true;
        var run = Task.Run(aligner.RunOnce);
        Assert.True(_engine.Entered.Wait(Wait)); // the aligner holds the engine, mid-call

        PhoneAlignJob(1);
        Assert.Equal(JobResult.Done, _link.WaitDone(1, Wait).Result);
        Assert.True(await run.WaitAsync(Wait));
        Assert.True(_engine.WasCancelled);
        Assert.Equal(1, _engine.MaxInFlight);
        Assert.Null(_store.WaitingResult("s1")); // put back, not failed
        Assert.Equal("", aligner.Snapshot.LastProblem);

        _engine.BlockOffline = false;
        Assert.True(aligner.RunOnce());
        Assert.NotNull(_store.WaitingResult("s1"));
    }

    [Fact]
    public async Task TheAlignerDoesNotEnterWhileAPhoneJobWaitsOrRuns()
    {
        var gate = _jobs.Gate;
        int told = 0;
        gate.PhoneWants += () => told++;
        IDisposable phone = await gate.EnterPhoneAsync(CancellationToken.None);
        Assert.Equal(1, told);
        Assert.True(gate.PhoneFirst);
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => gate.EnterOfflineAsync(CancellationToken.None));
        phone.Dispose();
        phone.Dispose(); // once only
        Assert.False(gate.PhoneFirst);
        using (await gate.EnterOfflineAsync(CancellationToken.None)) { }
        using (await gate.EnterPhoneAsync(CancellationToken.None)) { }
    }

    [Fact]
    public void PhoneJobsAndTheAlignerNeverRunEngineCallsAtOnce()
    {
        for (int i = 0; i < 6; i++) AddSong("s" + i, i % 2 == 0 ? LibAlignWants.Align : LibAlignWants.AlignOnVocals);
        _engine.DelayMs = 30;
        using var aligner = Aligner(start: true);
        aligner.EnqueueAll();
        for (uint id = 1; id <= 8; id++)
        {
            PhoneAlignJob(id);
            Assert.Equal(JobResult.Done, _link.WaitDone(id, Wait).Result);
            Thread.Sleep(25); // let the aligner get in between
        }
        var deadline = DateTime.UtcNow + Wait;
        while (_store.Usage().ResultsWaiting < 6 && DateTime.UtcNow < deadline) Thread.Sleep(20);
        Assert.Equal(6u, _store.Usage().ResultsWaiting);
        Assert.Equal(1, _engine.MaxInFlight);
    }

    private sealed class GateLink : IJobLink
    {
        private readonly List<BridgeMessage> _sent = new();
        public bool Send(BridgeMessage message) { lock (_sent) _sent.Add(message); return true; }
        public long QueuedBytes => 0;
        public bool IsClosed => false;

        public JobDoneMessage WaitDone(uint id, TimeSpan wait)
        {
            var deadline = DateTime.UtcNow + wait;
            while (DateTime.UtcNow < deadline)
            {
                lock (_sent)
                    if (_sent.OfType<JobDoneMessage>().FirstOrDefault(d => d.JobId == id) is { } done) return done;
                Thread.Sleep(5);
            }
            throw new TimeoutException($"job {id} didn't finish");
        }
    }
}
