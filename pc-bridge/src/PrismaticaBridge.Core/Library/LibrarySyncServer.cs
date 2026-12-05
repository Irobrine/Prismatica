using System.Collections.Concurrent;
using System.Security.Cryptography;
using PrismaticaBridge.Core.Media;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core.Library;

/// <summary>A file coming in from the phone: its song and form, the bytes in so far (as last recorded) and its size.</summary>
public sealed record LibraryReceiving(string SongId, string FormId, ulong Received, ulong Size);

/// <summary>
/// What the window shows of the phone's sync: whether a phone that speaks the library is connected (its name, over the
/// cable or not), its latest LIB_STATUS (null until one came), the file coming in now (null: none), and the smoothed
/// transfer rate (bytes a second over the last few seconds while sending; 0 otherwise).
/// </summary>
public sealed record LibrarySyncSnapshot(bool PhoneConnected, string PhoneName, bool Wired, LibStatusMessage? Status, LibraryReceiving? Receiving, double BytesPerSecond = 0)
{
    public static readonly LibrarySyncSnapshot None = new(false, "", false, null, null);
}

/// <summary>
/// The start-up decode recheck (the decoders changed since files were stored): how many stored files it set out to check
/// (<see cref="Total"/>), how many it has gone through, how many now play from this PC, and whether it is still going.
/// </summary>
public sealed record LibraryRecheckSnapshot(int Checked, int Repaired, int Total, bool Running)
{
    public static readonly LibraryRecheckSnapshot None = new(0, 0, 0, false);
}

/// <summary>
/// The PC's side of the library sync (docs/pc-library-sync.md, "Protocol" 0x4A–0x59 and "The sync", package 5): LIBRARY
/// to the phone after WELCOME and when the store changes (at most once a second); the phone's lists, songs, covers,
/// lyrics, removals and sound settings into the store; inventory pages (LIB_HAVE); files over the cable, resumable,
/// checked by SHA-256, then decoded at both ends and placed (<see cref="DecodeProbe"/>) before LIB_FILE_DONE; and the
/// separated vocals the store holds back to a wired phone (LIB_STEM_OFFER/REQUEST/DATA/END), resumed from its kept part.
/// <para>
/// Threads: the reader thread only queues work (and keeps LIB_STATUS); one worker thread runs it in order, so a message
/// never overtakes an earlier one and the reader is never held up by the disk, a hash or a decode. LIBRARY is sent by
/// the worker when the server's tick finds the store changed.
/// </para>
/// <para>
/// Files: one at a time per link, only when <see cref="IExtensionLink.IsWired"/>. LIB_FILE_DATA must come at the
/// expected offset: a piece anywhere else (or past the size) ends the transfer with LIB_FILE_DONE 4 (cancelled) and
/// keeps the <c>.part</c> as far as it was in order, so the next LIB_FILE resumes from there; a piece for a transfer
/// that isn't open (it ended) is dropped. A LIB_FILE with the open transfer's number starts it again from the kept
/// part (the phone's pause and resume); one with another number is refused (ACK 3) unless the open one has been idle
/// for <see cref="StallMs"/> or the phone's LIB_STATUS says it stopped sending.
/// </para>
/// </summary>
public sealed class LibrarySyncServer : IBridgeExtension, IDisposable
{
    /// <summary>LIBRARY goes at most this often.</summary>
    public const int LibraryIntervalMs = 1000;

    /// <summary>The store's received bytes are brought up to date after this many bytes…</summary>
    public const ulong RecordEveryBytes = 4UL * 1024 * 1024;

    /// <summary>…or this long, whichever comes first.</summary>
    public const int RecordEveryMs = 2000;

    /// <summary>An open transfer with no piece for this long gives way to another LIB_FILE.</summary>
    public const int StallMs = 30_000;

    /// <summary>The largest file taken.</summary>
    public const ulong MaxFileSize = 4UL * 1024 * 1024 * 1024;

    /// <summary>The longest list taken (LIB_LIST_SONGS' total).</summary>
    public const uint MaxListSongs = 1_000_000;

    /// <summary>How many stems are offered at once (one is streamed at a time; the phone asks for the next).</summary>
    public const int MaxStemOffers = 4;

    /// <summary>The least time between two LIB_STEM_DATA pieces (as files go to the PC: one every 50 ms).</summary>
    public const int StemPieceIntervalMs = 50;

    /// <summary>While stems wait and the phone is wired, they're offered again this often (the cable comes up later than HELLO).</summary>
    public const int StemRetryMs = 60_000;

    /// <summary>A stem the phone declined waits this long before it's offered again (no room: not again this session).</summary>
    public const int StemDeclinedRetryMs = 5 * 60_000;

    /// <summary>Files whose check (fingerprint, decode probe) may be in flight at once; the receiver holds the next LIB_FILE meanwhile.</summary>
    public const int MaxPendingChecks = 8;

    /// <summary>Threads that check received files beside the receiver (so the next file's ACK never waits for a probe).</summary>
    public const int CheckThreads = 2;

    /// <summary>How often songs removed more than 30 days ago are purged.</summary>
    public static readonly TimeSpan PurgeEvery = TimeSpan.FromHours(1);

    private const int HashChunk = 1024 * 1024;

    private readonly LibraryStore _store;
    private readonly IBridgeLog _log;
    private readonly IAudioFileDecoderFactory? _decoders;
    private readonly Func<long> _nowMs;
    private readonly Func<DateTimeOffset> _wallClock;
    private readonly ConcurrentDictionary<int, LinkState> _links = new();
    /// <summary>What belongs to one phone session (its links share it: USB and Bluetooth are two connections of one).</summary>
    private readonly ConcurrentDictionary<long, SessionState> _sessions = new();
    private readonly BlockingCollection<Action> _queue = new();
    private readonly Thread _worker;
    /// <summary>The files received and waiting for (or in) their check: at most <see cref="MaxPendingChecks"/>.</summary>
    private readonly BlockingCollection<Action> _checks = new(MaxPendingChecks);
    private readonly SemaphoreSlim _checkSlots = new(MaxPendingChecks, MaxPendingChecks);
    private readonly CancellationTokenSource _checksCancel = new();
    private readonly Thread[] _checkers;
    private readonly Timer? _purgeTimer;
    private readonly object _snapshotLock = new();
    private readonly TransferRate _rate = new();
    private readonly LibraryDelivery _delivery = new();
    private readonly CancellationTokenSource _recheckCancel = new();
    private readonly Thread _recheckThread;
    private readonly object _recheckLock = new();
    private readonly TaskCompletionSource _recheckDone = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private LibrarySyncSnapshot _snapshot = LibrarySyncSnapshot.None;
    private LibraryRecheckSnapshot _recheck = LibraryRecheckSnapshot.None;
    private volatile LinkState? _current;
    private volatile bool _receiving;
    private volatile bool _disposed;

    /// <summary>
    /// Serves <paramref name="store"/>. <paramref name="decoders"/>: the decoder for the decode check (null: FFmpeg);
    /// <paramref name="nowMs"/> a monotonic clock in ms and <paramref name="wallClock"/> the time removals are stamped
    /// with (tests pass their own); <paramref name="purgeTimer"/> false leaves purging to <see cref="PurgeAsync"/>.
    /// </summary>
    public LibrarySyncServer(LibraryStore store, IBridgeLog? log = null, IAudioFileDecoderFactory? decoders = null,
        Func<long>? nowMs = null, Func<DateTimeOffset>? wallClock = null, bool purgeTimer = true)
    {
        _store = store;
        _log = log ?? NullBridgeLog.Instance;
        _decoders = decoders;
        _nowMs = nowMs ?? (() => Environment.TickCount64);
        _wallClock = wallClock ?? (() => DateTimeOffset.UtcNow);
        _store.Changed += OnStoreChanged;
        _worker = new Thread(Work) { IsBackground = true, Name = "library sync" };
        _worker.Start();
        // The checks run beside the receiver, so a DONE's probe never stops the next LIB_FILE from being answered.
        _checkers = new Thread[CheckThreads];
        for (int i = 0; i < _checkers.Length; i++)
            _checkers[i] = new Thread(CheckWork) { IsBackground = true, Name = $"library check {i + 1}" };
        foreach (Thread t in _checkers) t.Start();
        // The decoders may have changed since files were stored: check again (after the store opens, off every other thread).
        _recheckThread = new Thread(RecheckStoredFiles) { IsBackground = true, Name = "library recheck" };
        _recheckThread.Start();
        if (purgeTimer) _purgeTimer = new Timer(_ => Enqueue(() => Purge()), null, TimeSpan.FromMinutes(1), PurgeEvery);
    }

    /// <summary>The store this serves.</summary>
    public LibraryStore Store => _store;

    /// <summary>The phone's sync as last heard (see <see cref="LibrarySyncSnapshot"/>).</summary>
    public LibrarySyncSnapshot Snapshot
    {
        get { lock (_snapshotLock) return _snapshot; }
    }

    /// <summary>How the start-up decode recheck is going (see <see cref="LibraryRecheckSnapshot"/>).</summary>
    public LibraryRecheckSnapshot Recheck
    {
        get { lock (_recheckLock) return _recheck; }
    }

    /// <summary>Completes when the start-up decode recheck has finished (at once when there was nothing to check).</summary>
    public Task RecheckAsync() => _recheckDone.Task;

    /// <summary>Raised (on any thread) when <see cref="Snapshot"/> changed: a phone came or went, a LIB_STATUS, a file's progress.</summary>
    public event Action? Changed;

    /// <summary>A phone that speaks the library is connected (the controls can be sent).</summary>
    public bool CanControl => _current is { } c && !c.Link.IsClosed;

    /// <summary>The delivery to the phone's figures (the window's timed lyrics and vocals lines).</summary>
    public LibraryDeliverySnapshot Delivery => _delivery.Snapshot;

    /// <summary>What the connected phone still has to fetch, or null when no phone can take it.</summary>
    public LibraryDeliveryPending? PendingDelivery()
    {
        LinkState? state = _current;
        if (state is null || state.Link.IsClosed) return null;
        try
        {
            return new LibraryDeliveryPending((uint)_store.Usage().ResultsWaiting, _store.StemsToSendCount());
        }
        catch (Exception e) when (e is IOException or InvalidOperationException or Microsoft.Data.Sqlite.SqliteException)
        {
            return new LibraryDeliveryPending(0, 0);
        }
    }

    // ---- Controls (LIB_CONTROL, PC → phone): the window's buttons. False when no phone can take them.

    /// <summary>Starts a sync run of <paramref name="scope"/> (None: everything).</summary>
    public bool Start(LibScope scope = LibScope.All) =>
        SendControl(new LibControlMessage(LibControl.Start, scope == LibScope.None ? LibScope.All : scope));

    public bool Pause() => SendControl(new LibControlMessage(LibControl.Pause));

    public bool Resume() => SendControl(new LibControlMessage(LibControl.Resume));

    /// <summary>Cancels the run: the file coming in now ends (LIB_FILE_DONE 4) and its <c>.part</c> goes.</summary>
    public bool Cancel()
    {
        LinkState? state = _current;
        bool sent = SendControl(new LibControlMessage(LibControl.Cancel));
        if (state is not null)
            Enqueue(() =>
            {
                if (state.Transfer is not null) CloseTransfer(state, keepPart: false, LibFileResult.Cancelled);
            });
        return sent;
    }

    /// <summary>Sends LIBRARY again now (the phone looks at what's waiting). False when no phone can take it.</summary>
    public bool SendLibraryNow()
    {
        LinkState? state = _current;
        if (state is null || state.Link.IsClosed) return false;
        lock (state.Lock)
        {
            state.LibraryDirty = true;
            state.LibraryQueued = true;
        }
        return Enqueue(() => SendLibrary(state, force: true));
    }

    /// <summary>
    /// Asks the connected phone to fetch what's waiting now: LIBRARY at once, and the stems offered again (a manual send
    /// retries those skipped this session). False when no phone can take it.
    /// </summary>
    public bool Nudge()
    {
        LinkState? state = _current;
        if (state is null || state.Link.IsClosed) return false;
        SessionState? session = state.Session;
        bool queued = Enqueue(() =>
        {
            if (session is not null)
            {
                // A manual send retries what a decline put off (and what the phone had no room for at the time).
                session.StemRetryAfter.Clear();
                session.StemNoRoom.Clear();
                lock (session.Lock) session.LastStemOfferMs = long.MinValue / 2;
            }
            SendLibrary(state, force: true);
            if (session is not null) OfferStems(session);
        });
        if (queued)
        {
            lock (state.Lock)
            {
                state.LibraryDirty = true;
                state.LibraryQueued = true;
            }
            if (session is not null) lock (session.Lock) session.StemsDirty = true;
        }
        return queued;
    }

    /// <summary>
    /// Stops the delivery: the phone stops asking for timed lyrics (LIB_CONTROL 5) and the stem stream ends after the
    /// piece in flight (it goes on from that offset when resumed).
    /// </summary>
    public bool PauseDelivery()
    {
        _delivery.Pause();
        return SendControl(new LibControlMessage(LibControl.PauseDelivery));
    }

    /// <summary>Starts the delivery again: the phone asks for timed lyrics anew (LIB_CONTROL 6) and the stem goes on.</summary>
    public bool ResumeDelivery()
    {
        _delivery.Resume();
        bool sent = SendControl(new LibControlMessage(LibControl.ResumeDelivery));
        // A paused stem belongs to a session (the window doesn't know which link it went to): carry each on.
        foreach (SessionState session in _sessions.Values) Enqueue(() => ContinueStem(session));
        return sent;
    }

    private bool SendControl(LibControlMessage message)
    {
        LinkState? state = _current;
        if (state is null || state.Link.IsClosed) return false;
        return state.Link.Send(message);
    }

    // ---- IBridgeExtension

    public ushort WelcomeFlags => ProtocolConstants.FlagLibrary;

    public void OnWelcome(IExtensionLink link)
    {
        if (_disposed || !link.PhoneLibrary) return;
        LinkState state = _links.GetOrAdd(link.Id, _ => new LinkState(link));
        // The stocks' state belongs to the phone session: a request may come on the Bluetooth link for an offer made on
        // the cable, and the pieces must go out on the cable of the same session.
        SessionState session = _sessions.GetOrAdd(link.SessionId, id => new SessionState(id));
        if (!state.SessionCounted)
        {
            state.SessionCounted = true;
            state.Session = session;
            Interlocked.Increment(ref session.Links);
        }
        else if (state.Session is null) state.Session = session;
        _current = state;
        _rate.Reset();
        lock (state.Lock)
        {
            state.LibraryDirty = false;
            state.LibraryQueued = true;
        }
        // The stems wait for the tick: at HELLO the wired connector may not be up yet (the phone would decline).
        lock (session.Lock) session.StemsDirty = true;
        SetSnapshot(s => s with { PhoneConnected = true, PhoneName = link.PhoneName, Wired = link.IsWired, Status = null, Receiving = null, BytesPerSecond = 0 });
        // A batch of the timed lyrics waiting now (the stems have no count: they're offered once the cable is up).
        _delivery.Begin(ResultsWaitingSafe());
        Enqueue(() => SendLibrary(state, force: true));
    }

    private uint ResultsWaitingSafe()
    {
        try { return (uint)_store.Usage().ResultsWaiting; }
        catch (Exception e) when (e is IOException or InvalidOperationException or Microsoft.Data.Sqlite.SqliteException) { return 0; }
    }

    public bool OnMessage(IExtensionLink link, BridgeMessage message)
    {
        switch (message)
        {
            case LibStatusMessage m:
                OnStatus(link, m);
                return true;
            case LibHaveRequestMessage m:
                On(link, s => AnswerHave(s, m));
                return true;
            case LibListsMessage m:
                On(link, _ => _store.ReplaceLists(m));
                return true;
            case LibListSongsMessage m:
                On(link, s => TakeListSongs(s, m));
                return true;
            case LibSongMessage m:
                On(link, _ => _store.UpsertSong(m));
                return true;
            case LibFileMessage m:
                On(link, s => BeginFile(s, m));
                return true;
            case LibFileDataMessage m:
                On(link, s => TakeData(s, m));
                return true;
            case LibArtMessage m:
                On(link, _ => _store.SetArt(m.SongId, m.Jpeg));
                return true;
            case LibLyricsMessage m:
                On(link, _ => _store.UpsertLyrics(m));
                return true;
            case LibRemoveMessage m:
                On(link, _ => _store.MarkRemoved(m.SongIds ?? Array.Empty<string>(), _wallClock()));
                return true;
            case LibSoundMessage m:
                On(link, _ => _store.SetSound(m.Json));
                return true;
            case LibStemRequestMessage m:
                _log.Info($"library: the phone asks for stem offer {m.Offer} from {m.Offset} bytes (session {link.SessionId}, connection #{link.Id})");
                On(link, s => BeginStem(s, m));
                return true;
            case LibStemEndMessage m:
                On(link, s => EndStem(s, m));
                return true;
            case LibResultAckMessage m:
                // Counted for the window's delivery line; ResultDelivery (after this extension) does the rest.
                _delivery.Acked();
                return false;
            default:
                return false;
        }
    }

    public void OnClosed(IExtensionLink link)
    {
        if (!_links.TryRemove(link.Id, out LinkState? state)) return;
        state.Closed = true;
        bool sessionEnded = false;
        if (state.SessionCounted && state.Session is { } session && Interlocked.Decrement(ref session.Links) <= 0)
        {
            // Both links are gone (or this was the only one): the session's stems, offers and pause go with it.
            _sessions.TryRemove(session.Id, out _);
            sessionEnded = true;
        }
        if (_current == state)
        {
            _current = null;
            _rate.Reset();
            if (sessionEnded) _delivery.Clear();
            SetSnapshot(_ => LibrarySyncSnapshot.None);
        }
        else if (sessionEnded) _delivery.Clear();
        // A drop mid-file keeps the .part: the next LIB_FILE resumes from it.
        Enqueue(() =>
        {
            if (state.Transfer is not null) CloseTransfer(state, keepPart: true, done: null);
            state.Lists.Clear();
        });
    }

    public void OnTick(IExtensionLink link, long nowMs)
    {
        if (!_links.TryGetValue(link.Id, out LinkState? state)) return;
        long now = _nowMs();
        bool library = false, stems = false;
        SessionState? session = state.Session;
        lock (state.Lock)
        {
            if (state.LibraryDirty && !state.LibraryQueued && now - state.LastLibraryMs >= LibraryIntervalMs)
            {
                state.LibraryQueued = true;
                library = true;
            }
        }
        // Stems go only once the cable is really up (onWelcome can come before the wired connector is ready), and are
        // offered again every StemRetryMs while any wait, so a cable that comes up later isn't missed. The offer may be
        // sent on a connection other than the one ticking: the session's wired link.
        if (session is not null)
            lock (session.Lock)
            {
                if (!session.StemsQueued && session.Stem is null && session.Offers.Count == 0 &&
                    (session.StemsDirty || now - session.LastStemOfferMs >= StemRetryMs) && WiredLink(session) is not null)
                {
                    session.StemsQueued = true;
                    stems = true;
                }
            }
        if (library) Enqueue(() => SendLibrary(state, force: false));
        if (stems) Enqueue(() => { lock (session!.Lock) session.StemsQueued = false; OfferStems(session); });
    }

    /// <summary>The session's connection over the cable now, or null.</summary>
    private LinkState? WiredLink(SessionState session)
    {
        foreach (LinkState s in _links.Values)
            if (ReferenceEquals(s.Session, session) && !s.Closed && !s.Link.IsClosed && s.Link.IsWired && s.Link.PhoneLibrary)
                return s;
        return null;
    }

    // ---- Work queue

    /// <summary>Completes when everything queued before it has run (tests, and an orderly shutdown).</summary>
    public Task FlushAsync()
    {
        var done = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        if (!Enqueue(() => done.TrySetResult())) done.TrySetResult();
        return done.Task;
    }

    /// <summary>Purges songs removed more than 30 days ago now (the timer does it hourly); how many went.</summary>
    public Task<int> PurgeAsync()
    {
        var done = new TaskCompletionSource<int>(TaskCreationOptions.RunContinuationsAsynchronously);
        if (!Enqueue(() => done.TrySetResult(Purge()))) done.TrySetResult(0);
        return done.Task;
    }

    private bool Enqueue(Action work)
    {
        if (_disposed) return false;
        try
        {
            _queue.Add(work);
            return true;
        }
        catch (InvalidOperationException)
        {
            return false; // Disposed meanwhile.
        }
    }

    private void On(IExtensionLink link, Action<LinkState> work)
    {
        LinkState state = _links.GetOrAdd(link.Id, _ => new LinkState(link));
        Enqueue(() =>
        {
            if (!state.Closed) work(state);
        });
    }

    private void Work()
    {
        foreach (Action work in _queue.GetConsumingEnumerable())
        {
            try
            {
                work();
            }
            catch (Exception e)
            {
                _log.Error("library sync: " + e.Message, e);
            }
        }
    }

    /// <summary>
    /// A checker thread: a received file's fingerprint, decode probe and completion, then its LIB_FILE_DONE. Bounded by
    /// <see cref="MaxPendingChecks"/>, the same number the receiver may have in flight.
    /// </summary>
    private void CheckWork()
    {
        try
        {
            foreach (Action work in _checks.GetConsumingEnumerable(_checksCancel.Token))
            {
                try
                {
                    work();
                }
                catch (Exception e)
                {
                    _log.Error("library check: " + e.Message, e);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Shutting down: the files left are Pending and the next start's recheck takes them.
        }
    }

    private int Purge()
    {
        try
        {
            int purged = _store.PurgeExpired(_wallClock());
            if (purged > 0) _log.Info($"library: purged {purged} songs removed more than {LibraryStore.RemovalGrace.TotalDays:0} days ago");
            return purged;
        }
        catch (Exception e) when (e is IOException or InvalidOperationException or Microsoft.Data.Sqlite.SqliteException)
        {
            _log.Warn("library: purge failed: " + e.Message);
            return 0;
        }
    }

    // ---- Decode recheck (start-up)

    /// <summary>
    /// Runs the decode check again on the stored forms that didn't play from this PC (the decoders changed since they
    /// were stored). One file at a time, yielding between them, and not while a file is coming in; the store's revision
    /// grows only for the forms that now decode (LIB_HAVE's bit 0 follows it). Cancelled by <see cref="Dispose"/>.
    /// </summary>
    private void RecheckStoredFiles()
    {
        try
        {
            IReadOnlyList<StoredFormRecheck> forms;
            try
            {
                forms = _store.FormsToRecheck();
            }
            catch (Exception e) when (e is IOException or InvalidOperationException or Microsoft.Data.Sqlite.SqliteException)
            {
                _log.Warn("library: reading the forms to recheck failed: " + e.Message);
                return;
            }
            if (forms.Count == 0) return;
            SetRecheck(new LibraryRecheckSnapshot(0, 0, forms.Count, true));
            int checkedCount = 0, repaired = 0;
            foreach (StoredFormRecheck item in forms)
            {
                if (_recheckCancel.IsCancellationRequested || _disposed) break;
                while (_receiving && !_recheckCancel.IsCancellationRequested && !_disposed) Thread.Sleep(250);
                if (_recheckCancel.IsCancellationRequested || _disposed) break;

                DecodeProbeResult probe;
                try
                {
                    probe = DecodeProbe.Run(item.Form.Path, Array.Empty<float>(), _decoders);
                }
                catch (Exception e) when (e is not OutOfMemoryException)
                {
                    probe = new DecodeProbeResult(DecodeProbeStatus.CantDecode, 0, 0, 0, 0, 0, e.Message);
                }
                checkedCount++;
                if (probe.Status == DecodeProbeStatus.Ok)
                {
                    try
                    {
                        ulong frames = (ulong)Math.Max(0, probe.Frames - probe.DecoderOffset);
                        _store.SetDecodeCheck(item.Form.FormId, DecodeCheck.OffsetFound, probe.DecoderOffset,
                            (uint)probe.SampleRate, (byte)probe.Channels, frames);
                        repaired++;
                    }
                    catch (Exception e) when (e is IOException or UnauthorizedAccessException or InvalidOperationException or Microsoft.Data.Sqlite.SqliteException)
                    {
                        _log.Warn($"library: {item.SongId} ({item.Form.FormId}) now decodes but couldn't be recorded: {e.Message}");
                    }
                }
                else if (probe.Detail is not { } detail || !detail.Contains("windows to compare"))
                {
                    // A lossy form with no envelope from the phone can't be placed here; that says nothing about the
                    // file, so it isn't reported as if it were broken.
                    _log.Info($"library: {item.SongId} ({item.Form.FormId}) still doesn't play from this PC: {probe.Detail ?? probe.Status.ToString()}");
                }
                SetRecheck(new LibraryRecheckSnapshot(checkedCount, repaired, forms.Count, true));
                Thread.Yield();
            }
            _log.Info($"library: rechecked {checkedCount} files: {repaired} now play from this PC");
            SetRecheck(new LibraryRecheckSnapshot(checkedCount, repaired, forms.Count, false));
        }
        finally
        {
            _recheckDone.TrySetResult();
        }
    }

    private void SetRecheck(LibraryRecheckSnapshot next)
    {
        bool changed;
        lock (_recheckLock)
        {
            changed = next != _recheck;
            _recheck = next;
        }
        if (changed) Changed?.Invoke();
    }

    // ---- LIBRARY

    private void OnStoreChanged()
    {
        foreach (LinkState state in _links.Values)
        {
            lock (state.Lock) state.LibraryDirty = true;
            if (state.Session is { } session)
                lock (session.Lock) session.StemsDirty = true;
        }
    }

    private void SendLibrary(LinkState state, bool force)
    {
        lock (state.Lock)
        {
            state.LibraryQueued = false;
            state.LibraryDirty = false;
        }
        if (state.Closed) return;
        LibraryUsage u = _store.Usage();
        _delivery.Adjust(u.ResultsWaiting); // results timed since the batch began grow its total
        var message = new LibraryMessage(LibraryProtocol.Schema, _store.LibraryId, _store.State, u.BytesUsed, u.BytesFree, u.Cap,
            u.SongsHeld, u.InventoryRevision, u.ResultsWaiting);
        lock (state.Lock)
        {
            if (!force && state.LastLibrary is { } last && SameFigures(last, message)) return;
            state.LastLibrary = message;
            state.LastLibraryMs = _nowMs();
        }
        state.Link.Send(message);
    }

    /// <summary>The same LIBRARY but for the disk's free bytes (which move with anything on the PC).</summary>
    private static bool SameFigures(LibraryMessage a, LibraryMessage b) => a with { BytesFree = 0 } == b with { BytesFree = 0 };

    // ---- LIB_STATUS

    private void OnStatus(IExtensionLink link, LibStatusMessage status)
    {
        if (_links.TryGetValue(link.Id, out LinkState? state) && state == _current)
        {
            double rate = 0;
            if (status.State == LibSyncState.Sending) rate = _rate.PerSecond(_nowMs(), status.BytesDone);
            else _rate.Reset();
            SetSnapshot(s => s with { Status = status, BytesPerSecond = rate });
        }
        // The phone stopped sending (paused, cancelled, done, lost the cable): the open transfer ends, its part kept.
        if (status.State is not (LibSyncState.Sending or LibSyncState.Listing or LibSyncState.Comparing))
            On(link, s =>
            {
                if (s.Transfer is not null) CloseTransfer(s, keepPart: true, done: null);
            });
    }

    // ---- Inventory and lists

    private void AnswerHave(LinkState state, LibHaveRequestMessage m)
    {
        int count = Math.Min((int)m.Count, LibraryProtocol.MaxHavePage);
        InventoryPage page = _store.Inventory(m.First, count);
        state.Link.Send(new LibHaveMessage(m.Request, page.Revision, page.Total, page.First, page.Entries));
    }

    private void TakeListSongs(LinkState state, LibListSongsMessage m)
    {
        if (m.Total > MaxListSongs)
        {
            _log.Warn($"library: list {m.ListId} has {m.Total} songs, more than {MaxListSongs}: not taken");
            return;
        }
        if (!state.Lists.TryGetValue(m.ListId, out ListParts? parts) || parts.Revision != m.Revision || parts.Ids.Length != m.Total)
            state.Lists[m.ListId] = parts = new ListParts(m.Revision, new string?[m.Total]);
        IReadOnlyList<string> ids = m.SongIds ?? Array.Empty<string>();
        for (int i = 0; i < ids.Count; i++)
        {
            long at = (long)m.First + i;
            if (at >= parts.Ids.Length) break;
            if (parts.Ids[at] is null) parts.Filled++;
            parts.Ids[at] = ids[i];
        }
        // The last part is in when every place is filled (parts may come in any order).
        if (parts.Filled < parts.Ids.Length) return;
        state.Lists.Remove(m.ListId);
        _store.ReplaceListSongs(m.ListId, m.Revision, parts.Ids!);
    }

    // ---- Files

    private void Ack(LinkState state, uint transfer, LibFileAckResult result, ulong offset = 0) =>
        state.Link.Send(new LibFileAckMessage(transfer, result, offset));

    private void BeginFile(LinkState state, LibFileMessage m)
    {
        if (!state.Link.IsWired)
        {
            _log.Info($"library: {m.FormId} refused: files come over the cable only");
            Ack(state, m.Transfer, LibFileAckResult.Refused);
            return;
        }
        if (m.FormId.Length == 0 || m.Sha256.Length != LibraryProtocol.Sha256Length || m.Size == 0 || m.Size > MaxFileSize)
        {
            _log.Warn($"library: {m.FormId} refused: size {m.Size}, SHA-256 of {m.Sha256.Length} bytes");
            Ack(state, m.Transfer, LibFileAckResult.Refused);
            return;
        }
        if (state.Transfer is { } open)
        {
            if (open.Id == m.Transfer || _nowMs() - open.LastActivityMs >= StallMs)
                CloseTransfer(state, keepPart: true, done: null);
            else
            {
                _log.Warn($"library: {m.FormId} refused: transfer {open.Id} ({open.File.FormId}) is still coming");
                Ack(state, m.Transfer, LibFileAckResult.Refused);
                return;
            }
        }

        StoredForm? existing = _store.Form(m.FormId);
        bool sameSha = existing is not null && existing.Sha256.Span.SequenceEqual(m.Sha256.Span);
        // Whole on disk: done (Pending: its check is queued or running; the DONE went or will go with it, and a
        // reconnect's LIB_FILE is answered without receiving the bytes again).
        if (existing is not null && existing.State != FormState.Partial && sameSha && File.Exists(existing.Path))
        {
            Ack(state, m.Transfer, LibFileAckResult.StoredAlready);
            return;
        }
        ulong needed = existing is { State: FormState.Partial } && sameSha && existing.Size == m.Size && existing.Received <= m.Size
            ? m.Size - existing.Received
            : m.Size;
        if (!_store.HasRoomFor(needed))
        {
            _log.Warn($"library: no room for {m.FormId} ({m.Size} bytes)");
            Ack(state, m.Transfer, LibFileAckResult.NoRoom);
            return;
        }

        // Backpressure: the phone waits here (no ACK) while MaxPendingChecks files are still being checked.
        if (!AcquireCheckSlot())
        {
            Ack(state, m.Transfer, LibFileAckResult.Refused);
            return;
        }
        bool slotHeld = true;
        StoredForm part;
        FileStream? stream = null;
        IncrementalHash? hash = null;
        try
        {
            part = _store.BeginForm(m);
            if (part.State != FormState.Partial)
            {
                ReleaseCheckSlot();
                slotHeld = false;
                Ack(state, m.Transfer, LibFileAckResult.StoredAlready);
                return;
            }
            stream = new FileStream(part.Path, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.Read, 1 << 16);
            hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            ulong kept = Math.Min(part.Received, (ulong)stream.Length);
            // Resuming: the kept bytes go into the running hash first (off the reader: this is the worker).
            var buffer = new byte[HashChunk];
            ulong read = 0;
            stream.Position = 0;
            while (read < kept)
            {
                int n = stream.Read(buffer, 0, (int)Math.Min((ulong)buffer.Length, kept - read));
                if (n <= 0) break;
                hash.AppendData(buffer, 0, n);
                read += (ulong)n;
            }
            stream.SetLength((long)read);
            stream.Position = (long)read;
            long now = _nowMs();
            state.Transfer = new Transfer(m.Transfer, m, stream, hash, read, now);
            slotHeld = false; // the transfer owns the slot until it ends (finish, cancel, drop)
            if (read > 0) _log.Info($"library: {m.FormId} resumes at {read} of {m.Size} bytes");
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            stream?.Dispose();
            hash?.Dispose();
            _log.Warn($"library: {m.FormId} can't be written: {e.Message}");
            Ack(state, m.Transfer, LibFileAckResult.Refused);
            return;
        }
        finally
        {
            if (slotHeld) ReleaseCheckSlot();
        }
        Transfer t = state.Transfer!;
        Ack(state, m.Transfer, LibFileAckResult.Send, t.Expected);
        SetReceiving(t);
        // A part kept whole (a restart between the last piece and the check): nothing more comes, check it now.
        if (t.Expected == m.Size) Finish(state);
    }

    private void TakeData(LinkState state, LibFileDataMessage m)
    {
        Transfer? t = state.Transfer;
        if (t is null || t.Id != m.Transfer)
        {
            _log.Debug($"library: a piece of transfer {m.Transfer}, which isn't open: dropped");
            return;
        }
        ulong length = (ulong)m.Data.Length;
        if (m.Offset != t.Expected || length > t.File.Size - t.Expected)
        {
            _log.Warn($"library: {t.File.FormId}: a piece at {m.Offset} ({length} bytes) where {t.Expected} was due of {t.File.Size}: transfer ended");
            CloseTransfer(state, keepPart: true, LibFileResult.Cancelled);
            return;
        }
        if (length == 0) return;
        t.LastActivityMs = _nowMs();
        try
        {
            t.Stream.Write(m.Data.Span);
        }
        catch (IOException e)
        {
            _log.Warn($"library: {t.File.FormId} can't be written at {t.Expected}: {e.Message}");
            bool full = !_store.HasRoomFor(t.File.Size - t.Expected);
            CloseTransfer(state, keepPart: true, full ? LibFileResult.NoRoom : LibFileResult.Cancelled);
            return;
        }
        t.Hash.AppendData(m.Data.Span);
        t.Expected += length;
        if (t.Expected == t.File.Size)
        {
            Finish(state);
            return;
        }
        long now = _nowMs();
        if (t.Expected - t.Recorded >= RecordEveryBytes || now - t.RecordedMs >= RecordEveryMs)
        {
            try
            {
                t.Stream.Flush();
                _store.FormReceived(t.File.FormId, t.Expected);
            }
            catch (IOException e)
            {
                _log.Warn($"library: {t.File.FormId}: {e.Message}");
            }
            t.Recorded = t.Expected;
            t.RecordedMs = now;
            SetReceiving(t);
        }
    }

    /// <summary>
    /// Ends the open transfer. <paramref name="keepPart"/>: the <c>.part</c> stays (cut to the bytes taken in order) for
    /// a resume; else it goes. <paramref name="done"/>: the LIB_FILE_DONE to send, or none.
    /// </summary>
    private void CloseTransfer(LinkState state, bool keepPart, LibFileResult? done)
    {
        Transfer? t = state.Transfer;
        if (t is null) return;
        state.Transfer = null;
        try
        {
            if (keepPart)
            {
                t.Stream.SetLength((long)t.Expected);
                t.Stream.Flush();
            }
        }
        catch (IOException e)
        {
            _log.Warn($"library: {t.File.FormId}: {e.Message}");
        }
        finally
        {
            t.Stream.Dispose();
            t.Hash.Dispose();
        }
        try
        {
            if (keepPart) _store.FormReceived(t.File.FormId, t.Expected);
            else _store.DropPartial(t.File.FormId);
        }
        catch (IOException e)
        {
            _log.Warn($"library: {t.File.FormId}: {e.Message}");
        }
        ReleaseSlot(t);
        if (done is LibFileResult result) state.Link.Send(new LibFileDoneMessage(t.Id, result, "", 0, 0, 0));
        SetReceiving(null);
    }

    /// <summary>
    /// The last byte is in: the SHA-256 (hashed as the pieces came) is compared, the file is made whole on disk and the
    /// verification (fingerprint, decode probe, placed form, LIB_FILE_DONE) goes to the check queue — so the next
    /// LIB_FILE is answered at once.
    /// </summary>
    private void Finish(LinkState state)
    {
        Transfer t = state.Transfer!;
        state.Transfer = null;
        string formId = t.File.FormId;
        byte[] sha;
        try
        {
            t.Stream.Flush();
        }
        finally
        {
            t.Stream.Dispose();
            sha = t.Hash.GetHashAndReset();
            t.Hash.Dispose();
        }
        SetReceiving(null);
        if (!sha.AsSpan().SequenceEqual(t.File.Sha256.Span))
        {
            _log.Warn($"library: {formId}: the SHA-256 doesn't match: dropped");
            _store.DropPartial(formId);
            ReleaseSlot(t);
            Done(state, t, LibFileResult.Sha256Mismatch);
            return;
        }

        StoredForm whole;
        try
        {
            // Whole and checked by SHA; until the check answers it's held by no LIB_HAVE bit (a crash here: rechecked).
            whole = _store.CompleteForm(formId, "", 0, 0, 0, 0, FormState.Undecodable, DecodeCheck.Pending);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or InvalidOperationException)
        {
            _log.Warn($"library: {formId} can't be completed: {e.Message}");
            ReleaseSlot(t);
            Done(state, t, LibFileResult.Cancelled);
            return;
        }
        IExtensionLink link = state.Link;
        uint id = t.Id;
        LibFileMessage file = t.File;
        // How long the bytes took: the checks run apart from the wire, so this says whether a slow file is the link's
        // or the checking's.
        long receiveMs = Math.Max(0, _nowMs() - t.StartedMs);
        if (!EnqueueCheck(() => Check(link, id, file, whole.Path, receiveMs)))
        {
            ReleaseSlot(t);
            return; // shutting down: the form stays Pending for the next start's recheck
        }
    }

    /// <summary>Fingerprint and decode probe (beside the receiver), the placed form, and LIB_FILE_DONE for its transfer.</summary>
    private void Check(IExtensionLink link, uint id, LibFileMessage file, string path, long receiveMs = 0)
    {
        string formId = file.FormId;
        long checkStart = _nowMs();
        try
        {
            string fingerprint;
            try
            {
                fingerprint = Fingerprint.Of(path) ?? "";
            }
            catch (IOException e)
            {
                _log.Warn($"library: {formId}: no fingerprint: {e.Message}");
                fingerprint = "";
            }
            DecodeProbeResult probe;
            try
            {
                probe = DecodeProbe.Run(path, file.Energy ?? Array.Empty<float>(), _decoders);
            }
            catch (Exception e) when (e is not OutOfMemoryException)
            {
                probe = new DecodeProbeResult(DecodeProbeStatus.CantDecode, 0, 0, 0, 0, 0, e.Message);
            }

            try
            {
                switch (probe.Status)
                {
                    case DecodeProbeStatus.Ok:
                    {
                        ulong frames = (ulong)Math.Max(0, probe.Frames - probe.DecoderOffset);
                        _store.CompleteForm(formId, fingerprint, (uint)probe.SampleRate, (byte)probe.Channels, frames, probe.DecoderOffset,
                            FormState.Complete, DecodeCheck.OffsetFound);
                        _log.Info($"library: {formId} stored ({file.Size} bytes, {probe.SampleRate} Hz, offset {probe.DecoderOffset}; " +
                                  $"received in {receiveMs} ms, checked in {_nowMs() - checkStart} ms)");
                        Done(link, id, LibFileResult.Stored, fingerprint, (uint)probe.SampleRate, (byte)probe.Channels, frames);
                        break;
                    }
                    case DecodeProbeStatus.OffsetNotFound:
                    {
                        // Held and playable on the PC on its own, but render streams send it inline (no LIB_HAVE bit 0).
                        ulong frames = (ulong)Math.Max(0, probe.Frames);
                        _store.CompleteForm(formId, fingerprint, (uint)probe.SampleRate, (byte)probe.Channels, frames, 0,
                            FormState.Complete, DecodeCheck.NotPlaced);
                        _log.Info($"library: {formId} stored, frame 0 not placed ({probe.Detail}): it plays inline");
                        Done(link, id, LibFileResult.Stored, fingerprint, (uint)probe.SampleRate, (byte)probe.Channels, frames);
                        break;
                    }
                    default:
                        _store.CompleteForm(formId, fingerprint, 0, 0, 0, 0, FormState.Undecodable, DecodeCheck.NotPlaced);
                        _log.Info($"library: {formId} doesn't decode here ({probe.Detail})");
                        Done(link, id, LibFileResult.CantDecode, fingerprint);
                        break;
                }
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException or InvalidOperationException)
            {
                _log.Warn($"library: {formId} can't be completed: {e.Message}");
                Done(link, id, LibFileResult.Cancelled);
            }
        }
        finally
        {
            ReleaseCheckSlot();
        }
    }

    private bool EnqueueCheck(Action work)
    {
        try
        {
            _checks.Add(work);
            return true;
        }
        catch (Exception e) when (e is InvalidOperationException or ObjectDisposedException)
        {
            return false; // shutting down
        }
    }

    private bool AcquireCheckSlot()
    {
        try
        {
            _checkSlots.Wait(_checksCancel.Token);
            return true;
        }
        catch (Exception e) when (e is OperationCanceledException or ObjectDisposedException)
        {
            return false;
        }
    }

    private void ReleaseCheckSlot()
    {
        try { _checkSlots.Release(); } catch (Exception e) when (e is SemaphoreFullException or ObjectDisposedException) { }
    }

    private void ReleaseSlot(Transfer t)
    {
        if (!t.HasSlot) return;
        t.HasSlot = false;
        ReleaseCheckSlot();
    }

    private static void Done(LinkState state, Transfer t, LibFileResult result, string fingerprint = "", uint rate = 0, byte channels = 0, ulong frames = 0) =>
        state.Link.Send(new LibFileDoneMessage(t.Id, result, fingerprint, rate, channels, frames));

    private static void Done(IExtensionLink link, uint id, LibFileResult result, string fingerprint = "", uint rate = 0, byte channels = 0, ulong frames = 0) =>
        link.Send(new LibFileDoneMessage(id, result, fingerprint, rate, channels, frames));

    // ---- Stems (docs/pc-library-sync.md, "Protocol" 0x62–0x65)

    /// <summary>
    /// Offers the stems the store holds and the phone hasn't fetched, at most <see cref="MaxStemOffers"/> at a time; only
    /// over the session's cable, and only to a phone that speaks the library messages. The offers belong to the session,
    /// not the connection: the phone may ask on its Bluetooth link for an offer made on the cable.
    /// </summary>
    private void OfferStems(SessionState session)
    {
        lock (session.Lock) session.StemsDirty = false;
        if (session.Stem is not null || session.Offers.Count >= MaxStemOffers) return;
        LinkState? wired = WiredLink(session);
        if (wired is null) return;
        long now = _nowMs();
        lock (session.Lock) session.LastStemOfferMs = now;
        IReadOnlyList<StemToSend> stems;
        try
        {
            stems = _store.StemsToSend(MaxStemOffers + session.StemRetryAfter.Count + session.StemNoRoom.Count + session.Offers.Count);
        }
        catch (Exception e) when (e is IOException or InvalidOperationException or Microsoft.Data.Sqlite.SqliteException)
        {
            _log.Warn("library: reading the stems to send failed: " + e.Message);
            return;
        }
        foreach (StemToSend stem in stems)
        {
            if (session.Offers.Count >= MaxStemOffers) break;
            if (session.StemNoRoom.Contains(stem.FormId)) continue;
            if (session.StemRetryAfter.TryGetValue(stem.FormId, out long retryAt) && retryAt > now) continue;
            if (session.Offers.Values.Any(o => o.FormId == stem.FormId)) continue;
            if (stem.Rate == 0 || stem.Bytes == 0 || !File.Exists(stem.Path)) continue;
            // The file's own length, not only the stored row: a row written by an older build over-reported it (twice the
            // real size), and the phone would then wait for bytes that never come.
            ulong realBytes = stem.Bytes;
            try { realBytes = (ulong)new FileInfo(stem.Path).Length; }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { continue; }
            if (realBytes == 0) continue;
            // Frames follow the bytes on disk (16-bit stereo, 4 a frame), not the stored row, which an older build
            // could have written doubled: the phone checks the pair and refuses an offer whose frames don't fit.
            StemToSend offerOf = stem with { Bytes = realBytes, Frames = realBytes / 4 };
            // Re-checked before each send: the cable can be pulled at any moment.
            wired = WiredLink(session);
            if (wired is null) return;
            uint offer = session.NextOffer++;
            session.Offers[offer] = offerOf;
            if (!wired.Link.Send(new LibStemOfferMessage(offer, offerOf.SongId, offerOf.FormId, offerOf.Rate, offerOf.Channels, offerOf.Frames, offerOf.Bytes)))
            {
                session.Offers.Remove(offer);
                return;
            }
            _log.Info($"library: offering the vocals of {offerOf.SongId} ({offerOf.Bytes / 1e6:0} MB) to the phone (session {session.Id}, connection #{wired.Link.Id})");
        }
    }

    /// <summary>LIB_STEM_REQUEST: stream the stem from the offset asked (the phone's kept part after a drop).</summary>
    private void BeginStem(LinkState origin, LibStemRequestMessage m)
    {
        SessionState? session = origin.Session;
        string at = $"session {origin.Session?.Id ?? 0}, connection #{origin.Link.Id}";
        if (session is null)
        {
            _log.Info($"library: a stem request for offer {m.Offer} ignored: no session ({at})");
            return;
        }
        if (!session.Offers.TryGetValue(m.Offer, out StemToSend? stem))
        {
            _log.Info($"library: a stem request for offer {m.Offer} ignored: a stale offer ({at})");
            return;
        }
        if (session.Stem is not null)
        {
            _log.Info($"library: the vocals of {stem.SongId} wait: another stem is going ({at})");
            return;
        }
        LinkState? wired = WiredLink(session);
        if (wired is null)
        {
            if (!session.NoWiredLogged)
            {
                session.NoWiredLogged = true;
                _log.Info($"library: the vocals of {stem.SongId} wait for the cable ({at})");
            }
            return; // the offer stays: a later request, or the 60 s retry, takes it once the cable is up
        }
        session.NoWiredLogged = false;
        ulong length;
        try { length = (ulong)new FileInfo(stem.Path).Length; }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            _log.Warn($"library: the vocals of {stem.SongId} can't be read: {e.Message}");
            EndStem(origin, new LibStemEndMessage(m.Offer, LibStemResult.Cancelled));
            return;
        }
        var send = new StemSend(m.Offer, stem) { At = Math.Min(m.Offset, length), Started = false };
        session.Stem = send;
        _log.Info($"library: sending the vocals of {stem.SongId} from {send.At} of {length} bytes on connection #{wired.Link.Id} ({at})");
        StreamStem(session, send);
    }

    /// <summary>
    /// Sends the stem from <see cref="StemSend.At"/> on, a piece at most every <see cref="StemPieceIntervalMs"/>, on the
    /// session's cable. Paused: stops after the piece in flight and leaves the send where it is for
    /// <see cref="ResumeDelivery"/>.
    /// </summary>
    private void StreamStem(SessionState session, StemSend send)
    {
        LinkState? wired = WiredLink(session);
        if (wired is null)
        {
            // Only the cable carries stems: stop here, keep the offer for the next wired tick.
            session.Stem = null;
            _delivery.StemEnded();
            if (!session.NoWiredLogged)
            {
                session.NoWiredLogged = true;
                _log.Info($"library: the vocals of {send.Stem.SongId} wait for the cable (session {session.Id})");
            }
            return;
        }
        ulong length;
        try { length = (ulong)new FileInfo(send.Stem.Path).Length; }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            _log.Warn($"library: the vocals of {send.Stem.SongId} can't be read: {e.Message}");
            session.Stem = null;
            _delivery.StemEnded();
            EndStem(wired, new LibStemEndMessage(send.Offer, LibStemResult.Cancelled));
            return;
        }
        if (!send.Started)
        {
            send.Started = true;
            _delivery.StemStarted(send.Stem.SongId, send.Stem.Bytes);
        }
        var buffer = new byte[LibraryProtocol.MaxStemData];
        try
        {
            using var stream = new FileStream(send.Stem.Path, FileMode.Open, FileAccess.Read, FileShare.Read, 1 << 16);
            stream.Seek((long)send.At, SeekOrigin.Begin);
            while (send.At < length)
            {
                if (_delivery.Paused) return; // keep session.Stem: ResumeDelivery carries on from here
                if (wired is null || wired.Closed || wired.Link.IsClosed || !wired.Link.IsWired)
                {
                    // The cable went: keep the offer, no END (the phone resumes from its part on the next request).
                    wired = WiredLink(session);
                    if (wired is null) break;
                }
                int n = stream.Read(buffer, 0, (int)Math.Min((ulong)buffer.Length, length - send.At));
                if (n <= 0) break;
                if (!wired.Link.Send(new LibStemDataMessage(send.Offer, send.At, buffer.AsMemory(0, n)))) break;
                send.At += (ulong)n;
                _delivery.StemProgress(send.At);
                if (send.At < length && StemPieceIntervalMs > 0) Thread.Sleep(StemPieceIntervalMs);
            }
        }
        catch (IOException e)
        {
            _log.Warn($"library: the vocals of {send.Stem.SongId} stopped at {send.At}: {e.Message}");
        }
        session.Stem = null;
        _delivery.StemEnded();
    }

    private void ContinueStem(SessionState session)
    {
        if (session.Stem is { } send && WiredLink(session) is not null) StreamStem(session, send);
    }

    /// <summary>LIB_STEM_END: stored (never offered again) or not (a backoff, or nothing more this session for no room).</summary>
    private void EndStem(LinkState origin, LibStemEndMessage m)
    {
        SessionState? session = origin.Session;
        string at = $"session {origin.Session?.Id ?? 0}, connection #{origin.Link.Id}";
        if (session is null)
        {
            _log.Info($"library: a stem end for offer {m.Offer} ignored: no session ({at})");
            return;
        }
        if (session.Stem?.Offer == m.Offer)
        {
            session.Stem = null;
            _delivery.StemEnded();
        }
        if (!session.Offers.Remove(m.Offer, out StemToSend? stem))
        {
            _log.Info($"library: a stem end for offer {m.Offer} ignored: a stale offer ({at})");
            return;
        }
        if (m.Result == LibStemResult.Stored)
        {
            session.StemRetryAfter.Remove(stem.FormId);
            try { _store.StemSent(stem.FormId, _wallClock()); }
            catch (Exception e) when (e is IOException or InvalidOperationException or Microsoft.Data.Sqlite.SqliteException)
            {
                _log.Warn("library: the stem's delivery couldn't be recorded: " + e.Message);
            }
            _log.Info($"library: the phone took the vocals of {stem.SongId} ({stem.Bytes / 1e6:0} MB) ({at})");
        }
        else if (m.Result == LibStemResult.NoRoom)
        {
            // No room on the phone: nothing to gain from asking again this session (a new one tries).
            session.StemNoRoom.Add(stem.FormId);
            _log.Info($"library: the phone has no room for the vocals of {stem.SongId} ({stem.Bytes / 1e6:0} MB): declined (2) ({at})");
        }
        else
        {
            // Declined for now (the cable wasn't really up, say): offered again after the backoff, or by the next send.
            session.StemRetryAfter[stem.FormId] = _nowMs() + StemDeclinedRetryMs;
            string why = m.Reason.Length > 0 ? $": {m.Reason}" : "";
            _log.Info($"library: the phone declined the vocals of {stem.SongId} ({(int)m.Result}{why}) ({at})");
        }
        OfferStems(session);
    }

    // ---- Snapshot

    private void SetReceiving(Transfer? t)
    {
        _receiving = t is not null;
        LibraryReceiving? receiving = t is null ? null : new LibraryReceiving(t.File.SongId, t.File.FormId, t.Expected, t.File.Size);
        SetSnapshot(s => s.PhoneConnected ? s with { Receiving = receiving } : s);
    }

    private void SetSnapshot(Func<LibrarySyncSnapshot, LibrarySyncSnapshot> change)
    {
        bool changed;
        lock (_snapshotLock)
        {
            LibrarySyncSnapshot next = change(_snapshot);
            changed = next != _snapshot;
            _snapshot = next;
        }
        if (changed) Changed?.Invoke();
    }

    // ---- Lifetime

    public void Dispose()
    {
        if (_disposed) return;
        _purgeTimer?.Dispose();
        _recheckCancel.Cancel();
        // Open transfers keep their parts (a restart resumes them).
        foreach (LinkState state in _links.Values)
            Enqueue(() =>
            {
                if (state.Transfer is not null) CloseTransfer(state, keepPart: true, done: null);
            });
        _disposed = true;
        _queue.CompleteAdding();
        // Files still being checked are left Pending: the next start's recheck completes them.
        _checksCancel.Cancel();
        _checks.CompleteAdding();
        if (!_worker.Join(TimeSpan.FromSeconds(10))) _log.Warn("library sync: the worker didn't stop in time");
        foreach (Thread t in _checkers) if (!t.Join(TimeSpan.FromSeconds(10))) _log.Warn("library check: a thread didn't stop in time");
        if (!_recheckThread.Join(TimeSpan.FromSeconds(10))) _log.Warn("library recheck: the thread didn't stop in time");
        _store.Changed -= OnStoreChanged;
        _queue.Dispose();
        _checks.Dispose();
        _checksCancel.Dispose();
    }

    // ---- State

    private sealed class LinkState(IExtensionLink link)
    {
        public readonly IExtensionLink Link = link;
        public readonly object Lock = new();
        public volatile bool Closed;

        // LIBRARY (under Lock).
        public bool LibraryDirty;
        public bool LibraryQueued;
        public long LastLibraryMs = long.MinValue / 2;
        public LibraryMessage? LastLibrary;

        /// <summary>The phone session this connection belongs to (shared with the same phone's other link).</summary>
        public SessionState? Session;
        /// <summary>Came through <see cref="OnWelcome"/> and was counted in the session (once).</summary>
        public bool SessionCounted;

        // The worker's only.
        public Transfer? Transfer;
        public readonly Dictionary<string, ListParts> Lists = new();
    }

    /// <summary>
    /// What belongs to one phone session (docs/pc-library-sync.md, "Protocol"): the stems offered, the one going (and
    /// where it got to), the backoffs. USB and Bluetooth are two connections of one session, so a request on either may
    /// take an offer made on the other, and the pieces go on the session's cable.
    /// </summary>
    private sealed class SessionState(long id)
    {
        public readonly long Id = id;
        /// <summary>Guards <see cref="Links"/> bookkeeping and the offer/dirty flags; the rest is the worker's only.</summary>
        public readonly object Lock = new();

        /// <summary>Connections of this session still open (the state goes when it reaches 0).</summary>
        public int Links;
        public bool StemsDirty;
        public bool StemsQueued;
        public long LastStemOfferMs = long.MinValue / 2;
        /// <summary>Whether the "waiting for the cable" line was logged since a cable was last found.</summary>
        public bool NoWiredLogged;

        // The worker's only.
        public readonly Dictionary<uint, StemToSend> Offers = new();
        public readonly Dictionary<string, long> StemRetryAfter = new();
        public readonly HashSet<string> StemNoRoom = new();
        public uint NextOffer;
        public StemSend? Stem;
    }

    /// <summary>A stem going to the phone: its offer, where it has got to, and whether its line is already shown.</summary>
    private sealed class StemSend(uint offer, StemToSend stem)
    {
        public readonly uint Offer = offer;
        public readonly StemToSend Stem = stem;
        public ulong At;
        public bool Started;
    }

    private sealed class ListParts(uint revision, string?[] ids)
    {
        public readonly uint Revision = revision;
        public readonly string?[] Ids = ids;
        public int Filled;
    }

    private sealed class Transfer(uint id, LibFileMessage file, FileStream stream, IncrementalHash hash, ulong expected, long nowMs)
    {
        public readonly uint Id = id;
        public readonly LibFileMessage File = file;
        public readonly FileStream Stream = stream;
        public readonly IncrementalHash Hash = hash;
        /// <summary>Holds one of the check slots (released when the transfer ends or its check finishes).</summary>
        public bool HasSlot = true;
        /// <summary>When its LIB_FILE came: the receive time (the wire) is measured from it.</summary>
        public readonly long StartedMs = nowMs;
        public ulong Expected = expected;
        public ulong Recorded = expected;
        public long RecordedMs = nowMs;
        public long LastActivityMs = nowMs;
    }
}

/// <summary>
/// A transfer's speed, smoothed over the last few seconds of the phone's LIB_STATUS <c>bytesDone</c>: the window asks
/// once a second, so one report's size is too jumpy. A run that starts again (its bytes go back) starts afresh;
/// <see cref="Reset"/> forgets everything (a pause, a new phone).
/// </summary>
public sealed class TransferRate
{
    private readonly int _windowMs;
    private readonly List<(long Ms, ulong Bytes)> _samples = new();

    /// <param name="windowMs">How far back the rate is measured (3 s by default).</param>
    public TransferRate(int windowMs = 3000)
    {
        if (windowMs <= 0) throw new ArgumentOutOfRangeException(nameof(windowMs));
        _windowMs = windowMs;
    }

    /// <summary>The bytes a second between now and <see cref="_windowMs"/> ago; 0 until two samples are in.</summary>
    public double PerSecond(long nowMs, ulong bytesDone)
    {
        if (_samples.Count > 0 && bytesDone < _samples[^1].Bytes) _samples.Clear(); // a new run
        if (_samples.Count == 0 || nowMs > _samples[^1].Ms) _samples.Add((nowMs, bytesDone));
        else if (bytesDone != _samples[^1].Bytes) _samples[^1] = (nowMs, bytesDone);
        while (_samples.Count > 1 && nowMs - _samples[0].Ms > _windowMs) _samples.RemoveAt(0);
        if (_samples.Count < 2) return 0;
        (long firstMs, ulong firstBytes) = _samples[0];
        (long lastMs, ulong lastBytes) = _samples[^1];
        long ms = lastMs - firstMs;
        if (ms <= 0) return 0;
        return (lastBytes - firstBytes) * 1000.0 / ms;
    }

    public void Reset() => _samples.Clear();
}
