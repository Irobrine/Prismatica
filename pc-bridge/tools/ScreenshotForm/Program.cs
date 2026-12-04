// ScreenshotForm: draws Prismatica Bridge's window offscreen to PNGs, for checking the layout and both themes without
// running the app (whose single-instance mutex may be held by a running copy). Not shipped.
//
//   dotnet run --project tools/ScreenshotForm -- [--out DIR] [--unaware]
//
// Without --unaware the process is per-monitor DPI aware, so the window is drawn at the primary monitor's scale;
// with it, at 100 %. Each run writes <scale>-<theme>-<scene>.png for the light and dark looks and these scenes:
// disconnected; connected and playing; connected, paused, with a long title, shuffle and repeat one.
// Nothing is saved to the app's settings; no tray icon, no audio, no Bluetooth.

using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using PrismaticaBridge;
using PrismaticaBridge.Core;
using PrismaticaBridge.Core.Theming;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;
using PrismaticaBridge.Core.Streams;

string outDir = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", "..", "..", "..", "..", "out-screens"));
bool unaware = false;
for (int i = 0; i < args.Length; i++)
{
    switch (args[i])
    {
        case "--out": outDir = Path.GetFullPath(args[++i]); break;
        case "--unaware": unaware = true; break;
        default: Console.Error.WriteLine($"unknown option {args[i]}"); return 2;
    }
}
Directory.CreateDirectory(outDir);

Application.SetHighDpiMode(unaware ? HighDpiMode.DpiUnaware : HighDpiMode.PerMonitorV2);
Application.EnableVisualStyles();
Application.SetCompatibleTextRenderingDefault(false);

var playing = new NowPlayingMessage("Test Title", "Test Artist", "Test Album",
    NowPlayingFlags.Playing | NowPlayingFlags.HasNext | NowPlayingFlags.HasPrevious, RepeatMode.All, 225_000, 83_000);
var longSong = new NowPlayingMessage(
    "A Very Long Song Title That Goes On And On (Extended Live Version) [Remastered 2024] & More",
    "Somebody & The Band With An Extremely Long Name", "Live at the Very Long Venue Name, Disc 2",
    NowPlayingFlags.Shuffle | NowPlayingFlags.HasPrevious, RepeatMode.One, 4_000_000, 3_725_000);
// Window sizes in 96-DPI units (the whole window); null: the size it opens at.
var scenes = new (string Name, NowPlayingMessage? Song, double? Drag, Size? Size)[]
{
    ("normal-disconnected", null, null, null),
    // Not connected, a phone known from before: Reconnect; and after ringing it without an answer.
    ("normal-reconnect", null, null, null),
    ("normal-reconnect-failed", null, null, null),
    ("normal-playing", playing, null, null),
    ("normal-noqueue", playing, null, null), // connected, no QUEUE from the phone (an older Prismatica)
    ("tall-playing", playing, null, new Size(560, 1000)),
    ("normal-long", longSong, null, null),
    ("normal-dragging", playing, 0.7, null),
    ("min-long", longSong, null, new Size(360, 300)),
    ("min-disconnected", null, null, new Size(360, 300)),
    ("narrow-long", longSong, null, new Size(420, 820)),
    ("wide-long", longSong, null, new Size(1100, 750)),
    ("wide-playing", playing, null, new Size(1100, 750)),
    ("huge-playing", playing, null, new Size(1900, 1000)),
    // Landscape: the queue beside the card and status (and one just under the switch, still stacked).
    ("land-1200", playing, null, new Size(1200, 700)),
    ("land-1600-long", longSong, null, new Size(1600, 900)),
    ("land-max", playing, null, new Size(1920, 1040)),
    ("land-below", playing, null, new Size(1000, 800)),
    // The queue being reordered (the song at 152 dragged over 154) and a song just picked (153, before the phone answers).
    ("normal-qdrag", playing, null, null),
    ("land-1200-qdrag", playing, null, new Size(1200, 700)),
    ("normal-qpick", playing, null, null),
    // Lists, search and lyrics (tabs): stacked at the opening size and landscape.
    ("lib-songs", playing, null, null),
    ("land-lib-playlist", playing, null, new Size(1200, 700)),
    ("lib-search-wait", playing, null, null),
    ("land-lib-search", playing, null, new Size(1200, 700)),
    ("lib-lyrics-plain", playing, null, null),
    ("land-lyrics-line", playing, null, new Size(1200, 700)),
    ("lib-lyrics-karaoke", playing, null, null),
    ("land-lyrics-karaoke", playing, null, new Size(1200, 700)),
    ("narrow-lib-tabs", playing, null, new Size(420, 820)), // more tabs than fit: the strip scrolls
    // Search with the phone's pills (Top results picked) and mixed results (pages, songs); a list searched inside.
    ("lib-search-pills", playing, null, null),
    ("land-lib-search-pills", playing, null, new Size(1200, 700)),
    ("lib-filter", playing, null, null),
    // Home and Library: each a tab whose pills are the phone's lists (Library starting on Songs, the phone's start pill).
    ("lib-libtab-songs", playing, null, null),
    ("land-lib-libtab-songs", playing, null, new Size(1200, 700)),
    ("land-lib-libtab-albums", playing, null, new Size(1200, 700)),
    ("lib-hometab", playing, null, null),
    ("land-lib-hometab", playing, null, new Size(1200, 700)),
    // A playlist with its Shuffle button, and the tray click settings with the playlist picker (a tall window: all of it).
    ("land-lib-shuffle", playing, null, new Size(1200, 760)),
    ("lib-tray-settings", playing, null, new Size(560, 1240)),
    ("land-lib-filter", playing, null, new Size(1200, 700)),
    // A Japanese line timed by character, at 83 s in the middle of 名前を (名 sung, 前 half, を not yet).
    ("lib-lyrics-japanese", playing, null, null),
    ("land-lyrics-japanese", playing, null, new Size(1200, 700)),
    // With the phone's romanization and furigana: romaji under the line, over it, and instead of it.
    ("lib-lyrics-japanese-under", playing, null, null),
    ("land-lyrics-japanese-under", playing, null, new Size(1200, 700)),
    ("land-lyrics-japanese-over", playing, null, new Size(1200, 700)),
    ("land-lyrics-japanese-instead", playing, null, new Size(1200, 700)),
    // Colour schemes (Prism is every other scene): Kanagawa Wave / Dragon in dark, Lotus in light; the window and a
    // library tab. A dropdown open (the colour scheme's), in Prism and Kanagawa.
    ("scheme-kanagawa-wave", playing, null, null),
    ("scheme-kanagawa-dragon", playing, null, null),
    ("land-lib-songs-kanagawa-wave", playing, null, new Size(1200, 760)),
    ("land-lib-songs-kanagawa-dragon", playing, null, new Size(1200, 760)),
    ("land-lib-songs-prism", playing, null, new Size(1200, 760)),
    ("tall-dropdown", playing, null, new Size(560, 1240)),
    ("tall-dropdown-kanagawa-wave", playing, null, new Size(560, 1240)),
    // The player's extras: the card's cover, Like (liked) and Not for me; the queue's ✕ (hovered) and Clear; a song's
    // menu with Add to playlist open; the lyrics' tools (romaji, translation, offset, sources open, Sing on).
    // The connection area: over USB (wired ready), over Bluetooth (USB debugging to allow), no phone and no adb
    // (Download), downloading, USB off.
    ("land-conn-usb", playing, null, new Size(1200, 760)),
    ("land-conn-bt-unauthorized", playing, null, new Size(1200, 760)),
    ("land-conn-needs-tools", null, null, new Size(1200, 760)),
    ("land-conn-downloading", null, null, new Size(1200, 760)),
    ("land-conn-bt-off", playing, null, new Size(1200, 760)),
    ("card-cover", playing, null, null),
    ("card-cover-kanagawa-wave", playing, null, null),
    ("land-queue-actions", playing, null, new Size(1200, 700)),
    ("land-lib-songs-songmenu", playing, null, new Size(1200, 760)),
    ("land-lyrics-japanese-under-tools", playing, null, new Size(1200, 760)),
    ("land-lyrics-japanese-under-tools-kanagawa-wave", playing, null, new Size(1200, 760)),
};
string? only = Environment.GetEnvironmentVariable("SCREENSHOT_ONLY"); // e.g. "wide" to render matching scenes only
if (only is not null) scenes = scenes.Where(s => s.Name.Contains(only)).ToArray();

int failures = 0;
foreach (bool dark in new[] { false, true })
{
    Theme.ForcedDark = dark;
    foreach (var (name, song, drag, size) in scenes)
    {
        try
        {
            string file = Capture(name, song, drag, size, dark);
            Console.WriteLine(file);
        }
        catch (Exception e)
        {
            Console.Error.WriteLine($"{name} ({(dark ? "dark" : "light")}): {e}");
            failures++;
        }
    }
}
return failures == 0 ? 0 : 1;

// The phone's lists for the library scenes: a few loaded rows each (nothing answers requests here).
static ListItem Row(string list, int pos)
{
    string[] titles = { "Electric Rivers", "Quiet Skyline", "Golden Echoes", "Broken Midnight", "Endless Gardens", "Neon Signals",
        "Paper Harbor", "Velvet Motion", "Hollow Static", "Bright Summer", "Around the World (Radio Edit)", "One More Time" };
    string[] artists = { "The Lanterns", "Mira Vale", "Northbound", "Kito & The Tides", "Seven Owls", "Lumen", "Daft Punk" };
    int seed = list.Length * 13 + pos;
    // Lists of pages: Library's albums, artists and playlists, Home's mixes.
    string[] albums = { "Discovery", "Random Access Memories", "Northern Lights", "Glass Harbor", "Paper Moons", "Low Tide", "Night Drive",
        "Blue Hour", "Static Hearts", "Golden Hour", "Silver Lining", "Wild Rivers" };
    string[] mixes = { "My Supermix", "Discover Mix", "New Release Mix", "My Mix 1", "My Mix 2", "My Mix 3" };
    switch (list)
    {
        case "lib:albums":
            return new ListItem($"album:{pos}", albums[pos % albums.Length], $"Album · {artists[seed % artists.Length]} · {2001 + seed % 23}", 0,
                ListItem.PageFlags(PageKind.Album));
        case "lib:artists":
            return new ListItem($"artist:{pos}", artists[pos % artists.Length], "Artist", 0, ListItem.PageFlags(PageKind.Artist));
        case "lib:playlists":
            return new ListItem($"playlist:{pos}", new[] { "Road trip", "Focus", "Sunday morning coffee & rain" }[pos % 3], $"Playlist · {12 + seed % 90} songs", 0,
                ListItem.PageFlags(PageKind.Playlist));
        case "add:targets":
            return new ListItem($"pl:{pos + 1}", new[] { "Road trip", "Focus", "Late night", "Workout", "Liked music", "Chill mix" }[pos % 6],
                pos < 4 ? "Prism playlist" : "YouTube Music", 0, 0);
        case "home:made_for_you":
            return new ListItem($"mix:{pos}", mixes[pos % mixes.Length],
                $"Mix · {artists[seed % artists.Length]}, {artists[(seed + 3) % artists.Length]} and more", 0, ListItem.PageFlags(PageKind.Playlist));
    }
    return new ListItem($"{list}:{pos}", titles[seed % titles.Length], artists[seed % artists.Length], (uint)(150_000 + seed * 7919 % 180_000),
        pos % 5 == 2 ? ListItemFlags.Explicit : 0);
}

static ListsMessage Catalog(string? search = null)
{
    var lists = new List<ListEntry>
    {
        new("songs", ListKind.LibrarySongs, "Songs", 1200), new("downloads", ListKind.Downloads, "Downloads", 80),
        new("local", ListKind.LocalFiles, "Local files", 15), new("pl:1", ListKind.Playlist, "Road trip", 48),
        new("pl:2", ListKind.Playlist, "Focus", 230), new("pl:6", ListKind.Playlist, "Sunday morning coffee & rain", 33),
        // Home's sections and Library's pills (titled by the phone), each kind one tab with these as its pills.
        new("home:made_for_you", ListKind.HomeSection, "Made for you", 6), new("home:quick_picks", ListKind.HomeSection, "Quick picks", 20),
        new("lib:playlists", ListKind.LibraryPill, "Playlists", 3), new("lib:songs", ListKind.LibraryPill, "Songs", 1200),
        new("lib:albums", ListKind.LibraryPill, "Albums", 42), new("lib:artists", ListKind.LibraryPill, "Artists", 30),
        new("lib:history", ListKind.LibraryPill, "History", 100),
        new("add:targets", ListKind.AddTargets, "Add to playlist", 6),
    };
    if (search is not null) lists.Add(new ListEntry("search", ListKind.SearchResults, search, 17));
    return new ListsMessage(search is null ? 1u : 2u, lists, ScenePills(), LibraryStart: "lib:songs");
}

// The phone's pills, in its order (the first is the one search starts on).
static SearchPill[] ScenePills() => new SearchPill[]
{
    new("TOP", "Top results"), new("SONGS", "Songs"), new("VIDEOS", "Videos"), new("ALBUMS", "Albums"),
    new("ARTISTS", "Artists"), new("FEATURED_PLAYLISTS", "Featured playlists"), new("PLAYLISTS", "Community playlists"),
    new("PODCASTS", "Podcasts"), new("EPISODES", "Episodes"), new("LIVE", "Live"), new("PHONE", "On this phone"),
};

// Top results for "daft punk": an artist, an album, a playlist and a podcast, then songs.
static BridgeMessage[] MixedResults()
{
    var rows = new List<ListItem>
    {
        new("artist:1", "Daft Punk", "Artist", 0, ListItem.PageFlags(PageKind.Artist)),
        new("album:2", "Discovery", "Album · Daft Punk · 2001", 0, ListItem.PageFlags(PageKind.Album)),
        new("playlist:3", "Daft Punk essentials", "Playlist · 48 songs", 0, ListItem.PageFlags(PageKind.Playlist)),
        new("podcast:4", "The French Touch hour", "Podcast · Radio Nova", 0, ListItem.PageFlags(PageKind.Podcast)),
    };
    string[] songs = { "One More Time", "Around the World", "Harder, Better, Faster, Stronger", "Digital Love", "Get Lucky", "Instant Crush",
        "Something About Us", "Veridis Quo", "Aerodynamic", "Robot Rock", "Technologic", "Da Funk", "Lose Yourself to Dance" };
    for (int i = 0; i < songs.Length; i++)
        rows.Add(new ListItem($"search:{i + 4}", songs[i], i % 4 == 3 ? "Daft Punk, Pharrell Williams" : "Daft Punk",
            (uint)(200_000 + i * 17_000), i == 4 ? ListItemFlags.Explicit : 0));
    return new BridgeMessage[]
    {
        new ListInfoMessage("search", 2, (uint)rows.Count),
        new ListItemsMessage("search", 2, 0, rows.Take(ListItemsMessage.MaxItems).ToArray()),
    };
}

static BridgeMessage[] ListData(string list, int count, int loaded, uint version = 1)
{
    var messages = new List<BridgeMessage> { new ListInfoMessage(list, version, (uint)count) };
    for (int first = 0; first < loaded; first += ListItemsMessage.MaxItems)
        messages.Add(new ListItemsMessage(list, version, (uint)first,
            Enumerable.Range(first, Math.Min(ListItemsMessage.MaxItems, loaded - first)).Select(p => Row(list, p)).ToArray()));
    return messages.ToArray();
}

// Lyrics around the playing position (83 s): the 4th line being sung at 83.0 s, word by word.
static LyricsMessage SceneLyrics(LyricsKind kind)
{
    string[] text =
    {
        "City lights are calling out my name", "Running through the static of the night", "Every echo sounds a little the same",
        "Hold on, hold on to the light we found", "Paper hearts and velvet skies", "Golden rivers in your eyes",
        "We were never meant to stay", "Endless gardens far away", "Hold on, hold on", "Until the morning comes",
    };
    var lines = new List<LyricLine>();
    for (int i = 0; i < text.Length; i++)
    {
        uint start = (uint)(72_600 + i * 3_000), end = start + 2_800; // the 4th line: 81.6–84.4 s, half sung at 83 s
        var words = text[i].Split(' ');
        uint per = (end - start) / (uint)words.Length;
        var timed = kind == LyricsKind.SyncedByWord
            ? words.Select((w, k) => new LyricWord(start + (uint)k * per, start + (uint)(k + 1) * per, w)).ToArray()
            : Array.Empty<LyricWord>();
        var background = kind == LyricsKind.SyncedByWord && i == 3
            ? new[] { new LyricWord(start + 200, start + 1400, "(hold"), new LyricWord(start + 1400, end, "on)") }
            : Array.Empty<LyricWord>();
        lines.Add(new LyricLine(kind == LyricsKind.Plain ? 0 : start, kind == LyricsKind.Plain ? 0 : end, text[i], LyricLineFlags.None, timed, background));
    }
    return new LyricsMessage("", kind, "Scene", 0, lines);
}

// The 4th line Japanese, timed by character: 君の (81.6–82.4 s), 名前を (82.4–83.6 s), 呼んで (83.6–84.4 s);
// at 83.0 s 名 is sung, 前 half, を not yet: the fill stops in the middle of a word.
static LyricsMessage JapaneseLyrics()
{
    var baseLyrics = SceneLyrics(LyricsKind.SyncedByWord);
    static LyricWord Word(uint start, string text) =>
        new(start, start + (uint)(text.Length * 400), text)
        {
            Parts = Enumerable.Range(0, text.Length).Select(c => new LyricPart(start + (uint)(c * 400), start + (uint)((c + 1) * 400), 1)).ToArray(),
        };
    var words = new[] { Word(81_600, "君の"), Word(82_400, "名前を"), Word(83_600, "呼んで") };
    var lines = baseLyrics.Lines.ToArray();
    lines[3] = new LyricLine(81_600, 84_400, "君の名前を呼んで", LyricLineFlags.None, words, Array.Empty<LyricWord>());
    lines[4] = lines[4] with { Text = "夜空に光る星のように", Words = new[] { new LyricWord(84_600, 87_400, "夜空に光る星のように") } };
    return baseLyrics with { Lines = lines };
}

// JapaneseLyrics' extras: romaji timed by the original's words (at 83.0 s "namae wo" is half sung), furigana over
// 君, 名前, 呼 (line 4) and 夜空, 光, 星 (line 5).
static LyricsExtraMessage JapaneseExtra(RomanizationMode mode, bool over)
{
    var romanized = new[]
    {
        new RomanizedLine(3, "kimi no namae wo yonde",
            new[] { new LyricWord(81_600, 82_400, "kimi no"), new LyricWord(82_400, 83_600, "namae wo"), new LyricWord(83_600, 84_400, "yonde") },
            Array.Empty<LyricWord>()),
        new RomanizedLine(4, "yozora ni hikaru hoshi no you ni",
            new[] { new LyricWord(84_600, 87_400, "yozora ni hikaru hoshi no you ni") }, Array.Empty<LyricWord>()),
    };
    var furigana = new[]
    {
        new FuriganaLine(3, new[] { new FuriganaSpan(0, 1, "きみ"), new FuriganaSpan(2, 4, "なまえ"), new FuriganaSpan(5, 6, "よ") }),
        new FuriganaLine(4, new[] { new FuriganaSpan(0, 2, "よぞら"), new FuriganaSpan(3, 4, "ひか"), new FuriganaSpan(5, 6, "ほし") }),
    };
    var translations = new[]
    {
        new TranslatedLine(2, "Chaque écho sonne un peu pareil"),
        new TranslatedLine(3, "I call your name"),
        new TranslatedLine(4, "Like the stars shining in the night sky"),
        new TranslatedLine(5, "Des rivières dorées dans tes yeux"),
    };
    return new LyricsExtraMessage("", mode, over, romanized, furigana, translations);
}

void SetUpLibrary(string scene, MainForm form, FakeHost host, FakePhoneConnection phone)
{
    var library = form.LibraryForTools;
    bool search = scene.Contains("search");
    phone.SendAndWait(s => s.Lists?.Lists.Count > 0, Catalog());
    if (scene.Contains("libtab") || scene.Contains("hometab"))
    {
        // Library on its start pill (Songs) or on Albums (pages); Home on its first section (Made for you: mixes).
        string list = scene.Contains("hometab") ? "home:made_for_you" : scene.Contains("albums") ? "lib:albums" : "lib:songs";
        int count = list switch { "home:made_for_you" => 6, "lib:albums" => 42, _ => 1200 };
        phone.SendAndWait(s => s.Lists?.DataOf(list)?.Items.Count == Math.Min(count, 40), ListData(list, count, Math.Min(count, 40)));
        library.SelectPill(scene.Contains("hometab") ? "home" : "library", scene.Contains("albums") ? "lib:albums" : null);
    }
    else if (scene.Contains("pills"))
    {
        library.Select("search");
        library.Search.Box.Text = "daft punk";
        host.Search("daft punk", "TOP");
        phone.SendAndWait(s => s.Lists?.Search.Status == SearchStatus.Answered && s.Lists.DataOf("search")?.Items.Count == 17,
            new BridgeMessage[] { Catalog("daft punk") }.Concat(MixedResults()).ToArray());
    }
    else if (scene.Contains("filter"))
    {
        // The songs searched inside for "night": what the phone answers for that filter, the box focused.
        library.Select("list:songs");
        host.SetListFilter("songs", "night");
        var matches = new[] { "Broken Midnight", "Late Night Drive", "Midnight City", "Night Owl", "Static of the Night", "Neon Nights" };
        phone.SendAndWait(s => s.Lists?.DataOf("songs") is { Filter: "night", Known: true, Items.Count: 6 },
            new ListInfoMessage("songs", 1, 6, "night"),
            new ListItemsMessage("songs", 1, 0, matches.Select((t, i) => new ListItem($"songs:{i * 97}", t, Row("songs", i).Artist, (uint)(180_000 + i * 21_000), 0)).ToArray(), "night"));
        library.Lists.FilterBox.Text = "night";
        library.Lists.FilterBox.Focus();
        library.Lists.FilterBox.SelectionStart = library.Lists.FilterBox.Text.Length;
    }
    else if (scene.Contains("shuffle"))
    {
        phone.SendAndWait(s => s.Lists?.DataOf("pl:2")?.Items.Count == 40, ListData("pl:2", 230, 40));
        library.SelectPlaylist("pl:2");
    }
    else if (scene.Contains("tray"))
    {
        // Click: shuffle a playlist (picked: Focus); double-click: show/hide.
        host.Settings.Tray.PlaylistId = "pl:2";
        host.Settings.Tray.PlaylistTitle = "Focus";
        form.RefreshStatus();
        form.PreviewTraySettings(TrayAction.ShufflePlaylist, TrayAction.ShowHideWindow);
    }
    else if (scene.Contains("songs") || scene.Contains("tabs"))
    {
        phone.SendAndWait(s => s.Lists?.DataOf("songs")?.Items.Count == 40, ListData("songs", 1200, 40));
        library.Select("list:songs");
    }
    else if (scene.Contains("playlist"))
    {
        phone.SendAndWait(s => s.Lists?.DataOf("pl:6")?.Items.Count == 30, ListData("pl:6", 33, 30));
        library.SelectPlaylist("pl:6");
    }
    else if (search)
    {
        library.Select("search");
        library.Search.Box.Text = "daft punk";
        host.Search("daft punk");
        if (!scene.Contains("wait"))
        {
            phone.SendAndWait(s => s.Lists?.Search.Status == SearchStatus.Answered && s.Lists.DataOf("search")?.Items.Count == 17,
                new BridgeMessage[] { Catalog("daft punk") }.Concat(ListData("search", 17, 17, 2)).ToArray());
        }
    }
    else if (scene.Contains("lyrics"))
    {
        var kind = scene.Contains("plain") ? LyricsKind.Plain : scene.Contains("line") ? LyricsKind.SyncedByLine : LyricsKind.SyncedByWord;
        var lyrics = scene.Contains("japanese") ? JapaneseLyrics() : SceneLyrics(kind);
        phone.SendAndWait(s => s.Lyrics is not null, lyrics);
        if (scene.Contains("japanese-"))
        {
            // Romanization and furigana as the phone shows them: under / over / instead of the line.
            var mode = scene.Contains("instead") ? RomanizationMode.Instead : RomanizationMode.Beside;
            phone.SendAndWait(s => s.LyricsExtra is not null, JapaneseExtra(mode, scene.Contains("over")));
        }
        if (scene.Contains("tools"))
        {
            var extra = new NowPlayingExtra(SongFlags.SingAvailable | SongFlags.SingOn | SongFlags.Liked, 60, -2, 400);
            phone.SendAndWait(s => s.NowPlaying?.Message.SingOn == true && s.LyricsSources is not null,
                playing with { Extra = extra },
                new LyricsSourcesMessage("", "lrclib", new[]
                {
                    new LyricsSourceEntry("ytm", "YouTube Music", LyricsSourceState.Plain, false),
                    new LyricsSourceEntry("lrclib", "LRCLIB", LyricsSourceState.SyncedByWord, false),
                    new LyricsSourceEntry("musixmatch", "Musixmatch", LyricsSourceState.SyncedByLine, true),
                    new LyricsSourceEntry("netease", "NetEase", LyricsSourceState.Looking, false),
                }));
        }
        library.Select("lyrics");
    }
    for (int i = 0; i < 3; i++) { Application.DoEvents(); Thread.Sleep(20); }
    form.RefreshStatus();
    for (int i = 0; i < 12; i++) { Application.DoEvents(); Thread.Sleep(40); } // the lyrics glide into place
}

string Capture(string scene, NowPlayingMessage? song, double? drag, Size? size, bool dark)
{
    using var server = new BridgeServer(new BridgeServerOptions { PcName = "TESTPC", TickIntervalMs = 0 }, new FakeAudio());
    using var host = new FakeHost(server);
    // Over USB (loopback, the wired link) unless the scene says Bluetooth.
    string remote = scene.Contains("-bt") ? "Bluetooth A4:C3:F0:12:34:56" : "TCP 127.0.0.1:51234";
    using var phone = song is null ? null : FakePhoneConnection.Connect(server, song, withQueue: !scene.Contains("noqueue"), remote: remote);
    // The wired line's states (nothing runs adb here).
    if (scene.Contains("conn-"))
    {
        host.WiredStatus = scene switch
        {
            _ when scene.Contains("unauthorized") => new WiredStatus(WiredState.Unauthorized, "Pixel 9 Pro"),
            _ when scene.Contains("needs-tools") => new WiredStatus(WiredState.NeedsTools),
            _ when scene.Contains("downloading") => new WiredStatus(WiredState.Downloading, Progress: 0.42),
            _ when scene.Contains("nophone") => new WiredStatus(WiredState.NoPhone),
            _ => new WiredStatus(WiredState.Ready, "Pixel 9 Pro"),
        };
        if (scene.Contains("off")) host.Settings.UseUsbWhenPluggedIn = false;
    }

    // Colour schemes: Kanagawa (Lotus in the light pass; Wave or Dragon in the dark one).
    if (scene.Contains("kanagawa"))
        host.Settings.Colors = new ColorSchemeChoice { Scheme = ColorSchemes.KanagawaId, DarkVariant = scene.Contains("dragon") ? "dragon" : "wave" }.Sanitized();
    using var form = new MainForm(host, trayIcon: false)
    {
        StartPosition = FormStartPosition.Manual,
        Location = new Point(-32000, -32000),
        ShowInTaskbar = false,
    };
    if (scene.Contains("reconnect"))
    {
        host.Settings.LastPhoneAddress = "A4:C3:F0:12:34:56";
        host.Settings.LastPhoneName = "Pixel 9 Pro";
        if (scene.Contains("failed")) host.Reconnector.RingAsync(host.Settings.LastPhoneAddress).GetAwaiter().GetResult();
    }
    form.Show();
    for (int i = 0; i < 5; i++) { Application.DoEvents(); Thread.Sleep(20); }
    if (size is { } z) form.Size = new Size(z.Width * form.DeviceDpi / 96, z.Height * form.DeviceDpi / 96);
    for (int i = 0; i < 3; i++) { Application.DoEvents(); Thread.Sleep(20); }
    form.RefreshStatus();
    if (scene.Contains("qdrag")) form.PreviewQueueDrag(152, 154);
    if (scene.Contains("qpick"))
    {
        host.PlayQueued(153, "song-153", 153); // the row lights up at once; nothing answers here
        form.RefreshStatus();
    }
    if (scene.Contains("card") || scene.Contains("queue-actions") || scene.Contains("songmenu"))
    {
        var withId = song! with { SongId = "song-150", Extra = new NowPlayingExtra(SongFlags.Liked | SongFlags.SingAvailable, 100, 0, 0) };
        phone!.SendAndWait(s => s.Cover is not null && s.NowPlaying?.Message.Liked == true, withId, new CoverMessage("song-150", CoverJpeg()));
        form.RefreshStatus();
    }
    if (scene.Contains("queue-actions"))
    {
        // The mouse over the ✕ of the second song to come.
        form.QueueListForTools.PreviewHover(152, 1);
    }
    if (scene.Contains("lib") || scene.Contains("lyrics")) SetUpLibrary(scene, form, host, phone!);
    if (scene.Contains("songmenu"))
    {
        // Add to playlist's choices loaded, the fourth row's ⋯ under the mouse and its menu open.
        phone!.SendAndWait(s => s.Lists?.DataOf("add:targets")?.Items.Count == 6, ListData("add:targets", 6, 6));
        var rows = form.LibraryForTools.Lists.List;
        rows.SelectedIndex = 3;
        rows.PreviewHover(3, chip: true);
        form.RefreshStatus();
    }
    if (drag is { } fraction)
    {
        form.PreviewTimelineDrag(fraction);
        form.RefreshStatus(); // a refresh while dragging must leave the thumb where the user has it
    }
    for (int i = 0; i < 5; i++) { Application.DoEvents(); Thread.Sleep(20); }

    if (Environment.GetEnvironmentVariable("SCREENSHOT_DEBUG") == "1")
    {
        void Dump(Control c, string indent)
        {
            Console.WriteLine($"{indent}{c.GetType().Name} '{(c.Text.Length > 30 ? c.Text[..30] : c.Text)}' {c.Bounds} pref {c.PreferredSize} dpi {c.DeviceDpi}");
            foreach (Control k in c.Controls) Dump(k, indent + "  ");
        }
        Dump(form, "");
    }
    form.Refresh(); // paint everything that just moved, before the capture
    for (int i = 0; i < 3; i++) { Application.DoEvents(); Thread.Sleep(20); }
    using var bmp = Snapshot(form);
    if (scene.Contains("dropdown")) DrawOpenDropDown(bmp, form, form.TraySingleForTools);
    if (scene.Contains("tools")) DrawOpenDropDown(bmp, form, form.LibraryForTools.LyricsTop.SourceBox);
    if (scene.Contains("songmenu")) DrawSongMenu(bmp, form);
    int percent = (int)Math.Round(form.DeviceDpi * 100 / 96.0);
    string path = Path.Combine(outDir, $"{percent}-{(dark ? "dark" : "light")}-{scene}.png");
    bmp.Save(path, System.Drawing.Imaging.ImageFormat.Png);
    form.Hide();
    return $"{path} ({bmp.Width}x{bmp.Height}, client {form.ClientSize.Width}x{form.ClientSize.Height}, dpi {form.DeviceDpi}; {form.LayoutReport})";
}

// A cover as the phone sends it: a square JPEG (a violet-to-teal gradient with a disc).
static byte[] CoverJpeg()
{
    using var bmp = new Bitmap(256, 256);
    using (var g = Graphics.FromImage(bmp))
    {
        using var brush = new System.Drawing.Drawing2D.LinearGradientBrush(new Rectangle(0, 0, 256, 256),
            Color.FromArgb(124, 92, 255), Color.FromArgb(0, 196, 220), 45f);
        g.FillRectangle(brush, 0, 0, 256, 256);
        g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
        using var ring = new Pen(Color.FromArgb(90, Color.White), 14);
        g.DrawEllipse(ring, 58, 58, 140, 140);
        using var dot = new SolidBrush(Color.FromArgb(150, Color.White));
        g.FillEllipse(dot, 112, 112, 32, 32);
    }
    using var ms = new MemoryStream();
    bmp.Save(ms, System.Drawing.Imaging.ImageFormat.Jpeg);
    return ms.ToArray();
}

// A row's song menu, open from its ⋯, with Add to playlist's submenu: menus are their own windows, so they're laid
// out and drawn here (their Opening handlers run as on a right-click) at the places they'd open.
static void DrawSongMenu(Bitmap bmp, MainForm form)
{
    var page = form.LibraryForTools.Lists;
    var list = page.List;
    var menu = page.Menu;
    typeof(ToolStripDropDown).GetMethod("OnOpening", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Instance)!
        .Invoke(menu, new object[] { new System.ComponentModel.CancelEventArgs() });
    page.SongMenu.FillForTools();
    var addTo = page.SongMenu.AddToItem;
    Bitmap Render(ToolStripDropDown d)
    {
        d.PerformLayout();
        var size = d.GetPreferredSize(Size.Empty);
        d.Size = size;
        d.PerformLayout();
        var b = new Bitmap(size.Width, size.Height);
        d.DrawToBitmap(b, new Rectangle(Point.Empty, size));
        return b;
    }
    addTo.Select();
    using var main = Render(menu);
    using var sub = Render(addTo.DropDown);
    GetWindowRect(form.Handle, out var wr);
    var chip = RowChips.Layout(list.GetItemRectangle(list.SelectedIndex), 1, list.DeviceDpi)[0];
    var at = list.PointToScreen(new Point(chip.Left, chip.Bottom));
    int x = at.X - wr.Left, y = at.Y - wr.Top;
    // Opening to the left when it would leave the window, as Windows places it at a screen's edge.
    if (x + main.Width + sub.Width > bmp.Width) x = Math.Max(0, bmp.Width - main.Width - sub.Width - 8);
    if (y + Math.Max(main.Height, addTo.Bounds.Y + sub.Height) > bmp.Height) y = Math.Max(0, bmp.Height - Math.Max(main.Height, addTo.Bounds.Y + sub.Height) - 8);
    using var g = Graphics.FromImage(bmp);
    void Shadowed(Bitmap b, int bx, int by)
    {
        for (int k = 4; k >= 1; k--)
        {
            using var shadow = new SolidBrush(Color.FromArgb(14, 0, 0, 0));
            g.FillRectangle(shadow, bx - k + 2, by - k + 3, b.Width + 2 * k - 2, b.Height + 2 * k - 2);
        }
        g.DrawImage(b, bx, by);
    }
    Shadowed(main, x, y);
    Shadowed(sub, x + main.Width - 2, y + addTo.Bounds.Y - 3);
}

// A dropdown's popup is its own window (it can't be in the window's snapshot, and off screen it would be moved onto
// it): its list control is drawn here under the dropdown, rounded and with a soft shadow, as DWM shows it.
static void DrawOpenDropDown(Bitmap bmp, Form form, ThemedComboBox box)
{
    using var popup = new ThemedComboBox.DropDownPopup(box);
    var size = popup.View.Measure();
    using var list = new Bitmap(size.Width, size.Height);
    popup.View.DrawToBitmap(list, new Rectangle(Point.Empty, size));
    GetWindowRect(form.Handle, out var wr);
    var at = box.PointToScreen(new Point(0, box.Height + (int)Math.Round(2 * box.DeviceDpi / 96f)));
    float x = at.X - wr.Left, y = at.Y - wr.Top, radius = 8 * box.DeviceDpi / 96f;
    // No room under it (as at the bottom of a screen): over it, as the popup opens then.
    if (y + size.Height > bmp.Height - 8)
        y = box.PointToScreen(Point.Empty).Y - wr.Top - size.Height - (int)Math.Round(2 * box.DeviceDpi / 96f);
    using var g = Graphics.FromImage(bmp);
    g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
    for (int k = 6; k >= 1; k--)
    {
        using var shadow = new SolidBrush(Color.FromArgb(10, 0, 0, 0));
        using var sp = RoundedPath(new RectangleF(x - k + 1, y - k + 3, size.Width + 2 * k - 2, size.Height + 2 * k - 2), radius + k);
        g.FillPath(shadow, sp);
    }
    using var texture = new TextureBrush(list);
    texture.TranslateTransform(x, y);
    using var path = RoundedPath(new RectangleF(x, y, size.Width, size.Height), radius);
    g.FillPath(texture, path);
    using var edge = new Pen(Color.FromArgb(box.Palette.Dark ? 60 : 30, box.Palette.Dark ? Color.White : Color.Black));
    g.DrawPath(edge, path);
}

static System.Drawing.Drawing2D.GraphicsPath RoundedPath(RectangleF r, float radius)
{
    var p = new System.Drawing.Drawing2D.GraphicsPath();
    float d = radius * 2;
    p.AddArc(r.X, r.Y, d, d, 180, 90);
    p.AddArc(r.Right - d, r.Y, d, d, 270, 90);
    p.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
    p.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
    p.CloseFigure();
    return p;
}

static Bitmap Snapshot(Form form)
{
    // The whole window as DWM draws it (title bar included); DrawToBitmap if that isn't available.
    GetWindowRect(form.Handle, out var r);
    var bmp = new Bitmap(r.Right - r.Left, r.Bottom - r.Top);
    using (var g = Graphics.FromImage(bmp))
    {
        IntPtr hdc = g.GetHdc();
        bool ok;
        try { ok = PrintWindow(form.Handle, hdc, 2 /* PW_RENDERFULLCONTENT */); }
        finally { g.ReleaseHdc(hdc); }
        if (ok) return bmp;
    }
    bmp.Dispose();
    var fallback = new Bitmap(form.Width, form.Height);
    form.DrawToBitmap(fallback, new Rectangle(Point.Empty, form.Size));
    return fallback;
}

[DllImport("user32.dll")]
static extern bool PrintWindow(IntPtr hwnd, IntPtr hdc, uint flags);

[DllImport("user32.dll")]
static extern bool GetWindowRect(IntPtr hwnd, out Rect rect);

[StructLayout(LayoutKind.Sequential)]
struct Rect { public int Left, Top, Right, Bottom; }

sealed class FakeAudio : IAudioOutputFactory
{
    public OutputDeviceInfo CurrentOutput => new("Speakers (Realtek(R) Audio)", 48000, 2, 32);
    public IStreamOutput CreateOutput(StreamBuffer buffer, uint channelMask) => new Nothing();
    private sealed class Nothing : IStreamOutput { public void Dispose() { } }
}

/// <summary>The app's side for the window: a real <see cref="BridgeServer"/>, everything else inert.</summary>
sealed class FakeHost : IBridgeHost, IDisposable
{
    private readonly BridgeServer _server;

    public FakeHost(BridgeServer server)
    {
        _server = server;
        Settings.SetPercent(37);
        BluetoothHost = new ListenerHost("Bluetooth", () => throw new InvalidOperationException("not in screenshots"), server, NullBridgeLog.Instance);
    }

    public IBridgeLog Log => NullBridgeLog.Instance;
    public AppSettings Settings { get; } = new();
    public ListenerHost BluetoothHost { get; }
    public ListenerHost? TcpHost => null;
    public ListenerHost? WiredHost => null;
    // The wired line as a scene sets it (nothing runs adb here).
    public WiredStatus WiredStatus { get; set; } = new(WiredState.NoPhone);
    public event Action? WiredChanged;
    public void SetUseUsb(bool use)
    {
        Settings.UseUsbWhenPluggedIn = use;
        WiredChanged?.Invoke();
    }
    public void DownloadPlatformTools() => WiredStatus = new WiredStatus(WiredState.Downloading, Progress: 0.42);
    // The lyrics engine's line as a scene sets it (nothing is set up here).
    public PrismaticaBridge.Core.Enhance.EngineStatus EnhanceStatus { get; set; } = PrismaticaBridge.Core.Enhance.EngineStatus.NotSetUp;
    public PrismaticaBridge.Core.Enhance.JobSnapshot? EnhanceJob { get; set; }
    public PrismaticaBridge.Core.Protocol.EnhanceStatusMessage? PhoneEnhance { get; set; }
    public void ControlEnhance(PrismaticaBridge.Core.Protocol.EnhanceControl control) => _server.ControlEnhance(control);
#pragma warning disable CS0067 // never raised: nothing sets up here
    public event Action? EnhanceChanged;
#pragma warning restore CS0067
    public void SetUpEnhance() => EnhanceStatus = new(PrismaticaBridge.Core.Protocol.EngineState.SettingUp, Detail: "downloading PyTorch for ROCm (about 3 GB)");
    public OutputDeviceInfo CurrentOutput => new("Speakers (Realtek(R) Audio)", 48000, 2, 32);
#pragma warning disable CS0067 // never raised: there is no Volume Mixer here
    public event Action<int>? VolumeObserved;
#pragma warning restore CS0067
    public BridgeSnapshot GetSnapshot() => _server.GetSnapshot();
    public void SetVolume(int percent) { }
    public void SaveSettings() { }
    public void Disconnect() { }
    public void SetAcceptConnections(bool accept) { }
    public void SendCommand(BridgeCommand command, long argument = 0) => Console.WriteLine($"COMMAND {command} {argument}");
    // The real server: asking marks positions pending (the fake phone here doesn't answer, so they stay placeholders).
    public void RequestQueueRange(int first, int last) => _server.RequestQueueRange(first, last);
    public void PlayQueued(uint queueIndex, string uid, int position) => _server.PlayQueued(queueIndex, uid, position);
    public void SongAction(string listId, int position, string key, SongAction action, string argument = "") => _server.SongAction(listId, position, key, action, argument);
    public void RemoveQueued(uint queueIndex, string uid) => _server.RemoveQueued(queueIndex, uid);
    public void SongActions(string listId, SongAction action, string argument, IReadOnlyList<SongRef> songs) => _server.SongActions(listId, action, argument, songs);
    public void RequestLyricsSources(string songId) => _server.RequestLyricsSources(songId);
    public void SetLyricsSource(string songId, string sourceId) => _server.SetLyricsSource(songId, sourceId);
    public bool MoveQueued(int from, int to) => _server.MoveQueued(from, to);
    public void RequestListRange(string listId, int first, int last) => _server.RequestListRange(listId, first, last);
    public void PlayFromList(string listId, int position, string key, PlayHow how) => _server.PlayFromList(listId, position, key, how);
    public void Search(string query, string? pill = null) => _server.Search(query, pill);
    public void SetListFilter(string listId, string filter) => _server.SetListFilter(listId, filter);
    public void OpenPage(string listId, int position, string key) => _server.OpenPage(listId, position, key);
    public bool ShuffleList(string listId) => _server.PlayFromList(listId, 0, "", PlayHow.ShuffleList);
    public void Reconnect() => Settings.AcceptConnections = true;
    // The doorbell never answers here (no Bluetooth in a screenshot): the "failed" scene shows that status.
    public PhoneReconnector Reconnector { get; } =
        new((_, _) => Task.FromException(new IOException("no Bluetooth here")), NullBridgeLog.Instance, timeoutMs: 2000);
    public bool CanReconnect => PhoneReconnector.CanReconnect(_server.IsConnected, Settings.LastPhoneAddress, Reconnector.Status);
    public void SetLyricsWanted(bool wanted, string songId) => _server.SetLyricsWanted(wanted, songId);
    public void Dispose() => BluetoothHost.Dispose();
}

/// <summary>A phone on loopback TCP that says HELLO, sends what's playing and opens one (empty) stream.</summary>
sealed class FakePhoneConnection : IDisposable
{
    private readonly Socket _client;
    private NetworkStream? _net;
    private BridgeServer? _server;

    private FakePhoneConnection(Socket client) => _client = client;

    /// <summary>Sends a message as the phone.</summary>
    public void Send(BridgeMessage m) => _net!.Write(MessageCodec.Encode(m));

    /// <summary>Sends, then waits until the server shows it (<paramref name="taken"/>).</summary>
    public void SendAndWait(Func<BridgeSnapshot, bool> taken, params BridgeMessage[] messages)
    {
        foreach (var m in messages) Send(m);
        var deadline = Environment.TickCount64 + 3000;
        while (!taken(_server!.GetSnapshot()))
        {
            if (Environment.TickCount64 > deadline) throw new TimeoutException("the server didn't take the phone's messages");
            Thread.Sleep(10);
        }
    }

    /// <summary>
    /// With <paramref name="withQueue"/>: a queue of 300 songs, the current one at 150, loaded 120..200 except
    /// 156..161 (rows not loaded yet show their placeholder). Nothing answers QUEUE_REQUEST here.
    /// </summary>
    public static FakePhoneConnection Connect(BridgeServer server, NowPlayingMessage song, bool withQueue = true, string remote = "TCP 127.0.0.1")
    {
        using var listener = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
        listener.Bind(new IPEndPoint(IPAddress.Loopback, 0));
        listener.Listen(1);
        var client = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
        client.Connect(listener.LocalEndPoint!);
        var accepted = listener.Accept();
        server.Accept(new SocketTransport(accepted, remote));

        var phone = new FakePhoneConnection(client);
        var net = new NetworkStream(client, ownsSocket: false);
        phone._net = net;
        phone._server = server;
        void Send(BridgeMessage m) => net.Write(MessageCodec.Encode(m));
        Send(new HelloMessage(ProtocolConstants.Version, 0, "Pixel 9 Pro", "4.2.0"));
        var reader = new MessageReader(net);
        if (reader.Read() is not WelcomeMessage) throw new InvalidOperationException("no WELCOME");
        Send(song);
        Send(new StreamOpenMessage(1, StreamCodec.Flac, 44100, 2, 16, 0, 1000, 1f));
        if (withQueue)
        {
            Send(new QueueMessage(1, 300, 150));
            string[] titles = { "Electric Rivers", "Quiet Skyline", "Golden Echoes (Extended Mix)", "Broken Midnight", "Endless Gardens",
                "Neon Signals", "Paper Harbor", "Velvet Motion", "Hollow Static", "Bright Summer", "A Much Longer Song Title Than Most of the Others Here" };
            string[] artists = { "The Lanterns", "Mira Vale", "Northbound", "Kito & The Tides", "Seven Owls", "Lumen", "Ada Frost" };
            var items = Enumerable.Range(120, 81).Where(p => p is < 156 or > 161)
                .Select(p => (p, new QueueItem($"song-{p}", (uint)p, p == 150 ? song.Title : titles[p % titles.Length],
                    p == 150 ? song.Artist : artists[p % artists.Length], (uint)(150_000 + p * 7919 % 180_000))))
                .ToList();
            // Runs of consecutive positions, in messages of at most 25.
            for (int i = 0; i < items.Count;)
            {
                int start = items[i].p, n = 1;
                while (i + n < items.Count && n < QueueItemsMessage.MaxItems && items[i + n].p == start + n) n++;
                Send(new QueueItemsMessage(1, (uint)start, items.Skip(i).Take(n).Select(x => x.Item2).ToArray()));
                i += n;
            }
        }
        var deadline = Environment.TickCount64 + 3000;
        while (server.GetSnapshot() is not { NowPlaying: not null, Streams.Count: > 0 } s || (withQueue && s.Queue?.Items.Count != 75))
        {
            if (Environment.TickCount64 > deadline) throw new TimeoutException("the server didn't take NOW_PLAYING");
            Thread.Sleep(10);
        }
        return phone;
    }

    public void Dispose() => _client.Dispose();
}
