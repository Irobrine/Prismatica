namespace PrismaticaBridge.Core.Session;

/// <summary>
/// The paging both the queue and the lists share: which positions were asked for and not answered yet, and which
/// runs of positions in a range are neither loaded nor asked for. An unanswered request is asked again after
/// <see cref="PendingTimeoutMs"/>. Not thread-safe: its owner (<see cref="QueueMirror"/>, <see cref="ListMirror"/>)
/// calls it under its own lock.
/// </summary>
public sealed class PageTracker
{
    public const long PendingTimeoutMs = 5000;

    /// <summary>Position → when the request for it expires.</summary>
    private readonly Dictionary<int, long> _pending = new();

    /// <summary>A new version (or the end of the connection): nothing asked for counts any more.</summary>
    public void Clear() => _pending.Clear();

    /// <summary>A position arrived.</summary>
    public void Answered(int position) => _pending.Remove(position);

    /// <summary>Positions just asked for: not asked again until answered or <see cref="PendingTimeoutMs"/> passes.</summary>
    public void MarkRequested(int first, int count, long nowMs)
    {
        for (int p = first; p < first + count; p++) _pending[p] = nowMs + PendingTimeoutMs;
    }

    /// <summary>
    /// The runs of positions in <paramref name="first"/>..<paramref name="last"/> (clamped to 0..<paramref name="count"/>-1)
    /// that are neither <paramref name="loaded"/> nor asked for (within the timeout), each at most
    /// <paramref name="maxRun"/> long.
    /// </summary>
    public List<(int First, int Count)> MissingRanges(int first, int last, int count, Func<int, bool> loaded, long nowMs, int maxRun)
    {
        var runs = new List<(int, int)>();
        if (count <= 0) return runs;
        first = Math.Max(0, first);
        last = Math.Min(count - 1, last);
        int start = -1;
        for (int p = first; p <= last + 1; p++)
        {
            bool missing = p <= last && !loaded(p) && !(_pending.TryGetValue(p, out long until) && until > nowMs);
            if (missing && start < 0) start = p;
            if (start >= 0 && (!missing || p - start == maxRun))
            {
                runs.Add((start, p - start));
                start = missing ? p : -1;
            }
        }
        return runs;
    }
}
