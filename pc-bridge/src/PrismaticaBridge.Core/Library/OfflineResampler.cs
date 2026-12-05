namespace PrismaticaBridge.Core.Library;

/// <summary>
/// The port of the phone's <c>Resampler</c> (playback/sing/Fft.kt), step for step: streaming sample-rate conversion by
/// windowed sinc (Kaiser, 32 zero crossings either side, from a finely sampled table), each output sample taken at its
/// exact time, polyphase for rational ratios. The offline aligner uses it as the phone's <c>AudioScratch</c> does, so
/// the 16 kHz audio aligned on the PC is the audio the phone would have sent. Feed it with <see cref="Push"/>, then
/// <see cref="Finish"/>.
/// </summary>
public sealed class OfflineResampler
{
    private const int MaxPhases = 4096;
    private const int Zeros = 32;
    private const int PerUnit = 512;
    private const double Beta = 8.0;

    private static readonly Lazy<double[]> Table = new(() =>
    {
        var t = new double[Zeros * PerUnit + 2];
        for (int i = 0; i < t.Length; i++)
        {
            double x = (double)i / PerUnit;
            if (x >= Zeros) { t[i] = 0.0; continue; }
            double sinc = x == 0.0 ? 1.0 : Math.Sin(Math.PI * x) / (Math.PI * x);
            double r = x / Zeros;
            t[i] = sinc * Bessel0(Beta * Math.Sqrt(1 - r * r)) / Bessel0(Beta);
        }
        return t;
    });

    private readonly int _channels;
    private readonly int _from;
    private readonly int _to;
    private readonly double _ratio;
    private readonly double _cutoff;
    private readonly int _reach;
    private readonly int _up;
    private readonly int _down;
    private readonly int _taps;
    private readonly float[][]? _phases;
    private float[] _buf = Array.Empty<float>();
    private int _bufFrames;
    private long _bufStart;
    private long _outIndex;
    private bool _ended;

    public OfflineResampler(int channels, int from, int to)
    {
        if (channels < 1) throw new ArgumentOutOfRangeException(nameof(channels));
        if (from <= 0 || to <= 0) throw new ArgumentOutOfRangeException(nameof(from));
        _channels = channels;
        _from = from;
        _to = to;
        _ratio = (double)from / to;
        _cutoff = Math.Min(1.0, (double)to / from);
        _reach = (int)(Zeros / _cutoff) + 1;
        int g = Gcd(from, to);
        _up = to / g;
        _down = from / g;
        _taps = 2 * _reach;
        if (_up is >= 1 and <= MaxPhases)
        {
            _phases = new float[_up][];
            for (int p = 0; p < _up; p++)
            {
                double frac = (double)p / _up;
                var h = new double[_taps];
                double sum = 0;
                for (int i = 0; i < _taps; i++)
                {
                    h[i] = Kernel((frac - (i - _reach + 1)) * _cutoff);
                }
                // Kotlin's DoubleArray.sum(): in order.
                for (int i = 0; i < _taps; i++) sum += h[i];
                var f = new float[_taps];
                for (int i = 0; i < _taps; i++) f[i] = (float)(h[i] / sum);
                _phases[p] = f;
            }
        }
    }

    /// <summary>Appends <paramref name="input"/> (interleaved, whole frames) and returns the output samples it completes.</summary>
    public float[] Push(float[] input)
    {
        if (_from == _to) return input;
        Append(input, input.Length / _channels);
        return Produce();
    }

    /// <summary>The rest of the output, once the input is over.</summary>
    public float[] Finish()
    {
        if (_from == _to) return Array.Empty<float>();
        _ended = true;
        return Produce();
    }

    /// <summary>A whole signal in one go.</summary>
    public static float[] Convert(float[] input, int channels, int from, int to)
    {
        var r = new OfflineResampler(channels, from, to);
        float[] a = r.Push(input);
        float[] b = r.Finish();
        var all = new float[a.Length + b.Length];
        a.CopyTo(all, 0);
        b.CopyTo(all, a.Length);
        return all;
    }

    private void Append(float[] input, int frames)
    {
        if (_bufFrames + frames > _buf.Length / _channels)
            Array.Resize(ref _buf, Math.Max(_buf.Length * 2, (_bufFrames + frames) * _channels));
        Array.Copy(input, 0, _buf, _bufFrames * _channels, frames * _channels);
        _bufFrames += frames;
    }

    private float[] Produce()
    {
        int channels = _channels;
        long totalIn = _bufStart + _bufFrames;
        var output = new List<float[]>();
        int count = 0;
        var block = new float[4096 * channels];
        int n = 0;
        while (true)
        {
            double t = _outIndex * _ratio;
            long last = (long)t + _reach;
            if (!_ended && last >= totalIn) break;
            if (_ended && t >= totalIn) break;
            long first = (_phases != null ? _outIndex * _down / _up : (long)t) - _reach + 1;
            if (_phases != null && first >= _bufStart && first + _taps <= totalIn)
            {
                // The usual case: all the taps are in hand.
                float[] h = _phases[(int)(_outIndex * _down % _up)];
                int baseAt = (int)((first - _bufStart) * channels);
                for (int ch = 0; ch < channels; ch++)
                {
                    float acc = 0f;
                    int at = baseAt + ch;
                    for (int i = 0; i < _taps; i++) { acc += _buf[at] * h[i]; at += channels; }
                    block[n * channels + ch] = acc;
                }
            }
            else
            {
                for (int ch = 0; ch < channels; ch++)
                {
                    // The song's very start or end (some taps fall outside it), or an awkward ratio.
                    double acc = 0.0;
                    double norm = 0.0;
                    long center = (long)t;
                    for (long k = center - _reach + 1; k <= center + _reach; k++)
                    {
                        if (k < 0 || k >= totalIn || k < _bufStart) continue;
                        double w = Kernel((t - k) * _cutoff);
                        if (w == 0.0) continue;
                        acc += _buf[(int)((k - _bufStart) * channels + ch)] * w;
                        norm += w;
                    }
                    block[n * channels + ch] = norm != 0.0 ? (float)(acc / norm) : 0f;
                }
            }
            n++; count++; _outIndex++;
            if (n == 4096) { output.Add((float[])block.Clone()); n = 0; }
        }
        if (n > 0) output.Add(block.AsSpan(0, n * channels).ToArray());
        // Keep only what later output samples still reach.
        long keepFrom = Math.Max((long)(_outIndex * _ratio) - _reach - 1, _bufStart);
        int drop = (int)(keepFrom - _bufStart);
        if (drop > 0)
        {
            Array.Copy(_buf, drop * channels, _buf, 0, (_bufFrames - drop) * channels);
            _bufFrames -= drop;
            _bufStart += drop;
        }
        var result = new float[count * channels];
        int pos = 0;
        foreach (float[] b in output) { b.CopyTo(result, pos); pos += b.Length; }
        return result;
    }

    private static int Gcd(int a, int b) => b == 0 ? a : Gcd(b, a % b);

    private static double Kernel(double x)
    {
        double a = Math.Abs(x) * PerUnit;
        int i = (int)a;
        if (i >= Zeros * PerUnit) return 0.0;
        double f = a - i;
        double[] table = Table.Value;
        return table[i] * (1 - f) + table[i + 1] * f;
    }

    private static double Bessel0(double x)
    {
        double sum = 1.0, term = 1.0;
        int k = 1;
        while (term > 1e-12 * sum) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; k++; }
        return sum;
    }
}

/// <summary>
/// The phone's 16-bit conversions and envelope (<c>AudioScratch.writeFloats</c>, <c>AlignRepair.rmsFrames</c>), so what the
/// PC aligns and the RMS it sends are what the phone would have made of the same audio.
/// </summary>
public static class OfflinePcm
{
    /// <summary>Samples in one 20 ms frame at 16 kHz (<c>AlignRepair.FRAME_SAMPLES</c>).</summary>
    public const int RmsFrameSamples = 320;

    /// <summary>A float sample as <c>AudioScratch</c> writes it: clamped, × 32767, rounded as Kotlin's <c>roundToInt</c>.</summary>
    public static short ToPcm16(float v)
    {
        float c = Math.Clamp(v, -1f, 1f) * 32767f;
        return (short)(int)MathF.Floor(c + 0.5f);
    }

    /// <summary>
    /// Stereo frames (interleaved) to mono 16-bit as <c>AudioScratch.writeFloats(…, channels = 1)</c>: (left + right) × 0.5.
    /// </summary>
    public static short[] StereoToMono16(ReadOnlySpan<float> stereo)
    {
        var out16 = new short[stereo.Length / 2];
        for (int i = 0; i < out16.Length; i++) out16[i] = ToPcm16((stereo[2 * i] + stereo[2 * i + 1]) * 0.5f);
        return out16;
    }

    /// <summary>
    /// The 20 ms RMS envelope of 16 kHz samples (as <c>AlignRepair.rmsFrames</c>: one value per whole 320-sample frame,
    /// sqrt(mean x²), a trailing partial frame left out).
    /// </summary>
    public static float[] RmsFrames(ReadOnlySpan<float> audio16k)
    {
        var acc = new RmsAccumulator();
        foreach (float x in audio16k) acc.Add(x);
        return acc.Frames.ToArray();
    }

    /// <summary><see cref="RmsFrames"/> fed a sample at a time (the audio is never held whole).</summary>
    public sealed class RmsAccumulator
    {
        private readonly List<float> _frames = new();
        private double _sum;
        private int _n;

        public IReadOnlyList<float> Frames => _frames;

        public void Add(float x)
        {
            // As the phone: the square in float, the sum in double.
            float sq = x * x;
            _sum += sq;
            if (++_n == RmsFrameSamples)
            {
                _frames.Add((float)Math.Sqrt(_sum / RmsFrameSamples));
                _sum = 0;
                _n = 0;
            }
        }

        /// <summary>A 16-bit sample, read back as the phone reads its scratch file (÷ 32768).</summary>
        public void Add(short s) => Add(s / 32768f);
    }
}
