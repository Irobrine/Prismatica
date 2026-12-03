using PrismaticaBridge.Core.Enhance;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Tests;

/// <summary>The PC's side of the phone's enhancement jobs (docs/pc-bridge.md, "Lyrics enhancement on the PC").</summary>
public sealed class EnhanceJobsTests : IDisposable
{
    private readonly string _work = Path.Combine(Path.GetTempPath(), "prism-enhance-tests-" + Guid.NewGuid().ToString("N"));
    private readonly FakeEngine _engine = new();
    private readonly LinkSwitchTests.ListLog _log = new();
    private readonly EnhanceJobs _jobs;
    private readonly Link _link = new();

    public EnhanceJobsTests()
    {
        _jobs = new EnhanceJobs(_engine, _work, _log);
    }

    public void Dispose()
    {
        _jobs.Dispose();
        try { Directory.Delete(_work, recursive: true); } catch (DirectoryNotFoundException) { }
    }

    private sealed class Link : IJobLink
    {
        private readonly List<BridgeMessage> _sent = new();
        public bool Send(BridgeMessage message) { lock (_sent) _sent.Add(message); return !IsClosed; }
        public long QueuedBytes => 0;
        public bool IsClosed { get; set; }
        public BridgeMessage[] Sent { get { lock (_sent) return _sent.ToArray(); } }

        public JobDoneMessage WaitDone(uint id)
        {
            var until = DateTime.UtcNow.AddSeconds(10);
            while (DateTime.UtcNow < until)
            {
                if (Sent.OfType<JobDoneMessage>().FirstOrDefault(d => d.JobId == id) is { } done) return done;
                Thread.Sleep(5);
            }
            throw new TimeoutException($"no JOB_DONE for {id}");
        }
    }

    private sealed class FakeEngine : IEnhanceEngine
    {
        public EngineStatus Status { get; set; } = new(EngineState.Ready, "sep/1", "ali/1", "Test GPU");
#pragma warning disable CS0067
        public event Action? StatusChanged;
#pragma warning restore CS0067
        public byte[]? Input;
        public AlignRequest? Aligned;
        public Func<AlignRequest, IReadOnlyList<AlignedPiece>>? Answer;
        public readonly ManualResetEventSlim Running = new(false);
        public ManualResetEventSlim? Hold;
        public int Starts;

        public Task EnsureStartedAsync(CancellationToken token) { Starts++; return Task.CompletedTask; }

        public async Task SeparateAsync(SeparateRequest r, IProgress<float> progress, CancellationToken token)
        {
            Input = File.ReadAllBytes(r.Input);
            Running.Set();
            if (Hold is { } hold) await Task.Run(() => hold.Wait(token), token);
            token.ThrowIfCancellationRequested();
            progress.Report(0.5f);
            progress.Report(1f);
            // The vocals are the input itself; the rest is silence of the same length.
            File.WriteAllBytes(r.Vocals, Input);
            File.WriteAllBytes(r.Instrumental, new byte[Input.Length]);
        }

        public Task<IReadOnlyList<AlignedPiece>> AlignAsync(AlignRequest r, IProgress<float> progress, CancellationToken token)
        {
            Input = File.ReadAllBytes(r.Input);
            Aligned = r;
            return Task.FromResult(Answer?.Invoke(r) ?? r.Pieces.Select(p => (AlignedPiece)new AlignedPiece(0.8f,
                p.Units.Select((_, i) => new UnitTime(p.FromMs + (uint)i * 100, p.FromMs + (uint)i * 100 + 80)).ToArray())).ToList());
        }
    }

    private static byte[] Pcm(int frames, int channels, int seed = 1) =>
        Enumerable.Range(0, frames * channels * 2).Select(i => (byte)((i * 7 + seed) & 0xFF)).ToArray();

    [Fact]
    public void Separate_ReceivesTheAudio_AndSendsBothStemsWhole()
    {
        // A stem larger than one message: 300,000 stereo frames (1.2 MB) goes in two JOB_STEMs.
        const int frames = 300_000;
        byte[] pcm = Pcm(frames, 2);
        _jobs.OnJob(_link, new JobMessage(1, JobKind.Separate, 44100, 2, frames, Array.Empty<AlignPiece>()), wired: true);
        _jobs.OnAudio(_link, new JobAudioMessage(1, 0, pcm.AsMemory(0, 400_000).ToArray()));
        _jobs.OnAudio(_link, new JobAudioMessage(1, 100_000, pcm.AsMemory(400_000).ToArray()));
        var done = _link.WaitDone(1);

        Assert.Equal(JobResult.Done, done.Result);
        Assert.Equal(pcm, _engine.Input);
        foreach (var stem in new[] { JobStemKind.Vocals, JobStemKind.Instrumental })
        {
            var parts = _link.Sent.OfType<JobStemMessage>().Where(s => s.Stem == stem).ToList();
            Assert.True(parts.Count >= 2);
            Assert.True(parts.All(p => p.Pcm.Length <= ProtocolConstants.MaxJobPcm && p.Pcm.Length % 4 == 0));
            // In order, without gaps, exactly the job's length.
            ulong next = 0;
            foreach (var p in parts) { Assert.Equal(next, p.FirstFrame); next += (ulong)(p.Pcm.Length / 4); }
            Assert.Equal((ulong)frames, next);
        }
        Assert.Equal(pcm, _link.Sent.OfType<JobStemMessage>().Where(s => s.Stem == JobStemKind.Vocals).SelectMany(s => s.Pcm.ToArray()).ToArray());
        // The vocals go before the rest, and JOB_DONE is the last word.
        var sent = _link.Sent.ToList();
        Assert.True(sent.FindLastIndex(m => m is JobStemMessage { Stem: JobStemKind.Vocals }) < sent.FindIndex(m => m is JobStemMessage { Stem: JobStemKind.Instrumental }));
        Assert.IsType<JobDoneMessage>(sent[^1]);
        Assert.Contains(sent, m => m is JobProgressMessage { Stage: JobStage.Working });
        // Nothing is left in the work folder.
        Assert.Empty(Directory.EnumerateFiles(_work));
        Assert.Equal(0, _jobs.Count);
    }

    [Fact]
    public void Align_SendsTheEnginesTimes()
    {
        var pieces = new[] { new AlignPiece(0, 60_000, new[] { "だ", "れ" }), new AlignPiece(60_000, 120_000, new[] { "How" }) };
        _jobs.OnJob(_link, new JobMessage(2, JobKind.Align, 16000, 1, 1600, pieces), wired: true);
        _jobs.OnAudio(_link, new JobAudioMessage(2, 0, Pcm(1600, 1)));
        Assert.Equal(JobResult.Done, _link.WaitDone(2).Result);

        Assert.Equal(pieces, _engine.Aligned!.Pieces);
        var aligned = Assert.Single(_link.Sent.OfType<JobAlignedMessage>());
        Assert.Equal(2, aligned.Pieces.Count);
        Assert.Equal(new UnitTime(60_000, 60_080), aligned.Pieces[1].Times[0]);
    }

    [Fact]
    public void Align_AnAnswerThatDoesntFit_Fails()
    {
        _engine.Answer = _ => new[] { new AlignedPiece(1, new[] { new UnitTime(0, 1) }) }; // one unit for two
        _jobs.OnJob(_link, new JobMessage(3, JobKind.Align, 16000, 1, 160, new[] { new AlignPiece(0, 1000, new[] { "a", "b" }) }), wired: true);
        _jobs.OnAudio(_link, new JobAudioMessage(3, 0, Pcm(160, 1)));
        var done = _link.WaitDone(3);
        Assert.Equal(JobResult.Failed, done.Result);
        Assert.Empty(_link.Sent.OfType<JobAlignedMessage>());
    }

    [Fact]
    public void Jobs_AreTakenOnlyOverUsb_AndOnlyWithAnEngine()
    {
        _jobs.OnJob(_link, new JobMessage(4, JobKind.Separate, 44100, 2, 100, Array.Empty<AlignPiece>()), wired: false);
        Assert.Equal(JobResult.Failed, _link.WaitDone(4).Result);

        _engine.Status = new EngineStatus(EngineState.NotSetUp);
        _jobs.OnJob(_link, new JobMessage(5, JobKind.Separate, 44100, 2, 100, Array.Empty<AlignPiece>()), wired: true);
        Assert.Equal(JobResult.NoEngine, _link.WaitDone(5).Result);
        Assert.Equal(0, _jobs.Count);
    }

    [Theory]
    [InlineData(3, 44100, 100u)]      // channels
    [InlineData(2, 4000, 100u)]       // rate
    [InlineData(2, 44100, 0u)]        // no audio
    [InlineData(1, 16000, 40_000_000u)] // over 30 minutes
    public void Jobs_OutOfBounds_AreRefused(byte channels, uint rate, ulong frames)
    {
        _jobs.OnJob(_link, new JobMessage(6, JobKind.Separate, rate, channels, frames, Array.Empty<AlignPiece>()), wired: true);
        Assert.Equal(JobResult.Failed, _link.WaitDone(6).Result);
        Assert.Equal(0, _jobs.Count);
    }

    [Fact]
    public void Audio_OutOfOrder_FailsTheJob()
    {
        _jobs.OnJob(_link, new JobMessage(7, JobKind.Separate, 44100, 2, 1000, Array.Empty<AlignPiece>()), wired: true);
        _jobs.OnAudio(_link, new JobAudioMessage(7, 10, Pcm(10, 2)));
        Assert.Equal(JobResult.Failed, _link.WaitDone(7).Result);
        Assert.Null(_engine.Input);
        Assert.Empty(Directory.EnumerateFiles(_work));
    }

    [Fact]
    public void Cancel_BeforeTheAudioIsIn_EndsIt_WithoutTheEngine()
    {
        _jobs.OnJob(_link, new JobMessage(8, JobKind.Separate, 44100, 2, 1000, Array.Empty<AlignPiece>()), wired: true);
        _jobs.OnAudio(_link, new JobAudioMessage(8, 0, Pcm(500, 2)));
        _jobs.OnCancel(_link, 8);
        Assert.Equal(JobResult.Cancelled, _link.WaitDone(8).Result);
        _jobs.OnAudio(_link, new JobAudioMessage(8, 500, Pcm(500, 2))); // the rest arrives after: dropped
        Thread.Sleep(50);
        Assert.Null(_engine.Input);
        Assert.Single(_link.Sent.OfType<JobDoneMessage>());
    }

    [Fact]
    public void Cancel_WhileRunning_StopsTheEngine()
    {
        _engine.Hold = new ManualResetEventSlim(false);
        _jobs.OnJob(_link, new JobMessage(9, JobKind.Separate, 44100, 2, 10, Array.Empty<AlignPiece>()), wired: true);
        _jobs.OnAudio(_link, new JobAudioMessage(9, 0, Pcm(10, 2)));
        Assert.True(_engine.Running.Wait(5000));
        _jobs.OnCancel(_link, 9);
        Assert.Equal(JobResult.Cancelled, _link.WaitDone(9).Result);
        Assert.Empty(_link.Sent.OfType<JobStemMessage>());
        Assert.Single(_link.Sent.OfType<JobDoneMessage>());
    }

    [Fact]
    public void Drop_ForgetsTheConnectionsJobs_AndTheirFiles()
    {
        _jobs.OnJob(_link, new JobMessage(10, JobKind.Separate, 44100, 2, 1000, Array.Empty<AlignPiece>()), wired: true);
        _jobs.OnAudio(_link, new JobAudioMessage(10, 0, Pcm(500, 2)));
        _link.IsClosed = true;
        _jobs.Drop(_link);
        Assert.Equal(0, _jobs.Count);
        Assert.Empty(_link.Sent.OfType<JobDoneMessage>()); // nobody to tell
        Assert.Empty(Directory.EnumerateFiles(_work));
    }

    [Theory]
    [InlineData(GpuBackend.Cuda, "NVIDIA GeForce RTX 4070", "Intel(R) UHD Graphics 770")]
    [InlineData(GpuBackend.Cuda, "AMD Radeon(TM) Graphics", "NVIDIA GeForce RTX 3060 Laptop GPU")] // the NVIDIA card over the APU's
    [InlineData(GpuBackend.Rocm, "AMD Radeon RX 9070 XT", "Microsoft Basic Display Adapter")]
    [InlineData(null, "Intel(R) Arc(TM) A770 Graphics", "")]
    public void Setup_PicksCudaForNvidia_AndRocmForAmd(GpuBackend? want, string a, string b)
    {
        Assert.Equal(want, GpuBackends.Pick(new[] { a, b }));
    }

    [Fact]
    public void Setup_FetchesTheBackendsOwnPyTorch()
    {
        Assert.All(EnhanceSetup.WheelsFor(GpuBackend.Cuda), u => Assert.Contains("/whl/cu128/", u));
        Assert.Contains(EnhanceSetup.WheelsFor(GpuBackend.Cuda), u => u.Contains("torch-2.9.1%2Bcu128-cp312"));
        Assert.All(EnhanceSetup.WheelsFor(GpuBackend.Rocm), u => Assert.StartsWith("https://repo.radeon.com/rocm/windows/rocm-rel-7.2.1/", u));
        // Saved under their real names (uv reads a wheel's version from it).
        var setup = new EnhanceSetup(new EnhancePaths(_work), GpuBackend.Cuda, new HttpClient(), _log);
        Assert.Contains(setup.WheelFiles(), f => Path.GetFileName(f.Path) == "torch-2.9.1+cu128-cp312-cp312-win_amd64.whl");
    }

    [Fact]
    public void HelperRequests_AreOneLineOfJson_WithTheLyricsAsTheyAre()
    {
        var request = HelperEngine.AlignRequestJson(new AlignRequest(@"C:\work\job1.in.pcm", 16000, 1,
            new[] { new AlignPiece(0, 205_000, new[] { "だれ", "How", "\"q\"" }) }));
        request["id"] = 7;
        string line = HelperEngine.ToLine(request);
        Assert.DoesNotContain('\n', line);
        Assert.Contains("\"units\":[\"だれ\",\"How\",\"\\\"q\\\"\"]", line);
        var back = System.Text.Json.Nodes.JsonNode.Parse(line)!;
        Assert.Equal(@"C:\work\job1.in.pcm", back["input"]!.GetValue<string>());
        Assert.Equal(205_000u, back["pieces"]![0]!["to"]!.GetValue<uint>());
    }

    [Fact]
    public void Jobs_RunOneAtATime_InTheOrderTheirAudioCameIn()
    {
        _engine.Hold = new ManualResetEventSlim(false);
        _jobs.OnJob(_link, new JobMessage(11, JobKind.Separate, 44100, 1, 4, Array.Empty<AlignPiece>()), wired: true);
        _jobs.OnJob(_link, new JobMessage(12, JobKind.Separate, 44100, 1, 4, Array.Empty<AlignPiece>()), wired: true);
        _jobs.OnAudio(_link, new JobAudioMessage(11, 0, Pcm(4, 1, seed: 11)));
        Assert.True(_engine.Running.Wait(5000));
        _jobs.OnAudio(_link, new JobAudioMessage(12, 0, Pcm(4, 1, seed: 12)));
        // The second waits for the engine meanwhile.
        Assert.Contains(_link.Sent, m => m is JobProgressMessage { JobId: 12, Stage: JobStage.WaitingForEngine });
        Assert.DoesNotContain(_link.Sent, m => m is JobDoneMessage);
        _engine.Hold.Set();
        Assert.Equal(JobResult.Done, _link.WaitDone(11).Result);
        Assert.Equal(JobResult.Done, _link.WaitDone(12).Result);
        Assert.Equal(Pcm(4, 1, seed: 12), _engine.Input);
    }
}
