using PrismaticaBridge.Core.Library;

namespace PrismaticaBridge.Core.Media;

/// <summary>What the decode check found.</summary>
public enum DecodeProbeStatus
{
    /// <summary>Decodes at both ends and frame 0 is placed: <see cref="DecodeProbeResult.DecoderOffset"/> applies.</summary>
    Ok,
    /// <summary>FFmpeg can't open or decode it (it plays inline).</summary>
    CantDecode,
    /// <summary>It decodes, but the phone's envelope doesn't place frame 0 (silent start, too flat, or no clear match).</summary>
    OffsetNotFound,
}

/// <summary>
/// The decode check's answer: the file's format as decoded (with offset 0), the offset found (frames to drop: positive,
/// or pad: negative, after FFmpeg's frame 0 to land on the phone's) and how sure (the envelopes' correlation at it, 0–1).
/// </summary>
public sealed record DecodeProbeResult(
    DecodeProbeStatus Status,
    int SampleRate,
    int Channels,
    long Frames,
    long DecoderOffset,
    double Confidence,
    string? Detail);

/// <summary>
/// The decode check before LIB_FILE_DONE (docs/pc-library-sync.md, "The sync"): decodes the first and last 2 s, and
/// places FFmpeg's frame 0 against the phone's: LIB_FILE carries the first second's energy as the phone decodes it, in
/// 10 ms windows (<see cref="Envelope"/>: the mean of x² over every sample of every channel in rate / 100 frames,
/// from frame 0). The PC's envelope is computed at every shift within ±50 ms (one frame apart, from a prefix sum) and
/// correlated with the phone's (Pearson, over the square roots); the best shift is the offset when the correlation is
/// high and the envelope moves enough to tell shifts apart.
/// <para>
/// A lossless format (FLAC, WAV, AIFF, ALAC) needs none of that: its decode is the phone's samples bit for bit, so once
/// the file is confirmed to decode and carry audio, frame 0 is placed at offset 0 without correlating — a silent or
/// flat first second can't leave it unplaced.
/// </para>
/// </summary>
public static class DecodeProbe
{
    /// <summary>How far the offset is searched, each way.</summary>
    public const int SearchMs = 50;

    /// <summary>The lowest correlation accepted.</summary>
    public const double MinCorrelation = 0.95;

    /// <summary>The least variation (std / mean of the RMS envelope) that can place a shift.</summary>
    public const double MinVariation = 0.05;

    private const int EdgeSeconds = 2;

    /// <summary>Runs the check on <paramref name="path"/> with <paramref name="phoneEnergy"/> (LIB_FILE's).</summary>
    public static DecodeProbeResult Run(string path, IReadOnlyList<float> phoneEnergy, IAudioFileDecoderFactory? factory = null)
    {
        factory ??= FfmpegDecoderFactory.Instance;
        int rate, channels;
        long frames;
        float[] head;
        try
        {
            using var d = factory.Open(path, 0);
            rate = d.SampleRate;
            channels = d.Channels;
            frames = d.Frames;
            if (rate <= 0 || channels <= 0) return new(DecodeProbeStatus.CantDecode, rate, channels, frames, 0, 0, "no rate or channels");
            if (frames <= 0) return new(DecodeProbeStatus.CantDecode, rate, channels, frames, 0, 0, "no audio");

            int edge = EdgeSeconds * rate;
            head = new float[edge * channels];
            int got = ReadFully(d, head, edge);
            if (got < Math.Min(edge, frames)) return new(DecodeProbeStatus.CantDecode, rate, channels, frames, 0, 0, $"the start decodes {got} of {Math.Min(edge, frames)} frames");
            if (got < edge) Array.Resize(ref head, got * channels);

            // A lossless decode is the phone's samples exactly (FLAC, WAV, AIFF, ALAC), so both decoders' frame 0 is
            // the same sample: no correlation is needed, and a silent or flat start can't hide the placement. The head
            // decoding is enough: the tail is never read (it's the expensive part for a whole library of FLACs).
            if (IsLossless(d))
                return new(DecodeProbeStatus.Ok, rate, channels, frames, 0, 1, null);

            long tailFrom = Math.Max(0, frames - edge);
            d.Seek(tailFrom);
            var tail = new float[edge * channels];
            long want = frames - tailFrom;
            int tailGot = ReadFully(d, tail, (int)want);
            if (tailGot < want) return new(DecodeProbeStatus.CantDecode, rate, channels, frames, 0, 0, $"the end decodes {tailGot} of {want} frames");
        }
        catch (Exception e) when (e is InvalidDataException or IOException or InvalidOperationException or DllNotFoundException or EntryPointNotFoundException)
        {
            return new(DecodeProbeStatus.CantDecode, 0, 0, 0, 0, 0, e.Message);
        }

        var (status, offset, confidence, detail) = FindOffset(head, channels, rate, phoneEnergy);
        return new(status, rate, channels, frames, offset, confidence, detail);
    }

    /// <summary>
    /// The 10 ms energy envelope of interleaved <paramref name="pcm"/>: per window of rate / 100 frames, the mean of x²
    /// over all its samples (every channel); at most <paramref name="windows"/> whole windows.
    /// </summary>
    public static float[] Envelope(ReadOnlySpan<float> pcm, int channels, int rate, int windows = 100)
    {
        int w = rate / 100;
        int n = Math.Min(windows, pcm.Length / channels / w);
        var env = new float[Math.Max(0, n)];
        for (int k = 0; k < n; k++)
        {
            double sum = 0;
            var s = pcm.Slice(k * w * channels, w * channels);
            foreach (float x in s) sum += (double)x * x;
            env[k] = (float)(sum / s.Length);
        }
        return env;
    }

    /// <summary>
    /// The shift of <paramref name="pcm"/> (the PC's decode from its frame 0) that best matches the phone's envelope:
    /// the phone's frame j is the PC's frame j + offset.
    /// </summary>
    public static (DecodeProbeStatus Status, long Offset, double Confidence, string? Detail) FindOffset(
        ReadOnlySpan<float> pcm, int channels, int rate, IReadOnlyList<float> phoneEnergy)
    {
        int w = rate / 100;
        int maxShift = rate * SearchMs / 1000;
        int frames = pcm.Length / channels;
        // The phone's windows the PC's audio covers at every shift.
        int n = Math.Min(phoneEnergy.Count, (frames - maxShift) / w);
        if (n < 10) return (DecodeProbeStatus.OffsetNotFound, 0, 0, $"{n} windows to compare");

        var phone = new double[n];
        double mean = 0;
        for (int k = 0; k < n; k++)
        {
            float e = phoneEnergy[k];
            phone[k] = float.IsFinite(e) && e > 0 ? Math.Sqrt(e) : 0;
            mean += phone[k];
        }
        mean /= n;
        double var = 0;
        foreach (double v in phone) var += (v - mean) * (v - mean);
        double std = Math.Sqrt(var / n);
        if (mean <= 1e-6) return (DecodeProbeStatus.OffsetNotFound, 0, 0, "the first second is silent");
        if (std / mean < MinVariation) return (DecodeProbeStatus.OffsetNotFound, 0, 0, "the first second is too even to place");

        // Energy per frame (all channels), as a prefix sum; frames before 0 are silence.
        var prefix = new double[frames + 1];
        for (int i = 0; i < frames; i++)
        {
            double e = 0;
            for (int c = 0; c < channels; c++) { double x = pcm[i * channels + c]; e += x * x; }
            prefix[i + 1] = prefix[i] + e;
        }
        double P(long i) => i <= 0 ? 0 : prefix[Math.Min(i, frames)];

        double best = double.NegativeInfinity;
        int bestShift = 0;
        var pc = new double[n];
        for (int d = -maxShift; d <= maxShift; d++)
        {
            double pm = 0;
            for (int k = 0; k < n; k++)
            {
                long a = d + (long)k * w;
                pc[k] = Math.Sqrt(Math.Max(0, (P(a + w) - P(a)) / ((double)w * channels)));
                pm += pc[k];
            }
            pm /= n;
            double cov = 0, pv = 0;
            for (int k = 0; k < n; k++)
            {
                double x = pc[k] - pm, y = phone[k] - mean;
                cov += x * y;
                pv += x * x;
            }
            double r = pv <= 0 ? 0 : cov / Math.Sqrt(pv * var);
            if (r > best) { best = r; bestShift = d; }
        }

        double confidence = Math.Clamp(best, 0, 1);
        if (Math.Abs(bestShift) == maxShift) return (DecodeProbeStatus.OffsetNotFound, 0, confidence, "the best match is at the edge of ±50 ms");
        if (best < MinCorrelation) return (DecodeProbeStatus.OffsetNotFound, 0, confidence, $"correlation {best:0.000}");
        return (DecodeProbeStatus.Ok, bestShift, confidence, null);
    }

    private static bool IsLossless(IAudioFileDecoder d) => d switch
    {
        FfmpegDecoder f => f.IsLossless,
        WavDecoder => true,
        _ => false,
    };

    private static int ReadFully(IAudioFileDecoder d, float[] dest, int frames)
    {
        int got = 0;
        while (got < frames)
        {
            int n = d.Read(dest.AsSpan(got * d.Channels), frames - got);
            if (n <= 0) break;
            got += n;
        }
        return got;
    }
}
