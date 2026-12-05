using PrismaticaBridge.Core.Enhance;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Local;

/// <summary>
/// The PC's own word timing laid over the stored lyrics, for a song playing on this PC: the simple equivalent of the
/// phone's <c>EnhanceStore.apply</c> (EnhanceStore.kt). By line index; a line whose text (or gap) differs keeps its own
/// timing, and too many of those means the timing is for other lyrics (nothing applied). A line-synced line keeps its
/// stamps, widened to its first and last word (the PC's words are trusted for that, as the phone trusts a <c>pc:</c>
/// record); a plain line takes the generated span. Words are the generated ones, clamped into the line's span; when
/// they don't add up to the line's text, only those found in order are kept.
/// </summary>
internal static class LocalLyrics
{
    public static LyricsMessage Apply(LyricsMessage lyrics, AlignedLyrics final)
    {
        if (final.Lines.Count == 0) return lyrics;
        var byIndex = new Dictionary<int, AlignedLine>();
        foreach (var l in final.Lines) byIndex[l.Index] = l;
        bool stamped = lyrics.Kind is LyricsKind.SyncedByLine or LyricsKind.SyncedByWord;
        int applied = 0, mismatched = 0;
        var output = new List<LyricLine>(lyrics.Lines.Count);
        for (int i = 0; i < lyrics.Lines.Count; i++)
        {
            var line = lyrics.Lines[i];
            if (!byIndex.TryGetValue(i, out var gen)) { output.Add(line); continue; }
            bool isGap = (line.Flags & LyricLineFlags.Gap) != 0;
            if (isGap != gen.IsGap || line.Text != gen.Text) { mismatched++; output.Add(line); continue; }
            var words = gen.WordList;
            long? firstWord = words.Count > 0 ? words[0].StartMs : null;
            long? lastWord = words.Count > 0 ? words[^1].EndMs : null;
            long time = !stamped ? Math.Max(0, gen.TimeMs)
                : firstWord is { } fw && fw >= 0 && fw < line.StartMs ? fw
                : line.StartMs;
            long end = !stamped || line.EndMs <= line.StartMs ? Math.Max(gen.EndMs, time)
                : lastWord is { } lw && lw > line.EndMs ? lw
                : line.EndMs;
            if (end <= time)
            {
                long? next = final.Lines.Where(l => l.Index > i && !l.IsGap && l.TimeMs > time).Select(l => (long?)l.TimeMs).Min();
                end = Math.Max(next ?? time + 4_000, time + 400);
            }
            var fitted = FitWords(words, line.Text, time, end);
            if (fitted.Count == 0) { output.Add(line); continue; }
            applied++;
            output.Add(line with { StartMs = Ms(time), EndMs = Ms(end), Words = fitted });
        }
        if (applied == 0 || mismatched > Math.Max(2, lyrics.Lines.Count / 10)) return lyrics;
        return lyrics with { Kind = LyricsKind.SyncedByWord, Lines = output };
    }

    private static List<LyricWord> FitWords(IReadOnlyList<AlignedWord> words, string text, long from, long to)
    {
        var result = new List<LyricWord>();
        if (words.Count == 0) return result;
        string joined = string.Concat(words.Select(w => w.Text));
        bool whole = joined == text || joined.Trim() == text.Trim();
        int at = 0;
        foreach (var w in words)
        {
            if (!whole)
            {
                // Only the words found in order in the line's text.
                int found = w.Text.Length == 0 ? -1 : text.IndexOf(w.Text, at, StringComparison.Ordinal);
                if (found < 0) continue;
                at = found + w.Text.Length;
            }
            long s = Math.Clamp(w.StartMs, from, to), e = Math.Clamp(Math.Max(w.EndMs, w.StartMs), s, to);
            IReadOnlyList<LyricPart>? parts = null;
            if (w.Parts is { Count: > 0 } ps)
            {
                var list = ps.Select(p =>
                {
                    long ps0 = Math.Clamp(p.StartMs, s, e);
                    return new LyricPart(Ms(ps0), Ms(Math.Clamp(p.EndMs, ps0, e)), (ushort)Math.Clamp(p.Length, 0, ushort.MaxValue));
                }).ToList();
                if (LyricWord.PartsFit(w.Text, list)) parts = list;
            }
            result.Add(new LyricWord(Ms(s), Ms(e), w.Text) { Parts = parts });
        }
        return result;
    }

    private static uint Ms(long ms) => (uint)Math.Clamp(ms, 0, uint.MaxValue);
}
