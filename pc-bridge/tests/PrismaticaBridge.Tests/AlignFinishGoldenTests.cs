using System.Globalization;
using System.Text.Json;
using PrismaticaBridge.Core.Enhance;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using Xunit.Abstractions;

namespace PrismaticaBridge.Tests;

/// <summary>
/// The C# port of the phone's finishing tail (Core/Enhance/AlignRepair.cs, AlignFinish.cs) against the phone's own
/// <c>PcAlignFinish.finish</c>: every case in pc-bridge/tests/fixtures/align/*.json (written by
/// app/src/test/java/com/prism/music/AlignFinishFixtures.kt) is finished from the same inputs, sent through the wire
/// types (the plan's clean text as "" when it's what's sung, certainty as bytes) as LIB_LYRICS and LIB_RESULT carry
/// them. Times and texts must be equal; floats within 1e-6 relative. Then the store keeps the PC's final timing and
/// <see cref="AlignFinish.FinalFor"/> gives way to the phone's words.
/// </summary>
public sealed class AlignFinishGoldenTests
{
    private readonly ITestOutputHelper _out;

    public AlignFinishGoldenTests(ITestOutputHelper output) => _out = output;

    private static string FixtureDir
    {
        get
        {
            var copied = Path.Combine(AppContext.BaseDirectory, "fixtures", "align");
            if (Directory.Exists(copied) && Directory.EnumerateFiles(copied, "*.json").Any()) return copied;
            for (var d = new DirectoryInfo(AppContext.BaseDirectory); d != null; d = d.Parent)
            {
                var p = Path.Combine(d.FullName, "pc-bridge", "tests", "fixtures", "align");
                if (Directory.Exists(p)) return p;
                p = Path.Combine(d.FullName, "tests", "fixtures", "align");
                if (Directory.Exists(p)) return p;
            }
            throw new DirectoryNotFoundException("pc-bridge/tests/fixtures/align not found");
        }
    }

    public static IEnumerable<object[]> Cases() =>
        Directory.EnumerateFiles(FixtureDir, "*.json").Select(Path.GetFileNameWithoutExtension).Order(StringComparer.Ordinal)
            .Select(n => new object[] { n! });

    private static JsonElement Load(string name) =>
        JsonDocument.Parse(File.ReadAllText(Path.Combine(FixtureDir, name + ".json"))).RootElement.Clone();

    private static float F(JsonElement e) => float.Parse(e.GetRawText(), NumberStyles.Float, CultureInfo.InvariantCulture);
    private static float Bits(JsonElement e) => BitConverter.Int32BitsToSingle(e.GetInt32());

    // ---- The inputs, through the wire types

    private static IReadOnlyList<LibPlanPiece> WirePlan(JsonElement plan) => plan.EnumerateArray().Select(p => new LibPlanPiece(
        p.GetProperty("fromMs").GetUInt32(), p.GetProperty("toMs").GetUInt32(),
        p.GetProperty("units").EnumerateArray().Select(u =>
        {
            string spoken = u.GetProperty("spoken").GetString()!, clean = u.GetProperty("clean").GetString()!;
            return new LibPlanUnit(spoken, clean == spoken ? "" : clean, (ushort)u.GetProperty("line").GetInt32(),
                (ushort)u.GetProperty("start").GetInt32(), (ushort)u.GetProperty("end").GetInt32(), (ushort)u.GetProperty("group").GetInt32());
        }).ToArray())).ToArray();

    private static IReadOnlyList<AlignedPiece>? WireAnswer(JsonElement answer) => answer.ValueKind == JsonValueKind.Null ? null :
        answer.EnumerateArray().Select(a =>
        {
            var starts = a.GetProperty("starts").EnumerateArray().Select(x => x.GetUInt32()).ToArray();
            var ends = a.GetProperty("ends").EnumerateArray().Select(x => x.GetUInt32()).ToArray();
            var c = a.GetProperty("certainty");
            IReadOnlyList<byte>? certainty = c.ValueKind == JsonValueKind.Null ? null : c.EnumerateArray().Select(x => (byte)x.GetInt32()).ToArray();
            return new AlignedPiece(Bits(a.GetProperty("confidenceBits")), starts.Select((s, i) => new UnitTime(s, ends[i])).ToArray(), certainty);
        }).ToArray();

    private static IReadOnlyList<AlignLyricLine> Lines(JsonElement lines) => lines.EnumerateArray().Select(l => new AlignLyricLine(
        l.GetProperty("timeMs").GetInt64(), l.GetProperty("text").GetString()!, l.GetProperty("endMs").GetInt64(), l.GetProperty("isGap").GetBoolean())).ToArray();

    private sealed record Inputs(IReadOnlyList<LibPlanPiece> Plan, IReadOnlyList<AlignedPiece> Readings, IReadOnlyList<AlignedPiece>? AsWritten,
        IReadOnlyList<AlignLyricLine> Lines, float[] Rms, float MinConfidence);

    private static Inputs Read(JsonElement c)
    {
        var input = c.GetProperty("input");
        return new Inputs(WirePlan(input.GetProperty("plan")), WireAnswer(input.GetProperty("readings"))!, WireAnswer(input.GetProperty("asWritten")),
            Lines(input.GetProperty("lines")), input.GetProperty("rmsBits").EnumerateArray().Select(Bits).ToArray(), F(c.GetProperty("minConfidence")));
    }

    private static AlignFinishResult Run(Inputs i) => AlignFinish.Finish(AlignPlan.FromWire(i.Plan), i.Readings.Select(AlignAnswer.From).ToArray(),
        i.AsWritten?.Select(AlignAnswer.From).ToArray(), i.Lines, i.Rms, i.MinConfidence);

    // ---- Comparing

    private sealed class Floats
    {
        public int Compared, Exact;
        public double WorstRelative;

        public void Check(string what, float expected, float actual)
        {
            Compared++;
            if (BitConverter.SingleToInt32Bits(expected) == BitConverter.SingleToInt32Bits(actual)) { Exact++; return; }
            double rel = Math.Abs((double)expected - actual) / Math.Max(Math.Abs((double)expected), 1e-30);
            WorstRelative = Math.Max(WorstRelative, rel);
            Assert.True(rel <= 1e-6, $"{what}: expected {expected:R}, got {actual:R} (relative {rel:E2})");
        }
    }

    [Theory]
    [MemberData(nameof(Cases))]
    public void FinishEqualsThePhones(string name)
    {
        var c = Load(name);
        var done = Run(Read(c));
        var expected = c.GetProperty("output");
        var floats = new Floats();

        var units = expected.GetProperty("units").EnumerateArray().ToArray();
        Assert.Equal(units.Length, done.Units.Count);
        for (int i = 0; i < units.Length; i++)
        {
            var u = units[i];
            var want = new AlignedUnit(u.GetProperty("clean").GetString()!, u.GetProperty("start").GetInt32(), u.GetProperty("end").GetInt32(),
                u.GetProperty("group").GetInt32(), u.GetProperty("startMs").GetInt64(), u.GetProperty("endMs").GetInt64(), u.GetProperty("line").GetInt32());
            Assert.True(want == done.Units[i], $"{name}: unit {i}: expected {want}, got {done.Units[i]}");
        }

        var certainty = expected.GetProperty("certainty").EnumerateArray().Select(F).ToArray();
        Assert.Equal(certainty.Length, done.Certainty.Length);
        for (int i = 0; i < certainty.Length; i++) floats.Check($"{name}: certainty {i}", certainty[i], done.Certainty[i]);
        floats.Check($"{name}: average confidence", F(expected.GetProperty("averageConfidence")), done.AverageConfidence);

        var q = expected.GetProperty("quality");
        floats.Check($"{name}: quality.confidence", F(q.GetProperty("confidence")), done.Quality.Confidence);
        floats.Check($"{name}: quality.phonetic", F(q.GetProperty("phonetic")), done.Quality.Phonetic);
        floats.Check($"{name}: quality.monotonic", F(q.GetProperty("monotonic")), done.Quality.Monotonic);
        floats.Check($"{name}: quality.vocalActivity", F(q.GetProperty("vocalActivity")), done.Quality.VocalActivity);
        floats.Check($"{name}: quality.score", F(q.GetProperty("score")), done.Quality.Score);
        Assert.Equal(q.GetProperty("reliable").GetBoolean(), done.Quality.Reliable);
        Assert.Equal(q.GetProperty("reasons").EnumerateArray().Select(r => r.GetString()!).ToArray(), done.Quality.ReasonList.ToArray());

        var lines = expected.GetProperty("lines").EnumerateArray().ToArray();
        Assert.Equal(lines.Length, done.Lines.Count);
        int words = 0;
        for (int i = 0; i < lines.Length; i++)
        {
            var l = lines[i];
            var want = new AlignedLine(l.GetProperty("index").GetInt32(), l.GetProperty("text").GetString()!, l.GetProperty("timeMs").GetInt64(),
                l.GetProperty("endMs").GetInt64(), l.GetProperty("isGap").GetBoolean(),
                l.GetProperty("words").EnumerateArray().Select(w => new AlignedWord(w.GetProperty("startMs").GetInt64(), w.GetProperty("endMs").GetInt64(),
                    w.GetProperty("text").GetString()!, w.GetProperty("parts").EnumerateArray().Select(p => new AlignedPart(p.GetProperty("startMs").GetInt64(),
                        p.GetProperty("endMs").GetInt64(), p.GetProperty("length").GetInt32())).ToArray())).ToArray());
            Assert.True(want == done.Lines[i], $"{name}: line {i}: expected {Describe(want)}, got {Describe(done.Lines[i])}");
            words += want.WordList.Count;
        }
        _out.WriteLine($"{name}: {done.Units.Count} units, {words} words in {lines.Length} lines equal; {floats.Exact}/{floats.Compared} floats " +
                       $"bit-exact, worst relative difference {floats.WorstRelative:E2}; reliable {done.Quality.Reliable}");
    }

    private static string Describe(AlignedLine l) =>
        $"[{l.Index} {l.TimeMs}..{l.EndMs}{(l.IsGap ? " gap" : "")} \"{l.Text}\" " +
        string.Join(" ", l.WordList.Select(w => $"{w.StartMs}-{w.EndMs}:\"{w.Text}\"({string.Join(",", w.PartList.Select(p => $"{p.StartMs}-{p.EndMs}x{p.Length}"))})")) + "]";

    [Fact]
    public void TheCasesAreThere()
    {
        var names = Cases().Select(c => (string)c[0]).ToArray();
        Assert.True(names.Length >= 8, $"only {names.Length} fixtures in {FixtureDir}");
    }

    [Fact]
    public void AnAnswerThatDoesNotFitThePlanIsRefused()
    {
        var i = Read(Load("latin"));
        var shortAnswer = i.Readings.Select(p => new AlignedPiece(p.Confidence, p.Times.Take(1).ToArray())).ToArray();
        Assert.Throws<ArgumentException>(() => AlignFinish.Finish(AlignPlan.FromWire(i.Plan), shortAnswer.Select(AlignAnswer.From).ToArray(), null, i.Lines, i.Rms));
        Assert.Throws<ArgumentException>(() => AlignFinish.Finish(AlignPlan.FromWire(i.Plan), Array.Empty<AlignAnswer>(), null, i.Lines, i.Rms));
    }

    [Fact]
    public void CertaintyIsReadAsThePhoneReadsIt()
    {
        var a = AlignAnswer.From(new AlignedPiece(0.5f, new[] { new UnitTime(1, 2), new UnitTime(3, 4) }, new byte[] { 0, 255 }));
        Assert.Equal(new[] { 0f, 1f }, a.Certainty);
        // A count that doesn't match the units: the phone drops it.
        Assert.Null(AlignAnswer.From(new AlignedPiece(0.5f, new[] { new UnitTime(1, 2), new UnitTime(3, 4) }, new byte[] { 9 })).Certainty);
        Assert.Null(AlignAnswer.From(new AlignedPiece(0.5f, new[] { new UnitTime(1, 2) })).Certainty);
    }

    // ---- The stored lyrics and the final timing

    private static LyricsMessage Display(string songId, IReadOnlyList<AlignLyricLine> lines, LyricsKind kind) => new(songId, kind, "test", 0,
        lines.Select(l => new LyricLine((uint)Math.Max(0, l.TimeMs), (uint)Math.Max(0, l.EndMs), l.Text, l.IsGap ? LyricLineFlags.Gap : LyricLineFlags.None,
            kind == LyricsKind.SyncedByWord && !l.IsGap ? new[] { new LyricWord((uint)Math.Max(0, l.TimeMs), (uint)Math.Max(0, l.EndMs), l.Text) } : Array.Empty<LyricWord>(),
            Array.Empty<LyricWord>())).ToArray());

    [Theory]
    [InlineData("ja_readings_and_written", LyricsKind.SyncedByLine)]
    [InlineData("credits_plain", LyricsKind.Plain)]
    public void TheLinesOfAStoredBodyAreThePhones(string name, LyricsKind kind)
    {
        var i = Read(Load(name));
        var encoded = MessageCodec.Encode(Display("s", i.Lines, kind));
        // With its header (as the phone sends it in LIB_LYRICS) and without.
        foreach (var body in new[] { (ReadOnlyMemory<byte>)encoded, encoded.AsMemory(ProtocolConstants.HeaderSize) })
            Assert.Equal(i.Lines, AlignFinish.LinesOf(body));
    }

    [Fact]
    public void TheStoreKeepsThePcsFinalAndThePhonesWordsWin()
    {
        string root = Path.Combine(Path.GetTempPath(), "prism-alignfinish-" + Guid.NewGuid().ToString("N"));
        try
        {
            using var store = new LibraryStore(root, _ => 100UL * 1024 * 1024 * 1024);
            var c = Load("ja_readings_and_written");
            var i = Read(c);
            const string song = "song/1";
            var lyrics = new LibLyricsMessage(song, MessageCodec.Encode(Display(song, i.Lines, LyricsKind.SyncedByLine)), ReadOnlyMemory<byte>.Empty,
                "lh", "ak", "ja", LibAlignWants.Align, 0x1234u, i.Plan);
            store.UpsertLyrics(lyrics);
            Assert.Null(AlignFinish.FinalFor(store, song));

            var result = new LibResultMessage(song, "lh", "ak", "ja", false, "fp", "aligner-1", "", 0x1234u, 1_000UL, i.Readings, i.AsWritten, i.Rms);
            store.AddResult(result);
            Assert.Null(store.ResultFinal(song));
            var final = AlignFinish.FinishAndStore(store, result);
            Assert.NotNull(final);
            Assert.NotNull(store.ResultFinal(song));

            // What the window gets is exactly the finish, read back from the store.
            var expected = Run(i);
            var shown = AlignFinish.FinalFor(store, song);
            Assert.NotNull(shown);
            Assert.Equal(expected.Lines, shown!.Lines);
            Assert.Equal(expected.Quality, shown.Quality);
            Assert.Equal(expected.AverageConfidence, shown.AverageConfidence);
            Assert.Equal(0x1234u, shown.PlanHash);

            // Delivered to the phone, it's still the PC's to show until the phone's words come back.
            store.ResultDelivered(song, LibResultAckResult.Stored);
            Assert.NotNull(AlignFinish.FinalFor(store, song));

            // The phone sends LIB_LYRICS again with its final words: they win.
            store.UpsertLyrics(lyrics with { LyricsBody = MessageCodec.Encode(Display(song, i.Lines, LyricsKind.SyncedByWord)), Wants = LibAlignWants.No });
            Assert.Null(AlignFinish.FinalFor(store, song));

            // Other lyrics now: the PC's timing doesn't fit them.
            store.UpsertLyrics(lyrics with { LyricsHash = "other" });
            Assert.Null(AlignFinish.FinalFor(store, song));
            store.UpsertLyrics(lyrics);
            Assert.NotNull(AlignFinish.FinalFor(store, song));

            // A result whose plan isn't the stored one isn't finished here; one for keys no longer stored isn't kept.
            Assert.Null(AlignFinish.FinishAndStore(store, result with { PlanHash = 0x9999u }));
            Assert.False(store.SetResultFinal(song, "lh", "ak", 0x9999u, new byte[] { 1 }));
        }
        finally
        {
            Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
            try { Directory.Delete(root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
        }
    }
}
