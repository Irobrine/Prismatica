namespace PrismaticaBridge.Core.Dsp;

/// <summary>
/// The song gain normalization gives a song (dB): a port of the phone's <c>NormalizerProcessor.gainFor</c>, on the
/// song's stored LUFS and peak (album mode: the album's figures).
/// </summary>
public static class GainFor
{
    /// <summary>The limiter's ceiling (dBFS): 0.89, as <see cref="Normalizer"/> has it.</summary>
    private const float CeilingDb = -1f;
    /// <summary>How much the limiter may take off a lifted song's peaks.</summary>
    private const float LimitedDb = 6f;
    /// <summary>At most this much up or down.</summary>
    private const float MaxLiftDb = 20f;
    private const float MaxCutDb = 24f;

    /// <summary>
    /// The gain (dB) that brings a song measured at <paramref name="lufs"/> to <paramref name="target"/>;
    /// <paramref name="peakDb"/>: its loudest sample (dBFS), null when unknown. Lifted as far as its peaks have room
    /// (up to the −1 dB ceiling) plus 6 dB the limiter may take; cut by at most 24 dB, lifted by at most 20 dB.
    /// </summary>
    public static float Compute(float target, float lufs, float? peakDb = null)
    {
        float want = target - lufs;
        if (want <= 0f) return Math.Max(want, -MaxCutDb);
        float room = peakDb is { } p ? CeilingDb - p + LimitedDb : LimitedDb;
        return Math.Max(Math.Min(Math.Min(want, room), MaxLiftDb), 0f);
    }

    /// <summary>A slider's place (0 … 1) as a volume, squared (the phone's <c>NormalizerProcessor.volumeFor</c>).</summary>
    public static float VolumeFor(float slider)
    {
        float s = Math.Clamp(slider, 0f, 1f);
        return s * s;
    }
}
