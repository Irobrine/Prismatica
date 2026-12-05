using PrismaticaBridge.Core.Dsp;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core.Render;

/// <summary>What a render pipeline reads from the PC's library: a form's file and its vocals stem.</summary>
public interface IRenderFormSource
{
    /// <summary>The form as stored, or null when the PC doesn't hold it.</summary>
    StoredForm? Form(string formId);

    /// <summary>Whether a render stream may copy the form: whole, decodable, its frame 0 placed (false: MISS 2).</summary>
    bool IsCopyable(string formId) => true;

    /// <summary>Whether a vocals stem is there for <paramref name="formId"/> (Sing).</summary>
    bool HasVocals(string formId);

    /// <summary>
    /// The form's vocals stem: 16-bit little-endian interleaved stereo PCM at the form's rate, frame 0 at the form's
    /// frame 0 (after its decoder offset); null when there is none. The caller disposes it.
    /// </summary>
    Stream? OpenVocals(string formId);
}

/// <summary>The library store as a render pipeline's source: forms from the store, stems beside it (<see cref="LibraryPaths.Stems"/>).</summary>
public sealed class LibraryFormSource : IRenderFormSource
{
    private readonly ILibraryStore _store;

    public LibraryFormSource(ILibraryStore store) => _store = store;

    /// <summary>The stored form, or null when it isn't there (its file gone too).</summary>
    public StoredForm? Form(string formId) => _store.Form(formId) is { } f && File.Exists(f.Path) ? f : null;

    public bool IsCopyable(string formId) => _store is not ILibraryStoreExtras x || x.IsCopyable(formId);

    public bool HasVocals(string formId) => File.Exists(LibraryPaths.Stems(_store.Root, formId, vocals: true));

    public Stream? OpenVocals(string formId)
    {
        string path = LibraryPaths.Stems(_store.Root, formId, vocals: true);
        if (!File.Exists(path)) return null;
        try { (_store as ILibraryStoreExtras)?.TouchStems(formId, DateTimeOffset.UtcNow); }
        catch { /* only the eviction order */ }
        return new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 1 << 16);
    }
}

/// <summary>Opens <see cref="RenderPipeline"/>s on the PC's library and FFmpeg.</summary>
public sealed class RenderPipelineFactory : IRenderPipelineFactory
{
    private readonly IRenderFormSource _source;
    private readonly IAudioFileDecoderFactory _decoders;
    private readonly IBridgeLog _log;

    public RenderPipelineFactory(IRenderFormSource source, IAudioFileDecoderFactory decoders, IBridgeLog? log = null)
    {
        _source = source;
        _decoders = decoders;
        _log = log ?? NullBridgeLog.Instance;
    }

    public RenderPipelineFactory(ILibraryStore store, IAudioFileDecoderFactory decoders, IBridgeLog? log = null)
        : this(new LibraryFormSource(store), decoders, log) { }

    public IRenderPipeline Open(RstreamOpenMessage open) => new RenderPipeline(open, _source, _decoders, _log);
}

/// <summary>
/// One render stream's audio (docs/pc-library-sync.md, "Render streams", 5): a timeline of pieces by pre-Sonic frame —
/// copies decoded from the PC's own files, silence, and inline PCM the phone sent — run through the phone's chain as
/// ported to C# (SingMix → ParametricEq → Spatial → Normalizer → BridgeEffects; inline pieces skip it, they are the
/// phone's processed PCM already) and then Sonic, never past the grant.
/// <para>
/// Everything runs on the 16-bit path, as the phone's chain does: decoded audio is rounded to 16 bits first (exact for
/// 16-bit files), each processor works in shorts, and the output is the shorts as float. Effects take hold at their
/// pre-Sonic frame: a block of audio never crosses an effect's frame or a piece's start, since the ports read their
/// settings at a buffer's start. A speed or pitch change drains Sonic (its held-back output comes out), sets the new
/// values and flushes the chain, as Media3 does for new playback parameters.
/// </para>
/// <para>
/// Feeding: only as many pre-Sonic frames as the grant's output frames need (one to one while Sonic passes through;
/// by the speed otherwise), so the pipeline never runs past what the phone's own tap has passed, and with it past a
/// piece or an effect the phone hasn't sent yet. At <see cref="Drain"/>: Sonic is ended when its output, with what it
/// holds, reaches the grant (or when nothing more can come), and the stream is padded with silence or cut to the grant
/// exactly.
/// </para>
/// Threads: <see cref="AddPiece"/>, <see cref="AddInline"/>, <see cref="ApplyFx"/>, <see cref="Grant"/> and
/// <see cref="Drain"/> on the connection's reader thread; <see cref="Render"/> on one render thread at a time.
/// </summary>
public sealed class RenderPipeline : IRenderPipeline
{
    /// <summary>The most pre-Sonic frames processed as one buffer.</summary>
    public const int MaxBlockFrames = 4096;

    private readonly IRenderFormSource _source;
    private readonly IAudioFileDecoderFactory _decoders;
    private readonly IBridgeLog _log;
    private readonly int _rate, _channels;

    // ---- Shared with the reader thread (under _sync)
    private readonly object _sync = new();
    private readonly List<RstreamPieceMessage> _pieces = new();
    private readonly List<(ulong At, IReadOnlyList<RenderFx> Fx)> _fxAt = new();
    private readonly List<IReadOnlyList<RenderFx>> _fxNow = new();
    private readonly InlineStore _inline;
    private readonly HashSet<string> _missed = new(StringComparer.Ordinal);
    private ulong _granted;
    private bool _drained;
    /// <summary>Sing as last asked (any frame): for checking a new copy piece's stems on arrival.</summary>
    private bool _singAsked;
    private long _preSeen; // the render thread's pre-Sonic position, for late messages

    // ---- The render thread's (under _render)
    private readonly object _render = new();
    private bool _disposed;
    private long _pre;
    private long _rendered;
    private short[] _out = new short[MaxBlockFrames * 2];
    private int _outHead, _outCount; // frames
    private bool _sonicEnded, _finished;
    private readonly short[] _block;
    private readonly short[] _vocalsBlock;
    private readonly float[] _decoded;
    private readonly byte[] _vocalsBytes;

    private readonly SingMix _sing = new();
    private readonly ParametricEq _peq = new();
    private readonly Spatial _spatial = new();
    private readonly Normalizer _normalizer = new();
    private readonly BridgeEffects _effects = new();
    private readonly SonicProcessor _sonic = new();
    private HeadphoneEqFx? _headphone;
    private bool _singOn;
    private float _singLevel = 1f;
    private bool _singRunning;
    private string? _singForm;

    private string? _decForm;
    private IAudioFileDecoder? _decoder;
    private long _decNext = -1;
    private string? _vocalsForm;
    private Stream? _vocals;

    public RenderPipeline(RstreamOpenMessage open, IRenderFormSource source, IAudioFileDecoderFactory decoders, IBridgeLog? log = null)
    {
        if (open.Channels is < 1 or > 8) throw new ProtocolException($"render stream {open.StreamId}: {open.Channels} channels");
        if (open.SampleRate is < 1 or > 655350) throw new ProtocolException($"render stream {open.StreamId}: sample rate {open.SampleRate}");
        StreamId = open.StreamId;
        _rate = (int)open.SampleRate;
        _channels = open.Channels;
        _source = source;
        _decoders = decoders;
        _log = log ?? NullBridgeLog.Instance;
        _inline = new InlineStore(_channels);
        _block = new short[MaxBlockFrames * _channels];
        _vocalsBlock = new short[MaxBlockFrames * _channels];
        _decoded = new float[MaxBlockFrames * _channels];
        _vocalsBytes = new byte[MaxBlockFrames * 4];
        _out = new short[MaxBlockFrames * _channels];

        _sing.Configure(_rate, _channels);
        _peq.Configure(_rate, _channels);
        _spatial.Configure(_rate, _channels);
        _normalizer.Configure(_rate, _channels);
        _effects.Configure(_rate, _channels);
        _effects.Routing = true;
        _sonic.Configure(_rate, _channels);
        // The effects at frame 0 are the stream's starting state: set before the first flush, so the song's gain and
        // speed start where they are (a fresh chain, as a new output on the phone after a seek).
        foreach (var fx in open.Fx ?? Array.Empty<RenderFx>())
        {
            if (fx is SpeedPitchFx sp)
            {
                if (ValidSpeed(sp)) { _sonic.SetSpeed(sp.Speed); _sonic.SetPitch(sp.Pitch); }
            }
            else Apply(fx, initial: true);
        }
        _singAsked = _singOn;
        _peq.Flush();
        _spatial.Flush();
        _normalizer.Flush();
        _effects.Flush();
        _sonic.Flush();
    }

    public uint StreamId { get; }
    public int SampleRate => _rate;
    public int Channels => _channels;

    public event Action<RstreamMissMessage>? Miss;

    public ulong Granted { get { lock (_sync) return _granted; } }

    public ulong Rendered => (ulong)Interlocked.Read(ref _rendered);

    /// <summary>Drained, and every granted frame has been rendered: nothing more will come.</summary>
    public bool IsFinished
    {
        get { lock (_sync) return _drained && (ulong)Interlocked.Read(ref _rendered) >= _granted; }
    }

    /// <summary>The pre-Sonic frames processed so far (for tests and logs).</summary>
    public long PreSonicFrames => Interlocked.Read(ref _preSeen);

    /// <summary>Output frames Sonic has produced so far: rendered (padding excluded) and waiting (tests).</summary>
    internal long ProducedFrames { get { lock (_render) return _producedFrames; } }
    private long _producedFrames;

    /// <summary>The speed and pitch Sonic runs at now.</summary>
    public (float Speed, float Pitch) SpeedPitch { get { lock (_render) return (_sonic.Speed, _sonic.Pitch); } }

    // ---------------------------------------------------------------- Reader thread

    public void AddPiece(RstreamPieceMessage piece)
    {
        lock (_sync)
        {
            int i = _pieces.Count;
            while (i > 0 && _pieces[i - 1].At > piece.At) i--;
            if (i > 0 && _pieces[i - 1].At == piece.At) _pieces[i - 1] = piece; // the same frame: the later one wins
            else _pieces.Insert(i, piece);
            if ((long)Math.Min(piece.At, long.MaxValue) < Interlocked.Read(ref _preSeen))
                _log.Debug($"render stream {StreamId}: piece at {piece.At} arrived after frame {_preSeen} was rendered");
        }
        if (piece.Kind == RenderPieceKind.Copy && piece.FormId.Length > 0) CheckForm(piece.FormId, checkStems: SingAsked);
    }

    public void AddInline(ulong firstFrame, ReadOnlySpan<float> pcm, int frames)
    {
        if (frames <= 0) return;
        if (pcm.Length < frames * _channels) throw new ArgumentException("pcm shorter than the frames", nameof(pcm));
        var data = new short[frames * _channels];
        for (int i = 0; i < data.Length; i++) data[i] = ToShort(pcm[i]);
        lock (_sync) _inline.Add((long)Math.Min(firstFrame, long.MaxValue), data, frames);
    }

    public void ApplyFx(ulong at, IReadOnlyList<RenderFx> fx)
    {
        if (fx.Count == 0) return;
        lock (_sync)
        {
            foreach (var f in fx)
                if (f is SingFx s) _singAsked = s.On;
            if (at == LibraryProtocol.Now)
            {
                _fxNow.Add(fx);
                return;
            }
            int i = _fxAt.Count;
            while (i > 0 && _fxAt[i - 1].At > at) i--;
            _fxAt.Insert(i, (at, fx));
        }
    }

    public void Grant(ulong outputFrames)
    {
        lock (_sync)
            if (outputFrames > _granted) _granted = outputFrames;
    }

    public void Drain()
    {
        lock (_sync) _drained = true;
    }

    private bool SingAsked { get { lock (_sync) return _singAsked; } }

    // ---------------------------------------------------------------- MISS

    /// <summary>Whether <paramref name="formId"/> can be copied; sends MISS (once per form) when it can't.</summary>
    private bool CheckForm(string formId, bool checkStems)
    {
        StoredForm? form;
        try { form = _source.Form(formId); }
        catch (Exception e)
        {
            _log.Warn($"render stream {StreamId}: looking up form \"{formId}\" failed: {e.Message}");
            form = null;
        }
        if (form is null || form.State == FormState.Partial) return SendMiss(formId, RenderMissReason.NotHeld);
        if (form.State == FormState.Undecodable || !Copyable(formId)) return SendMiss(formId, RenderMissReason.CantDecode);
        if (checkStems && !StemsUsable(formId)) return SendMiss(formId, RenderMissReason.NoStems);
        return true;
    }

    private bool Copyable(string formId)
    {
        try { return _source.IsCopyable(formId); }
        catch { return false; }
    }

    private bool StemsUsable(string formId)
    {
        if (_channels != 2) return false;
        try { return _source.HasVocals(formId); }
        catch { return false; }
    }

    private bool IsMissed(string formId)
    {
        lock (_sync) return _missed.Contains(formId);
    }

    private bool SendMiss(string formId, RenderMissReason reason)
    {
        lock (_sync)
            if (!_missed.Add(formId)) return false;
        _log.Info($"render stream {StreamId}: can't copy form \"{formId}\" ({reason}); the phone sends it inline");
        try { Miss?.Invoke(new RstreamMissMessage(StreamId, formId, reason)); }
        catch (Exception e) { _log.Error($"render stream {StreamId}: MISS handler failed", e); }
        return false;
    }

    // ---------------------------------------------------------------- Render thread

    public int Render(Span<float> destination, int frames)
    {
        lock (_render)
        {
            if (_disposed || frames <= 0) return 0;
            if (destination.Length < frames * _channels) throw new ArgumentException("destination too small", nameof(destination));
            ulong granted;
            bool drained;
            lock (_sync) { granted = _granted; drained = _drained; }
            long limit = Math.Min(frames, (long)Math.Min(granted - Math.Min((ulong)_rendered, granted), int.MaxValue));
            if (limit <= 0) return 0;

            while (_outCount < limit && !_finished)
            {
                long deficit = limit - _outCount;
                if (drained && !_sonicEnded && _sonic.IsActive)
                {
                    // Sonic holds output back: end it once what it holds would reach the grant.
                    double held = SonicPendingInput() / (double)_sonic.Speed;
                    if (_rendered + _outCount + (long)Math.Ceiling(held) >= (long)granted)
                    {
                        EndSonic();
                        _finished = true;
                        break;
                    }
                }
                if (!Step(deficit))
                {
                    if (drained)
                    {
                        // Nothing more comes: what Sonic holds, then silence up to the grant.
                        EndSonic();
                        _finished = true;
                    }
                    break;
                }
            }

            int n = (int)Math.Min(_outCount, limit);
            var src = _out.AsSpan(_outHead * _channels, n * _channels);
            for (int i = 0; i < src.Length; i++) destination[i] = src[i] / 32768f;
            _outHead += n;
            _outCount -= n;
            if (_outCount == 0) _outHead = 0;
            int total = n;
            if (n < limit && _finished)
            {
                // Pad to the grant (and whatever Sonic gave beyond it is never rendered: trimmed).
                destination.Slice(n * _channels, (int)(limit - n) * _channels).Clear();
                total = (int)limit;
            }
            Interlocked.Add(ref _rendered, total);
            return total;
        }
    }

    /// <summary>Processes one block of pre-Sonic frames; false when nothing can be processed now.</summary>
    private bool Step(long deficitOut)
    {
        RstreamPieceMessage? piece = null;
        long boundary = long.MaxValue;
        List<IReadOnlyList<RenderFx>>? due = null;
        lock (_sync)
        {
            while (_fxAt.Count > 0 && (long)Math.Min(_fxAt[0].At, long.MaxValue) <= _pre)
            {
                (due ??= new()).Add(_fxAt[0].Fx);
                _fxAt.RemoveAt(0);
            }
            if (_fxNow.Count > 0)
            {
                (due ??= new()).AddRange(_fxNow);
                _fxNow.Clear();
            }
            if (_fxAt.Count > 0) boundary = (long)Math.Min(_fxAt[0].At, long.MaxValue);
            int idx = -1;
            for (int i = 0; i < _pieces.Count && (long)Math.Min(_pieces[i].At, long.MaxValue) <= _pre; i++) idx = i;
            if (idx > 0)
            {
                _pieces.RemoveRange(0, idx);
                idx = 0;
            }
            if (idx == 0) piece = _pieces[0];
            int next = idx + 1;
            if (next < _pieces.Count) boundary = Math.Min(boundary, (long)Math.Min(_pieces[next].At, long.MaxValue));
        }
        if (due is not null)
            foreach (var list in due)
                foreach (var fx in list)
                    Apply(fx, initial: false);
        if (piece is null) return false;

        long need = deficitOut;
        if (_sonic.IsActive) need = Math.Max(1, (long)Math.Ceiling(deficitOut * (double)_sonic.Speed));
        long n = Math.Min(Math.Min(need, MaxBlockFrames), boundary - _pre);
        if (n <= 0) return false;

        bool inline = piece.Kind == RenderPieceKind.Inline || (piece.Kind == RenderPieceKind.Copy && piece.FormId.Length == 0);
        var block = _block.AsSpan(0, (int)n * _channels);
        if (inline)
        {
            lock (_sync)
            {
                _inline.DropBefore(_pre);
                n = Math.Min(n, _inline.AvailableFrom(_pre));
                if (n <= 0) return false;
                block = _block.AsSpan(0, (int)n * _channels);
                _inline.Read(_pre, block);
            }
            if (_singRunning) _singRunning = false; // the phone's PCM: Sing is in it already
        }
        else if (piece.Kind == RenderPieceKind.Copy)
        {
            long sourceFrame = (long)piece.SourceFrame + (_pre - (long)piece.At);
            bool sung = Decode(piece.FormId, sourceFrame, block, (int)n);
            if (!sung) _singRunning = false;
            Chain(block);
        }
        else
        {
            block.Clear();
            _singRunning = false;
            Chain(block);
        }

        _sonic.QueueInput(block);
        _sonicFed += n;
        TakeSonicOutput();
        _pre += n;
        Interlocked.Exchange(ref _preSeen, _pre);
        return true;
    }

    /// <summary>
    /// Decodes <paramref name="frames"/> of a copy piece into <paramref name="block"/> as 16-bit, with Sing applied when
    /// it's on (true then). A form that can't be played gives silence (and MISS, once).
    /// </summary>
    private bool Decode(string formId, long sourceFrame, Span<short> block, int frames)
    {
        block.Clear();
        if (IsMissed(formId)) return false;
        var decoder = DecoderFor(formId);
        if (decoder is null) return false;
        try
        {
            if (_decNext != sourceFrame) decoder.Seek(sourceFrame);
            int done = 0;
            while (done < frames)
            {
                int got = decoder.Read(_decoded.AsSpan(done * _channels), frames - done);
                if (got <= 0) break;
                done += got;
            }
            for (int i = 0; i < done * _channels; i++) block[i] = ToShort(_decoded[i]);
            _decNext = sourceFrame + frames;
            if (done < frames) _decNext = -1; // past the end: seek again next time
        }
        catch (Exception e)
        {
            _log.Warn($"render stream {StreamId}: decoding \"{formId}\" failed: {e.Message}");
            CloseDecoder();
            block.Clear();
            SendMiss(formId, RenderMissReason.CantDecode);
            return false;
        }

        if (!_singOn) return false;
        if (!SingVocals(formId, sourceFrame, frames)) return false;
        if (!_singRunning || _singForm != formId)
        {
            _sing.Restart();
            _singRunning = true;
            _singForm = formId;
        }
        _sing.Level = _singLevel;
        _sing.Process(block, _vocalsBlock.AsSpan(0, frames * _channels), block);
        return true;
    }

    private IAudioFileDecoder? DecoderFor(string formId)
    {
        if (_decoder is not null && _decForm == formId) return _decoder;
        CloseDecoder();
        StoredForm? form;
        try { form = _source.Form(formId); }
        catch { form = null; }
        if (form is null || form.State == FormState.Partial)
        {
            SendMiss(formId, RenderMissReason.NotHeld);
            return null;
        }
        if (form.State == FormState.Undecodable || !Copyable(formId))
        {
            SendMiss(formId, RenderMissReason.CantDecode);
            return null;
        }
        try
        {
            var d = _decoders.Open(form.Path, form.DecoderOffset);
            if (d.SampleRate != _rate || d.Channels != _channels)
            {
                _log.Warn($"render stream {StreamId}: form \"{formId}\" decodes as {d.SampleRate} Hz {d.Channels} ch, the stream is {_rate} Hz {_channels} ch");
                d.Dispose();
                SendMiss(formId, RenderMissReason.CantDecode);
                return null;
            }
            _decoder = d;
            _decForm = formId;
            _decNext = 0;
            return d;
        }
        catch (Exception e)
        {
            _log.Warn($"render stream {StreamId}: opening \"{formId}\" failed: {e.Message}");
            SendMiss(formId, RenderMissReason.CantDecode);
            return null;
        }
    }

    private void CloseDecoder()
    {
        try { _decoder?.Dispose(); } catch { /* gone */ }
        _decoder = null;
        _decForm = null;
        _decNext = -1;
    }

    /// <summary>Reads the vocals stem for these frames into <see cref="_vocalsBlock"/>; false (and MISS 3) without one.</summary>
    private bool SingVocals(string formId, long sourceFrame, int frames)
    {
        if (_vocalsForm != formId)
        {
            _vocals?.Dispose();
            _vocals = null;
            _vocalsForm = formId;
            if (_channels == 2)
            {
                try { _vocals = _source.OpenVocals(formId); }
                catch (Exception e) { _log.Warn($"render stream {StreamId}: opening the stems of \"{formId}\" failed: {e.Message}"); }
            }
        }
        if (_vocals is null)
        {
            SendMiss(formId, RenderMissReason.NoStems);
            return false;
        }
        var bytes = _vocalsBytes.AsSpan(0, frames * 4);
        bytes.Clear();
        try
        {
            long at = sourceFrame * 4;
            if (at < _vocals.Length)
            {
                _vocals.Position = at;
                int done = 0;
                while (done < bytes.Length)
                {
                    int got = _vocals.Read(bytes[done..]);
                    if (got <= 0) break;
                    done += got;
                }
            }
        }
        catch (Exception e)
        {
            _log.Warn($"render stream {StreamId}: reading the stems of \"{formId}\" failed: {e.Message}");
            bytes.Clear();
        }
        var v = _vocalsBlock.AsSpan(0, frames * 2);
        for (int i = 0; i < v.Length; i++) v[i] = (short)(bytes[2 * i] | (bytes[2 * i + 1] << 8));
        return true;
    }

    /// <summary>The phone's chain after Sing, in its order, on 16-bit PCM in place.</summary>
    private void Chain(Span<short> block)
    {
        _peq.Process(block, block);
        _spatial.Process(block, block);
        _normalizer.Process(block, block);
        _effects.Process(block, block);
    }

    private void Apply(RenderFx fx, bool initial)
    {
        switch (fx)
        {
            case SongGainFx g:
                if (float.IsFinite(g.GainDb)) _normalizer.SetGainDb(g.GainDb, float.IsFinite(g.GlideS) ? g.GlideS : 0.1f);
                break;
            case ChainVolumeFx v:
                _normalizer.AppVolume = float.IsFinite(v.Volume) ? Math.Max(0f, v.Volume) : 1f;
                break;
            case EqFx e:
                _effects.Settings = new BridgeEqSettings
                {
                    Enabled = e.On,
                    PreampDb = e.PreampDb,
                    Bands = e.Bands.ToArray(),
                    BassBoost = (int)Math.Clamp(e.Bass, 0f, 1000f),
                    LoudnessGainMb = (int)Math.Max(e.Loudness, 0f),
                };
                break;
            case HeadphoneEqFx h:
                // Any setting crossfades on the phone; the same one again is no change there (it isn't set again).
                if (_headphone is not null && _headphone.Equals(h)) break;
                _headphone = h;
                // The profile's preamp as the phone has it (a double there; f32 on the wire), scaled by the strength in ParametricEq.
                _peq.SetProfile(h.Filters.Count == 0 ? null : new EqProfile("", float.IsFinite(h.PreampDb) ? h.PreampDb : 0.0, h.Filters.Select(ToFilter).ToArray()), h.Strength);
                break;
            case SpatialFx s:
                _spatial.SetAmount(s.Amount > 0f, s.Amount);
                break;
            case SingFx s:
                bool on = s.On && s.Source == SingSource.SongVocals;
                if (on && !_singOn) _singRunning = false; // lined up afresh: it fades in
                _singOn = on;
                _singLevel = float.IsFinite(s.Level) ? Math.Clamp(s.Level, 0f, 1f) : 1f;
                if (!initial && on && _decForm is { } form && !StemsUsable(form)) SendMiss(form, RenderMissReason.NoStems);
                break;
            case SpeedPitchFx sp:
                ChangeSpeed(sp);
                break;
        }
    }

    private static EqFilter ToFilter(HeadphoneFilter f) =>
        new((EqFilterType)Math.Min(f.FilterType, (byte)EqFilterType.HighPass), f.Hz, f.GainDb, f.Q);

    private static bool ValidSpeed(SpeedPitchFx sp) => float.IsFinite(sp.Speed) && float.IsFinite(sp.Pitch) && sp.Speed > 0f && sp.Pitch > 0f;

    /// <summary>New playback parameters, as Media3 applies them: drain Sonic, set them, flush the chain.</summary>
    private void ChangeSpeed(SpeedPitchFx sp)
    {
        if (!ValidSpeed(sp) || (sp.Speed == _sonic.Speed && sp.Pitch == _sonic.Pitch)) return;
        _sonic.QueueEndOfStream();
        TakeSonicOutput();
        _sonic.SetSpeed(sp.Speed);
        _sonic.SetPitch(sp.Pitch);
        _sonic.Flush();
        _sonicFed = 0;
        _peq.Flush();
        _spatial.Flush();
        _normalizer.Flush();
        _effects.Flush();
        _singRunning = false;
    }

    /// <summary>Input frames Sonic holds unprocessed (its output for them comes later, or at its end).</summary>
    private long SonicPendingInput() => _sonic.IsActive ? Math.Max(0, _sonicFed - _sonic.ProcessedInputFrames) : 0;

    /// <summary>Frames given to Sonic since its last flush.</summary>
    private long _sonicFed;

    private void EndSonic()
    {
        if (_sonicEnded) return;
        _sonicEnded = true;
        _sonic.QueueEndOfStream();
        TakeSonicOutput();
    }

    private void TakeSonicOutput()
    {
        int samples = _sonic.OutputSamples;
        if (samples <= 0) return;
        int frames = samples / _channels;
        EnsureOut(frames);
        int at = (_outHead + _outCount) * _channels;
        int got = _sonic.GetOutput(_out.AsSpan(at, frames * _channels));
        _outCount += got / _channels;
        _producedFrames += got / _channels;
    }

    private void EnsureOut(int more)
    {
        if (_outHead > 0)
        {
            Array.Copy(_out, _outHead * _channels, _out, 0, _outCount * _channels);
            _outHead = 0;
        }
        int need = (_outCount + more) * _channels;
        if (need > _out.Length) Array.Resize(ref _out, Math.Max(need, _out.Length * 2));
    }

    /// <summary>A decoded sample as the 16-bit chain gets it: round(x × 32768), clamped (exact for 16-bit sources).</summary>
    internal static short ToShort(float x) => (short)Math.Clamp(PcmMath.RoundToInt(x * 32768f), short.MinValue, short.MaxValue);

    public void Dispose()
    {
        lock (_render)
        {
            if (_disposed) return;
            _disposed = true;
            CloseDecoder();
            _vocals?.Dispose();
            _vocals = null;
        }
    }

    // ---------------------------------------------------------------- Inline PCM

    /// <summary>Inline PCM by pre-Sonic frame: chunks in order, read from a position while they're contiguous.</summary>
    private sealed class InlineStore
    {
        private readonly int _channels;
        private readonly List<(long First, short[] Data, int Frames)> _chunks = new();

        public InlineStore(int channels) => _channels = channels;

        public void Add(long first, short[] data, int frames)
        {
            int i = _chunks.Count;
            while (i > 0 && _chunks[i - 1].First > first) i--;
            _chunks.Insert(i, (first, data, frames));
        }

        public void DropBefore(long frame)
        {
            int k = 0;
            while (k < _chunks.Count && _chunks[k].First + _chunks[k].Frames <= frame) k++;
            if (k > 0) _chunks.RemoveRange(0, k);
        }

        /// <summary>Frames available without a gap from <paramref name="frame"/> on.</summary>
        public long AvailableFrom(long frame)
        {
            long at = frame;
            foreach (var c in _chunks)
            {
                if (c.First + c.Frames <= at) continue;
                if (c.First > at) break;
                at = c.First + c.Frames;
            }
            return at - frame;
        }

        public void Read(long frame, Span<short> destination)
        {
            long at = frame;
            int done = 0, want = destination.Length / _channels;
            foreach (var c in _chunks)
            {
                if (done >= want) break;
                if (c.First + c.Frames <= at) continue;
                if (c.First > at) break;
                int from = (int)(at - c.First);
                int n = Math.Min(c.Frames - from, want - done);
                c.Data.AsSpan(from * _channels, n * _channels).CopyTo(destination[(done * _channels)..]);
                done += n;
                at += n;
            }
        }
    }
}
