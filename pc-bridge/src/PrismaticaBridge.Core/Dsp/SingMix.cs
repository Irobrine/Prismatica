namespace PrismaticaBridge.Core.Dsp;

/// <summary>
/// Sing's subtraction: music − gain × vocals, with gain gliding to (1 − <see cref="Level"/>) over 30 ms — the sample loop
/// of the phone's <c>VocalStemProcessor.processRun</c> for the case "vocals lined up and present, no quick stand-ins, no
/// chosen instrumental". Single precision, as the phone.
/// </summary>
/// <remarks>
/// The phone also fades the subtraction in once its alignment thread lines the stem up (<c>fade</c>, from 0); here the
/// caller lines the vocals up (by source frame) and a fresh instance or <see cref="Restart"/> starts that fade.
/// <see cref="Level"/> is read at the start of each buffer. Input and output may be the same span.
/// </remarks>
public sealed class SingMix
{
    private int _rate = 48_000;
    private int _channels = 2;
    private float _glide;
    private float _fade;
    private float _gain;

    /// <summary>How much of the vocals stays (0 = all out, 1 = all in). Read at each buffer's start.</summary>
    public float Level { get; set; } = 1f;

    public void Configure(int sampleRate, int channels)
    {
        _rate = sampleRate;
        _channels = channels;
        _glide = 1f - PcmMath.ExpF(-1f / (0.03f * sampleRate));
    }

    /// <summary>Vocals (newly) lined up: the subtraction fades in from nothing.</summary>
    public void Restart()
    {
        _fade = 0f;
        _gain = 0f;
    }

    /// <summary>16-bit interleaved music and vocals (the tested path); out = round(y × 32767), clamped.</summary>
    public void Process(ReadOnlySpan<short> music, ReadOnlySpan<short> vocals, Span<short> output) =>
        Run(music, vocals, output, default, default, default, false);

    /// <summary>Float interleaved.</summary>
    public void Process(ReadOnlySpan<float> music, ReadOnlySpan<float> vocals, Span<float> output) =>
        Run(default, default, default, music, vocals, output, true);

    private void Run(ReadOnlySpan<short> sm, ReadOnlySpan<short> sv, Span<short> so,
                     ReadOnlySpan<float> fm, ReadOnlySpan<float> fv, Span<float> fo, bool isFloat)
    {
        int samples = isFloat ? fm.Length : sm.Length;
        if ((isFloat ? fv.Length : sv.Length) < samples) throw new ArgumentException("vocals shorter than the music");
        float level = Level;
        float glide = _glide;
        int frames = samples / _channels;
        int i = 0;
        for (int f = 0; f < frames; f++)
        {
            _fade += (1f - _fade) * glide;
            _gain += ((1f - level) * _fade - _gain) * glide;
            for (int ch = 0; ch < _channels; ch++, i++)
            {
                float x = isFloat ? fm[i] : sm[i] / 32768f;
                float v = _gain < 1e-5f ? 0f : (isFloat ? fv[i] : sv[i] / 32768f);
                float y = x - _gain * v;
                if (isFloat) fo[i] = y; else so[i] = PcmMath.ToShort(y, 32767f);
            }
        }
    }
}
