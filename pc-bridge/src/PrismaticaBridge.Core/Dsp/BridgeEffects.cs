namespace PrismaticaBridge.Core.Dsp;

/// <summary>
/// The phone's equalizer settings as the bridge's effects use them (the fields of <c>EqSettings</c> that change the
/// sound). Value equality, bands included, as the Kotlin data class.
/// </summary>
public sealed class BridgeEqSettings : IEquatable<BridgeEqSettings>
{
    public bool Enabled { get; init; }
    /// <summary>Gains in dB for the 10 ISO bands (31 Hz … 16 kHz).</summary>
    public IReadOnlyList<float> Bands { get; init; } = new float[10];
    /// <summary>0..1000.</summary>
    public int BassBoost { get; init; }
    /// <summary>Millibels.</summary>
    public int LoudnessGainMb { get; init; }
    public float PreampDb { get; init; }

    /// <summary>Whether these ask for any processing (the phone's <c>BridgeEffectsProcessor.asks</c>).</summary>
    public bool Asks => Enabled && (PreampDb != 0f || Bands.Any(b => b != 0f) || BassBoost > 0 || LoudnessGainMb > 0);

    public bool Equals(BridgeEqSettings? o) =>
        o is not null && Enabled == o.Enabled && BassBoost == o.BassBoost && LoudnessGainMb == o.LoudnessGainMb &&
        PreampDb.Equals(o.PreampDb) && Bands.SequenceEqual(o.Bands);

    public override bool Equals(object? obj) => Equals(obj as BridgeEqSettings);

    public override int GetHashCode()
    {
        var h = new HashCode();
        h.Add(Enabled); h.Add(BassBoost); h.Add(LoudnessGainMb); h.Add(PreampDb);
        foreach (var b in Bands) h.Add(b);
        return h.ToHashCode();
    }
}

/// <summary>
/// The phone's equalizer, bass boost and loudness boost in the PCM: a literal port of <c>BridgeEffectsProcessor</c>.
/// The 10 bands as peaking filters (Q 1.41, the non-zero ones, in band order), bass boost as a 100 Hz low shelf, preamp
/// and loudness as gain before them, then a 10:1 limiter above 0.891 (instant attack, 60 ms release) on each frame's
/// loudest channel. Double precision; 16-bit output scaled by 32768 (not 32767).
/// </summary>
/// <remarks>
/// Lifecycle: <see cref="Configure"/> → <see cref="Flush"/> → <see cref="Process(ReadOnlySpan{short}, Span{short})"/>.
/// <see cref="Settings"/> and <see cref="Routing"/> are read at the start of each buffer: new settings with as many
/// filters keep the filters' state, a different count starts it at 0; off passes through (and starts afresh next time).
/// Input and output may be the same span.
/// </remarks>
public sealed class BridgeEffects
{
    private static readonly float[] Frequencies = { 31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f };
    private const double BandQ = 1.41;
    private const double BassHz = 100.0;
    private const double BassMaxDb = 12.0;
    private const double Threshold = 0.891;
    private const double Ratio = 10.0;
    private const double ReleaseS = 0.06;

    private int _rate = 48_000;
    private int _channels = 2;
    private BridgeEqSettings? _applied;
    private Biquad[] _filters = Array.Empty<Biquad>();
    private double _gain = 1.0;
    private double[][] _z1 = { Array.Empty<double>(), Array.Empty<double>() };
    private double[][] _z2 = { Array.Empty<double>(), Array.Empty<double>() };
    private double _limit = 1.0;
    private double _release;
    private double[] _frame = new double[2];

    /// <summary>The settings now (read at each buffer's start).</summary>
    public BridgeEqSettings Settings { get; set; } = new();

    /// <summary>Whether the effects apply at all (the phone: the sound goes to the PC).</summary>
    public bool Routing { get; set; } = true;

    public void Configure(int sampleRate, int channels)
    {
        _rate = sampleRate;
        _channels = channels;
        _release = Math.Exp(-1.0 / (ReleaseS * sampleRate));
        _frame = new double[channels];
        _applied = null;
    }

    public void Flush()
    {
        foreach (var z in _z1) Array.Clear(z);
        foreach (var z in _z2) Array.Clear(z);
        _limit = 1.0;
    }

    public void Reset()
    {
        _applied = null;
        _filters = Array.Empty<Biquad>();
        _limit = 1.0;
    }

    private void Build(BridgeEqSettings s)
    {
        var list = new List<Biquad>();
        for (int i = 0; i < Frequencies.Length; i++)
        {
            double db = i < s.Bands.Count ? s.Bands[i] : 0f;
            if (db != 0.0 && Biquad.Of(new EqFilter(EqFilterType.Peak, Frequencies[i], db, BandQ), _rate) is { } b) list.Add(b);
        }
        if (s.BassBoost > 0 &&
            Biquad.Of(new EqFilter(EqFilterType.LowShelf, BassHz, Math.Clamp(s.BassBoost, 0, 1000) / 1000.0 * BassMaxDb, 0.7), _rate) is { } bass)
            list.Add(bass);
        bool keep = _filters.Length == list.Count && _applied != null;
        _filters = list.ToArray();
        if (!keep)
        {
            _z1 = new double[_channels][];
            _z2 = new double[_channels][];
            for (int c = 0; c < _channels; c++) { _z1[c] = new double[_filters.Length]; _z2[c] = new double[_filters.Length]; }
        }
        // Float sum (preampDb + mB/100f), then double: as the phone.
        float db2 = s.PreampDb + Math.Max(s.LoudnessGainMb, 0) / 100f;
        _gain = Math.Pow(10.0, db2 / 20.0);
        _applied = s;
    }

    /// <summary>16-bit interleaved (the tested path).</summary>
    public void Process(ReadOnlySpan<short> input, Span<short> output) => Run(input, output, default, default, false);

    /// <summary>Float interleaved (the phone's float path).</summary>
    public void Process(ReadOnlySpan<float> input, Span<float> output) => Run(default, default, input, output, true);

    private void Run(ReadOnlySpan<short> si, Span<short> so, ReadOnlySpan<float> fi, Span<float> fo, bool isFloat)
    {
        int samples = isFloat ? fi.Length : si.Length;
        if (samples == 0) return;
        var s = Settings;
        if (!Routing || !s.Asks)
        {
            _applied = null;
            if (isFloat) fi.CopyTo(fo); else si.CopyTo(so);
            return;
        }
        if (!s.Equals(_applied)) Build(s);
        int frames = samples / _channels;
        var frame = _frame;
        int i = 0;
        for (int f = 0; f < frames; f++)
        {
            double peak = 0.0;
            for (int ch = 0; ch < _channels; ch++)
            {
                double y = (isFloat ? fi[i + ch] : si[i + ch] / 32768.0) * _gain;
                var s1 = _z1[ch]; var s2 = _z2[ch];
                for (int k = 0; k < _filters.Length; k++)
                {
                    var b = _filters[k];
                    double o = b.B0 * y + s1[k];
                    s1[k] = b.B1 * y - b.A1 * o + s2[k];
                    s2[k] = b.B2 * y - b.A2 * o;
                    y = o;
                }
                frame[ch] = y;
                peak = Math.Max(peak, Math.Abs(y));
            }
            double want = peak > Threshold ? (Threshold + (peak - Threshold) / Ratio) / peak : 1.0;
            _limit = want < _limit ? want : want - (want - _limit) * _release;
            for (int ch = 0; ch < _channels; ch++, i++)
            {
                double y = frame[ch] * _limit;
                if (isFloat) fo[i] = (float)y;
                else so[i] = PcmMath.ToShort(y, 32768.0);
            }
        }
    }
}
