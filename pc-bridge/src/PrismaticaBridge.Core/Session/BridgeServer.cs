using PrismaticaBridge.Core.Enhance;
using PrismaticaBridge.Core.Flac;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Streams;

namespace PrismaticaBridge.Core.Session;

public sealed class BridgeServerOptions
{
    public string PcName { get; init; } = Environment.MachineName;
    public string AppVersion { get; init; } = "1.0.0";
    /// <summary>Sent in WELCOME: how far ahead of playback the phone may send.</summary>
    public uint MaxBufferMs { get; init; } = 8000;
    /// <summary>Close a connection after this long without receiving any message.</summary>
    public long ReceiveTimeoutMs { get; init; } = 15000;
    /// <summary>
    /// STATUS cadence while any stream is active (play requested and not over); otherwise STATUS goes out only when
    /// its content changed, at most this often.
    /// </summary>
    public long StatusIntervalMs { get; init; } = 100;
    /// <summary>Nothing received this long while a stream plays: hold playout (the link may be gone) until data returns.</summary>
    public long LinkStallMs { get; init; } = 5000;
    /// <summary>How long a closing connection may take to flush its last message and see the peer close.</summary>
    public long CloseGraceMs { get; init; } = 2000;
    /// <summary>Connections that haven't sent HELLO yet; more are refused.</summary>
    public int MaxPendingConnections { get; init; } = 4;
    /// <summary>Most streams one connection may have open.</summary>
    public int MaxStreams { get; init; } = 16;
    /// <summary>Cap on a stream's buffered audio; more is a protocol error.</summary>
    public int MaxBufferSeconds { get; init; } = 60;
    /// <summary>Period of the internal tick thread; 0 = no thread, the owner calls <see cref="BridgeServer.Tick"/>.</summary>
    public int TickIntervalMs { get; init; } = 20;
    /// <summary>
    /// When the phone's connection ends without the PC ending it, how long its state is kept for the same phone to come
    /// back on another link (USB ↔ Bluetooth, docs/pc-bridge.md "Wired"): the window keeps showing it meanwhile. 0: none.
    /// </summary>
    public long SwitchGraceMs { get; init; } = 5000;
}

/// <summary>What the UI shows.</summary>
public sealed record BridgeSnapshot(
    bool Connected,
    string? PhoneName,
    string? PhoneAppVersion,
    string? Remote,
    long TotalBytesReceived,
    IReadOnlyList<StreamSnapshot> Streams,
    NowPlayingSnapshot? NowPlaying = null,
    QueueSnapshot? Queue = null,
    CatalogSnapshot? Lists = null,
    LyricsMessage? Lyrics = null,
    LyricsExtraMessage? LyricsExtra = null,
    /// <summary>The cover of the song playing (by its song id), or null.</summary>
    CoverMessage? Cover = null,
    /// <summary>The latest LYRICS_SOURCES for the song playing (or for an unnamed song), or null.</summary>
    LyricsSourcesMessage? LyricsSources = null,
    /// <summary>The latest NOTICE (its serial grows with each), or null.</summary>
    NoticeSnapshot? Notice = null)
{
    /// <summary>
    /// The phone's connection ended moments ago (no PC Disconnect): shown as connected while it may come back on another
    /// link (<see cref="BridgeServerOptions.SwitchGraceMs"/>); nothing can be sent meanwhile.
    /// </summary>
    public bool Switching { get; init; }

    /// <summary>The link the phone is on (from <see cref="Remote"/>).</summary>
    public LinkKind Link => LinkKinds.Of(Remote);
}

/// <summary>
/// The PC side of the protocol (docs/pc-bridge.md, "Session" and "Streams"), independent of transport and audio API.
/// Each accepted transport gets a reader thread (here) and a writer thread (in the connection). A connection that
/// completes HELLO becomes the current one, replacing (BYE 2) any older one. <see cref="Tick"/> sends STATUS and
/// enforces the receive timeout.
/// </summary>
public sealed class BridgeServer : IDisposable
{
    private readonly BridgeServerOptions _options;
    private readonly IAudioOutputFactory _audio;
    private readonly IBridgeClock _clock;
    private readonly IBridgeLog _log;
    private readonly object _lock = new();
    private NoticeSnapshot? _notice;
    /// <summary>The phone's last connection, ended without the PC ending it: its state kept until this time (ms).</summary>
    private BridgeConnection? _lingering;
    private long _lingerUntilMs;
    private readonly List<BridgeConnection> _connections = new();
    private BridgeConnection? _current;
    private int _nextId;
    private long _nextSessionId;
    private long _totalBytes;
    private bool _shutDown;
    private readonly Thread? _tickThread;
    private readonly ManualResetEventSlim _stopTick = new(false);

    public BridgeServer(BridgeServerOptions options, IAudioOutputFactory audio, IBridgeClock? clock = null, IBridgeLog? log = null)
    {
        _options = options;
        _audio = audio;
        _clock = clock ?? new SystemBridgeClock();
        _log = log ?? NullBridgeLog.Instance;
        if (options.TickIntervalMs > 0)
        {
            _tickThread = new Thread(TickLoop) { IsBackground = true, Name = "Bridge tick" };
            _tickThread.Start();
        }
    }

    /// <summary>Raised (on any thread) when the current connection or the set of streams changes.</summary>
    public event Action? Changed;

    /// <summary>A phone said HELLO and is the connection now: its name and where it connected from (e.g. "Bluetooth AA:BB:…"). Any thread.</summary>
    public event Action<string, string>? PhoneConnected;

    public BridgeServerOptions Options => _options;

    /// <summary>A phone has completed HELLO and is the current connection.</summary>
    public bool IsConnected
    {
        get { lock (_lock) return _current is not null; }
    }

    // ---- Connections ----

    /// <summary>Takes over an accepted transport: starts its reader and writer threads.</summary>
    public void Accept(IBridgeTransport transport)
    {
        BridgeConnection conn;
        lock (_lock)
        {
            int pending = _connections.Count(c => c.Phase == ConnectionPhase.Pending);
            if (_shutDown || pending >= _options.MaxPendingConnections)
            {
                _log.Warn($"refusing connection from {transport.RemoteDescription}: {(_shutDown ? "shutting down" : "too many pending connections")}");
                try { transport.Dispose(); } catch { /* already gone */ }
                return;
            }
            conn = new BridgeConnection(++_nextId, transport, _clock.NowMs, _log);
            _connections.Add(conn);
        }
        _log.Debug($"connection #{conn.Id} from {transport.RemoteDescription}");
        conn.StartWriter();
        var reader = new Thread(() => ReaderLoop(conn)) { IsBackground = true, Name = $"Bridge reader #{conn.Id}" };
        reader.Start();
    }

    private void ReaderLoop(BridgeConnection conn)
    {
        string reason = "connection closed by the phone";
        try
        {
            var reader = new MessageReader(conn.Transport.Stream);
            long lastBytes = 0;
            while (true)
            {
                var message = reader.Read();
                if (message is null) break;
                long bytes = reader.BytesRead;
                Interlocked.Add(ref _totalBytes, bytes - lastBytes);
                Interlocked.Exchange(ref conn.BytesReceived, bytes);
                lastBytes = bytes;
                Volatile.Write(ref conn.LastReceiveMs, _clock.NowMs);
                if (conn.LinkStalled) SetLinkStalled(conn, false);
                if (!Handle(conn, message)) { reason = "phone said goodbye"; break; }
            }
        }
        catch (Exception e) when (e is ProtocolException or FlacException)
        {
            reason = $"protocol error: {e.Message}";
            if (conn.Phase != ConnectionPhase.Retired) _log.Warn($"connection #{conn.Id}: {reason}");
        }
        catch (Exception e) when (e is IOException or ObjectDisposedException or System.Net.Sockets.SocketException or InvalidOperationException)
        {
            reason = $"connection lost: {e.Message}";
        }
        catch (Exception e)
        {
            reason = "internal error";
            _log.Error($"connection #{conn.Id}: reader failed", e);
        }
        finally
        {
            OnClosed(conn, reason);
        }
    }

    private void OnClosed(BridgeConnection conn, string reason)
    {
        conn.Abort();
        bool wasCurrent, beforeHello, linger = false;
        BridgeConnection? released = null;
        lock (_lock)
        {
            _connections.Remove(conn);
            beforeHello = conn.Phase == ConnectionPhase.Pending;
            wasCurrent = _current == conn;
            if (wasCurrent)
            {
                _current = null;
                // Ended by the phone or the link (not the PC): kept a moment, for the phone to come back on another link.
                if (!_shutDown && !conn.ClosedByPc && _options.SwitchGraceMs > 0)
                {
                    linger = true;
                    released = _lingering;
                    _lingering = conn;
                    _lingerUntilMs = _clock.NowMs + _options.SwitchGraceMs;
                }
            }
            conn.Phase = ConnectionPhase.Retired;
        }
        DiscardStreams(conn);
        _jobs?.Drop(conn);
        if (conn.ExtensionsWelcomed is { } welcomed)
        {
            conn.ExtensionsWelcomed = null;
            foreach (var x in welcomed)
            {
                try { x.OnClosed(conn); }
                catch (Exception e) { _log.Error($"extension {x.GetType().Name}: OnClosed failed", e); }
            }
        }
        if (released is not null) ReleaseState(released);
        if (!linger) ReleaseState(conn);
        // A connection closed before HELLO is nothing to note (the phone checking the wired link is there).
        if (beforeHello) _log.Debug($"connection #{conn.Id} closed before HELLO: {reason}");
        else if (linger) _log.Info($"connection #{conn.Id} ended: {reason}; its state kept {_options.SwitchGraceMs / 1000.0:0.#} s for the phone to come back");
        else _log.Info($"connection #{conn.Id} ended: {reason}");
        if (wasCurrent) RaiseChanged();
    }

    /// <summary>Forgets what a connection knew of the phone (it ended, and no other took its state over).</summary>
    private void ReleaseState(BridgeConnection conn)
    {
        conn.NowPlaying.Set(null, _clock.NowMs, false);
        conn.Queue.Clear();
        conn.Lists.Clear();
        conn.Covers.Clear();
        lock (_lock)
        {
            conn.Lyrics.Clear();
            conn.LyricsWanted = null;
            conn.LyricsSources = null;
        }
    }

    /// <summary>The same phone (by its name in HELLO): it may continue the other's session.</summary>
    private static bool SamePhone(BridgeConnection a, string phoneName) =>
        phoneName.Length > 0 && string.Equals(a.PhoneName, phoneName, StringComparison.Ordinal);

    /// <summary>Handles one message on the connection's reader thread. Returns false to stop reading.</summary>
    private bool Handle(BridgeConnection conn, BridgeMessage message)
    {
        switch (conn.Phase)
        {
            case ConnectionPhase.Retired:
                return true; // draining until the peer closes
            case ConnectionPhase.Pending:
                switch (message)
                {
                    case HelloMessage hello:
                        OnHello(conn, hello);
                        return true;
                    case UnknownMessage:
                        return true;
                    case ByeMessage:
                        return false;
                    default:
                        throw new ProtocolException($"expected HELLO, got {message.Type}");
                }
        }

        switch (message)
        {
            case HelloMessage:
                throw new ProtocolException("second HELLO on one connection");
            case PingMessage ping:
                conn.Send(new PongMessage(ping.Token));
                break;
            case LogMessage line:
                _log.Info($"connection #{conn.Id}: phone: {line.Text}");
                break;
            case NowPlayingMessage np:
                conn.NowPlaying.Set(np, _clock.NowMs, AnyStreamPlaying(conn));
                RaiseChanged();
                break;
            case QueueMessage q:
                if (conn.Queue.Apply(q)) RaiseChanged();
                break;
            case QueueItemsMessage items:
                if (conn.Queue.Apply(items)) RaiseChanged();
                break;
            case ListsMessage lists:
                if (conn.Lists.Apply(lists)) RaiseChanged();
                break;
            case ListInfoMessage info:
                if (conn.Lists.Apply(info, _clock.NowMs)) RaiseChanged();
                break;
            case ListItemsMessage listItems:
                if (conn.Lists.Apply(listItems)) RaiseChanged();
                break;
            case LyricsMessage lyrics:
                lock (_lock) conn.Lyrics.Apply(lyrics);
                RaiseChanged();
                break;
            case LyricsExtraMessage extra:
                lock (_lock) conn.Lyrics.Apply(extra);
                RaiseChanged();
                break;
            case CoverMessage cover:
                conn.Covers.Apply(cover);
                RaiseChanged();
                break;
            case LyricsSourcesMessage sources:
                lock (_lock) conn.LyricsSources = sources;
                RaiseChanged();
                break;
            case JobMessage job:
                if (_jobs is { } jobs) jobs.OnJob(conn, job, IsWired(conn));
                else conn.Send(new JobDoneMessage(job.JobId, JobResult.NoEngine, "this PC has no lyrics engine"));
                break;
            case JobAudioMessage jobAudio:
                _jobs?.OnAudio(conn, jobAudio);
                break;
            case EnhanceStatusMessage status:
                lock (_lock) _enhanceStatus = status.Idle ? null : status;
                RaiseChanged();
                break;
            case JobCancelMessage jobCancel:
                _jobs?.OnCancel(conn, jobCancel.JobId);
                break;
            case NoticeMessage notice:
                _log.Info($"connection #{conn.Id}: notice \"{notice.Text}\"");
                lock (_lock) _notice = new NoticeSnapshot(notice.Text, (_notice?.Serial ?? 0) + 1);
                RaiseChanged();
                break;
            case ByeMessage bye:
                _log.Info($"connection #{conn.Id}: phone sent BYE {(int)bye.Reason} \"{bye.Message}\"");
                return false;
            case StreamOpenMessage open:
                OpenStream(conn, open);
                break;
            case StreamAudioMessage audio:
                OnAudio(conn, audio);
                break;
            // A stream id the server has no stream for may be an extension's (a render stream shares stream ids).
            case StreamPlayMessage m: if (!ExtensionStream(conn, m.StreamId, m)) WithStream(conn, m.StreamId, s => s.Buffer.Play()); break;
            case StreamPauseMessage m: if (!ExtensionStream(conn, m.StreamId, m)) WithStream(conn, m.StreamId, s => s.Buffer.Pause()); break;
            case StreamGainMessage m: if (!ExtensionStream(conn, m.StreamId, m)) WithStream(conn, m.StreamId, s => s.Buffer.SetGain(m.Gain)); break;
            case StreamDrainMessage m: if (!ExtensionStream(conn, m.StreamId, m)) WithStream(conn, m.StreamId, Drain); break;
            case StreamCloseMessage m: if (!ExtensionStream(conn, m.StreamId, m)) CloseStream(conn, m.StreamId); break;
            case UnknownMessage:
                OfferToExtensions(conn, message);
                break;
            default:
                // The library's messages and the like go to the extensions; with none taking it, a PC → phone type
                // arriving at the PC (or one nothing here speaks) is skipped like an unknown type.
                if (!OfferToExtensions(conn, message)) _log.Warn($"connection #{conn.Id}: ignoring {message.Type} from the phone");
                break;
        }
        return true;
    }

    // ---- Extensions (docs/pc-library-sync.md: the library sync, render streams and lyrics results plug in here)

    private IBridgeExtension[] _extensions = Array.Empty<IBridgeExtension>();

    /// <summary>
    /// Adds an extension: it is offered every message of the current connection the server doesn't handle itself, told
    /// of each connection that completes HELLO and of its end, and its <see cref="IBridgeExtension.WelcomeFlags"/> go
    /// into WELCOME. Add extensions before phones connect: one that connected earlier isn't told of it.
    /// </summary>
    public void AddExtension(IBridgeExtension extension)
    {
        lock (_lock) _extensions = _extensions.Append(extension).ToArray();
    }

    private IBridgeExtension[] Extensions
    {
        get { lock (_lock) return _extensions; }
    }

    /// <summary>Runs one extension's call; a failure is logged (a <see cref="ProtocolException"/> ends the connection).</summary>
    private T CallExtension<T>(IBridgeExtension extension, Func<T> call, T fallback, string what)
    {
        try { return call(); }
        catch (ProtocolException) { throw; }
        catch (Exception e)
        {
            _log.Error($"extension {extension.GetType().Name}: {what} failed", e);
            return fallback;
        }
    }

    /// <summary>Offers a message to the extensions in order; true when one handled it.</summary>
    private bool OfferToExtensions(BridgeConnection conn, BridgeMessage message)
    {
        foreach (var x in Extensions)
            if (CallExtension(x, () => x.OnMessage(conn, message), false, $"{message.Type}")) return true;
        return false;
    }

    /// <summary>A stream control for a stream the server doesn't have, taken by an extension (a render stream).</summary>
    private bool ExtensionStream(BridgeConnection conn, uint streamId, BridgeMessage message)
    {
        var extensions = Extensions;
        if (extensions.Length == 0) return false;
        lock (conn.StreamsLock)
            if (conn.Streams.ContainsKey(streamId)) return false;
        return OfferToExtensions(conn, message);
    }

    /// <summary>An extension's query (not a message): any failure is logged and gives <paramref name="fallback"/>.</summary>
    private T CallExtensionQuietly<T>(IBridgeExtension extension, Func<T> call, T fallback = default!)
    {
        try { return call(); }
        catch (Exception e)
        {
            _log.Error($"extension {extension.GetType().Name}: a query failed", e);
            return fallback;
        }
    }

    /// <summary>Whether any stream, the server's or an extension's, is actually playing.</summary>
    private bool AnyStreamPlaying(BridgeConnection conn) =>
        conn.AnyStreamPlaying() || Extensions.Any(x => CallExtensionQuietly(x, () => x.AnyStreamPlaying(conn)));

    /// <summary>The extensions' STATUS lines.</summary>
    private StreamStatusEntry[] ExtensionStatus(BridgeConnection conn)
    {
        var extensions = Extensions;
        if (extensions.Length == 0) return Array.Empty<StreamStatusEntry>();
        return extensions.SelectMany(x => CallExtensionQuietly(x, () => x.StreamStatus(conn), Array.Empty<StreamStatusEntry>())).ToArray();
    }

    private void OnHello(BridgeConnection conn, HelloMessage hello)
    {
        if (hello.Version != ProtocolConstants.Version)
        {
            _log.Warn($"connection #{conn.Id}: protocol version {hello.Version} is not supported");
            lock (_lock) conn.Phase = ConnectionPhase.Retired;
            conn.SendAndClose(new ByeMessage(ByeReason.UnsupportedVersion,
                $"protocol version {hello.Version} is not supported; this PC speaks version {ProtocolConstants.Version}"), _clock.NowMs);
            return;
        }

        BridgeConnection? old, lingering, adopted = null;
        lock (_lock)
        {
            if (_shutDown || conn.IsClosed) return;
            old = _current;
            lingering = _lingering;
            _lingering = null;
            if (old is not null) old.Phase = ConnectionPhase.Retired;
            conn.Phase = ConnectionPhase.Active;
            conn.PhoneName = hello.PhoneName;
            conn.PhoneAppVersion = hello.AppVersion;
            conn.PhoneFlags = hello.Flags;
            // The same phone on another link: it continues its session (nothing in the window empties meanwhile).
            if (old is not null && SamePhone(old, hello.PhoneName)) adopted = old;
            else if (lingering is not null && SamePhone(lingering, hello.PhoneName)) adopted = lingering;
            if (adopted is not null) conn.AdoptState(adopted);
            // The session's number is shared by the same phone's links, so an extension can key state per session.
            conn.SessionId = adopted?.SessionId ?? ++_nextSessionId;
            _current = conn;
        }
        if (lingering is not null && lingering != adopted) ReleaseState(lingering);
        if (old is not null)
        {
            _log.Info($"connection #{old.Id} replaced by #{conn.Id}");
            DiscardStreams(old);
            old.SendAndClose(new ByeMessage(ByeReason.Replaced, "replaced by a newer connection"), _clock.NowMs);
        }
        _log.Info($"connection #{conn.Id}: HELLO from \"{hello.PhoneName}\" (Prismatica {hello.AppVersion}) over {conn.Transport.RemoteDescription}" +
                  (adopted is not null ? $", continuing #{adopted.Id}'s session" : ""));
        // Flags: what the extensions offer (bit 0, the library, once something here speaks it); 0 without any.
        var extensions = Extensions;
        ushort flags = 0;
        foreach (var x in extensions) flags |= CallExtensionQuietly(x, () => x.WelcomeFlags, (ushort)0);
        conn.Send(new WelcomeMessage(ProtocolConstants.Version, flags, _options.MaxBufferMs, _options.PcName, _options.AppVersion));
        conn.Send(MakeOutputMessage());
        // The lyrics engine is offered only on the cable (its jobs are tens of megabytes each way).
        if (_jobs is { } jobs && IsWired(conn)) conn.Send(jobs.Engine.Status.ToMessage());
        conn.ExtensionsWelcomed = extensions;
        foreach (var x in extensions) CallExtension(x, () => { x.OnWelcome(conn); return true; }, false, "OnWelcome");
        try { PhoneConnected?.Invoke(hello.PhoneName, conn.Transport.RemoteDescription); }
        catch (Exception e) { _log.Error("PhoneConnected handler failed", e); }
        RaiseChanged();
    }

    // ---- Lyrics enhancement (docs/pc-bridge.md, "Lyrics enhancement on the PC")

    private EnhanceJobs? _jobs;
    private EnhanceStatusMessage? _enhanceStatus;

    /// <summary>What the phone's enhancement queue said it's doing last (null: nothing, or no phone).</summary>
    public EnhanceStatusMessage? PhoneEnhanceStatus
    {
        get { lock (_lock) return _current is null ? null : _enhanceStatus; }
    }

    /// <summary>Takes the phone's enhancement jobs from now on, and tells a wired phone the engine's state as it changes.</summary>
    public void AttachEnhance(EnhanceJobs jobs)
    {
        _jobs = jobs;
        jobs.Engine.StatusChanged += () =>
        {
            BridgeConnection? conn;
            lock (_lock) conn = _current;
            if (conn is not null && IsWired(conn)) conn.Send(jobs.Engine.Status.ToMessage());
        };
    }

    private static bool IsWired(BridgeConnection conn) => LinkKinds.Of(conn.Transport.RemoteDescription) == LinkKind.Usb;

    private OutputMessage MakeOutputMessage()
    {
        OutputDeviceInfo info;
        try { info = _audio.CurrentOutput; }
        catch (Exception e)
        {
            _log.Warn($"output device info unavailable: {e.Message}");
            info = new OutputDeviceInfo("", 0, 0, 0);
        }
        return new OutputMessage(info.Name, info.SampleRate, info.Channels, info.BitsPerSample);
    }

    // ---- Streams ----

    private void OpenStream(BridgeConnection conn, StreamOpenMessage m)
    {
        string format;
        int bitsPerSample;
        switch (m.Codec)
        {
            case StreamCodec.Flac:
                if (m.Channels is < 1 or > 8) throw new ProtocolException($"stream {m.StreamId}: {m.Channels} channels");
                if (m.BitsPerSample is not (16 or 24)) throw new ProtocolException($"stream {m.StreamId}: {m.BitsPerSample} bits per sample");
                if (m.SampleRate is < 1 or > 655350) throw new ProtocolException($"stream {m.StreamId}: sample rate {m.SampleRate}");
                bitsPerSample = m.BitsPerSample;
                format = $"FLAC {m.BitsPerSample}-bit {m.SampleRate} Hz";
                break;
            case StreamCodec.Opus:
                if (m.SampleRate != OpusStreamDecoder.SampleRate)
                    throw new ProtocolException($"stream {m.StreamId}: Opus at {m.SampleRate} Hz (only {OpusStreamDecoder.SampleRate})");
                if (m.Channels is < 1 or > 2) throw new ProtocolException($"stream {m.StreamId}: Opus with {m.Channels} channels");
                bitsPerSample = 16; // decoded to float; the field is 16 by the doc and not used
                format = $"Opus {m.SampleRate} Hz, pre-skip {m.PreSkip}";
                break;
            default:
                throw new ProtocolException($"stream {m.StreamId}: unsupported codec {(byte)m.Codec}");
        }

        var buffer = new StreamBuffer(m.StreamId, (int)m.SampleRate, m.Channels, bitsPerSample, m.StartThresholdMs,
            m.InitialGain, _options.MaxBufferSeconds, () => _clock.NowMs, m.Codec);
        uint mask = ChannelMasks.Resolve(m.ChannelMask, m.Channels);
        IStreamDecoder decoder = m.Codec == StreamCodec.Opus
            ? new OpusStreamDecoder(m.StreamId, m.Channels, m.PreSkip)
            : new FlacStreamDecoder(message => _log.Warn(message));
        var stream = new ActiveStream(buffer, mask, decoder);
        lock (conn.StreamsLock)
        {
            string? refused = conn.StreamsDiscarded ? ""
                : conn.Streams.ContainsKey(m.StreamId) ? $"stream id {m.StreamId} is already open"
                : conn.Streams.Count >= _options.MaxStreams ? $"more than {_options.MaxStreams} streams"
                : null;
            if (refused is not null)
            {
                decoder.Dispose();
                if (refused.Length == 0) return;
                throw new ProtocolException(refused);
            }
            conn.Streams.Add(m.StreamId, stream);
        }
        _log.Info($"connection #{conn.Id}: stream {m.StreamId} opened: {format}, " +
                  $"{m.Channels} ch (mask 0x{mask:x}), threshold {m.StartThresholdMs} ms, gain {m.InitialGain}");

        IStreamOutput? output = null;
        try { output = _audio.CreateOutput(buffer, mask); }
        catch (Exception e) { _log.Error($"stream {m.StreamId}: creating its output failed", e); }
        bool discarded;
        lock (conn.StreamsLock)
        {
            discarded = conn.StreamsDiscarded || !conn.Streams.ContainsKey(m.StreamId);
            if (!discarded) stream.Output = output;
        }
        if (discarded) SafeDispose(output);
        RaiseChanged();
    }

    private void OnAudio(BridgeConnection conn, StreamAudioMessage m)
    {
        ActiveStream? s;
        lock (conn.StreamsLock) conn.Streams.TryGetValue(m.StreamId, out s);
        if (s is null)
        {
            // A render stream's inline audio (render streams share stream ids): an extension's.
            if (OfferToExtensions(conn, m)) return;
            _log.Warn($"connection #{conn.Id}: audio for unknown stream {m.StreamId} ignored");
            return;
        }
        s.Decoder.Decode(m, s.Buffer);
    }

    private static void Drain(ActiveStream s)
    {
        s.Decoder.Drain();
        s.Buffer.Drain();
    }

    private void WithStream(BridgeConnection conn, uint id, Action<ActiveStream> action)
    {
        ActiveStream? s;
        lock (conn.StreamsLock) conn.Streams.TryGetValue(id, out s);
        if (s is null)
        {
            _log.Warn($"connection #{conn.Id}: command for unknown stream {id} ignored");
            return;
        }
        action(s);
    }

    private void CloseStream(BridgeConnection conn, uint id)
    {
        ActiveStream? s;
        bool lastOne;
        lock (conn.StreamsLock)
        {
            if (!conn.Streams.Remove(id, out s))
            {
                _log.Warn($"connection #{conn.Id}: close of unknown stream {id} ignored");
                return;
            }
            lastOne = conn.Streams.Count == 0;
        }
        StopStream(s);
        _log.Info($"connection #{conn.Id}: stream {id} closed");
        if (lastOne) SendStatus(conn); // the one STATUS after the last stream closes
        RaiseChanged();
    }

    private void StopStream(ActiveStream s)
    {
        s.Buffer.Close();
        SafeDispose(s.Output);
        SafeDispose(s.Decoder);
    }

    private void DiscardStreams(BridgeConnection conn)
    {
        List<ActiveStream> streams;
        lock (conn.StreamsLock)
        {
            conn.StreamsDiscarded = true;
            streams = conn.Streams.Values.ToList();
            conn.Streams.Clear();
        }
        foreach (var s in streams) StopStream(s);
        if (streams.Count > 0) RaiseChanged();
    }

    private void SafeDispose(IDisposable? d)
    {
        if (d is null) return;
        try { d.Dispose(); }
        catch (Exception e) { _log.Error("disposing a stream output failed", e); }
    }

    // ---- Tick: STATUS and timeouts ----

    private void TickLoop()
    {
        while (!_stopTick.Wait(_options.TickIntervalMs))
        {
            try { Tick(); }
            catch (Exception e) { _log.Error("tick failed", e); }
        }
    }

    /// <summary>Sends STATUS when due and closes connections that went silent. Called by the tick thread or by tests.</summary>
    public void Tick()
    {
        long now = _clock.NowMs;
        BridgeConnection[] conns;
        BridgeConnection? current, expired = null;
        lock (_lock)
        {
            conns = _connections.ToArray();
            current = _current;
            if (_lingering is not null && now >= _lingerUntilMs)
            {
                expired = _lingering;
                _lingering = null;
            }
        }
        if (expired is not null)
        {
            _log.Info($"connection #{expired.Id}: the phone didn't come back; it's disconnected");
            ReleaseState(expired);
            RaiseChanged();
        }
        foreach (var c in conns)
        {
            if (c.ClosingSinceMs >= 0 && now - c.ClosingSinceMs > _options.CloseGraceMs)
            {
                c.Abort();
            }
            else if (now - Volatile.Read(ref c.LastReceiveMs) > _options.ReceiveTimeoutMs)
            {
                _log.Warn($"connection #{c.Id}: nothing received for {_options.ReceiveTimeoutMs / 1000} s; closing");
                c.Abort();
            }
        }
        if (current is not null && !current.IsClosed)
        {
            var extensions = Extensions;
            foreach (var x in extensions)
            {
                try { x.OnTick(current, now); }
                catch (Exception e) { _log.Error($"extension {x.GetType().Name}: OnTick failed", e); }
            }
            current.NowPlaying.Sample(now, AnyStreamPlaying(current));
            ActiveStream[] streams;
            lock (current.StreamsLock) streams = current.Streams.Values.ToArray();
            var extra = ExtensionStatus(current);
            if (streams.Length == 0 && extra.Length == 0)
            {
                // An extension's last stream has gone: the one (empty) STATUS after the last stream closes. Only to a
                // phone that has render streams (an older phone never got an empty STATUS, so it keeps not getting one).
                if (extensions.Length > 0 && (current.PhoneFlags & ProtocolConstants.FlagLibrary) != 0 &&
                    current.LastStatus is { Length: > 0 } && now - current.LastStatusMs >= _options.StatusIntervalMs)
                    SendStatus(current, Array.Empty<StreamStatusEntry>());
                return;
            }

            if (!current.LinkStalled && now - Volatile.Read(ref current.LastReceiveMs) >= _options.LinkStallMs &&
                streams.Any(s => s.Buffer.IsPlaying))
            {
                SetLinkStalled(current, true);
            }

            if (now - current.LastStatusMs < _options.StatusIntervalMs) return;
            var entries = streams.Select(s => s.Buffer.GetStatus()).Concat(extra).OrderBy(e => e.StreamId).ToArray();
            bool active = streams.Any(s => s.Buffer.IsActive) ||
                          extensions.Any(x => CallExtensionQuietly(x, () => x.AnyStreamActive(current)));
            // Active: every 100 ms. Otherwise (paused, ended, not yet played) only when something in it changed, so
            // an idle stream doesn't keep the phone's radio busy.
            if (active || current.LastStatus is null || !entries.SequenceEqual(current.LastStatus))
                SendStatus(current, entries);
        }
    }

    private void SendStatus(BridgeConnection conn, StreamStatusEntry[]? entries = null)
    {
        if (entries is null)
        {
            StreamStatusEntry[] own;
            lock (conn.StreamsLock) own = conn.Streams.Values.Select(s => s.Buffer.GetStatus()).ToArray();
            entries = own.Concat(ExtensionStatus(conn)).OrderBy(e => e.StreamId).ToArray();
        }
        conn.LastStatusMs = _clock.NowMs;
        conn.LastStatus = entries;
        conn.Send(new StatusMessage(entries));
    }

    private void SetLinkStalled(BridgeConnection conn, bool stalled)
    {
        lock (conn.StreamsLock)
        {
            if (conn.LinkStalled == stalled) return;
            conn.LinkStalled = stalled;
            foreach (var s in conn.Streams.Values) s.Buffer.SetLinkStalled(stalled);
        }
        if (stalled) _log.Warn($"connection #{conn.Id}: nothing received for {_options.LinkStallMs / 1000} s; holding playout");
        else _log.Info($"connection #{conn.Id}: data again; playout continues");
    }

    // ---- Control from the app ----

    /// <summary>The default output changed: tell the phone (OUTPUT).</summary>
    public void NotifyOutputChanged()
    {
        BridgeConnection? current;
        lock (_lock) current = _current;
        current?.Send(MakeOutputMessage());
    }

    /// <summary>
    /// Asks the phone to act as if one of its playback buttons was pressed (COMMAND). Any thread. Returns false when no
    /// phone is connected (nothing is sent).
    /// </summary>
    public bool SendCommand(BridgeCommand command, long argument = 0, string uid = "", long targetIndex = 0, string targetUid = "")
    {
        var current = ActiveConnection();
        if (current is null) return false;
        if (!CommandMessage.TakesArgument(command)) argument = 0;
        if (!CommandMessage.TakesUid(command)) uid = "";
        if (command != BridgeCommand.MoveQueued)
        {
            targetIndex = 0;
            targetUid = "";
        }
        string arg = command switch
        {
            BridgeCommand.SeekTo or BridgeCommand.SeekBy or BridgeCommand.LyricsOffset => $" {argument} ms",
            BridgeCommand.PlayQueued or BridgeCommand.RemoveQueued => $" index {argument}, uid \"{uid}\"",
            _ when CommandMessage.TakesArgument(command) => $" {argument}",
            BridgeCommand.MoveQueued => $" index {argument}, uid \"{uid}\" into index {targetIndex}, uid \"{targetUid}\"",
            _ => "",
        };
        _log.Info($"connection #{current.Id}: COMMAND {command}{arg}");
        return current.Send(new CommandMessage(command, argument, uid ?? "", targetIndex, targetUid ?? ""));
    }

    /// <summary>
    /// Moves the song at queue position <paramref name="from"/> into the place of the one at <paramref name="to"/>
    /// (COMMAND 11 with both songs' queue index and uid), shown moved at once until the phone's answer
    /// (<see cref="QueueMirror.Move"/>). Only songs still to come, to places still to come, both loaded. False if
    /// not connected or it can't be moved.
    /// </summary>
    public bool MoveQueued(int from, int to)
    {
        var current = ActiveConnection();
        var q = current?.Queue.Snapshot;
        if (current is null || q is null) return false;
        if (!q.Items.TryGetValue(from, out var song) || !q.Items.TryGetValue(to, out var target)) return false;
        if (!current.Queue.Move(from, to, _clock.NowMs)) return false;
        bool sent = SendCommand(BridgeCommand.MoveQueued, song.QueueIndex, song.Uid, target.QueueIndex, target.Uid);
        RaiseChanged();
        return sent;
    }

    private BridgeConnection? ActiveConnection()
    {
        lock (_lock) return _current is { Phase: ConnectionPhase.Active } c ? c : null;
    }

    // ---- Lists, search and lyrics ----

    /// <summary>
    /// Asks for positions <paramref name="first"/>.. of a list (LIST_REQUEST with the version the PC has, 0 none; at
    /// most 100, clamped to the list once its length is known). Marks them asked for. False when not connected.
    /// </summary>
    public bool RequestList(string listId, int first, int count)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        var mirror = current.Lists.Mirror(listId);
        var s = mirror.Snapshot;
        first = Math.Max(0, first);
        count = Math.Min(count, ListRequestMessage.MaxCount);
        if (s.Known) count = Math.Min(count, s.Count - first);
        if (count <= 0) return false;
        mirror.MarkRequested(first, count, _clock.NowMs);
        return current.Send(new ListRequestMessage(listId, s.Known ? s.Version : 0, (uint)first, (ushort)count, s.Filter));
    }

    /// <summary>
    /// Shows only a list's songs matching <paramref name="filter"/> ("" the whole list), as the phone's own search of a
    /// list finds them: what's loaded goes, positions are then within the matches. False when not connected.
    /// </summary>
    public bool SetListFilter(string listId, string filter)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        if (current.Lists.Mirror(listId).SetFilter(filter)) RaiseChanged();
        return true;
    }

    /// <summary>
    /// Opens a page found in a list (a row with <see cref="ListItemFlags.Page"/>: an album, artist, playlist or show):
    /// OPEN; the phone loads it into the list "open" and announces it. False when not connected.
    /// </summary>
    public bool OpenPage(string listId, int position, string key)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        current.Lists.NoteOpen();
        _log.Info($"connection #{current.Id}: OPEN \"{listId}\" {position} \"{key}\"");
        bool sent = current.Send(new OpenMessage(listId, (uint)Math.Max(0, position), key));
        RaiseChanged();
        return sent;
    }

    /// <summary>Asks for whatever of a list's positions <paramref name="first"/>..<paramref name="last"/> isn't loaded or asked for. Requests sent.</summary>
    public int RequestListRange(string listId, int first, int last)
    {
        var current = ActiveConnection();
        if (current is null) return 0;
        int sent = 0;
        foreach (var (start, count) in current.Lists.Mirror(listId).MissingRanges(first, last, _clock.NowMs))
            if (RequestList(listId, start, count)) sent++;
        return sent;
    }

    /// <summary>
    /// Searches songs (SEARCH with a new query id; an empty query clears). The old results are dropped at once; the
    /// answer comes as the list "search". False when not connected.
    /// </summary>
    public bool Search(string query, string? pill = null)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        // A pill only to a phone that offers pills (an older one doesn't know the field).
        if (current.Lists.Snapshot(_clock.NowMs).Pills.Count == 0) pill = null;
        uint id = current.Lists.StartSearch(query, _clock.NowMs, pill);
        _log.Info($"connection #{current.Id}: SEARCH {id} \"{query.Trim()}\"{(pill is null ? "" : $" ({pill})")}");
        bool sent = current.Send(new SearchMessage(id, query.Trim(), pill));
        RaiseChanged();
        return sent;
    }

    /// <summary>Plays from a list (COMMAND 12): the list, the song's position and key, and how. False when not connected.</summary>
    public bool PlayFromList(string listId, int position, string key, PlayHow how)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        _log.Info($"connection #{current.Id}: COMMAND PlayFromList \"{listId}\" {position} \"{key}\" {how}");
        return current.Send(new CommandMessage(BridgeCommand.PlayFromList, Math.Max(0, position), key, ListId: listId, How: how));
    }

    /// <summary>
    /// Whether the PC shows lyrics now: LYRICS_REQUEST for <paramref name="songId"/> when they appear, "-" when they
    /// go. Sent only when that changes (the phone sends the next song's lyrics by itself). False when not connected.
    /// </summary>
    public bool SetLyricsWanted(bool wanted, string songId = "")
    {
        var current = ActiveConnection();
        if (current is null) return false;
        lock (_lock)
        {
            if (current.LyricsWanted == wanted) return true;
            current.LyricsWanted = wanted;
        }
        return current.Send(new LyricsRequestMessage(wanted ? songId : LyricsRequestMessage.Stop));
    }

    /// <summary>Asks for a song's lyrics now (LYRICS_REQUEST), even if lyrics were already wanted.</summary>
    public bool RequestLyrics(string songId)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        lock (_lock) current.LyricsWanted = true;
        return current.Send(new LyricsRequestMessage(songId));
    }

    /// <summary>
    /// A song menu's action (SONG_ACTION) on a list's row (its list id, position and key), a queued song
    /// (<see cref="SongActionMessage.QueueListId"/>, its queue index and uid) or the song playing
    /// (<see cref="SongActionMessage.NowListId"/>). The phone answers with NOTICE. False when not connected.
    /// </summary>
    public bool SongAction(string listId, int position, string key, SongAction action, string argument = "")
    {
        var current = ActiveConnection();
        if (current is null) return false;
        _log.Info($"connection #{current.Id}: SONG_ACTION {action} on \"{listId}\" {position} \"{key}\"{(argument.Length > 0 ? $" \"{argument}\"" : "")}");
        return current.Send(new SongActionMessage(listId, (uint)Math.Max(0, position), key ?? "", action, argument ?? ""));
    }

    /// <summary>
    /// One action for several songs of a list or the queue (SONG_ACTIONS), picked together. The phone answers with
    /// NOTICE. False when not connected or nothing's picked.
    /// </summary>
    public bool SongActions(string listId, SongAction action, string argument, IReadOnlyList<SongRef> songs)
    {
        var current = ActiveConnection();
        if (current is null || songs.Count == 0) return false;
        _log.Info($"connection #{current.Id}: SONG_ACTIONS {action} on {songs.Count} song(s) of \"{listId}\"{(argument.Length > 0 ? $" \"{argument}\"" : "")}");
        return current.Send(new SongActionsMessage(listId, action, argument, songs));
    }

    /// <summary>Pause, resume or cancel the phone's enhancement queue (ENHANCE_CONTROL). False when not connected.</summary>
    public bool ControlEnhance(EnhanceControl control)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        _log.Info($"connection #{current.Id}: ENHANCE_CONTROL {control}");
        return current.Send(new EnhanceControlMessage(control));
    }

    /// <summary>Asks for what each lyrics source has for the song (LYRICS_SOURCES_REQUEST; "" the song playing).</summary>
    public bool RequestLyricsSources(string songId)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        return current.Send(new LyricsSourcesRequestMessage(songId ?? ""));
    }

    /// <summary>These lyrics for the song from now on (LYRICS_SOURCE); the phone sends LYRICS again.</summary>
    public bool SetLyricsSource(string songId, string sourceId)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        _log.Info($"connection #{current.Id}: LYRICS_SOURCE \"{sourceId}\" for \"{songId}\"");
        return current.Send(new LyricsSourceMessage(songId ?? "", sourceId));
    }

    /// <summary>Removes a queued song (COMMAND 15: its queue index and uid). Never the song playing: the caller checks.</summary>
    public bool RemoveQueued(uint queueIndex, string uid) => SendCommand(BridgeCommand.RemoveQueued, queueIndex, uid);

    /// <summary>Stops lyrics (LYRICS_REQUEST "-"), if they were wanted.</summary>
    public bool StopLyrics() => SetLyricsWanted(false);

    /// <summary>
    /// Plays a queued song (COMMAND 10): its queue index and uid from QUEUE_ITEMS. With the row's
    /// <paramref name="position"/>, that row shows as current at once, until the phone's next QUEUE
    /// (<see cref="QueueMirror.Pick"/>). False when not connected.
    /// </summary>
    public bool PlayQueued(uint queueIndex, string uid, int position = -1)
    {
        var current = ActiveConnection();
        if (current is null) return false;
        if (position >= 0) current.Queue.Pick(uid, position, _clock.NowMs);
        if (SendCommand(BridgeCommand.PlayQueued, queueIndex, uid)) { RaiseChanged(); return true; }
        return false;
    }

    /// <summary>
    /// Asks the phone for queue positions <paramref name="first"/>.. (QUEUE_REQUEST of the version known now, at most
    /// 100; clamped to the queue). Marks them as asked for. False when not connected or no queue is known.
    /// </summary>
    public bool RequestQueue(int first, int count)
    {
        var current = ActiveConnection();
        var q = current?.Queue.Snapshot;
        if (current is null || q is null) return false;
        first = Math.Max(0, first);
        count = Math.Min(Math.Min(count, QueueRequestMessage.MaxCount), q.Count - first);
        if (count <= 0) return false;
        current.Queue.MarkRequested(first, count, _clock.NowMs);
        return current.Send(new QueueRequestMessage(q.Version, (uint)first, (ushort)count));
    }

    /// <summary>
    /// Asks for whatever of positions <paramref name="first"/>..<paramref name="last"/> isn't loaded or already asked
    /// for, in requests of at most 100. Returns how many requests went out.
    /// </summary>
    public int RequestQueueRange(int first, int last)
    {
        var current = ActiveConnection();
        if (current is null) return 0;
        int sent = 0;
        foreach (var (start, count) in current.Queue.MissingRanges(first, last, _clock.NowMs))
            if (RequestQueue(start, count)) sent++;
        return sent;
    }

    /// <summary>Ends the current connection with a BYE (e.g. 1 "disconnected on the PC"). Keeps accepting new ones.</summary>
    public void Disconnect(ByeReason reason, string message)
    {
        BridgeConnection? current, lingering;
        lock (_lock)
        {
            current = _current;
            _current = null;
            lingering = _lingering;
            _lingering = null;
            if (current is not null)
            {
                current.Phase = ConnectionPhase.Retired;
                current.ClosedByPc = true;
            }
        }
        if (lingering is not null)
        {
            ReleaseState(lingering);
            if (current is null) RaiseChanged();
        }
        if (current is null) return;
        _log.Info($"connection #{current.Id}: disconnecting (BYE {(int)reason})");
        DiscardStreams(current);
        current.SendAndClose(new ByeMessage(reason, message), _clock.NowMs);
        RaiseChanged();
    }

    /// <summary>Sends BYE 4 to the current phone, waits up to <paramref name="flushTimeout"/> for it to go out, closes everything.</summary>
    public void Shutdown(TimeSpan flushTimeout)
    {
        BridgeConnection? current;
        BridgeConnection[] all;
        lock (_lock)
        {
            if (_shutDown) return;
            _shutDown = true;
            current = _current;
            _current = null;
            all = _connections.ToArray();
            foreach (var c in all) c.Phase = ConnectionPhase.Retired;
        }
        _stopTick.Set();
        if (current is not null)
        {
            DiscardStreams(current);
            current.SendAndClose(new ByeMessage(ByeReason.ShuttingDown, "the PC is shutting down"), _clock.NowMs);
            current.WaitClosed(flushTimeout);
        }
        foreach (var c in all)
        {
            DiscardStreams(c);
            c.Abort();
        }
        RaiseChanged();
    }

    public void Dispose() => Shutdown(TimeSpan.FromSeconds(1));

    public BridgeSnapshot GetSnapshot()
    {
        BridgeConnection? current;
        bool switching = false;
        lock (_lock)
        {
            current = _current;
            if (current is null && _lingering is not null && _clock.NowMs < _lingerUntilMs)
            {
                current = _lingering;
                switching = true;
            }
        }
        long total = Interlocked.Read(ref _totalBytes);
        if (current is null) return new BridgeSnapshot(false, null, null, null, total, Array.Empty<StreamSnapshot>());
        current.NowPlaying.Sample(_clock.NowMs, current.AnyStreamPlaying());
        var nowPlaying = current.NowPlaying.Snapshot();
        current.Queue.Expire(_clock.NowMs);
        var queue = current.Queue.Snapshot;
        var lists = current.Lists.Snapshot(_clock.NowMs);
        LyricsMessage? lyrics;
        LyricsExtraMessage? lyricsExtra;
        LyricsSourcesMessage? sources;
        NoticeSnapshot? notice;
        string songId = nowPlaying?.Message.SongId ?? "";
        lock (_lock)
        {
            lyrics = current.Lyrics.Lyrics;
            lyricsExtra = current.Lyrics.CurrentExtra;
            sources = current.LyricsSources is { } s && (s.SongId.Length == 0 || songId.Length == 0 || s.SongId == songId) ? s : null;
            notice = _notice;
        }
        var cover = current.Covers.Of(songId);
        StreamSnapshot[] streams;
        lock (current.StreamsLock) streams = current.Streams.Values.Select(s => s.Buffer.GetSnapshot()).ToArray();
        return new BridgeSnapshot(true, current.PhoneName, current.PhoneAppVersion, current.Transport.RemoteDescription, total, streams, nowPlaying, queue, lists, lyrics, lyricsExtra,
            cover, sources, notice) { Switching = switching };
    }

    private void RaiseChanged()
    {
        try { Changed?.Invoke(); }
        catch (Exception e) { _log.Error("Changed handler failed", e); }
    }
}
