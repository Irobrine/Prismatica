using PrismaticaBridge.Core.Enhance;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Local;

namespace PrismaticaBridge.Tests;

public class LocalLyricsTests
{
    internal static AlignedLyrics Final(params AlignedLine[] lines) =>
        new("s", "h", "k", 0, 0, 0.9f, new AlignmentQuality(Reliable: true), lines);

    private static LyricLine Line(uint from, uint to, string text, LyricLineFlags flags = LyricLineFlags.None) =>
        new(from, to, text, flags, Array.Empty<LyricWord>(), Array.Empty<LyricWord>());

    [Fact]
    public void Words_go_onto_their_lines_and_widen_a_stamped_line()
    {
        var lyrics = new LyricsMessage("s", LyricsKind.SyncedByLine, "Src", 0, new[] { Line(1000, 2000, "a b"), Line(2000, 3000, "c") });
        var final = Final(
            new AlignedLine(0, "a b", 1000, 2000, false, new[] { new AlignedWord(800, 1200, "a "), new AlignedWord(1300, 2400, "b") }),
            new AlignedLine(1, "c", 2000, 3000, false, new[] { new AlignedWord(2100, 2900, "c", new[] { new AlignedPart(2100, 2900, 1) }) }));
        var shown = LocalLyrics.Apply(lyrics, final);
        Assert.Equal(LyricsKind.SyncedByWord, shown.Kind);
        // Sung before the source's stamp and held past its end: the line opens and closes with its words.
        Assert.Equal(800u, shown.Lines[0].StartMs);
        Assert.Equal(2400u, shown.Lines[0].EndMs);
        Assert.Equal(new[] { "a ", "b" }, shown.Lines[0].Words.Select(w => w.Text));
        Assert.Single(shown.Lines[1].Words[0].Parts!);
        Assert.Equal("Src", shown.Source);
    }

    [Fact]
    public void A_plain_line_takes_the_generated_span()
    {
        var lyrics = new LyricsMessage("s", LyricsKind.Plain, "Src", 0, new[] { Line(0, 0, "hey") });
        var shown = LocalLyrics.Apply(lyrics, Final(new AlignedLine(0, "hey", 5000, 6000, false, new[] { new AlignedWord(5100, 5900, "hey") })));
        Assert.Equal(5000u, shown.Lines[0].StartMs);
        Assert.Equal(6000u, shown.Lines[0].EndMs);
        Assert.Equal(5100u, shown.Lines[0].Words[0].StartMs);
    }

    [Fact]
    public void Lyrics_that_changed_keep_their_own_timing()
    {
        var lyrics = new LyricsMessage("s", LyricsKind.SyncedByLine, "Src", 0,
            new[] { Line(0, 1000, "x1"), Line(1000, 2000, "x2"), Line(2000, 3000, "x3"), Line(3000, 4000, "x4") });
        var final = Final(
            new AlignedLine(0, "y1", 0, 1000, false, new[] { new AlignedWord(0, 900, "y1") }),
            new AlignedLine(1, "y2", 1000, 2000, false, new[] { new AlignedWord(1000, 1900, "y2") }),
            new AlignedLine(2, "y3", 2000, 3000, false, new[] { new AlignedWord(2000, 2900, "y3") }),
            new AlignedLine(3, "x4", 3000, 4000, false, new[] { new AlignedWord(3000, 3900, "x4") }));
        Assert.Same(lyrics, LocalLyrics.Apply(lyrics, final));
    }

    [Fact]
    public void Words_that_dont_spell_the_line_are_kept_only_where_found()
    {
        var lyrics = new LyricsMessage("s", LyricsKind.SyncedByLine, "Src", 0, new[] { Line(0, 3000, "one, two") });
        var shown = LocalLyrics.Apply(lyrics, Final(new AlignedLine(0, "one, two", 0, 3000, false, new[]
        {
            new AlignedWord(100, 900, "one"), new AlignedWord(1000, 1500, "zzz"), new AlignedWord(1600, 2900, "two"),
        })));
        Assert.Equal(new[] { "one", "two" }, shown.Lines[0].Words.Select(w => w.Text));
    }
}
