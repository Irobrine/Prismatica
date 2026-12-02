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

    /// <summary>How much of a word is sung at <paramref name="t"/> (a time without the offset): 0 before, 1 after.</summary>
    public static float WordFraction(LyricWord word, long t)
    {
        if (t <= word.StartMs) return 0f;
        if (t >= word.EndMs || word.EndMs <= word.StartMs) return 1f;
        return (float)(t - word.StartMs) / (word.EndMs - word.StartMs);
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
