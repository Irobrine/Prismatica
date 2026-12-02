using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Session;

/// <summary>
/// The covers a connection got (COVER), the last per song id, a few songs' worth (the one playing, the one before and
/// the next, say). Thread-safe.
/// </summary>
public sealed class CoverCache
{
    public const int Capacity = 8;
    private readonly object _lock = new();
    private readonly LinkedList<CoverMessage> _covers = new();

    /// <summary>Keeps the cover (or "no cover") for its song, replacing an older one; the oldest songs go first.</summary>
    public void Apply(CoverMessage cover)
    {
        lock (_lock)
        {
            for (var n = _covers.First; n is not null; n = n.Next)
            {
                if (n.Value.SongId != cover.SongId) continue;
                _covers.Remove(n);
                break;
            }
            _covers.AddFirst(cover);
            while (_covers.Count > Capacity) _covers.RemoveLast();
        }
    }

    /// <summary>The song's cover, or null (none sent, or "no cover", or no song id).</summary>
    public CoverMessage? Of(string? songId)
    {
        if (string.IsNullOrEmpty(songId)) return null;
        lock (_lock) return _covers.FirstOrDefault(c => c.SongId == songId) is { HasCover: true } c ? c : null;
    }

    public void Clear()
    {
        lock (_lock) _covers.Clear();
    }
}

/// <summary>A NOTICE to show: its text and a number that grows with each one (the window shows a new one once).</summary>
public sealed record NoticeSnapshot(string Text, int Serial);

/// <summary>Formats and limits for the song's own settings the PC can change (lyrics offset, Sing).</summary>
public static class SongSettings
{
    public const int MaxLyricsOffsetMs = 120_000;
    public const int MinSingKey = -6, MaxSingKey = 6;

    public static int ClampOffset(long ms) => (int)Math.Clamp(ms, -MaxLyricsOffsetMs, MaxLyricsOffsetMs);
    public static int ClampKey(int key) => Math.Clamp(key, MinSingKey, MaxSingKey);
    public static int ClampLevel(int level) => Math.Clamp(level, 0, 100);

    /// <summary>"In sync", "+0.4 s earlier" (positive: shown earlier), "−1.2 s later".</summary>
    public static string DescribeOffset(int ms)
    {
        if (ms == 0) return "In sync";
        string s = (Math.Abs(ms) / 1000.0).ToString("0.0#", System.Globalization.CultureInfo.InvariantCulture);
        return ms > 0 ? $"+{s} s earlier" : $"−{s} s later";
    }

    /// <summary>A key in semitones: "0", "+2", "−3".</summary>
    public static string DescribeKey(int key) => key == 0 ? "0" : key > 0 ? $"+{key}" : $"−{-key}";

    /// <summary>How a lyrics source's state reads in the source picker.</summary>
    public static string DescribeSource(LyricsSourceState state) => state switch
    {
        LyricsSourceState.SyncedByWord => "Word by word",
        LyricsSourceState.SyncedByLine => "Synced",
        LyricsSourceState.Plain => "Plain",
        LyricsSourceState.Nothing => "None",
        LyricsSourceState.Looking => "Looking…",
        _ => "Not looked yet",
    };
}

/// <summary>
/// A value the window shows as the user set it until the phone answers: kept while the NOW_PLAYING it was set against
/// is still the latest and for at most <see cref="HoldMs"/>; then the phone's value. Not thread-safe (the window's).
/// </summary>
public sealed class Optimistic<T>
{
    public const long HoldMs = 3000;
    private T? _value;
    private object? _against;
    private long _atMs;
    private bool _set;

    /// <summary>The user set <paramref name="value"/>; <paramref name="against"/> is the phone's message showing then.</summary>
    public void Set(T value, object? against, long nowMs)
    {
        _value = value;
        _against = against;
        _atMs = nowMs;
        _set = true;
    }

    /// <summary>What to show: the user's value while it holds, else <paramref name="actual"/>.</summary>
    public T Resolve(T actual, object? current, long nowMs)
    {
        if (_set && ReferenceEquals(current, _against) && nowMs - _atMs < HoldMs) return _value!;
        _set = false;
        return actual;
    }

    public bool Pending => _set;
}
