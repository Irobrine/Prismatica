using System.Buffers.Binary;
using System.Text.Json;
using System.Text.Json.Serialization;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core.Enhance;

/// <summary>One unit the PC was asked to time: what's said, what's shown (the same when no reading), its line, range and group.</summary>
public sealed record AlignPlanUnit(string Spoken, string Clean, int Line, int Start, int End, int Group);

/// <summary>One piece of the song (song ms) and its units, in order.</summary>
public sealed record AlignPlanPiece(long FromMs, long ToMs, IReadOnlyList<AlignPlanUnit> Units);

/// <summary>The plan the phone sent with LIB_LYRICS (its <c>PcAlignPlan</c>).</summary>
public sealed record AlignPlan(IReadOnlyList<AlignPlanPiece> Pieces)
{
    public int UnitCount => Pieces.Sum(p => p.Units.Count);

    /// <summary>The plan from LIB_LYRICS' pieces: a unit's clean text comes as "" when it's what's sung.</summary>
    public static AlignPlan FromWire(IReadOnlyList<LibPlanPiece> pieces) => new(pieces.Select(p => new AlignPlanPiece(p.FromMs, p.ToMs,
        p.Units.Select(u => new AlignPlanUnit(u.Spoken, u.Clean.Length == 0 ? u.Spoken : u.Clean, u.Line, u.Start, u.End, u.Group)).ToArray())).ToArray());
}

/// <summary>
/// One piece of an answer as the phone reads it (<c>BridgeProtocol.AlignedPiece</c>): the model's confidence, a start and
/// end per unit, and how sure it was of each (0–1), or null when not sent.
/// </summary>
public sealed record AlignAnswer(float Confidence, long[] Starts, long[] Ends, float[]? Certainty = null)
{
    /// <summary>
    /// A JOB_ALIGNED / LIB_RESULT piece as the phone decodes it: certainty bytes as <c>b / 255f</c>, kept only when there's
    /// one per unit.
    /// </summary>
    public static AlignAnswer From(AlignedPiece piece)
    {
        int n = piece.Times.Count;
        var starts = new long[n];
        var ends = new long[n];
        for (int i = 0; i < n; i++) { starts[i] = piece.Times[i].StartMs; ends[i] = piece.Times[i].EndMs; }
        float[]? certainty = null;
        if (piece.Certainty is { } c && c.Count == n)
        {
            certainty = new float[n];
            for (int i = 0; i < n; i++) certainty[i] = c[i] / 255f;
        }
        return new AlignAnswer(piece.Confidence, starts, ends, certainty);
    }
}

/// <summary>A word's run of characters with its own times.</summary>
public sealed record AlignedPart(long StartMs, long EndMs, int Length);

/// <summary>One word as it sits in the line (punctuation and spaces included), with its parts when timed by character.</summary>
public sealed record AlignedWord(long StartMs, long EndMs, string Text, IReadOnlyList<AlignedPart>? Parts = null)
{
    [JsonIgnore] public IReadOnlyList<AlignedPart> PartList => Parts ?? Array.Empty<AlignedPart>();

    public bool Equals(AlignedWord? other) =>
        other is not null && StartMs == other.StartMs && EndMs == other.EndMs && Text == other.Text && PartList.SequenceEqual(other.PartList);

    public override int GetHashCode() => HashCode.Combine(StartMs, EndMs, Text, PartList.Count);
}

/// <summary>A line's generated timing (the phone's <c>AlignedLine</c>): the original line's index, text and stamps, and the words.</summary>
public sealed record AlignedLine(int Index, string Text, long TimeMs, long EndMs, bool IsGap = false, IReadOnlyList<AlignedWord>? Words = null)
{
    [JsonIgnore] public IReadOnlyList<AlignedWord> WordList => Words ?? Array.Empty<AlignedWord>();

    public bool Equals(AlignedLine? other) =>
        other is not null && Index == other.Index && Text == other.Text && TimeMs == other.TimeMs && EndMs == other.EndMs &&
        IsGap == other.IsGap && WordList.SequenceEqual(other.WordList);

    public override int GetHashCode() => HashCode.Combine(Index, Text, TimeMs, EndMs, IsGap, WordList.Count);
}

/// <summary>What <see cref="AlignFinish.Finish"/> made: the repaired units, their certainty, the averaged confidence, the quality and the lines.</summary>
public sealed record AlignFinishResult(
    IReadOnlyList<AlignedUnit> Units,
    float[] Certainty,
    float AverageConfidence,
    AlignmentQuality Quality,
    IReadOnlyList<AlignedLine> Lines);

/// <summary>
/// The PC's own word timing for a song (kept in <c>align_results.final_blob</c>): the keys it was made for, and the
/// overlay lines with their words (one per line of the lyrics it was made from).
/// </summary>
public sealed record AlignedLyrics(
    string SongId,
    string LyricsHash,
    string AudioKey,
    uint PlanHash,
    ulong CreatedUnixMs,
    float AverageConfidence,
    AlignmentQuality Quality,
    IReadOnlyList<AlignedLine> Lines);

/// <summary>
/// Everything after the PC's answer, as the phone's <c>PcAlignFinish.finish</c> does it (docs/pc-library-sync.md,
/// "Lyrics timed on the PC", package 6b): the units given the answers' times, the readings or the kanji as written kept
/// line by line, the lines brought back together and onto their own times, untangled and filled along the voice, the
/// quality check, and the overlay. The PC runs it for its own display; the phone runs its own on the same LIB_RESULT
/// and its words win once they come back with LIB_LYRICS (<see cref="FinalFor"/>).
/// </summary>
public static class AlignFinish
{
    /// <summary>The bar for the PC model's own confidence (it runs lower than the phone's).</summary>
    public const float MinConfidence = 0.2f;

    /// <summary>
    /// Finishes the answers for <paramref name="plan"/>: <paramref name="readings"/> for its spoken pieces,
    /// <paramref name="asWritten"/> (null when not asked or failed) for the written ones, one piece per plan piece and a
    /// time per unit. <paramref name="lyricLines"/> are the lyrics as shown (credit lines are left out here);
    /// <paramref name="rms"/> the 20 ms envelope of the audio aligned. Throws <see cref="ArgumentException"/> when an
    /// answer doesn't fit the plan.
    /// </summary>
    public static AlignFinishResult Finish(
        AlignPlan plan,
        IReadOnlyList<AlignAnswer> readings,
        IReadOnlyList<AlignAnswer>? asWritten,
        IReadOnlyList<AlignLyricLine> lyricLines,
        float[] rms,
        float minConfidence = MinConfidence)
    {
        var source = CreditLines.Strip(lyricLines);
        var (byReading, readingCertainty) = Timed(plan, readings);
        IReadOnlyList<AlignedUnit> units;
        float[] certainty;
        if (asWritten != null)
        {
            var (written, writtenCertainty) = Timed(plan, asWritten);
            (units, certainty) = AlignRepair.PickByLine(byReading, readingCertainty, written, writtenCertainty);
        }
        else (units, certainty) = (byReading, readingCertainty);
        float averageConfidence;
        if (units.Count == 0) averageConfidence = 0f;
        else if (readings.Any(r => r.Certainty != null))
        {
            double sum = 0.0;
            foreach (float c in certainty) sum += c;
            averageConfidence = (float)(sum / certainty.Length);
        }
        else
        {
            // A PC that doesn't say per unit: its pieces' own figures.
            double sum = 0.0;
            for (int k = 0; k < plan.Pieces.Count; k++) sum += (double)readings[k].Confidence * plan.Pieces[k].Units.Count;
            averageConfidence = (float)(sum / units.Count);
        }
        bool[] voiced = AlignRepair.VoicedFromRms(rms);
        bool[] loud = AlignRepair.VoicedFromRms(rms, AlignRepair.OnsetDb);
        var anchored = AlignRepair.Anchor(AlignRepair.Regroup(units, voiced), source);
        var repaired = AlignRepair.Fill(AlignRepair.Untangle(anchored, certainty, voiced), voiced, loud);
        var quality = AlignmentQualityCheck.EvaluateRms(repaired, rms, averageConfidence, minConfidence);
        return new AlignFinishResult(repaired, certainty, averageConfidence, quality, OverlayLines(lyricLines, repaired, quality));
    }

    /// <summary>The units with one answer's times, and its certainty per unit (a PC that doesn't say: every unit is sure).</summary>
    public static (IReadOnlyList<AlignedUnit> Units, float[] Certainty) Timed(AlignPlan plan, IReadOnlyList<AlignAnswer> answer)
    {
        if (answer.Count < plan.Pieces.Count) throw new ArgumentException($"the answer has {answer.Count} pieces for {plan.Pieces.Count}");
        int count = plan.UnitCount;
        var units = new List<AlignedUnit>(count);
        var certainty = new float[count];
        int n = 0;
        for (int k = 0; k < plan.Pieces.Count; k++)
        {
            var p = plan.Pieces[k];
            var piece = answer[k];
            if (piece.Starts.Length < p.Units.Count || piece.Ends.Length < p.Units.Count)
                throw new ArgumentException($"piece {k} has {piece.Starts.Length}/{piece.Ends.Length} times for {p.Units.Count} units");
            for (int i = 0; i < p.Units.Count; i++)
            {
                var u = p.Units[i];
                units.Add(new AlignedUnit(u.Clean, u.Start, u.End, u.Group, piece.Starts[i], Math.Max(piece.Starts[i], piece.Ends[i]), u.Line));
                certainty[n++] = piece.Certainty is { } c && i < c.Length ? c[i] : 1f;
            }
        }
        return (units, certainty);
    }

    /// <summary>The generated lines, keeping every original line's text and (when it has them) its own stamps.</summary>
    public static IReadOnlyList<AlignedLine> OverlayLines(IReadOnlyList<AlignLyricLine> source, IReadOnlyList<AlignedUnit> aligned, AlignmentQuality quality)
    {
        var byLine = new Dictionary<int, List<AlignedUnit>>();
        foreach (var u in aligned)
        {
            if (!byLine.TryGetValue(u.Line, out var list)) byLine[u.Line] = list = new List<AlignedUnit>();
            list.Add(u);
        }
        var output = new List<AlignedLine>(source.Count);
        long previousEnd = 0L;
        for (int i = 0; i < source.Count; i++)
        {
            var line = source[i];
            IReadOnlyList<AlignedUnit> units = byLine.TryGetValue(i, out var l) ? l : Array.Empty<AlignedUnit>();
            if (line.IsGap || units.Count == 0)
            {
                if (line.IsGap)
                {
                    long gapStart = line.TimeMs >= 0 ? line.TimeMs : previousEnd;
                    long gapEnd = line.EndMs > gapStart ? line.EndMs : gapStart;
                    output.Add(new AlignedLine(i, line.Text, gapStart, gapEnd, IsGap: true));
                    previousEnd = Math.Max(previousEnd, gapEnd);
                }
                else output.Add(new AlignedLine(i, line.Text, line.TimeMs, line.EndMs));
                continue;
            }
            var words = AlignText.BuildWords(units, line.Text);
            if (words.Count == 0) { output.Add(new AlignedLine(i, line.Text, line.TimeMs, line.EndMs)); continue; }
            long start = line.TimeMs >= 0 ? line.TimeMs : words[0].StartMs;
            long end = line.EndMs > line.TimeMs ? line.EndMs : words[^1].EndMs;
            output.Add(new AlignedLine(i, line.Text, start, Math.Max(start + 1, end), Words: words));
            previousEnd = Math.Max(previousEnd, end);
        }
        // A plain-text set has no stamps at all; the generated gaps keep the display's order sensible.
        if (source.All(s => s.TimeMs < 0))
        {
            for (int j = 0; j < output.Count; j++)
            {
                var g = output[j];
                if (!g.IsGap || g.EndMs > g.TimeMs) continue;
                long? next = null;
                for (int t = j + 1; t < output.Count; t++)
                    if (!output[t].IsGap && output[t].TimeMs >= 0) { next = output[t].TimeMs; break; }
                long start = 0L;
                for (int t = j - 1; t >= 0; t--)
                    if (!output[t].IsGap && output[t].EndMs >= 0) { start = output[t].EndMs; break; }
                output[j] = g with { TimeMs = start, EndMs = Math.Max(next ?? start + 1_000, start + 1) };
            }
        }
        return output;
    }

    // ---- The stored lyrics

    /// <summary>
    /// The lines of a stored LYRICS body (LIB_LYRICS' display body, with or without its 5-byte header) as the finish reads
    /// them; null when it can't be read. The phone sends times clamped at 0, so they're read back as the phone had them:
    /// plain lyrics have no stamps (-1), and an end of 0 is none (-1). The listener's offset isn't applied (the PC times
    /// against the song itself, as the phone's enhancement source is).
    /// </summary>
    public static IReadOnlyList<AlignLyricLine>? LinesOf(ReadOnlyMemory<byte> body) => DisplayOf(body) is { } m ? LinesOf(m) : null;

    /// <summary><see cref="LinesOf(ReadOnlyMemory{byte})"/> from a decoded LYRICS.</summary>
    public static IReadOnlyList<AlignLyricLine> LinesOf(LyricsMessage lyrics)
    {
        if (lyrics.Kind == LyricsKind.None) return Array.Empty<AlignLyricLine>();
        bool plain = lyrics.Kind == LyricsKind.Plain;
        return lyrics.Lines.Select(l => new AlignLyricLine(
            plain ? -1 : l.StartMs,
            l.Text,
            plain || l.EndMs == 0 ? -1 : l.EndMs,
            (l.Flags & LyricLineFlags.Gap) != 0)).ToArray();
    }

    /// <summary>A stored LYRICS body decoded (with or without its header), or null.</summary>
    public static LyricsMessage? DisplayOf(ReadOnlyMemory<byte> body)
    {
        if (body.IsEmpty) return null;
        ReadOnlyMemory<byte> payload = body;
        var span = body.Span;
        if (span.Length >= ProtocolConstants.HeaderSize && span[0] == (byte)MessageType.Lyrics &&
            BinaryPrimitives.ReadUInt32LittleEndian(span.Slice(1)) == (uint)(span.Length - ProtocolConstants.HeaderSize))
            payload = body.Slice(ProtocolConstants.HeaderSize);
        try
        {
            return MessageCodec.Decode((byte)MessageType.Lyrics, payload) as LyricsMessage;
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            return null;
        }
    }

    // ---- The PC's own final timing

    private static readonly JsonSerializerOptions Json = new() { DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull };

    public static byte[] Serialize(AlignedLyrics lyrics) => JsonSerializer.SerializeToUtf8Bytes(lyrics, Json);

    /// <summary>A stored final timing, or null when it can't be read.</summary>
    public static AlignedLyrics? Deserialize(byte[] blob)
    {
        try
        {
            return JsonSerializer.Deserialize<AlignedLyrics>(blob, Json);
        }
        catch (JsonException)
        {
            return null;
        }
    }

    /// <summary>
    /// Finishes <paramref name="result"/> (just stored with <c>AddResult</c>) against the plan and lyrics it was made for,
    /// and keeps it as the result's final timing (<see cref="ILibraryStoreExtras.SetResultFinal"/>). Never throws: a
    /// result that doesn't fit its lyrics or plan only isn't finished here (the phone decides with its own copy).
    /// </summary>
    public static AlignedLyrics? FinishAndStore(ILibraryStore store, LibResultMessage result, IBridgeLog? log = null)
    {
        try
        {
            if (store is not ILibraryStoreExtras extras) return null;
            StoredLyrics? lyrics = store.Lyrics(result.SongId);
            if (lyrics is null || lyrics.LyricsHash != result.LyricsHash || lyrics.AudioKey != result.AudioKey || lyrics.PlanHash != result.PlanHash)
            {
                log?.Info($"align finish: {result.SongId}'s lyrics aren't the ones timed; not finished here");
                return null;
            }
            var lines = LinesOf(lyrics.DisplayBody);
            if (lines is null || lines.Count == 0)
            {
                log?.Info($"align finish: {result.SongId} has no lyrics to show the words in");
                return null;
            }
            var done = Finish(AlignPlan.FromWire(lyrics.Plan), result.ByReadings.Select(AlignAnswer.From).ToArray(),
                result.AsWritten?.Select(AlignAnswer.From).ToArray(), lines, result.Rms.ToArray());
            var final = new AlignedLyrics(result.SongId, result.LyricsHash, result.AudioKey, result.PlanHash, result.CreatedUnixMs,
                done.AverageConfidence, done.Quality, done.Lines);
            if (!extras.SetResultFinal(result.SongId, result.LyricsHash, result.AudioKey, result.PlanHash, Serialize(final)))
            {
                log?.Info($"align finish: {result.SongId}'s result is gone; not kept");
                return null;
            }
            log?.Info($"align finish: {result.SongId}: {done.Lines.Sum(l => l.WordList.Count)} words, score {done.Quality.Score:0.00}, " +
                      $"reliable {done.Quality.Reliable}{(done.Quality.ReasonList.Count == 0 ? "" : " " + string.Join(",", done.Quality.ReasonList))}");
            return final;
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            log?.Warn($"align finish: {result.SongId} failed: {e.Message}");
            return null;
        }
    }

    /// <summary>
    /// The PC's own word timing for <paramref name="songId"/>, for the window's lyrics when the song plays here; null when
    /// there is none for the lyrics stored now. <b>The phone's version wins:</b> once the phone has finished a result (or
    /// timed the song itself) it sends LIB_LYRICS again with the final words, so stored lyrics that already carry word
    /// timing (LYRICS kind 3, <see cref="LyricsKind.SyncedByWord"/>) are shown as they are and this returns null. It is
    /// also null when the stored lyrics aren't the ones the result was made from (another lyrics hash or audio key), or a
    /// line's text differs from the stored line's at the same index (the overlay wouldn't fit).
    /// </summary>
    public static AlignedLyrics? FinalFor(ILibraryStore store, string songId)
    {
        try
        {
            if (store is not ILibraryStoreExtras extras) return null;
            StoredResultFinal? stored = extras.ResultFinal(songId);
            if (stored is null) return null;
            StoredLyrics? lyrics = store.Lyrics(songId);
            if (lyrics is null || lyrics.LyricsHash != stored.LyricsHash || lyrics.AudioKey != stored.AudioKey) return null;
            LyricsMessage? display = DisplayOf(lyrics.DisplayBody);
            if (display is null || display.Kind == LyricsKind.SyncedByWord) return null;
            AlignedLyrics? final = Deserialize(stored.Blob);
            if (final is null || final.Lines.Count != display.Lines.Count) return null;
            for (int i = 0; i < final.Lines.Count; i++)
                if (!final.Lines[i].IsGap && final.Lines[i].Text != display.Lines[i].Text) return null;
            return final;
        }
        catch (Exception e) when (e is not OutOfMemoryException)
        {
            return null;
        }
    }
}
