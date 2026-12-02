using System.Collections.Immutable;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Core.Session;

/// <summary>
/// One list as the window shows it: <see cref="Known"/> once LIST_INFO came (until then <see cref="Count"/> is -1),
/// its version, length and the songs loaded so far by position. Immutable.
/// </summary>
public sealed record ListSnapshot(string Id, bool Known, uint Version, int Count, ImmutableDictionary<int, ListItem> Items, long Revision)
{
    /// <summary>The filter shown ("" the whole list): positions are within the songs matching it.</summary>
    public string Filter { get; init; } = "";

    public ListItem? ItemAt(int position) => Items.TryGetValue(position, out var item) ? item : null;
}

/// <summary>
/// The PC's copy of one of the phone's lists (library songs, downloads, a playlist, search results), paged like the
/// queue: LIST_INFO sets the version and length (a new version drops what's loaded), LIST_ITEMS of that version fill
/// positions, other versions' are dropped. Paging (what's missing, what was asked for) is <see cref="PageTracker"/>,
/// shared with <see cref="QueueMirror"/>. Thread-safe.
/// </summary>
public sealed class ListMirror
{
    private readonly object _lock = new();
    private readonly PageTracker _pages = new();
    private ListSnapshot _snapshot;
    private long _revision;

    public ListMirror(string id)
    {
        Id = id;
        _snapshot = new ListSnapshot(id, false, 0, -1, ImmutableDictionary<int, ListItem>.Empty, 0);
    }

    public string Id { get; }

    public ListSnapshot Snapshot
    {
        get { lock (_lock) return _snapshot; }
    }

    /// <summary>The filter shown ("" the whole list).</summary>
    public string Filter
    {
        get { lock (_lock) return _snapshot.Filter; }
    }

    /// <summary>
    /// Shows the songs matching <paramref name="filter"/> ("" the whole list): another filter is another list, so what
    /// was loaded and asked for goes, and answers for any other filter are dropped. Returns true if it changed.
    /// </summary>
    public bool SetFilter(string filter)
    {
        filter = filter.Trim();
        lock (_lock)
        {
            if (filter == _snapshot.Filter) return false;
            _pages.Clear();
            _snapshot = new ListSnapshot(Id, false, 0, -1, ImmutableDictionary<int, ListItem>.Empty, ++_revision) { Filter = filter };
            return true;
        }
    }

    /// <summary>Forgets what's loaded (the list is replaced: a new page opened), keeping the filter.</summary>
    public void Reset()
    {
        lock (_lock)
        {
            _pages.Clear();
            _snapshot = new ListSnapshot(Id, false, 0, -1, ImmutableDictionary<int, ListItem>.Empty, ++_revision) { Filter = _snapshot.Filter };
        }
    }

    /// <summary>A LIST_INFO for this list. Returns true if anything changed; false if for another filter (dropped).</summary>
    public bool Apply(ListInfoMessage m)
    {
        lock (_lock)
        {
            var s = _snapshot;
            if (m.Filter.Trim() != s.Filter) return false; // an answer for a filter no longer shown
            int count = (int)Math.Min(m.Count, int.MaxValue);
            if (s.Known && s.Version == m.Version && s.Count == count) return false;
            var items = s.Known && s.Version == m.Version ? s.Items : ImmutableDictionary<int, ListItem>.Empty;
            // A new version: what was asked for is void. The first LIST_INFO answers a request whose songs follow.
            if (s.Known && s.Version != m.Version) _pages.Clear();
            if (count < s.Count) items = items.RemoveRange(items.Keys.Where(k => k >= count).ToArray());
            _snapshot = new ListSnapshot(Id, true, m.Version, count, items, ++_revision) { Filter = s.Filter };
            return true;
        }
    }

    /// <summary>A LIST_ITEMS for this list. Returns false if dropped (no LIST_INFO yet, another version or another filter).</summary>
    public bool Apply(ListItemsMessage m)
    {
        lock (_lock)
        {
            var s = _snapshot;
            if (!s.Known || s.Version != m.Version || m.Filter.Trim() != s.Filter) return false;
            var b = s.Items.ToBuilder();
            for (int i = 0; i < m.Items.Count; i++)
            {
                long pos = (long)m.First + i;
                if (pos >= s.Count) break;
                b[(int)pos] = m.Items[i];
                _pages.Answered((int)pos);
            }
            _snapshot = s with { Items = b.ToImmutable(), Revision = ++_revision };
            return true;
        }
    }

    /// <summary>
    /// Runs in <paramref name="first"/>..<paramref name="last"/> neither loaded nor asked for, at most 100 each. Before
    /// LIST_INFO the length isn't known: the range itself (from <paramref name="first"/>) is what's missing.
    /// </summary>
    public List<(int First, int Count)> MissingRanges(int first, int last, long nowMs, int maxRun = ListRequestMessage.MaxCount)
    {
        lock (_lock)
        {
            var s = _snapshot;
            int count = s.Known ? s.Count : last + 1;
            var items = s.Items;
            return _pages.MissingRanges(first, last, count, items.ContainsKey, nowMs, maxRun);
        }
    }

    public void MarkRequested(int first, int count, long nowMs)
    {
        lock (_lock) _pages.MarkRequested(first, count, nowMs);
    }
}

/// <summary>Where a search is.</summary>
public enum SearchStatus
{
    /// <summary>No search (or cleared).</summary>
    None,
    /// <summary>Sent; the results list hasn't come yet.</summary>
    Searching,
    /// <summary>The results are in the list "search".</summary>
    Answered,
    /// <summary>Nothing came within <see cref="ListCatalog.SearchTimeoutMs"/>.</summary>
    NoAnswer,
}

/// <summary>The search: its query, where it is, and the pill it was made with (null: none sent).</summary>
public sealed record SearchSnapshot(string Query, SearchStatus Status, string? Pill = null);

/// <summary>
/// The lists (LISTS) and what's loaded of each, the search and its pills (empty from an older phone): one immutable
/// picture for the window. <see cref="OpenSerial"/> grows each time a page the PC opened (OPEN) is announced, so the
/// window can switch to it.
/// </summary>
public sealed record CatalogSnapshot(uint Version, IReadOnlyList<ListEntry> Lists, ImmutableDictionary<string, ListSnapshot> Data, SearchSnapshot Search)
{
    public IReadOnlyList<SearchPill> Pills { get; init; } = Array.Empty<SearchPill>();
    public int OpenSerial { get; init; }

    /// <summary>The Library pill the phone opens on (LISTS); null from an older phone.</summary>
    public string? LibraryStart { get; init; }

    public ListSnapshot? DataOf(string id) => Data.TryGetValue(id, out var s) ? s : null;
}

/// <summary>
/// A tab whose pills are lists of one kind (Library: <see cref="ListKind.LibraryPill"/>, Home:
/// <see cref="ListKind.HomeSection"/>), in LISTS order. It starts on its default pill (Library: the one the phone opens
/// on, if it's there; else, and for Home, the first) and keeps the pill picked while the app runs, as long as the
/// phone has it. Not thread-safe: the window's.
/// </summary>
public sealed class PillTab
{
    public PillTab(ListKind kind) => Kind = kind;

    public ListKind Kind { get; }

    /// <summary>The pill the user picked (kept even while the phone doesn't list it), or null.</summary>
    public string? Picked { get; private set; }

    /// <summary>This tab's pills, in LISTS order (none: the tab is hidden).</summary>
    public IReadOnlyList<ListEntry> PillsOf(CatalogSnapshot? catalog) =>
        catalog?.Lists.Where(l => l.Kind == Kind).ToList() ?? (IReadOnlyList<ListEntry>)Array.Empty<ListEntry>();

    /// <summary>The pill the tab starts on: Library's start pill when the phone lists it, else the first.</summary>
    public string? DefaultPill(CatalogSnapshot? catalog)
    {
        var pills = PillsOf(catalog);
        if (pills.Count == 0) return null;
        if (Kind == ListKind.LibraryPill && catalog?.LibraryStart is { } start && pills.Any(p => p.Id == start)) return start;
        return pills[0].Id;
    }

    /// <summary>The pill showing: the one picked if the phone lists it, else the default.</summary>
    public string? Current(CatalogSnapshot? catalog)
    {
        if (Picked is { } picked && PillsOf(catalog).Any(p => p.Id == picked)) return picked;
        return DefaultPill(catalog);
    }

    public void Pick(string id) => Picked = id;
}

/// <summary>
/// The phone's lists for one connection: LISTS (the tabs, in the app's order), a <see cref="ListMirror"/> per list
/// asked for, and the search. A search clears the old results at once; it counts as answered when the list
/// <see cref="SearchListId"/> got a LIST_INFO after it was sent and LISTS names it after the query (or, if LISTS is
/// slow, 1.5 s after that LIST_INFO), and as unanswered after <see cref="SearchTimeoutMs"/>. Thread-safe.
/// </summary>
public sealed class ListCatalog
{
    public const string SearchListId = "search";
    public const string OpenListId = "open";
    public const long SearchTimeoutMs = 20_000;
    private const long TitleGraceMs = 1500;

    private readonly object _lock = new();
    private readonly Dictionary<string, ListMirror> _mirrors = new();
    private ListsMessage _lists = new(0, Array.Empty<ListEntry>());
    private uint _queryId;
    private string _query = "";
    private string? _pill;
    private long _searchSentMs;
    private long _searchInfoMs = -1;
    private bool _openPending;
    private int _openSerial;

    /// <summary>
    /// A page is being opened (OPEN sent): the old page's songs go, and the next LISTS that announces an opened page
    /// (kind 6) counts as the answer (<see cref="CatalogSnapshot.OpenSerial"/> grows).
    /// </summary>
    public void NoteOpen()
    {
        Mirror(OpenListId).Reset();
        lock (_lock) _openPending = true;
    }

    /// <summary>The mirror of a list, made when first needed.</summary>
    public ListMirror Mirror(string id)
    {
        lock (_lock)
        {
            if (!_mirrors.TryGetValue(id, out var m)) _mirrors[id] = m = new ListMirror(id);
            return m;
        }
    }

    /// <summary>A LISTS: the tabs. Lists that went away are forgotten (the search's results are kept while searching).</summary>
    public bool Apply(ListsMessage m)
    {
        lock (_lock)
        {
            bool opened = false;
            if (_openPending && m.Lists.Any(l => l.Kind == ListKind.OpenedPage))
            {
                _openPending = false;
                _openSerial++;
                opened = true;
            }
            if (m.Equals(_lists)) return opened;
            _lists = m;
            var ids = m.Lists.Select(l => l.Id).ToHashSet();
            foreach (var gone in _mirrors.Keys.Where(k => !ids.Contains(k) && k != SearchListId).ToArray()) _mirrors.Remove(gone);
            return true;
        }
    }

    public bool Apply(ListInfoMessage m, long nowMs)
    {
        var mirror = Mirror(m.ListId);
        bool changed = mirror.Apply(m);
        if (m.ListId == SearchListId)
        {
            lock (_lock)
            {
                if (_query.Length > 0 && _searchInfoMs < 0)
                {
                    _searchInfoMs = nowMs;
                    changed = true;
                }
            }
        }
        return changed;
    }

    public bool Apply(ListItemsMessage m) => Mirror(m.ListId).Apply(m);

    /// <summary>A new search (an empty query clears) with a pill (null: none): its query id, the old results dropped.</summary>
    public uint StartSearch(string query, long nowMs, string? pill = null)
    {
        lock (_lock)
        {
            _query = query.Trim();
            _pill = pill;
            _searchSentMs = nowMs;
            _searchInfoMs = -1;
            _mirrors[SearchListId] = new ListMirror(SearchListId);
            return ++_queryId;
        }
    }

    public CatalogSnapshot Snapshot(long nowMs)
    {
        lock (_lock)
        {
            var data = _mirrors.ToImmutableDictionary(kv => kv.Key, kv => kv.Value.Snapshot);
            return new CatalogSnapshot(_lists.Version, _lists.Lists, data, new SearchSnapshot(_query, SearchStatusAt(nowMs), _pill))
            {
                Pills = _lists.Pills ?? Array.Empty<SearchPill>(),
                OpenSerial = _openSerial,
                LibraryStart = _lists.LibraryStart,
            };
        }
    }

    private SearchStatus SearchStatusAt(long nowMs)
    {
        if (_query.Length == 0) return SearchStatus.None;
        if (_searchInfoMs >= 0)
        {
            string? title = _lists.Lists.FirstOrDefault(l => l.Id == SearchListId).Title;
            bool named = title is not null && string.Equals(title.Trim(), _query, StringComparison.OrdinalIgnoreCase);
            if (named || nowMs - _searchInfoMs >= TitleGraceMs) return SearchStatus.Answered;
        }
        return nowMs - _searchSentMs >= SearchTimeoutMs ? SearchStatus.NoAnswer : SearchStatus.Searching;
    }

    public void Clear()
    {
        lock (_lock)
        {
            _mirrors.Clear();
            _lists = new ListsMessage(0, Array.Empty<ListEntry>());
            _query = "";
            _pill = null;
            _searchInfoMs = -1;
            _openPending = false;
        }
    }
}
