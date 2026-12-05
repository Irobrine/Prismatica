using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace PrismaticaBridge.Core.Enhance;

// A literal port of the phone's alignment repairs (docs/pc-library-sync.md, "Lyrics timed on the PC", package 6b):
// app/src/main/java/com/prism/music/data/enhance/AlignRepair.kt, AlignmentQualityCheck (QwenAligner.kt), CreditLines.kt
// and LyricsUnits.buildWords. Every step keeps Kotlin's order of operations and widths (Kotlin Float = float, Long =
// long, Int = int with wrap-around), so the PC's own word timing equals the phone's PcAlignFinish.finish on the same
// answers (checked against fixtures the phone writes: AlignFinishGoldenTests).

/// <summary>One unit with its generated time (song ms): <c>AlignedUnit</c> on the phone.</summary>
public sealed record AlignedUnit(string Clean, int Start, int End, int Group, long StartMs, long EndMs, int Line = -1);

/// <summary>
/// A lyric line as the repairs read it (the phone's <c>LyricLine</c>, only what they use): its own time (-1: none, plain
/// lyrics), its text, its end (-1: none) and whether it's an instrumental gap.
/// </summary>
public sealed record AlignLyricLine(long TimeMs, string Text, long EndMs = -1, bool IsGap = false);

/// <summary>What the quality check made of a result (the phone's <c>AlignmentQuality</c>).</summary>
public sealed record AlignmentQuality(
    float Confidence = 0f,
    float Phonetic = 1f,
    float Monotonic = 1f,
    float VocalActivity = 1f,
    float Score = 0f,
    bool Reliable = false,
    IReadOnlyList<string>? Reasons = null)
{
    public IReadOnlyList<string> ReasonList => Reasons ?? Array.Empty<string>();

    public bool Equals(AlignmentQuality? other) =>
        other is not null && Confidence.Equals(other.Confidence) && Phonetic.Equals(other.Phonetic) && Monotonic.Equals(other.Monotonic) &&
        VocalActivity.Equals(other.VocalActivity) && Score.Equals(other.Score) && Reliable == other.Reliable &&
        ReasonList.SequenceEqual(other.ReasonList);

    public override int GetHashCode() => HashCode.Combine(Confidence, Score, Reliable, ReasonList.Count);
}

/// <summary>Repairs for a whole-song alignment (the phone's <c>AlignRepair</c>; see it for why each one exists).</summary>
public static class AlignRepair
{
    /// <summary>A silent gap longer than this inside a line means part of it was placed with another line.</summary>
    public const long MaxGapMs = 1_500L;
    /// <summary>A moved unit keeps its length, but at least this much per character.</summary>
    public const long MinCharMs = 150L;
    /// <summary>A line whose aligned start is further than this from its own time (after the song's offset) is moved onto it.</summary>
    public const long AnchorMs = 300L;
    /// <summary>20 ms frames, voice where louder than this below the loud level (the 95th percentile).</summary>
    public const float VoiceDb = -30f;
    public const int FrameMs = 20;
    /// <summary>Samples in one frame at 16 kHz.</summary>
    public const int FrameSamples = 16 * FrameMs;
    /// <summary>Below this the model was guessing about a unit.</summary>
    public const float Doubtful = 0.12f;
    /// <summary>A unit this short or shorter has no real length.</summary>
    public const long SqueezedMs = 80L;
    /// <summary>Room a stretch at a line's end may take, per syllable, when nothing after it in the line bounds it.</summary>
    public const long SyllableMs = 400L;
    /// <summary>How much surer the model must be of the written kanji than of the readings for a line to take that version.</summary>
    public const float WrittenMargin = 0.05f;
    /// <summary>Where the voice clearly comes back.</summary>
    public const float OnsetDb = -20f;
    /// <summary>A word's end runs on to the next word over a gap at most this long when the voice carries on.</summary>
    public const long CarryMs = 1_500L;
    /// <summary>A line's last word is held while the voice goes on, at most this much longer.</summary>
    public const long HoldMs = 1_500L;

    /// <summary>The 20 ms RMS envelope of 16 kHz audio: one value per whole frame.</summary>
    public static float[] RmsFrames(float[] audio16k)
    {
        int frame = FrameSamples;
        int n = audio16k.Length / frame;
        var rms = new float[n];
        for (int i = 0; i < n; i++)
        {
            double s = 0.0;
            for (int k = i * frame; k < (i + 1) * frame; k++) s += (float)(audio16k[k] * audio16k[k]);
            rms[i] = (float)Math.Sqrt(s / frame);
        }
        return rms;
    }

    /// <summary>Where there's voice, a 20 ms frame at a time, from the envelope; a sound under three frames doesn't count.</summary>
    public static bool[] VoicedFromRms(float[] rmsFrames, float thresholdDb = VoiceDb)
    {
        int n = rmsFrames.Length;
        if (n == 0) return Array.Empty<bool>();
        var rms = new float[n];
        for (int i = 0; i < n; i++) rms[i] = (float)(rmsFrames[i] + 1e-9f);
        var sorted = (float[])rms.Clone();
        Array.Sort(sorted);
        float loud = sorted[(int)((n - 1) * 0.95)];
        var on = new bool[n];
        for (int i = 0; i < n; i++) on[i] = (float)(20f * (float)Math.Log10((float)(rms[i] / loud))) > thresholdDb;
        var output = new bool[n];
        int at = 0;
        while (at < n)
        {
            if (!on[at]) { at++; continue; }
            int j = at;
            while (j < n && on[j]) j++;
            if (j - at >= 3) for (int k = at; k < j; k++) output[k] = true;
            at = j;
        }
        return output;
    }

    private static float VoicedShare(bool[]? voiced, long fromMs, long toMs)
    {
        if (voiced == null || voiced.Length == 0) return 0f;
        int a = Math.Clamp((int)(fromMs / FrameMs), 0, voiced.Length);
        int b = Math.Clamp((int)(toMs / FrameMs), a, voiced.Length);
        if (b <= a) return 0f;
        int on = 0;
        for (int k = a; k < b; k++) if (voiced[k]) on++;
        return (float)on / (b - a);
    }

    private static int Chars(AlignedUnit u) => Math.Max(1, u.Clean.Length);

    private static int Weight(AlignedUnit u) => AlignmentQualityCheck.Syllables(u.Clean);

    /// <summary>Each line's units together; a long mostly silent gap inside a line has its smaller side moved against the larger.</summary>
    public static IReadOnlyList<AlignedUnit> Regroup(IReadOnlyList<AlignedUnit> units, bool[]? voiced)
    {
        if (units.Count < 2) return units;
        var output = new List<AlignedUnit>(units.Count);
        int i = 0;
        while (i < units.Count)
        {
            int j = i;
            while (j < units.Count && units[j].Line == units[i].Line) j++;
            var line = new List<AlignedUnit>(j - i);
            for (int k = i; k < j; k++) line.Add(units[k]);
            output.AddRange(RegroupLine(line, voiced));
            i = j;
        }
        return output;
    }

    private static List<AlignedUnit> RegroupLine(List<AlignedUnit> line, bool[]? voiced)
    {
        var g = line;
        int passes = g.Count;
        for (int pass = 0; pass < passes; pass++)
        {
            if (g.Count < 2) return g;
            int at = -1;
            long widest = 0L;
            for (int k = 0; k < g.Count - 1; k++)
            {
                long gap = g[k + 1].StartMs - g[k].EndMs;
                if (gap > widest) { widest = gap; at = k; }
            }
            if (at < 0 || widest <= MaxGapMs || VoicedShare(voiced, g[at].EndMs, g[at + 1].StartMs) > 0.5f) return g;
            var head = g.GetRange(0, at + 1);
            var tail = g.GetRange(at + 1, g.Count - (at + 1));
            int headChars = 0, tailChars = 0;
            foreach (var u in head) headChars += Chars(u);
            foreach (var u in tail) tailChars += Chars(u);
            if (headChars <= tailChars)
            {
                // The head goes forward, to end where the tail starts.
                long t = tail[0].StartMs;
                var moved = new List<AlignedUnit>(head.Count);
                for (int k = head.Count - 1; k >= 0; k--)
                {
                    var u = head[k];
                    long d = Math.Max(u.EndMs - u.StartMs, MinCharMs * Chars(u));
                    moved.Insert(0, u with { StartMs = Math.Max(0L, t - d), EndMs = t });
                    t = Math.Max(0L, t - d);
                }
                moved.AddRange(tail);
                g = moved;
            }
            else
            {
                // The tail goes back, to start where the head ends.
                long t = head[^1].EndMs;
                var moved = new List<AlignedUnit>(tail.Count);
                foreach (var u in tail)
                {
                    long d = Math.Max(u.EndMs - u.StartMs, MinCharMs * Chars(u));
                    moved.Add(u with { StartMs = t, EndMs = t + d });
                    t += d;
                }
                var joined = new List<AlignedUnit>(head);
                joined.AddRange(moved);
                g = joined;
            }
        }
        return g;
    }

    /// <summary>Shares startMs..endMs out among output[from..to) by syllables, along the voice.</summary>
    private static void Spread(List<AlignedUnit> output, int from, int to, long startMs, long endMs, bool[]? voiced)
    {
        if (to <= from || endMs <= startMs) return;
        int first = (int)(startMs / FrameMs);
        int end = Math.Max((int)(endMs / FrameMs), (int)(startMs / FrameMs) + 1);
        List<int>? onVoice = null;
        if (voiced != null)
        {
            onVoice = new List<int>();
            for (int f = first; f < end; f++) if (f >= 0 && f < voiced.Length && voiced[f]) onVoice.Add(f);
            if (onVoice.Count < 2 * (to - from)) onVoice = null;
        }
        List<int> frames;
        if (onVoice != null) frames = onVoice;
        else
        {
            frames = new List<int>(Math.Max(0, end - first));
            for (int f = first; f < end; f++) frames.Add(f);
        }
        var weights = new int[to - from];
        int sum = 0;
        for (int k = 0; k < weights.Length; k++) { weights[k] = Weight(output[from + k]); sum += weights[k]; }
        int total = Math.Max(sum, 1);
        int before = 0;
        for (int k = 0; k < weights.Length; k++)
        {
            int i = from + k;
            int a = frames.Count * before / total;
            before += weights[k];
            int b = Math.Min(Math.Max(frames.Count * before / total, a + 1), frames.Count);
            long s = (long)frames[Math.Min(a, frames.Count - 1)] * FrameMs;
            long e = (frames[Math.Max(b - 1, 0)] + 1L) * FrameMs;
            output[i] = output[i] with { StartMs = s, EndMs = Math.Max(e, s + FrameMs) };
        }
    }

    /// <summary>Where the model's timing inside a line can't be followed, the line's span is shared out along the voice.</summary>
    public static IReadOnlyList<AlignedUnit> Untangle(IReadOnlyList<AlignedUnit> units, float[]? certainty, bool[]? voiced)
    {
        if (units.Count == 0) return units;
        var output = units.ToList();
        var sure = new bool[output.Count];
        for (int x = 0; x < sure.Length; x++) sure[x] = certainty == null || (x < certainty.Length ? certainty[x] : 1f) >= Doubtful;
        int i = 0;
        while (i < output.Count)
        {
            int j = i;
            while (j < output.Count && output[j].Line == output[i].Line) j++;
            long? nextLine = j < output.Count ? output[j].StartMs : null;

            long LineEnd(int from, long startMs)
            {
                int syllables = 0;
                for (int t = from; t < j; t++) syllables += Weight(output[t]);
                long cap = Math.Min(nextLine ?? long.MaxValue, startMs + SyllableMs * syllables);
                if (voiced == null || voiced.Length == 0) return cap;
                long last = -1L;
                int f = Math.Max((int)(startMs / FrameMs), 0);
                while (f < voiced.Length && (f + 1L) * FrameMs <= cap) { if (voiced[f]) last = (f + 1L) * FrameMs; f++; }
                return last > startMs ? last : cap;
            }

            int k = i;
            while (k < j)
            {
                // A stretch the model was guessing about.
                if (!sure[k])
                {
                    int e = k;
                    while (e < j && !sure[e]) e++;
                    long from = k > i ? Math.Max(output[k - 1].EndMs, output[k - 1].StartMs) : output[k].StartMs;
                    long to = e < j ? output[e].StartMs : LineEnd(k, from);
                    Spread(output, k, e, from, Math.Max(to, from + FrameMs * (e - k)), voiced);
                    k = e;
                    continue;
                }
                // Units squeezed onto one instant.
                int end = k;
                while (end < j && output[end].EndMs - output[end].StartMs <= SqueezedMs) end++;
                int squeezed = end - k;
                bool pilesOnNext = end < j && squeezed >= 1 && output[end].StartMs - output[end - 1].StartMs <= SqueezedMs;
                if (squeezed >= 2 || (squeezed == 1 && pilesOnNext))
                {
                    int before = k - 1;
                    bool takeBefore = before >= i && output[before].EndMs - output[before].StartMs > MinCharMs * 2 * Weight(output[before]);
                    int first = takeBefore ? before : k;
                    int last = pilesOnNext ? end + 1 : end;
                    long from = output[first].StartMs;
                    long to = pilesOnNext ? output[end].EndMs
                        : end < j ? output[end].StartMs
                        : LineEnd(k, output[k].StartMs);
                    Spread(output, first, last, from, Math.Max(to, from + FrameMs * (last - first)), voiced);
                    k = last;
                    continue;
                }
                k = Math.Max(end, k + 1);
            }
            i = j;
        }
        return output;
    }

    /// <summary>Line by line, the better of two alignments of the same units (by readings, as written), by the model's certainty.</summary>
    public static (IReadOnlyList<AlignedUnit> Units, float[] Certainty) PickByLine(
        IReadOnlyList<AlignedUnit> byReading, float[] readingCertainty,
        IReadOnlyList<AlignedUnit> asWritten, float[] writtenCertainty)
    {
        if (asWritten.Count != byReading.Count) return (byReading, readingCertainty);
        var output = byReading.ToList();
        var cert = (float[])readingCertainty.Clone();
        int i = 0;
        while (i < output.Count)
        {
            int j = i;
            while (j < output.Count && byReading[j].Line == byReading[i].Line) j++;
            double reading = 0.0, written = 0.0;
            for (int k = i; k < j; k++) reading += readingCertainty[k];
            reading /= j - i;
            for (int k = i; k < j; k++) written += writtenCertainty[k];
            written /= j - i;
            if (written > reading + (double)WrittenMargin)
                for (int k = i; k < j; k++) { output[k] = asWritten[k]; cert[k] = writtenCertainty[k]; }
            i = j;
        }
        return (output, cert);
    }

    private static int FrameOf(long ms, int size) => Math.Clamp((int)(ms / FrameMs), 0, size);

    private static long OnsetAfterPause(bool[] loud, long fromMs, long beforeMs)
    {
        int f = FrameOf(fromMs, loud.Length);
        int end = FrameOf(beforeMs, loud.Length);
        while (f < end && loud[f]) f++; // the word's own sound, if any
        while (f < end && !loud[f]) f++; // the pause
        return f < end ? (long)f * FrameMs : -1;
    }

    /// <summary>Gives the words real lengths, along the voice (what the karaoke fill runs on).</summary>
    public static IReadOnlyList<AlignedUnit> Fill(IReadOnlyList<AlignedUnit> units, bool[]? voiced, bool[]? loud)
    {
        if (units.Count == 0) return units;
        var output = units.ToList();
        int i = 0;
        while (i < output.Count)
        {
            int j = i;
            while (j < output.Count && output[j].Line == output[i].Line) j++;
            for (int k = i; k < j; k++)
            {
                var u = output[k];
                var next = k + 1 < j ? output[k + 1] : null;
                if (u.EndMs <= u.StartMs && next != null && loud != null && next.StartMs - u.StartMs > 400)
                {
                    long onset = OnsetAfterPause(loud, u.StartMs, next.StartMs);
                    if (onset > u.StartMs) output[k] = u with { StartMs = onset, EndMs = onset };
                }
            }
            for (int k = i; k < j; k++)
            {
                var u = output[k];
                var next = k + 1 < j ? output[k + 1] : null;
                long end = u.EndMs;
                if (next != null)
                {
                    long gap = next.StartMs - end;
                    bool carries = gap >= 1 && gap <= CarryMs && VoicedShare(voiced, end, next.StartMs) > 0.5f;
                    if (carries) end = next.StartMs;
                    else if (end <= u.StartMs && next.StartMs > u.StartMs) end = Math.Min(next.StartMs, u.StartMs + MinCharMs * Chars(u));
                }
                else if (voiced != null)
                {
                    // The line's end: on while the voice goes on, up to the next line's first word.
                    long limit = Math.Min(u.EndMs + HoldMs, j < output.Count ? output[j].StartMs : long.MaxValue);
                    int f = FrameOf(Math.Max(end, u.StartMs), voiced.Length);
                    while (f < voiced.Length && voiced[f] && (f + 1L) * FrameMs <= limit) f++;
                    end = Math.Max(end, (long)f * FrameMs);
                }
                if (end <= u.StartMs) end = u.StartMs + MinCharMs * Chars(u);
                output[k] = u with { EndMs = end };
            }
            i = j;
        }
        return output;
    }

    /// <summary>Moves a line whose first unit starts more than <see cref="AnchorMs"/> from its own time (plus the song's offset) onto it.</summary>
    public static IReadOnlyList<AlignedUnit> Anchor(IReadOnlyList<AlignedUnit> units, IReadOnlyList<AlignLyricLine> lines)
    {
        var firsts = new List<(int Line, AlignedUnit Unit)>();
        var seen = new HashSet<int>();
        foreach (var u in units) if (u.Line >= 0 && seen.Add(u.Line)) firsts.Add((u.Line, u));
        var distances = new List<long>();
        foreach (var (line, u) in firsts)
            if (line < lines.Count && lines[line].TimeMs >= 0) distances.Add(u.StartMs - lines[line].TimeMs);
        if (distances.Count == 0) return units;
        distances.Sort();
        long offset = distances[distances.Count / 2];
        var shift = new Dictionary<int, long>();
        foreach (var (line, u) in firsts)
        {
            if (line >= lines.Count) continue;
            long own = lines[line].TimeMs;
            if (own < 0) continue;
            long d = own + offset - u.StartMs;
            if (Math.Abs(d) > AnchorMs) shift[line] = d;
        }
        if (shift.Count == 0) return units;
        return units.Select(u => shift.TryGetValue(u.Line, out long d)
            ? u with { StartMs = Math.Max(0L, u.StartMs + d), EndMs = Math.Max(0L, u.EndMs + d) }
            : u).ToList();
    }
}

/// <summary>How much to trust an alignment (the phone's <c>AlignmentQualityCheck</c>, from the 20 ms envelope).</summary>
public static class AlignmentQualityCheck
{
    /// <summary>The quality of <paramref name="aligned"/> over the envelope <paramref name="rmsFrames"/> (none: one silent frame).</summary>
    public static AlignmentQuality EvaluateRms(IReadOnlyList<AlignedUnit> aligned, float[] rmsFrames, float averageConfidence, float minConfidence = 0.55f)
    {
        if (aligned.Count == 0) return new AlignmentQuality(Reliable: false, Reasons: new[] { "no_words" });
        var reasons = new List<string>();
        int ordered = 0, pairs = 0, empty = 0;
        for (int i = 0; i < aligned.Count; i++)
        {
            var a = aligned[i];
            if (a.EndMs <= a.StartMs) empty++;
            if (i > 0)
            {
                pairs++;
                var b = aligned[i - 1];
                if (a.StartMs + 60 >= b.StartMs && a.EndMs + 60 >= b.EndMs) ordered++;
            }
        }
        float monotonic = pairs == 0 ? 1f : (float)ordered / pairs;
        float emptyShare = (float)empty / aligned.Count;
        if (monotonic < 0.85f) reasons.Add("timing_out_of_order");
        if (emptyShare > 0.08f) reasons.Add("empty_words");
        var perUnit = new List<float>(aligned.Count);
        foreach (var u in aligned) perUnit.Add(Math.Max(1e-3f, (float)((float)(u.EndMs - u.StartMs) / Syllables(u.Clean))));
        float median = Median(perUnit);
        int consistent = 0;
        foreach (float v in perUnit) if (v >= (float)(median * 0.2f) && v <= (float)(median * 5f)) consistent++;
        float phonetic = (float)consistent / perUnit.Count;
        if (phonetic < 0.7f) reasons.Add("word_lengths_irregular");
        float[] rms = rmsFrames.Length == 0 ? new float[1] : rmsFrames;
        double total = 0.0;
        for (int i = 0; i < rms.Length; i++) total += rms[i];
        float threshold = Math.Max(0.004f, (float)((float)(total / rms.Length) * 0.25f));
        int activeWords = 0;
        double coverage = 0.0;
        foreach (var u in aligned)
        {
            int from = Math.Clamp((int)(u.StartMs / 20), 0, rms.Length - 1);
            int to = Math.Clamp((int)(u.EndMs / 20), from + 1, rms.Length);
            int on = 0;
            for (int i = from; i < to; i++) if (rms[i] > threshold) on++;
            float share = (float)on / (to - from);
            coverage += share;
            if (share >= 0.25f) activeWords++;
        }
        float activity = (float)(coverage / aligned.Count);
        if (activity < 0.5f) reasons.Add("words_in_silence");
        float sum = (float)(0.40f * averageConfidence);
        sum = (float)(sum + (float)(0.18f * phonetic));
        sum = (float)(sum + (float)(0.22f * monotonic));
        sum = (float)(sum + (float)(0.20f * activity));
        float score = Math.Clamp(sum, 0f, 1f);
        bool reliable = averageConfidence >= minConfidence && phonetic >= 0.6f && monotonic >= 0.8f && activity >= 0.45f && emptyShare <= 0.15f;
        if (!reliable && reasons.Count == 0) reasons.Add("low_confidence");
        return new AlignmentQuality(averageConfidence, phonetic, monotonic, activity, score, reliable, reasons);
    }

    private const string Vowels = "aeiouyàáâãäåèéêëìíîïòóôõöùúûüāăąǖǘǚǜ";

    /// <summary>Roughly the syllables in a word: Latin vowel groups, one per CJK/kana/Hangul character, one per digit.</summary>
    public static int Syllables(string text)
    {
        int units = 0;
        bool latinVowel = false;
        foreach (char ch in text)
        {
            int cp = ch;
            if (AlignText.IsIdeograph(cp) || AlignText.IsKana(cp) || AlignText.IsHangul(cp)) { units++; latinVowel = false; }
            else if (char.IsDigit(ch)) { units++; latinVowel = false; }
            else if (char.IsLetter(ch))
            {
                bool vowel = Vowels.IndexOf(char.ToLowerInvariant(ch)) >= 0;
                if (vowel && !latinVowel) units++;
                latinVowel = vowel;
            }
            else latinVowel = false;
        }
        return Math.Max(units, 1);
    }

    private static float Median(List<float> values)
    {
        var s = new List<float>(values);
        s.Sort();
        return s.Count % 2 == 1 ? s[s.Count / 2] : (float)((float)(s[s.Count / 2 - 1] + s[s.Count / 2]) / 2);
    }
}

/// <summary>Text helpers as Kotlin has them (scripts, whitespace) and <c>LyricsUnits.buildWords</c>.</summary>
public static class AlignText
{
    public static bool IsKana(int cp) => (cp >= 0x3040 && cp <= 0x30FF) || cp == 0x30FC || cp == 0x3005;
    public static bool IsHangul(int cp) => (cp >= 0xAC00 && cp <= 0xD7AF) || (cp >= 0x1100 && cp <= 0x11FF) || (cp >= 0x3130 && cp <= 0x318F);
    public static bool IsIdeograph(int cp) => (cp >= 0x3400 && cp <= 0x4DBF) || (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0xF900 && cp <= 0xFAFF) ||
        (cp >= 0x20000 && cp <= 0x2A6DF) || (cp >= 0x2A700 && cp <= 0x2B73F) || (cp >= 0x2B740 && cp <= 0x2B81F) || (cp >= 0x2B820 && cp <= 0x2CEAF);

    /// <summary>Kotlin's <c>Char.isWhitespace()</c> on the JVM: Java's whitespace (with U+001C–001F) or a space separator.</summary>
    public static bool IsWhitespace(char c)
    {
        if (c is >= '\t' and <= '\r' || c is >= '\u001C' and <= '\u001F') return true;
        var cat = CharUnicodeInfo.GetUnicodeCategory(c);
        return cat is UnicodeCategory.SpaceSeparator or UnicodeCategory.LineSeparator or UnicodeCategory.ParagraphSeparator;
    }

    public static string Trim(string s) => TrimEnd(TrimStart(s));

    public static string TrimStart(string s)
    {
        int a = 0;
        while (a < s.Length && IsWhitespace(s[a])) a++;
        return a == 0 ? s : s.Substring(a);
    }

    public static string TrimEnd(string s)
    {
        int b = s.Length;
        while (b > 0 && IsWhitespace(s[b - 1])) b--;
        return b == s.Length ? s : s.Substring(0, b);
    }

    /// <summary>
    /// The line's display words from its timed units: units sharing a group become one word, punctuation and spaces go
    /// with the word before them, so joining every word's text gives <paramref name="text"/> back.
    /// </summary>
    public static IReadOnlyList<AlignedWord> BuildWords(IReadOnlyList<AlignedUnit> units, string text)
    {
        if (units.Count == 0) return Array.Empty<AlignedWord>();
        var ordered = new List<List<AlignedUnit>>();
        var byGroup = new Dictionary<int, List<AlignedUnit>>();
        foreach (var u in units)
        {
            if (!byGroup.TryGetValue(u.Group, out var list)) { list = new List<AlignedUnit>(); byGroup[u.Group] = list; ordered.Add(list); }
            list.Add(u);
        }
        var output = new List<AlignedWord>(ordered.Count);
        for (int index = 0; index < ordered.Count; index++)
        {
            var list = ordered[index];
            var first = list[0];
            var last = list[^1];
            long start = first.StartMs;
            long end = list.Max(u => u.EndMs);
            int from = index == 0 ? 0 : first.Start;
            int to = index + 1 < ordered.Count ? ordered[index + 1][0].Start : text.Length;
            if (from < 0 || to > text.Length || from >= to) continue;
            string wordText = text.Substring(from, to - from);
            IReadOnlyList<AlignedPart> parts;
            if (list.Count > 1 || (last.End - first.Start) > TrimEnd(wordText).Length)
            {
                var p = new List<AlignedPart>(wordText.Length);
                int at = from;
                foreach (var u in list)
                {
                    if (u.Start > at) p.Add(new AlignedPart(u.StartMs, u.StartMs, u.Start - at));
                    p.Add(new AlignedPart(u.StartMs, u.EndMs, u.End - u.Start));
                    at = u.End;
                }
                if (at < to) p.Add(new AlignedPart(end, end, to - at));
                int sum = 0;
                foreach (var part in p) sum += part.Length;
                parts = sum == wordText.Length ? p : Array.Empty<AlignedPart>();
            }
            else parts = Array.Empty<AlignedPart>();
            output.Add(new AlignedWord(start, end, wordText, parts));
        }
        return output;
    }
}

/// <summary>
/// Credit lines at the edges of a lyric file ("作詞：…", "Lyrics by …", "℗ 2024 …", a bare link) marked as gaps so no
/// words are made from them (the phone's <c>CreditLines</c>).
/// </summary>
public static class CreditLines
{
    private static readonly HashSet<string> CjkLabels = new(StringComparer.Ordinal)
    {
        "作词", "作詞", "作曲", "编曲", "編曲", "词", "詞", "曲", "词曲", "詞曲", "歌", "唄", "歌唱", "演唱", "歌手",
        "演奏", "演奏者", "制作", "製作", "制作人", "製作人", "监制", "監製", "出品", "发行", "發行", "版权", "版權",
        "混音", "母带", "母帶", "录音", "錄音", "配唱", "和声", "和聲", "合唱", "吉他", "贝斯", "鼓", "弦乐", "弦樂",
        "钢琴", "鋼琴", "翻译", "翻譯", "校对", "校對", "时间轴", "時間軸", "策划", "企划", "企劃", "原作", "原曲",
        "出处", "出處", "专辑", "專輯", "音源", "配信", "映像", "动画", "動畫", "主题曲", "主題曲", "片头曲", "片尾曲",
    };

    private static readonly HashSet<string> LatinLabels = new(StringComparer.Ordinal)
    {
        "lyrics", "lyric", "lyricist", "composer", "composed", "written", "words", "music", "arranged", "arranger",
        "arrangement", "producer", "produced", "mixed", "mix", "mastered", "master", "mastering", "vocals", "vocal",
        "performed", "performer", "singer", "artist", "album", "title", "opening", "ending", "theme", "op", "ed",
        "translation", "translated", "romaji", "copyright", "song", "direction", "directed", "illustration",
    };

    private static readonly HashSet<string> ByLabels = new(StringComparer.Ordinal)
    {
        "lyrics", "music", "words", "song", "vocals", "vocal", "performed", "written", "produced", "arranged",
        "composed", "mixed", "mastered", "translated", "translation", "directed",
    };

    private const int Edge = 6;

    // Java's \S is anything but [ \t\n\x0B\f\r]; matches() is the whole input.
    private static readonly Regex Link = new(@"^(?:https?://|www\.)[^ \t\n\x0B\f\r]+\z", RegexOptions.CultureInvariant);

    private static readonly char[] LabelSeparators = { '・', '/', '＆', '&', '、', ',', '，', '+', ' ' };

    /// <summary>The lines with credit lines at either edge marked as gaps (text ""); the same list when there are none.</summary>
    public static IReadOnlyList<AlignLyricLine> Strip(IReadOnlyList<AlignLyricLine> lines)
    {
        if (lines.Count < 3) return lines;
        int from = Math.Max(0, lines.Count - Edge);
        var edges = new List<int>();
        for (int i = 0; i < Math.Min(Edge, lines.Count); i++) edges.Add(i);
        for (int i = lines.Count - 1; i >= from; i--) edges.Add(i);
        List<AlignLyricLine>? output = null;
        foreach (int i in edges)
        {
            var line = (output ?? lines)[i];
            if (line.IsGap || !IsCredit(line.Text)) continue;
            output ??= lines.ToList();
            output[i] = line with { IsGap = true, Text = "" };
        }
        return output ?? lines;
    }

    private static bool IsCredit(string raw)
    {
        string text = AlignText.Trim(raw.Normalize(NormalizationForm.FormKC));
        if (text.Length == 0) return true;
        if (text.StartsWith("℗", StringComparison.Ordinal) || text.StartsWith("©", StringComparison.Ordinal) ||
            text.StartsWith("(p)", StringComparison.Ordinal) || text.StartsWith("(c)", StringComparison.Ordinal)) return true;
        string lower = text.ToLowerInvariant();
        if (Link.IsMatch(lower)) return true;
        if (lower.StartsWith("provided to youtube", StringComparison.Ordinal)) return true;
        int w = 0;
        while (w < lower.Length && char.IsLetter(lower[w])) w++;
        string firstWord = lower.Substring(0, w);
        if (ByLabels.Contains(firstWord) && AlignText.TrimStart(lower.Substring(w)).StartsWith("by ", StringComparison.Ordinal)) return true;
        int colon = text.IndexOf(':');
        if (colon <= 0) return false;
        string label = AlignText.Trim(text.Substring(0, colon));
        if (label.Length == 0) return false;
        var parts = label.Split(LabelSeparators).Select(p => AlignText.Trim(p).ToLowerInvariant()).Where(p => p.Length > 0).ToList();
        if (parts.Count == 0) return false;
        return parts.All(p => CjkLabels.Contains(p) || LatinLabels.Contains(p));
    }
}
