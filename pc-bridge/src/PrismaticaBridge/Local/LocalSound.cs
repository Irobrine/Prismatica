using System.Text.Json;
using PrismaticaBridge.Core.Dsp;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Local;

// No WinForms here (nor in the rest of Local/): the tests compile these files themselves.

/// <summary>How a crossfade's two volumes cross: the phone's <c>CrossfadeCurve</c> (Settings.kt), by its enum name.</summary>
internal enum CrossfadeCurve
{
    EqualPower,
    Linear,
    SCurve,
    DjCut,
}

internal static class CrossfadeCurves
{
    /// <summary>The phone's name for a curve (LIB_SOUND's <c>crossfade.curve</c>); unknown: equal power.</summary>
    public static CrossfadeCurve Parse(string? name) => name switch
    {
        "LINEAR" => CrossfadeCurve.Linear,
        "S_CURVE" => CrossfadeCurve.SCurve,
        "DJ_CUT" => CrossfadeCurve.DjCut,
        _ => CrossfadeCurve.EqualPower,
    };

    /// <summary>The (incoming, outgoing) volumes at <paramref name="p"/> (0 … 1) of the way through the blend, as the phone's <c>gains</c>.</summary>
    public static (float In, float Out) Gains(CrossfadeCurve curve, float p)
    {
        float x = Math.Clamp(float.IsNaN(p) ? 0f : p, 0f, 1f);
        switch (curve)
        {
            case CrossfadeCurve.Linear:
                return (x, 1f - x);
            case CrossfadeCurve.SCurve:
                float s = x * x * (3 - 2 * x);
                return (s, 1f - s);
            case CrossfadeCurve.DjCut:
                float d = Math.Clamp((x - 0.42f) / 0.16f, 0f, 1f);
                return ((float)Math.Sin(d * Math.PI / 2), (float)Math.Cos(d * Math.PI / 2));
            default:
                return ((float)Math.Sin(x * Math.PI / 2), (float)Math.Cos(x * Math.PI / 2));
        }
    }
}

/// <summary>
/// The phone's sound settings as the PC's player uses them (LIB_SOUND's JSON, <c>PcSoundJson</c> on the phone, schema 1).
/// Anything missing or unreadable keeps its default; the player's defaults with no LIB_SOUND yet are the phone's own
/// defaults (normalization on at −14 LUFS, no crossfade, no skip silence, normal speed).
/// </summary>
internal sealed record LocalSound
{
    public bool Normalize { get; init; } = true;
    public float TargetLufs { get; init; } = -14f;
    public bool NormalizeAlbums { get; init; }
    public bool Crossfade { get; init; }
    public float CrossfadeSeconds { get; init; } = 6f;
    public CrossfadeCurve Curve { get; init; } = CrossfadeCurve.EqualPower;
    public bool SkipSilence { get; init; }
    public float Speed { get; init; } = 1f;
    public float Pitch { get; init; } = 1f;
    /// <summary>The EQ as the bridge's PCM version takes it, or null (none sent).</summary>
    public EqFx? Eq { get; init; }
    /// <summary>Prism Spatial's amount (0: off).</summary>
    public float Spatial { get; init; }

    public static readonly LocalSound Default = new();

    /// <summary>Reads LIB_SOUND's JSON (null or broken: the defaults).</summary>
    public static LocalSound Parse(string? json)
    {
        if (string.IsNullOrWhiteSpace(json)) return Default;
        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return Default;
            var s = Default;
            if (Obj(root, "normalization") is { } n)
                s = s with
                {
                    Normalize = Bool(n, "on") ?? s.Normalize,
                    TargetLufs = Float(n, "targetLufs") ?? s.TargetLufs,
                    NormalizeAlbums = Bool(n, "albums") ?? s.NormalizeAlbums,
                };
            if (Obj(root, "crossfade") is { } c)
                s = s with
                {
                    Crossfade = Bool(c, "on") ?? s.Crossfade,
                    CrossfadeSeconds = Math.Clamp(Float(c, "seconds") ?? s.CrossfadeSeconds, 0f, 30f),
                    Curve = CrossfadeCurves.Parse(Str(c, "curve")),
                };
            if (Obj(root, "skipSilence") is { } k) s = s with { SkipSilence = Bool(k, "songs") ?? s.SkipSilence };
            if (Float(root, "speed") is { } speed && speed > 0f && float.IsFinite(speed)) s = s with { Speed = Math.Clamp(speed, 0.25f, 4f) };
            if (Float(root, "pitch") is { } pitch && pitch > 0f && float.IsFinite(pitch)) s = s with { Pitch = Math.Clamp(pitch, 0.25f, 4f) };
            if (Obj(root, "spatial") is { } sp)
                s = s with { Spatial = Bool(sp, "on") == true ? Math.Clamp(Float(sp, "amount") ?? 1f, 0f, 1f) : 0f };
            if (Obj(root, "eq") is { } eq)
            {
                var bands = new List<float>();
                if (eq.TryGetProperty("bands", out var b) && b.ValueKind == JsonValueKind.Array)
                    foreach (var v in b.EnumerateArray())
                        if (v.ValueKind == JsonValueKind.Number) bands.Add((float)v.GetDouble());
                s = s with
                {
                    Eq = new EqFx(Bool(eq, "on") ?? false, Float(eq, "preampDb") ?? 0f, bands,
                        Float(eq, "bassBoost") ?? 0f, Float(eq, "loudnessGainMb") ?? 0f),
                };
            }
            return s;
        }
        catch (JsonException)
        {
            return Default;
        }
    }

    private static JsonElement? Obj(JsonElement e, string name) =>
        e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Object ? v : null;

    private static bool? Bool(JsonElement e, string name) =>
        e.TryGetProperty(name, out var v) && v.ValueKind is JsonValueKind.True or JsonValueKind.False ? v.GetBoolean() : null;

    private static float? Float(JsonElement e, string name) =>
        e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.Number ? (float)v.GetDouble() : null;

    private static string? Str(JsonElement e, string name) =>
        e.TryGetProperty(name, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;
}

/// <summary>Normalization on the stored loudness (the phone's <c>gainFor</c>, <see cref="GainFor"/>).</summary>
internal static class LocalLoudness
{
    /// <summary>
    /// The song gain (dB) for <paramref name="track"/>: 0 with normalization off or the loudness unknown; album mode
    /// uses the album's figures when the track has them.
    /// </summary>
    public static float GainDb(LocalTrack track, LocalSound sound)
    {
        if (!sound.Normalize) return 0f;
        bool album = sound.NormalizeAlbums && float.IsFinite(track.AlbumLufs);
        float lufs = album ? track.AlbumLufs : track.Lufs;
        float peak = album ? track.AlbumPeakDb : track.PeakDb;
        if (!float.IsFinite(lufs)) return 0f;
        return GainFor.Compute(sound.TargetLufs, lufs, float.IsFinite(peak) ? peak : null);
    }

    /// <summary>
    /// An album's loudness from its songs' (an energy average of the measured ones, NaN with none) and its peak (the
    /// loudest, NaN with none).
    /// </summary>
    public static (float Lufs, float PeakDb) Album(IEnumerable<(float Lufs, float PeakDb)> songs)
    {
        double energy = 0;
        int n = 0;
        float peak = float.NaN;
        foreach (var (lufs, p) in songs)
        {
            if (float.IsFinite(lufs))
            {
                energy += Math.Pow(10, lufs / 10.0);
                n++;
            }
            if (float.IsFinite(p) && (float.IsNaN(peak) || p > peak)) peak = p;
        }
        return (n == 0 ? float.NaN : (float)(10 * Math.Log10(energy / n)), peak);
    }
}
