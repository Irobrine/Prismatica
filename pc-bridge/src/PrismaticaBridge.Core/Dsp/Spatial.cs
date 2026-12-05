namespace PrismaticaBridge.Core.Dsp;

/// <summary>
/// Prism Spatial: a literal port of the phone's <c>SpatialAudioProcessor</c> (mid/side widening, head-shadow
/// crossfeed, early reflections, a decorrelated room tail, loudness matched, soft clip above 0.9). Stereo only.
/// Single precision. The amount glides per frame (50 ms); a new instance starts at 0 wet, so even a constant amount
/// fades in. Once a buffer starts with amount 0 and wet under 1e-4 it passes straight through.
/// </summary>
/// <remarks>
/// Lifecycle: <see cref="Configure"/> (returns false for anything but stereo: the processor is then inactive and
/// copies) → <see cref="Flush"/> → <see cref="Process(ReadOnlySpan{short}, Span{short})"/>. A flush clears the delay
/// lines, filters and reverb but keeps wet. Input and output may be the same span.
/// </remarks>
public sealed class Spatial
{
    private volatile float _target;
    private float _wet;
    private int _rate = 48_000;
    private bool _active = true;

    private float _sideLp;
    private float _bassA;

    private float[] _xfDelay = Array.Empty<float>();
    private int _xfPos;
    private int _xfLen = 1;
    private float _lpL, _lpR, _lpA;

    private float[] _hist = Array.Empty<float>();
    private int _histPos;
    private static readonly float[] TapMs = { 7.1f, 11.3f, 17.9f, 23.4f, 31.7f, 41.2f, 53.9f };
    private static readonly float[] TapGain = { 0.42f, 0.36f, 0.30f, 0.25f, 0.20f, 0.16f, 0.12f };
    private int[] _taps = Array.Empty<int>();
    private float _refLp;
    private float _refA;

    private static readonly float[] CombMs = { 29.7f, 37.1f, 41.1f, 43.7f };
    private const float SpreadMs = 0.52f;
    private float[][] _combs = Array.Empty<float[]>();
    private int[] _combPos = Array.Empty<int>();
    private float[] _combDamp = Array.Empty<float>();
    private static readonly float[] ApMs = { 5.0f, 1.7f };
    private float[][] _aps = Array.Empty<float[]>();
    private int[] _apPos = Array.Empty<int>();

    /// <summary>Whether it's doing anything (or about to).</summary>
    public bool Engaged => _wet > 0.01f || _target > 0f;

    /// <summary>On or off and how much (0..1). Any thread; read per frame through the glide.</summary>
    public void SetAmount(bool enabled, float amount) => _target = enabled ? Math.Clamp(amount, 0f, 1f) : 0f;

    /// <summary>False (inactive, a plain copy) unless stereo.</summary>
    public bool Configure(int sampleRate, int channels)
    {
        _active = channels == 2;
        if (!_active) return false;
        _rate = sampleRate;
        _xfLen = Math.Max(PcmMath.RoundToInt(sampleRate * 0.00027f), 1);
        _lpA = OnePole(sampleRate, 700f);
        _refA = OnePole(sampleRate, 4500f);
        _bassA = OnePole(sampleRate, 180f);
        _taps = new int[TapMs.Length];
        for (int i = 0; i < _taps.Length; i++) _taps[i] = PcmMath.RoundToInt(TapMs[i] / 1000f * sampleRate);
        _combs = new float[CombMs.Length * 2][];
        for (int i = 0; i < _combs.Length; i++)
        {
            float ms = CombMs[i % CombMs.Length] + (i >= CombMs.Length ? SpreadMs : 0f);
            _combs[i] = new float[Math.Max(PcmMath.RoundToInt(ms / 1000f * sampleRate), 1)];
        }
        _aps = new float[ApMs.Length * 2][];
        for (int i = 0; i < _aps.Length; i++)
        {
            float ms = ApMs[i % ApMs.Length] * (i >= ApMs.Length ? 1.13f : 1f);
            _aps[i] = new float[Math.Max(PcmMath.RoundToInt(ms / 1000f * sampleRate), 1)];
        }
        ClearState();
        return true;
    }

    private static float OnePole(int sr, float hz) => (float)Math.Exp(-2.0 * Math.PI * hz / sr);

    private void ClearState()
    {
        _xfDelay = new float[_xfLen * 2];
        _xfPos = 0;
        int maxTap = 0;
        foreach (var t in _taps) maxTap = Math.Max(maxTap, t);
        _hist = new float[maxTap + 1];
        _histPos = 0;
        foreach (var c in _combs) Array.Clear(c);
        _combPos = new int[_combs.Length];
        _combDamp = new float[_combs.Length];
        foreach (var a in _aps) Array.Clear(a);
        _apPos = new int[_aps.Length];
        _lpL = 0f; _lpR = 0f; _refLp = 0f; _sideLp = 0f;
    }

    public void Flush() => ClearState();

    public void Reset()
    {
        ClearState();
        _wet = 0f;
    }

    private float Reverb(int ear, float input)
    {
        float sum = 0f;
        int n = CombMs.Length;
        int b = ear * n;
        for (int k = b; k < b + n; k++)
        {
            var buf = _combs[k];
            int p = _combPos[k];
            float y = buf[p];
            _combDamp[k] = y + (_combDamp[k] - y) * 0.3f;
            buf[p] = input + _combDamp[k] * 0.80f;
            _combPos[k] = p + 1 == buf.Length ? 0 : p + 1;
            sum += y;
        }
        float x = sum * 0.25f;
        int apBase = ear * ApMs.Length;
        for (int k = apBase; k < apBase + ApMs.Length; k++)
        {
            var buf = _aps[k];
            int p = _apPos[k];
            float d = buf[p];
            float v = x + d * 0.5f;
            buf[p] = v;
            x = d - v * 0.5f;
            _apPos[k] = p + 1 == buf.Length ? 0 : p + 1;
        }
        return x;
    }

    private static float Soft(float x)
    {
        float a = Math.Abs(x);
        if (a <= 0.9f) return x;
        float over = a - 0.9f;
        float y = 0.9f + over / (1f + over * 10f);
        return x < 0 ? -y : y;
    }

    /// <summary>16-bit interleaved stereo (the tested path).</summary>
    public void Process(ReadOnlySpan<short> input, Span<short> output) => Run(input, output, default, default, false);

    /// <summary>Float interleaved stereo (the phone's float path).</summary>
    public void Process(ReadOnlySpan<float> input, Span<float> output) => Run(default, default, input, output, true);

    private void Run(ReadOnlySpan<short> si, Span<short> so, ReadOnlySpan<float> fi, Span<float> fo, bool isFloat)
    {
        int samples = isFloat ? fi.Length : si.Length;
        if (samples == 0) return;
        float goal = _target;
        if (!_active || (goal == 0f && _wet < 1e-4f))
        {
            if (_active) _wet = 0f;
            if (isFloat) fi.CopyTo(fo); else si.CopyTo(so);
            return;
        }
        float glide = 1f - PcmMath.ExpF(-1f / (0.05f * _rate));
        int frames = samples / 2;
        for (int f = 0; f < frames; f++)
        {
            _wet += (goal - _wet) * glide;
            float l, r;
            if (isFloat) { l = fi[2 * f]; r = fi[2 * f + 1]; }
            else { l = si[2 * f] / 32768f; r = si[2 * f + 1] / 32768f; }
            float w = _wet;

            float mid = (l + r) * 0.5f;
            float side = (l - r) * 0.5f;
            _sideLp = side + (_sideLp - side) * _bassA;
            float wide = _sideLp + (side - _sideLp) * (1f + 1.4f * w);
            float oL = mid + wide;
            float oR = mid - wide;

            _lpL = l + (_lpL - l) * _lpA;
            _lpR = r + (_lpR - r) * _lpA;
            int i = _xfPos * 2;
            float dl = _xfDelay[i];
            float dr = _xfDelay[i + 1];
            _xfDelay[i] = _lpL;
            _xfDelay[i + 1] = _lpR;
            _xfPos = (_xfPos + 1) % _xfLen;
            oL += dr * 0.18f * w;
            oR += dl * 0.18f * w;

            _refLp = mid + (_refLp - mid) * _refA;
            _hist[_histPos] = _refLp;
            float el = 0f, er = 0f;
            for (int t = 0; t < _taps.Length; t++)
            {
                int p = _histPos - _taps[t];
                if (p < 0) p += _hist.Length;
                float v = _hist[p] * TapGain[t];
                if (t % 2 == 0) { el += v; er -= v * 0.35f; } else { er += v; el -= v * 0.35f; }
            }
            _histPos = (_histPos + 1) % _hist.Length;
            oL += el * 0.5f * w;
            oR += er * 0.5f * w;

            float feed = _refLp * 0.5f + wide * 0.25f;
            oL += Reverb(0, feed) * 0.55f * w;
            oR += Reverb(1, feed) * 0.55f * w;

            float g = 1f / (1f + 0.18f * w);
            oL = Soft(oL * g);
            oR = Soft(oR * g);
            if (isFloat) { fo[2 * f] = oL; fo[2 * f + 1] = oR; }
            else
            {
                so[2 * f] = PcmMath.ToShort(oL, 32767f);
                so[2 * f + 1] = PcmMath.ToShort(oR, 32767f);
            }
        }
    }
}
