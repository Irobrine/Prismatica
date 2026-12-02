using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core;

/// <summary>
/// What's sung at a moment: <see cref="Line"/> (-1 before the first line), whether that line is over
/// (<see cref="InGap"/>: between it and the next, or after the last), and for lines synced by word how much of each
/// word (and background word) is sung, 0..1, for the karaoke fill.
/// </summary>
public readonly record struct LyricsPosition(int Line, bool InGap, float[] Words, float[] Background)
{
    public static readonly LyricsPosition BeforeStart = new(-1, false, Array.Empty<float>(), Array.Empty<float>());
}

/// <summary>
/// The lyrics a connection has and their extras (romanization, furigana). The extras belong to a song id: they may
/// come before or after that song's LYRICS and are used (<see cref="CurrentExtra"/>) only once both are there for the
/// same song; LYRICS for another song drop extras of a song that isn't it; a new LYRICS for the same song keeps them
/// until new extras arrive. Not thread-safe: the owner locks.
/// </summary>
public sealed class LyricsState
{
    public LyricsMessage? Lyrics { get; private set; }
    public LyricsExtraMessage? Extra { get; private set; }

    public void Apply(LyricsMessage lyrics)
    {
        if (_pending is not null && _pending.SongId == lyrics.SongId) Extra = _pending;
        _pending = null;
        if (Extra is not null && Extra.SongId != lyrics.SongId) Extra = null;
        Lyrics = lyrics;
    }

    /// <summary>Extras for a song whose LYRICS hasn't come yet, while those shown have their own.</summary>
    private LyricsExtraMessage? _pending;

    /// <summary>
    /// Kept even before its song's LYRICS (it may come first). Extras for another song than the lyrics shown don't replace
    /// theirs (a late set for the song before used to, and the romaji and furigana went until the lyrics were asked for
    /// again): they wait for their song's LYRICS.
    /// </summary>
    public void Apply(LyricsExtraMessage extra)
    {
        if (Lyrics is not null && extra.SongId != Lyrics.SongId && Extra is not null && Extra.SongId == Lyrics.SongId) _pending = extra;
        else Extra = extra;
    }

    /// <summary>The extras of the lyrics there now, or null.</summary>
    public LyricsExtraMessage? CurrentExtra => Lyrics is not null && Extra is not null && Extra.SongId == Lyrics.SongId ? Extra : null;

    public void Clear()
    {
        Lyrics = null;
        Extra = null;
        _pending = null;
    }
}

/// <summary>Where a position falls in synced lyrics. Pure: the window calls it with its own clock's position.</summary>
public static class LyricsTiming
{
    /// <summary>
    /// The line and word progress at <paramref name="positionMs"/> (the song's position). Every time in the lyrics is
    /// shifted by their offset (the listener's lyric shift) first. Lines are taken in order; the current line is the
    /// last one that has started.
    /// </summary>
    public static LyricsPosition At(LyricsMessage lyrics, long positionMs)
    {
        if (lyrics.Kind is not (LyricsKind.SyncedByLine or LyricsKind.SyncedByWord) || lyrics.Lines.Count == 0)
            return LyricsPosition.BeforeStart;
        long t = positionMs - lyrics.OffsetMs; // same as adding the offset to every time
        int line = -1;
        for (int i = 0; i < lyrics.Lines.Count; i++)
        {
            if (lyrics.Lines[i].StartMs <= t) line = i;
            else break;
        }
        if (line < 0) return LyricsPosition.BeforeStart;
        var l = lyrics.Lines[line];
        bool gap = l.EndMs > l.StartMs && t >= l.EndMs;
        return new LyricsPosition(line, gap, Fractions(l.Words, t), Fractions(l.Background, t));
    }

    /// <summary>
    /// How much of a word is sung at <paramref name="t"/> (a time without the offset): 0 before, 1 after. A word timed
    /// in parts (syllables, characters) fills part by part: the share of its characters sung, each part counting its
    /// own characters by its own progress.
    /// </summary>
    public static float WordFraction(LyricWord word, long t)
    {
        if (word.Parts is { Count: > 0 } parts && LyricWord.PartsFit(word.Text, parts))
        {
            float sung = 0;
            foreach (var p in parts) sung += p.Length * Fraction(p.StartMs, p.EndMs, t);
            return word.Text.Length == 0 ? 1f : sung / word.Text.Length;
        }
        return Fraction(word.StartMs, word.EndMs, t);
    }

    /// <summary>
    /// How much of one character of a word is sung at <paramref name="t"/> (without the offset), 0..1: the word's fill
    /// running across its characters left to right (in a part, across that part's own characters by its progress). For
    /// furigana: the reading over a run fills as the run's characters are sung.
    /// </summary>
    public static float CharacterFill(LyricWord word, int index, long t)
    {
        if (index < 0 || index >= word.Text.Length) return 0f;
        if (word.Parts is { Count: > 0 } parts && LyricWord.PartsFit(word.Text, parts))
        {
            int start = 0;
            foreach (var part in parts)
            {
                if (index < start + part.Length)
                    return Math.Clamp(PartFraction(part, t) * part.Length - (index - start), 0f, 1f);
                start += part.Length;
            }
            return 0f;
        }
        return Math.Clamp(WordFraction(word, t) * word.Text.Length - index, 0f, 1f);
    }

    /// <summary>How much of one part is sung at <paramref name="t"/> (without the offset): its characters fill by this.</summary>
    public static float PartFraction(LyricPart part, long t) => Fraction(part.StartMs, part.EndMs, t);

    /// <summary>
    /// Per part of a word: the characters it covers (start index, length in UTF-16 units) and how much of it is sung.
    /// Empty for a word without (valid) parts: it fills as a whole by <see cref="WordFraction"/>.
    /// </summary>
    public static IReadOnlyList<(int Start, int Length, float Fraction)> PartProgress(LyricWord word, long t)
    {
        if (word.Parts is not { Count: > 0 } parts || !LyricWord.PartsFit(word.Text, parts)) return Array.Empty<(int, int, float)>();
        var result = new (int, int, float)[parts.Count];
        int start = 0;
        for (int i = 0; i < parts.Count; i++)
        {
            result[i] = (start, parts[i].Length, PartFraction(parts[i], t));
            start += parts[i].Length;
        }
        return result;
    }

    private static float Fraction(uint start, uint end, long t)
    {
        if (t <= start) return 0f;
        if (t >= end || end <= start) return 1f;
        return (float)(t - start) / (end - start);
    }

    private static float[] Fractions(IReadOnlyList<LyricWord> words, long t)
    {
        if (words.Count == 0) return Array.Empty<float>();
        var f = new float[words.Count];
        for (int i = 0; i < f.Length; i++) f[i] = WordFraction(words[i], t);
        return f;
    }

    /// <summary>Where a line starts in the song (with the offset): what clicking it seeks to.</summary>
    public static long LineStartMs(LyricsMessage lyrics, int line) =>
        Math.Max(0, lyrics.Lines[line].StartMs + (long)lyrics.OffsetMs);
}
