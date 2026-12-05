namespace PrismaticaBridge.Core.Dsp;

/// <summary>
/// Headphone correction: a literal port of the phone's <c>ParametricEqProcessor</c>. A profile's filters, in double
/// precision, on every channel; a new setting (any <see cref="SetProfile"/> call, even with the same values) crossfades
/// in over 20 ms against what played; after a <see cref="Flush"/> the first buffer fades in from "no EQ". With no
/// profile and no fade running, a buffer passes straight through.
/// </summary>
/// <remarks>
/// Lifecycle as Media3's: <see cref="Configure"/> → <see cref="Flush"/> → <see cref="Process(ReadOnlySpan{short}, Span{short})"/>
/// per buffer. The setting is read at the start of each buffer. Input and output may be the same span.
/// </remarks>
public sealed class ParametricEq
{
    private sealed class Setting
    {
        public readonly EqProfile? Profile;
        public readonly double Strength;
        public Setting(EqProfile? profile, double strength) { Profile = profile; Strength = strength; }
    }

    private volatile Setting _wanted = new(null, 1.0);
    private Setting? _applied;
    private int _rate = 48_000;
    private int _channels = 2;
    private Chain? _chain;
    private Chain? _fading;
    private int _fadeLeft;
    private int _fadeLength = 1;

    /// <summary>The profile asked for, or null.</summary>
    public EqProfile? Active => _wanted.Profile;

    /// <summary>Sets the correction (<paramref name="profile"/> null = none) at <paramref name="strength"/> 0..1. Any thread.</summary>
    public void SetProfile(EqProfile? profile, float strength) =>
        _wanted = new Setting(profile, Math.Clamp(strength, 0f, 1f));

    public void Configure(int sampleRate, int channels)
    {
        _rate = sampleRate;
        _channels = channels;
        _fadeLength = Math.Max(PcmMath.RoundToInt(sampleRate * 0.02), 1);
        _applied = null;
        _chain = null;
        _fading = null;
    }

    /// <summary>A seek: the filters' memory goes, the profile stays (and fades in again).</summary>
    public void Flush()
    {
        _applied = null;
        _chain = null;
        _fading = null;
        _fadeLeft = 0;
    }

    public void Reset() => Flush();

    private sealed class Chain
    {
        private readonly double _gain;
        private readonly Biquad[] _filters;
        private readonly double[][] _z1;
        private readonly double[][] _z2;
        public readonly bool Empty;

        public Chain(Setting setting, int rate, int channels)
        {
            _gain = Math.Pow(10.0, (setting.Profile?.PreampDb ?? 0.0) * setting.Strength / 20);
            var list = new List<Biquad>();
            if (setting.Profile != null)
                foreach (var f in setting.Profile.Filters)
                    if (Biquad.Of(f, rate, setting.Strength) is { } b) list.Add(b);
            _filters = list.ToArray();
            _z1 = new double[channels][];
            _z2 = new double[channels][];
            for (int c = 0; c < channels; c++) { _z1[c] = new double[_filters.Length]; _z2[c] = new double[_filters.Length]; }
            Empty = _filters.Length == 0 && _gain == 1.0;
        }

        public double Process(double x, int ch)
        {
            double y = x * _gain;
            var s1 = _z1[ch]; var s2 = _z2[ch];
            for (int k = 0; k < _filters.Length; k++)
            {
                var f = _filters[k];
                double o = f.B0 * y + s1[k];
                s1[k] = f.B1 * y - f.A1 * o + s2[k];
                s2[k] = f.B2 * y - f.A2 * o;
                y = o;
            }
            return y;
        }
    }

    /// <summary>16-bit interleaved, as the phone's chain runs it (the tested path).</summary>
    public void Process(ReadOnlySpan<short> input, Span<short> output) => Run(input, output, default, default, false);

    /// <summary>Float interleaved (the phone's float path: the same math, no 16-bit rounding).</summary>
    public void Process(ReadOnlySpan<float> input, Span<float> output) => Run(default, default, input, output, true);

    private void Run(ReadOnlySpan<short> si, Span<short> so, ReadOnlySpan<float> fi, Span<float> fo, bool isFloat)
    {
        int samples = isFloat ? fi.Length : si.Length;
        if (samples == 0) return;
        var want = _wanted;
        if (!ReferenceEquals(want, _applied))
        {
            var next = new Chain(want, _rate, _channels);
            _fading = _chain ?? new Chain(new Setting(null, 1.0), _rate, _channels);
            _chain = next;
            _fadeLeft = _fadeLength;
            _applied = want;
        }
        var current = _chain;
        if (_fadeLeft <= 0 && (current == null || current.Empty))
        {
            if (isFloat) fi.CopyTo(fo); else si.CopyTo(so);
            return;
        }
        int frames = samples / _channels;
        int i = 0;
        for (int f = 0; f < frames; f++)
        {
            double fade = _fadeLeft > 0 ? (double)_fadeLeft / _fadeLength : 0.0;
            for (int ch = 0; ch < _channels; ch++, i++)
            {
                double x = isFloat ? fi[i] : si[i] / 32768.0;
                double y = current!.Process(x, ch);
                var old = _fading;
                if (fade > 0 && old != null) y = y * (1 - fade) + old.Process(x, ch) * fade;
                if (isFloat) fo[i] = (float)y;
                else so[i] = PcmMath.ToShort(y, 32767.0);
            }
            if (_fadeLeft > 0 && --_fadeLeft == 0) _fading = null;
        }
    }
}
