namespace PrismaticaBridge.Core;

/// <summary>
/// The volume slider's taper. The slider (0–100 %) is perceptual: the app's session volume (a linear amplitude scalar,
/// what the Volume Mixer shows) is the slider cubed, so the low end, where listening levels are, gets most of the
/// slider's travel (37 % ≈ 0.05).
/// </summary>
public static class VolumeCurve
{
    /// <summary>A fresh install's slider position.</summary>
    public const int DefaultPercent = 40;

    /// <summary>The session volume scalar (0..1) for a slider position (0..100).</summary>
    public static float ToScalar(int percent)
    {
        double p = Math.Clamp(percent, 0, 100) / 100.0;
        return (float)(p * p * p);
    }

    /// <summary>The slider position (0..100) for a session volume scalar, the inverse of <see cref="ToScalar"/>.</summary>
    public static int ToPercent(float scalar)
    {
        if (!float.IsFinite(scalar)) return DefaultPercent;
        return (int)Math.Round(Math.Cbrt(Math.Clamp(scalar, 0f, 1f)) * 100);
    }

    /// <summary>
    /// The slider position from settings: the saved one when there is one; otherwise one migrated from the old setting,
    /// which stored the session scalar itself (the slider was linear), so the loudness stays as it was; otherwise the
    /// default.
    /// </summary>
    public static int FromSettings(int? savedPercent, float? legacyScalar)
    {
        if (savedPercent is { } p) return Math.Clamp(p, 0, 100);
        if (legacyScalar is { } v && float.IsFinite(v)) return ToPercent(v);
        return DefaultPercent;
    }
}
