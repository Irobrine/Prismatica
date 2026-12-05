namespace PrismaticaBridge.Core.Dsp;

/// <summary>
/// The JVM's arithmetic the phone's processors rely on, so their C# ports come out the same
/// (docs/pc-library-sync.md, "Render streams"; the golden fixtures in pc-bridge/tests/fixtures/dsp).
/// </summary>
/// <remarks>
/// .NET never contracts <c>a * b + c</c> into a fused multiply-add on its own, and float arithmetic is done in single
/// precision (SSE), as on the JVM; the ports keep the phone's operation order and types (float vs double) for that.
/// </remarks>
internal static class PcmMath
{
    /// <summary>Kotlin's <c>Float.roundToInt()</c> (Java's <c>Math.round(float)</c>): halves up, so −2.5 → −2; saturating.</summary>
    public static int RoundToInt(float x)
    {
        if (float.IsNaN(x)) return 0;
        // float + 0.5 is exact in double for every float that isn't already an integer-valued huge number.
        double r = Math.Floor((double)x + 0.5);
        return r >= int.MaxValue ? int.MaxValue : r <= int.MinValue ? int.MinValue : (int)r;
    }

    /// <summary>Kotlin's <c>Double.roundToInt()</c> (Java's <c>Math.round(double)</c>): halves up, exact; saturating.</summary>
    public static int RoundToInt(double x)
    {
        if (double.IsNaN(x)) return 0;
        double f = Math.Floor(x);
        // x − floor(x) is exact, so the tie is decided exactly (x + 0.5 could round up a value just under a half).
        double r = x - f >= 0.5 ? f + 1 : f;
        return r >= int.MaxValue ? int.MaxValue : r <= int.MinValue ? int.MinValue : (int)r;
    }

    /// <summary>Java's <c>Math.round(double)</c> as a long (Sonic).</summary>
    public static long RoundToLong(double x)
    {
        if (double.IsNaN(x)) return 0;
        double f = Math.Floor(x);
        double r = x - f >= 0.5 ? f + 1 : f;
        return r >= long.MaxValue ? long.MaxValue : r <= long.MinValue ? long.MinValue : (long)r;
    }

    /// <summary>Kotlin's <c>kotlin.math.exp(Float)</c>: the double exp, rounded to float.</summary>
    public static float ExpF(float x) => (float)Math.Exp(x);

    /// <summary>Kotlin's <c>Float.pow(Float)</c>: <c>Math.pow</c> in double, rounded to float.</summary>
    public static float PowF(float b, float e) => (float)Math.Pow(b, e);

    /// <summary>A short as the clamped 16-bit sample <c>round(y × scale)</c>.</summary>
    public static short ToShort(float y, float scale) => (short)Math.Clamp(RoundToInt(y * scale), short.MinValue, short.MaxValue);

    public static short ToShort(double y, double scale) => (short)Math.Clamp(RoundToInt(y * scale), short.MinValue, short.MaxValue);
}
