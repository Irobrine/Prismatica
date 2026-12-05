using System.Collections.Concurrent;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core.Library;

/// <summary>
/// Hands the lyrics the PC timed (<see cref="OfflineAligner"/>) to the phone (docs/pc-library-sync.md, "Lyrics timed on
/// the PC", 0x5A–0x5C): LIB_RESULT_REQUEST ("" the next one waiting, or a song) is answered with LIB_RESULT from the
/// store; LIB_RESULT_ACK marks it delivered whatever the phone did with it (stored, stale or kept its own), so it no
/// longer waits and the same keys aren't timed again. After "stored" the phone sends LIB_LYRICS again with the final
/// words, which <see cref="LibrarySyncServer"/> takes. LIBRARY's "results waiting" follows the store: both writes raise
/// its <see cref="ILibraryStore.Changed"/>, and the sync server resends LIBRARY on it.
/// <para>
/// A request with nothing waiting gets no answer (the protocol has none): LIBRARY's count says when to ask. Requests
/// and acks run in order on this extension's own thread, off the connection's reader.
/// </para>
/// </summary>
public sealed class ResultDelivery : IBridgeExtension, IDisposable
{
    private readonly ILibraryStore _store;
    private readonly IBridgeLog _log;
    private readonly BlockingCollection<Action> _queue = new();
    private readonly Thread _worker;
    private volatile bool _disposed;
    private int _sent;
    private int _acknowledged;

    public ResultDelivery(ILibraryStore store, IBridgeLog? log = null)
    {
        _store = store;
        _log = log ?? NullBridgeLog.Instance;
        _worker = new Thread(Work) { IsBackground = true, Name = "lyrics results" };
        _worker.Start();
    }

    /// <summary>Results sent since the bridge started.</summary>
    public int Sent => Volatile.Read(ref _sent);

    /// <summary>Acks taken since the bridge started.</summary>
    public int Acknowledged => Volatile.Read(ref _acknowledged);

    /// <summary>Raised (on this extension's thread) after a result was sent or acknowledged.</summary>
    public event Action? Changed;

    // ---- IBridgeExtension (the library flag is LibrarySyncServer's: this only answers alongside it)

    public void OnWelcome(IExtensionLink link) { }

    public bool OnMessage(IExtensionLink link, BridgeMessage message)
    {
        switch (message)
        {
            case LibResultRequestMessage m:
                if (link.PhoneLibrary) Enqueue(() => Answer(link, m.SongId));
                return true;
            case LibResultAckMessage m:
                if (link.PhoneLibrary) Enqueue(() => Acknowledge(m));
                return true;
            default:
                return false;
        }
    }

    public void OnClosed(IExtensionLink link) { }

    /// <summary>Completes when everything queued before it has run (tests).</summary>
    public Task FlushAsync()
    {
        var done = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        if (!Enqueue(() => done.TrySetResult())) done.TrySetResult();
        return done.Task;
    }

    // ---- The work

    private void Answer(IExtensionLink link, string songId)
    {
        if (link.IsClosed) return;
        LibResultMessage? result = _store.WaitingResult(songId);
        if (result is null)
        {
            _log.Debug($"lyrics results: none waiting{(songId.Length > 0 ? $" for {songId}" : "")}");
            return;
        }
        if (link.Send(result))
        {
            Interlocked.Increment(ref _sent);
            _log.Info($"lyrics results: sent {result.SongId} ({result.ByReadings.Count} piece(s){(result.UsedVocals ? ", on the vocals" : "")})");
            RaiseChanged();
        }
    }

    private void Acknowledge(LibResultAckMessage m)
    {
        if (m.SongId.Length == 0) return;
        _store.ResultDelivered(m.SongId, m.Result);
        Interlocked.Increment(ref _acknowledged);
        string what = m.Result switch
        {
            LibResultAckResult.Stored => "stored",
            LibResultAckResult.Stale => "stale, dropped",
            LibResultAckResult.KeptOwn => "the phone kept its own",
            _ => $"answer {(int)m.Result}",
        };
        _log.Info($"lyrics results: {m.SongId} delivered ({what})");
        RaiseChanged();
    }

    private void RaiseChanged()
    {
        try { Changed?.Invoke(); }
        catch (Exception e) { _log.Error("lyrics results: a handler failed", e); }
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
            return false; // disposed meanwhile
        }
    }

    private void Work()
    {
        foreach (Action work in _queue.GetConsumingEnumerable())
        {
            try { work(); }
            catch (Exception e) { _log.Error("lyrics results: " + e.Message, e); }
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _queue.CompleteAdding();
        _worker.Join(TimeSpan.FromSeconds(2));
    }
}
