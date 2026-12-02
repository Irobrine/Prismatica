using System.Collections.Immutable;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Session;

/// <summary>
/// The queue as the window shows it: <see cref="Version"/>, <see cref="Count"/>, <see cref="Current"/> (-1: none),
/// and the songs loaded so far by position (sparse: a position missing from <see cref="Items"/> isn't loaded yet).
/// Immutable: taking one costs nothing. <see cref="Revision"/> changes with any change, for redrawing.
/// <see cref="ShownCurrent"/> is what to highlight: <see cref="Current"/>, or a song just picked on the PC until the
/// phone confirms it (<see cref="QueueMirror.Pick"/>).
/// </summary>
public sealed record QueueSnapshot(uint Version, int Count, int Current, ImmutableDictionary<int, QueueItem> Items, long Revision)
{
    public int ShownCurrent { get; init; } = -2;

    /// <summary>The position highlighted as playing: the picked one while a pick waits, else <see cref="Current"/>.</summary>
    public int Highlighted => ShownCurrent == -2 ? Current : ShownCurrent;

    /// <summary>
    /// What a position probably holds after a move confirmed by a new version, until the phone sends that position:
    /// shown instead of a placeholder (no flicker back), but still asked for (it isn't in <see cref="Items"/>).
    /// </summary>
    public ImmutableDictionary<int, QueueItem> Provisional { get; init; } = ImmutableDictionary<int, QueueItem>.Empty;

    /// <summary>A move made on the PC waits for the phone's answer (the shown order is the moved one).</summary>
    public bool MovePending { get; init; }

    public QueueItem? ItemAt(int position) =>
        Items.TryGetValue(position, out var item) ? item : Provisional.TryGetValue(position, out var p) ? p : null;
}

/// <summary>
/// The PC's copy of the phone's queue for one connection (docs/pc-bridge.md, "The queue on the PC"): QUEUE sets the
/// version, length and current position; QUEUE_ITEMS fill positions of that version (items of another version are
/// dropped; a new version drops everything loaded). It also remembers which positions were asked for and not answered
/// yet, so the same range isn't asked twice (an unanswered request is forgotten after <see cref="PendingTimeoutMs"/>).
/// Thread-safe.
/// </summary>
public sealed class QueueMirror
{
    public const long PendingTimeoutMs = 5000;

    private readonly object _lock = new();
    private QueueSnapshot? _snapshot;
    /// <summary>Position → when the request for it expires.</summary>
    private readonly Dictionary<int, long> _pending = new();
    private long _revision;

    /// <summary>The queue as known now; null until the first QUEUE.</summary>
    public QueueSnapshot? Snapshot
    {
        get { lock (_lock) return _snapshot; }
    }

    // ---- A song picked on the PC, shown as playing until the phone says what plays ----

    /// <summary>How long a pick is shown without any QUEUE confirming or overruling it.</summary>
    public const long PickTimeoutMs = 3000;

    private string? _pickUid;
    private uint _pickVersion;
    private int _pickPosition = -1;
    private long _pickUntilMs;

    /// <summary>
    /// The user picked the song <paramref name="uid"/> at <paramref name="position"/> (COMMAND 10 going out): show it
    /// as current at once. The next QUEUE of the same version replaces it (the phone's truth wins, whatever its current
    /// is). A QUEUE of a new version (a reshuffle after the jump) keeps following the uid: its new position once
    /// QUEUE_ITEMS show it, the new QUEUE's current until then (never the old current). Dropped after
    /// <see cref="PickTimeoutMs"/> if nothing came.
    /// </summary>
    public void Pick(string uid, int position, long nowMs)
    {
        lock (_lock)
        {
            var s = _snapshot;
            if (s is null || position < 0 || position >= s.Count) return;
            _pickUid = uid;
            _pickVersion = s.Version;
            _pickPosition = position;
            _pickUntilMs = nowMs + PickTimeoutMs;
            Publish(s);
        }
    }

    /// <summary>Drops a pick or undoes moves nothing confirmed in time. Called before taking a snapshot.</summary>
    public void Expire(long nowMs)
    {
        lock (_lock)
        {
            bool changed = false;
            if (_pickUid is not null && nowMs >= _pickUntilMs)
            {
                ClearPick();
                changed = true;
            }
            if (_moves.Count > 0 && nowMs >= _moveUntilMs)
            {
                _moves.Clear(); // no answer: back to the phone's order
                changed = true;
            }
            if (changed && _snapshot is { } s) Publish(s);
        }
    }

    private void ClearPick()
    {
        _pickUid = null;
        _pickPosition = -1;
    }

    // ---- Songs moved on the PC, shown moved until the phone's next version ----

    /// <summary>How long a move is shown without the phone's answer (a new version) before it is undone.</summary>
    public const long MoveTimeoutMs = 3000;

    /// <summary>The phone's own items for the current version (what <see cref="QueueSnapshot.Items"/> holds without moves).</summary>
    private ImmutableDictionary<int, QueueItem> _truth = ImmutableDictionary<int, QueueItem>.Empty;
    private readonly List<(int From, int To)> _moves = new();
    private uint _moveVersion;
    private long _moveUntilMs;

    /// <summary>
    /// The user moved the song at <paramref name="from"/> into the place of the one at <paramref name="to"/>
    /// (COMMAND 11 going out): show it moved at once, the songs between moving along by one. Only songs to come, to
    /// places to come (after the highlighted current), both loaded. The phone's next version replaces it; with no
    /// answer within <see cref="MoveTimeoutMs"/> it is undone. Returns false (nothing changes) if it can't be moved.
    /// </summary>
    public bool Move(int from, int to, long nowMs)
    {
        lock (_lock)
        {
            var s = _snapshot;
            if (s is null || from == to) return false;
            int current = s.Highlighted;
            if (from <= current || to <= current || from >= s.Count || to >= s.Count) return false;
            if (!s.Items.ContainsKey(from) || !s.Items.ContainsKey(to)) return false;
            if (_moves.Count == 0) _moveVersion = s.Version;
            _moves.Add((from, to));
            _moveUntilMs = nowMs + MoveTimeoutMs;
            Publish(s);
            return true;
        }
    }

    /// <summary>Where the item at <paramref name="k"/> goes when the one at <paramref name="from"/> takes <paramref name="to"/>'s place.</summary>
    public static int MovedPosition(int k, int from, int to)
    {
        if (k == from) return to;
        if (from < to) return k > from && k <= to ? k - 1 : k;
        return k >= to && k < from ? k + 1 : k;
    }

    private ImmutableDictionary<int, QueueItem> Moved(ImmutableDictionary<int, QueueItem> items)
    {
        foreach (var (from, to) in _moves)
        {
            var b = ImmutableDictionary.CreateBuilder<int, QueueItem>();
            foreach (var (k, v) in items) b[MovedPosition(k, from, to)] = v;
            items = b.ToImmutable();
        }
        return items;
    }

    /// <summary>Stores <paramref name="s"/> with what to show now (moves applied, the highlight) as a new revision.</summary>
    private void Publish(QueueSnapshot s)
    {
        int shown = _pickUid is null ? -2 : _pickPosition >= 0 ? _pickPosition : s.Current;
        bool moving = _moves.Count > 0 && s.Version == _moveVersion;
        _snapshot = s with
        {
            Items = moving ? Moved(_truth) : _truth,
            ShownCurrent = shown,
            MovePending = moving,
            Revision = ++_revision,
        };
    }

    /// <summary>A QUEUE arrived. Returns true if anything changed.</summary>
    public bool Apply(QueueMessage m)
    {
        lock (_lock)
        {
            int count = (int)Math.Min(m.Count, int.MaxValue);
            int current = m.Current == QueueMessage.NoCurrent || m.Current >= m.Count ? -1 : (int)m.Current;
            var old = _snapshot;
            bool newVersion = old is null || old.Version != m.Version;
            if (_pickUid is not null)
            {
                if (m.Version == _pickVersion) ClearPick(); // the phone's answer: its current is the truth
                else
                {
                    // A new list (reshuffled after the jump): follow the uid to wherever it is now, once known.
                    _pickVersion = m.Version;
                    _pickPosition = -1;
                }
            }
            else if (!newVersion && old!.Count == count && old.Current == current && old.ShownCurrent == -2)
            {
                return false;
            }

            var provisional = old?.Provisional ?? ImmutableDictionary<int, QueueItem>.Empty;
            if (newVersion)
            {
                _pending.Clear();
                // The phone's answer to a move (its new version): what was shown moved stays as a stand-in for each
                // position until the phone sends it, so nothing flickers back. Any other new version starts empty.
                provisional = _moves.Count > 0 && old is not null && old.Version == _moveVersion
                    ? Moved(_truth).Where(kv => kv.Key < count).ToImmutableDictionary()
                    : ImmutableDictionary<int, QueueItem>.Empty;
                _moves.Clear();
                _truth = ImmutableDictionary<int, QueueItem>.Empty;
            }
            else if (count < old!.Count)
            {
                // Same version can't shrink by the doc; if it does anyway, keep nothing past the end.
                _truth = _truth.RemoveRange(_truth.Keys.Where(k => k >= count).ToArray());
                provisional = provisional.RemoveRange(provisional.Keys.Where(k => k >= count).ToArray());
            }
            if (_pickUid is not null && _pickPosition < 0) _pickPosition = FindUid(_truth, _pickUid);
            Publish(new QueueSnapshot(m.Version, count, current, _truth, 0) { Provisional = provisional });
            return true;
        }
    }

    private static int FindUid(ImmutableDictionary<int, QueueItem> items, string uid)
    {
        foreach (var (pos, item) in items) if (item.Uid == uid) return pos;
        return -1;
    }

    /// <summary>A QUEUE_ITEMS arrived. Returns false if it was dropped (no QUEUE yet, or another version).</summary>
    public bool Apply(QueueItemsMessage m)
    {
        lock (_lock)
        {
            var s = _snapshot;
            if (s is null || s.Version != m.Version) return false;
            var builder = _truth.ToBuilder();
            for (int i = 0; i < m.Items.Count; i++)
            {
                long pos = (long)m.First + i;
                if (pos >= s.Count) break;
                builder[(int)pos] = m.Items[i];
                _pending.Remove((int)pos);
                if (_pickUid is not null && _pickPosition < 0 && m.Items[i].Uid == _pickUid) _pickPosition = (int)pos;
            }
            _truth = builder.ToImmutable();
            Publish(s);
            return true;
        }
    }

    /// <summary>
    /// The runs of positions in <paramref name="first"/>..<paramref name="last"/> (clamped to the queue) that are
    /// neither loaded nor asked for (within the timeout), each at most <paramref name="maxRun"/> long.
    /// </summary>
    public List<(int First, int Count)> MissingRanges(int first, int last, long nowMs, int maxRun = QueueRequestMessage.MaxCount)
    {
        var runs = new List<(int, int)>();
        lock (_lock)
        {
            var s = _snapshot;
            if (s is null || s.Count == 0) return runs;
            first = Math.Max(0, first);
            last = Math.Min(s.Count - 1, last);
            int start = -1;
            for (int p = first; p <= last + 1; p++)
            {
                // The phone's positions: what it sent, not where a move waiting for its answer shows them.
                bool missing = p <= last && !_truth.ContainsKey(p) &&
                               !(_pending.TryGetValue(p, out long until) && until > nowMs);
                if (missing && start < 0) start = p;
                if (start >= 0 && (!missing || p - start == maxRun))
                {
                    runs.Add((start, p - start));
                    start = missing ? p : -1;
                }
            }
        }
        return runs;
    }

    /// <summary>Positions just asked for: not asked again until answered or <see cref="PendingTimeoutMs"/> passes.</summary>
    public void MarkRequested(int first, int count, long nowMs)
    {
        lock (_lock)
        {
            for (int p = first; p < first + count; p++) _pending[p] = nowMs + PendingTimeoutMs;
        }
    }

    /// <summary>The connection ended: forget everything.</summary>
    public void Clear()
    {
        lock (_lock)
        {
            _snapshot = null;
            _pending.Clear();
            ClearPick();
            _moves.Clear();
            _truth = ImmutableDictionary<int, QueueItem>.Empty;
        }
    }
}
