namespace PrismaticaBridge.Core.Library;

/// <summary>
/// What the window shows of the delivery to the phone (docs/pc-library-sync.md, "Delivery to the phone"): the timed
/// lyrics taken so far of how many the batch began with, whether it's paused, and the stem going now (whose, how far).
/// </summary>
public readonly record struct LibraryDeliverySnapshot(
    uint TimedDone, uint TimedTotal, bool Paused, string StemSongId, ulong StemSent, ulong StemTotal)
{
    public static readonly LibraryDeliverySnapshot None = new(0, 0, false, "", 0, 0);

    /// <summary>The batch began with some results and not all are taken yet.</summary>
    public bool TimedActive => TimedTotal > TimedDone;

    /// <summary>A stem is going now.</summary>
    public bool StemActive => StemTotal > 0;

    /// <summary>Something is under way (or paused on the way): the window keeps the Pause/Continue button live.</summary>
    public bool Active => TimedActive || StemActive;

    public bool HasTimed => TimedTotal > 0;

    /// <summary>0–1 of the timed lyrics taken, or null when the batch had none.</summary>
    public double? TimedBar => TimedTotal > 0 ? Math.Min(1.0, (double)TimedDone / TimedTotal) : null;

    /// <summary>0–1 of the stem sent, or null when none is going.</summary>
    public double? StemBar => StemTotal > 0 ? Math.Min(1.0, (double)StemSent / StemTotal) : null;
}

/// <summary>
/// The delivery to the phone's figures, kept for the window's two lines (timed lyrics and vocals to the phone): a batch
/// of timed lyrics begins when a phone connects (what the store has waiting then) and grows if a result is timed while
/// it's under way; each LIB_RESULT_ACK counts one taken. A stem's bytes are counted as they go. Paused stops both until
/// resumed. Thread-safe: the sync's worker and the window's thread.
/// </summary>
public sealed class LibraryDelivery
{
    private readonly object _lock = new();
    private uint _timedDone;
    private uint _timedTotal;
    private bool _paused;
    private Stem? _stem;

    private sealed record Stem(string SongId, ulong Sent, ulong Total);

    public LibraryDeliverySnapshot Snapshot
    {
        get
        {
            lock (_lock)
                return new LibraryDeliverySnapshot(_timedDone, _timedTotal, _paused, _stem?.SongId ?? "", _stem?.Sent ?? 0, _stem?.Total ?? 0);
        }
    }

    public bool Paused
    {
        get { lock (_lock) return _paused; }
    }

    /// <summary>A phone connected: a new batch of the <paramref name="resultsWaiting"/> timed lyrics (none: no batch).</summary>
    public void Begin(uint resultsWaiting)
    {
        lock (_lock)
        {
            _timedDone = 0;
            _timedTotal = resultsWaiting;
            _paused = false;
            _stem = null;
        }
    }

    /// <summary>The phone went: nothing to show.</summary>
    public void Clear()
    {
        lock (_lock)
        {
            _timedDone = 0;
            _timedTotal = 0;
            _paused = false;
            _stem = null;
        }
    }

    /// <summary>
    /// LIBRARY's results waiting now: a result timed while the batch is under way grows its total (the bar never jumps
    /// backwards); one that went another way shrinks it.
    /// </summary>
    public void Adjust(uint resultsWaiting)
    {
        lock (_lock)
        {
            uint expected = _timedTotal > _timedDone ? _timedTotal - _timedDone : 0;
            if (resultsWaiting > expected) _timedTotal += resultsWaiting - expected;
            else if (resultsWaiting < expected) _timedTotal = _timedDone + resultsWaiting;
        }
    }

    /// <summary>A LIB_RESULT_ACK: one more timed song delivered.</summary>
    public void Acked()
    {
        lock (_lock)
        {
            if (_timedTotal == 0) return;
            if (_timedDone < _timedTotal) _timedDone++;
        }
    }

    public void Pause()
    {
        lock (_lock) _paused = true;
    }

    public void Resume()
    {
        lock (_lock) _paused = false;
    }

    /// <summary>A stem starts going to the phone: its song and total bytes.</summary>
    public void StemStarted(string songId, ulong total)
    {
        lock (_lock) _stem = new Stem(songId, 0, total);
    }

    /// <summary>How many of the stem's bytes have gone.</summary>
    public void StemProgress(ulong sent)
    {
        lock (_lock)
        {
            if (_stem is null) return;
            _stem = _stem with { Sent = Math.Min(sent, _stem.Total) };
        }
    }

    /// <summary>The stem is over (stored, declined, or the phone asked nothing more of it).</summary>
    public void StemEnded()
    {
        lock (_lock) _stem = null;
    }
}
