namespace PrismaticaBridge.Core.Dsp;

/// <summary>A filter type, in EqualizerAPO / AutoEq terms (the phone's <c>EqFilter.Type</c>).</summary>
public enum EqFilterType { Peak, LowShelf, HighShelf, LowPass, HighPass }

/// <summary>One band of a parametric EQ (the phone's <c>EqFilter</c>).</summary>
public sealed record EqFilter(EqFilterType Type, double Hz, double GainDb, double Q);

/// <summary>A headphone's correction curve: a preamp and its filters, in order (the phone's <c>EqProfile</c>).</summary>
public sealed record EqProfile(string Name, double PreampDb, IReadOnlyList<EqFilter> Filters);

/// <summary>
/// A biquad's coefficients, normalized by a0 (RBJ Audio EQ Cookbook): a port of the phone's <c>Biquad</c>
/// (ParametricEq.kt), shared by <see cref="ParametricEq"/> and <see cref="BridgeEffects"/>. Double precision.
/// </summary>
public sealed class Biquad
{
    public double B0 { get; }
    public double B1 { get; }
    public double B2 { get; }
    public double A1 { get; }
    public double A2 { get; }

    public Biquad(double b0, double b1, double b2, double a1, double a2)
    {
        B0 = b0; B1 = b1; B2 = b2; A1 = a1; A2 = a2;
    }

    /// <summary>
    /// <paramref name="f"/> at <paramref name="rate"/>, its gain scaled by <paramref name="strength"/> (0..1); null when it
    /// can't be applied there (at or past 0.49 × the rate; a pass filter at strength 0).
    /// </summary>
    public static Biquad? Of(EqFilter f, int rate, double strength = 1.0)
    {
        if (f.Hz >= rate * 0.49) return null;
        double gain = f.GainDb * strength;
        double a = Math.Pow(10.0, gain / 40);
        double w0 = 2 * Math.PI * f.Hz / rate;
        double cw = Math.Cos(w0);
        double alpha = Math.Sin(w0) / (2 * f.Q);
        double b0, b1, b2, a0, a1, a2;
        switch (f.Type)
        {
            case EqFilterType.Peak:
                b0 = 1 + alpha * a; b1 = -2 * cw; b2 = 1 - alpha * a;
                a0 = 1 + alpha / a; a1 = -2 * cw; a2 = 1 - alpha / a;
                break;
            case EqFilterType.LowShelf:
            {
                double s = 2 * Math.Sqrt(a) * alpha;
                b0 = a * ((a + 1) - (a - 1) * cw + s);
                b1 = 2 * a * ((a - 1) - (a + 1) * cw);
                b2 = a * ((a + 1) - (a - 1) * cw - s);
                a0 = (a + 1) + (a - 1) * cw + s;
                a1 = -2 * ((a - 1) + (a + 1) * cw);
                a2 = (a + 1) + (a - 1) * cw - s;
                break;
            }
            case EqFilterType.HighShelf:
            {
                double s = 2 * Math.Sqrt(a) * alpha;
                b0 = a * ((a + 1) + (a - 1) * cw + s);
                b1 = -2 * a * ((a - 1) + (a + 1) * cw);
                b2 = a * ((a + 1) + (a - 1) * cw - s);
                a0 = (a + 1) - (a - 1) * cw + s;
                a1 = 2 * ((a - 1) - (a + 1) * cw);
                a2 = (a + 1) - (a - 1) * cw - s;
                break;
            }
            case EqFilterType.LowPass:
                if (strength <= 0) return null;
                b0 = (1 - cw) / 2; b1 = 1 - cw; b2 = (1 - cw) / 2;
                a0 = 1 + alpha; a1 = -2 * cw; a2 = 1 - alpha;
                break;
            case EqFilterType.HighPass:
                if (strength <= 0) return null;
                b0 = (1 + cw) / 2; b1 = -(1 + cw); b2 = (1 + cw) / 2;
                a0 = 1 + alpha; a1 = -2 * cw; a2 = 1 - alpha;
                break;
            default:
                return null;
        }
        return new Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0);
    }

    /// <summary>One sample through the filter (transposed direct form II) with its state <paramref name="s1"/>, <paramref name="s2"/>.</summary>
    public double Process(double x, ref double s1, ref double s2)
    {
        double o = B0 * x + s1;
        s1 = B1 * x - A1 * o + s2;
        s2 = B2 * x - A2 * o;
        return o;
    }
}
