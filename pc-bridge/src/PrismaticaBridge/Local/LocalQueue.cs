using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Local;

/// <summary>
/// A song the PC's player can play: its details for the window, its form (the file), its loudness (and its album's,
/// NaN when unknown) and whether skip silence trims it (not an episode's or a video's sound).
/// </summary>
internal sealed record LocalTrack(
    string SongId,
    string FormId,
    string Title,
    string Artist,
    string Album,
    string AlbumId,
    uint DurationMs,
    float Lufs = float.NaN,
    float PeakDb = float.NaN,
    float AlbumLufs = float.NaN,
    float AlbumPeakDb = float.NaN,
    bool Trims = true);

/// <summary>One queued song: a uid stable while it stays queued (QueueItem's) and the track.</summary>
internal sealed record LocalEntry(string Uid, LocalTrack Track);

/// <summary>
/// The PC player's queue (play order as shown, the current song, shuffle and repeat) — logic only, no audio. Shuffle
/// shuffles the songs after the current one and remembers the order they had, which comes back when it's turned off;
/// repeat is off → all → one. Not thread-safe: <see cref="LocalPlayer"/> guards it.
/// </summary>
internal sealed class LocalQueue
{
    private readonly List<LocalEntry> _items = new();
    /// <summary>Every entry's place in the unshuffled order (by uid).</summary>
    private readonly Dictionary<string, long> _order = new();
    private readonly Random _random;
    private long _nextOrder;
    private long _nextUid;

    public LocalQueue(Random? random = null) => _random = random ?? new Random();

    public IReadOnlyList<LocalEntry> Items => _items;
    public int Count => _items.Count;

    /// <summary>The current song's position (−1: none).</summary>
    public int Current { get; private set; } = -1;

    public LocalEntry? CurrentEntry => Current >= 0 && Current < _items.Count ? _items[Current] : null;
    public bool Shuffle { get; private set; }
    public RepeatMode Repeat { get; private set; }

    /// <summary>Grows with every change (the window redraws on it).</summary>
    public uint Version { get; private set; }

    private LocalEntry NewEntry(LocalTrack track)
    {
        var e = new LocalEntry("l" + (++_nextUid).ToString(System.Globalization.CultureInfo.InvariantCulture), track);
        _order[e.Uid] = _nextOrder++;
        return e;
    }

    private void Changed() => Version++;

    /// <summary>A new queue: <paramref name="tracks"/>, starting at <paramref name="start"/> (with shuffle on, the others after it in random order).</summary>
    public void Replace(IReadOnlyList<LocalTrack> tracks, int start)
    {
        _items.Clear();
        _order.Clear();
        foreach (var t in tracks) _items.Add(NewEntry(t));
        Current = _items.Count == 0 ? -1 : Math.Clamp(start, 0, _items.Count - 1);
        if (Shuffle && Current >= 0)
        {
            // The song picked first, then the rest shuffled.
            var picked = _items[Current];
            _items.RemoveAt(Current);
            _items.Insert(0, picked);
            Current = 0;
            ShuffleAfter(0);
        }
        Changed();
    }

    /// <summary>Plays next: right after the current song (or as the only song).</summary>
    public void InsertNext(IReadOnlyList<LocalTrack> tracks)
    {
        if (tracks.Count == 0) return;
        int at = Current < 0 ? _items.Count : Current + 1;
        var entries = tracks.Select(NewEntry).ToList();
        // In the unshuffled order they come right after the current song too.
        if (CurrentEntry is { } cur)
        {
            long after = _order[cur.Uid];
            foreach (var k in _order.Keys.ToList()) if (_order[k] > after && !entries.Any(e => e.Uid == k)) _order[k] += entries.Count;
            for (int i = 0; i < entries.Count; i++) _order[entries[i].Uid] = after + 1 + i;
        }
        _items.InsertRange(at, entries);
        if (Current < 0) Current = at;
        Changed();
    }

    /// <summary>Adds at the end.</summary>
    public void Append(IReadOnlyList<LocalTrack> tracks)
    {
        if (tracks.Count == 0) return;
        foreach (var t in tracks) _items.Add(NewEntry(t));
        if (Current < 0) Current = _items.Count - tracks.Count;
        Changed();
    }

    public int IndexOf(string uid) => _items.FindIndex(e => e.Uid == uid);

    /// <summary>Makes <paramref name="position"/> the current song.</summary>
    public bool Select(int position)
    {
        if (position < 0 || position >= _items.Count) return false;
        Current = position;
        Changed();
        return true;
    }

    /// <summary>
    /// The song after <paramref name="position"/>: <paramref name="auto"/> (the song ended by itself) with repeat one
    /// is the same song; after the last, the first with repeat all, else −1.
    /// </summary>
    public int NextOf(int position, bool auto)
    {
        if (_items.Count == 0 || position < 0) return -1;
        if (auto && Repeat == RepeatMode.One) return position;
        if (position + 1 < _items.Count) return position + 1;
        return Repeat == RepeatMode.Off ? -1 : 0;
    }

    /// <summary>The song before <paramref name="position"/> (with repeat all, the last before the first), or −1.</summary>
    public int PreviousOf(int position)
    {
        if (_items.Count == 0 || position < 0) return -1;
        if (position > 0) return position - 1;
        return Repeat == RepeatMode.Off ? -1 : _items.Count - 1;
    }

    public bool HasNext => NextOf(Current, auto: false) >= 0;

    /// <summary>Shuffle on (the songs after the current one shuffled) or off (back in the order they had).</summary>
    public void SetShuffle(bool on)
    {
        if (on == Shuffle) return;
        Shuffle = on;
        if (on) ShuffleAfter(Current);
        else
        {
            var current = CurrentEntry;
            _items.Sort((a, b) => _order[a.Uid].CompareTo(_order[b.Uid]));
            Current = current is null ? -1 : _items.IndexOf(current);
        }
        Changed();
    }

    private void ShuffleAfter(int position)
    {
        int from = position + 1;
        for (int i = _items.Count - 1; i > from; i--)
        {
            int j = from + _random.Next(i - from + 1);
            (_items[i], _items[j]) = (_items[j], _items[i]);
        }
    }

    /// <summary>Off → all → one → off.</summary>
    public void CycleRepeat()
    {
        Repeat = Repeat switch { RepeatMode.Off => RepeatMode.All, RepeatMode.All => RepeatMode.One, _ => RepeatMode.Off };
        Changed();
    }

    public void SetRepeat(RepeatMode mode)
    {
        Repeat = mode;
        Changed();
    }

    /// <summary>Moves the song at <paramref name="from"/> into <paramref name="to"/>'s place (the others move along by one).</summary>
    public bool Move(int from, int to)
    {
        if (from < 0 || from >= _items.Count || to < 0 || to >= _items.Count || from == to) return false;
        var current = CurrentEntry;
        var e = _items[from];
        _items.RemoveAt(from);
        _items.Insert(to, e);
        Current = current is null ? -1 : _items.IndexOf(current);
        // The moved order is the order from now on (also when shuffle goes off).
        if (!Shuffle) Renumber();
        Changed();
        return true;
    }

    /// <summary>Removes a song that isn't the current one.</summary>
    public bool Remove(int position)
    {
        if (position < 0 || position >= _items.Count || position == Current) return false;
        _order.Remove(_items[position].Uid);
        _items.RemoveAt(position);
        if (position < Current) Current--;
        Changed();
        return true;
    }

    /// <summary>Clears everything after the current song.</summary>
    public void ClearAfterCurrent()
    {
        int keep = Current + 1;
        if (keep >= _items.Count) return;
        foreach (var e in _items.Skip(keep)) _order.Remove(e.Uid);
        _items.RemoveRange(keep, _items.Count - keep);
        Changed();
    }

    private void Renumber()
    {
        _order.Clear();
        _nextOrder = 0;
        foreach (var e in _items) _order[e.Uid] = _nextOrder++;
    }
}
