namespace PrismaticaBridge.Core.Dsp;

/// <summary>
/// Volume normalization and the chain volume: a literal port of the phone's <c>NormalizerProcessor</c>. Each song's
/// gain glides (one pole, <c>glideSec</c>), the volume (<see cref="AppVolume"/> × <see cref="FadeVolume"/> ×
/// <see cref="SleepVolume"/>) glides over 30 ms, and a peak limiter (instant attack, 150 ms release, ceiling 0.89) keeps
/// lifted songs from clipping. Single precision throughout, as the phone, including its float glide stall (a glide
/// back to unity stops ~1.4e-4 short, so such buffers keep being processed rather than passed through).
/// </summary>
/// <remarks>
/// Lifecycle: <see cref="Configure"/> → <see cref="Flush"/> → <see cref="Process(ReadOnlySpan{short}, Span{short})"/> per
/// buffer. A gain asked for with <see cref="SetGainDb"/> and the volumes are read at the start of each buffer; a flush
/// snaps the gain to its target and clears the limiter, but not the volume glide. Input and output may be the same span.
/// </remarks>
public sealed class Normalizer
{
    private float _targetGain = 1f;
    private float _glideSec = 0.1f;
    private float _gain = 1f;
    private float _vol = 1f;
    private float _env;
    private int _rate = 48_000;
    private int _channels = 2;

    private sealed class Ask
    {
        public readonly string? SongId;
        public readonly float Gain;
        public readonly float GlideSec;
        public Ask(string? songId, float gain, float glideSec) { SongId = songId; Gain = gain; GlideSec = glideSec; }
    }

    private volatile Ask? _ask;
    private Ask? _taken;
    private string? _songId;
    private object? _periodUid;

    /// <summary>Prismatica's own volume (1 = full).</summary>
    public float AppVolume { get; set; } = 1f;
    /// <summary>The sleep timer's fade-out (1 except while it fades).</summary>
    public float FadeVolume { get; set; } = 1f;
    /// <summary>The sleep timer's own volume (<see cref="GainFor.VolumeFor"/> of its slider).</summary>
    public float SleepVolume { get; set; } = 1f;

    /// <summary>
    /// The gain (dB) a song gets when its sound starts (at a <see cref="Flush(object?, string?)"/> to a new period), by its
    /// audio id; null result: nothing known, 0 dB. Null: the gain set stays (the phone's Mix ending song).
    /// </summary>
    public Func<string?, float?>? SongGainDb { get; set; }

    /// <summary>
    /// The song's gain in dB, glided to over <paramref name="glideSec"/> (at least 0.01 s); for <paramref name="songId"/>
    /// (null: whatever plays), taken at the next buffer while that song plays. Any thread.
    /// </summary>
    public void SetGainDb(float db, float glideSec = 0.1f, string? songId = null) =>
        _ask = new Ask(songId, PcmMath.PowF(10f, db / 20f), Math.Max(glideSec, 0.01f));

    private void TakeAsk()
    {
        var a = _ask;
        if (a == null || ReferenceEquals(a, _taken)) return;
        if (a.SongId != null && _songId != null && a.SongId != _songId) return;
        _taken = a;
        _targetGain = a.Gain;
        _glideSec = a.GlideSec;
    }

    public void Configure(int sampleRate, int channels)
    {
        _rate = sampleRate;
        _channels = channels;
    }

    /// <summary>A flush with the default stream metadata (no period known): the gain snaps to its target.</summary>
    public void Flush() => Flush(null, null);

    /// <summary>
    /// A new song or a seek: <paramref name="periodUid"/> names the queue entry (null: unknown),
    /// <paramref name="audioId"/> the sound (the phone's <c>MediaItem.audioId</c>).
    /// </summary>
    public void Flush(object? periodUid, string? audioId)
    {
        if (periodUid != null && !periodUid.Equals(_periodUid))
        {
            var id = string.IsNullOrEmpty(audioId) ? null : audioId;
            var gainOf = SongGainDb;
            if (gainOf != null && (id == null || id != _songId))
            {
                float db;
                try { db = gainOf(id) ?? 0f; } catch { db = 0f; }
                _targetGain = PcmMath.PowF(10f, db / 20f);
                _glideSec = 0.1f;
                var a = _ask;
                if (a != null && (id == null || a.SongId != id)) _taken = a;
            }
            _songId = id;
        }
        _periodUid = periodUid;
        TakeAsk();
        _gain = _targetGain;
        _env = 0f;
    }

    public void Reset()
    {
        _env = 0f;
        _periodUid = null;
        _songId = null;
    }

    /// <summary>16-bit interleaved (the tested path): out = round(y × 32767).</summary>
    public void Process(ReadOnlySpan<short> input, Span<short> output) => Run(input, output, default, default, false);

    /// <summary>Float interleaved (the phone's float path).</summary>
    public void Process(ReadOnlySpan<float> input, Span<float> output) => Run(default, default, input, output, true);

    private void Run(ReadOnlySpan<short> si, Span<short> so, ReadOnlySpan<float> fi, Span<float> fo, bool isFloat)
    {
        TakeAsk();
        int samples = isFloat ? fi.Length : si.Length;
        if (samples == 0) return;
        float target = _targetGain;
        float volTarget = AppVolume * FadeVolume * SleepVolume;
        if (target == 1f && volTarget == 1f && Math.Abs(_gain - 1f) < 1e-4f && Math.Abs(_vol - 1f) < 1e-4f && _env < 0.89f)
        {
            _gain = 1f;
            _vol = 1f;
            if (isFloat) fi.CopyTo(fo); else si.CopyTo(so);
            return;
        }
        float glide = 1f - PcmMath.ExpF(-1f / (_glideSec * _rate));
        float volGlide = 1f - PcmMath.ExpF(-1f / (0.03f * _rate));
        float release = 1f - PcmMath.ExpF(-1f / (0.15f * _rate));
        const float ceiling = 0.89f;
        for (int s = 0; s < samples; s++)
        {
            // The phone moves the gain every other sample (it assumes stereo).
            if (s % 2 == 0)
            {
                _gain += (target - _gain) * glide;
                _vol += (volTarget - _vol) * volGlide;
            }
            float x = (isFloat ? fi[s] : si[s] / 32768f) * _gain * _vol;
            float a = Math.Abs(x);
            _env = a > _env ? a : _env + (a - _env) * release;
            float y = _env > ceiling ? x * (ceiling / _env) : x;
            if (y > 0.99f) y = 0.99f; else if (y < -0.99f) y = -0.99f;
            if (isFloat) fo[s] = y; else so[s] = (short)PcmMath.RoundToInt(y * 32767f);
        }
    }
}
