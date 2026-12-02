using System.Collections.Immutable;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Session;

/// <summary>
/// The queue as the window shows it: <see cref="Version"/>, <see cref="Count"/>, <see cref="Current"/> (-1: none),
/// and the songs loaded so far by position (sparse: a position missing from <see cref="Items"/> isn't loaded yet).
/// Immutable: taking one costs nothing. <see cref="Revision"/> changes with any change, for redrawing.
/// </summary>
public sealed record QueueSnapshot(uint Version, int Count, int Current, ImmutableDictionary<int, QueueItem> Items, long Revision)
{
    public QueueItem? ItemAt(int position) => Items.TryGetValue(position, out var item) ? item : null;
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

    /// <summary>A QUEUE arrived. Returns true if anything changed.</summary>
    public bool Apply(QueueMessage m)
    {
        lock (_lock)
        {
            int count = (int)Math.Min(m.Count, int.MaxValue);
            int current = m.Current == QueueMessage.NoCurrent || m.Current >= m.Count ? -1 : (int)m.Current;
            var old = _snapshot;
            if (old is not null && old.Version == m.Version && old.Count == count && old.Current == current) return false;
            var items = old is not null && old.Version == m.Version ? old.Items : ImmutableDictionary<int, QueueItem>.Empty;
            if (old is null || old.Version != m.Version) _pending.Clear();
            else if (count < old.Count)
            {
                // Same version can't shrink by the doc; if it does anyway, keep nothing past the end.
                items = items.RemoveRange(items.Keys.Where(k => k >= count).ToArray());
            }
            _snapshot = new QueueSnapshot(m.Version, count, current, items, ++_revision);
            return true;
        }
    }

    /// <summary>A QUEUE_ITEMS arrived. Returns false if it was dropped (no QUEUE yet, or another version).</summary>
    public bool Apply(QueueItemsMessage m)
    {
        lock (_lock)
        {
            var s = _snapshot;
            if (s is null || s.Version != m.Version) return false;
            var builder = s.Items.ToBuilder();
            for (int i = 0; i < m.Items.Count; i++)
            {
                long pos = (long)m.First + i;
                if (pos >= s.Count) break;
                builder[(int)pos] = m.Items[i];
                _pending.Remove((int)pos);
            }
            _snapshot = s with { Items = builder.ToImmutable(), Revision = ++_revision };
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
                bool missing = p <= last && !s.Items.ContainsKey(p) &&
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
        }
    }
}
