// FakePhone: plays the phone's side of the Prismatica Bridge protocol over TCP, for testing the PC app without a phone.
//
//   dotnet run --project tools/FakePhone -- [--host 127.0.0.1] [--port 47820] [--seconds 4] [--rate 44100]
//                                           [--bits 16] [--channels 2] [--level -30] [--wav file.wav]
//                                           [--capture DIR] [--opus [kbps]] [--romaji none|under|over|instead]
//                                           [--switch [gap ms]]
//
// --switch: after the session is set up (NOW_PLAYING, queue, lists, cover), it moves to a second connection as the
// phone does between Bluetooth and USB: connects again, BYE 0 on the first, waits the gap (default 500 ms), HELLO on
// the second, sends the session again, then streams there. The PC must show no disconnect and keep the lists.
//
// --romaji: how the Japanese lyric line's romanization is shown (LYRICS_EXTRA, sent after LYRICS with furigana over
// 君, 名前 and 呼): under the line (the default), over it, instead of it (no furigana), or none (furigana only).
// It makes a quiet test tone (default -30 dBFS, 4 s) or reads a 16/24-bit PCM WAV, encodes it with ffmpeg (fixed block
// size), rewrites every frame to blocking strategy 1 with the sample number in the header (as the phone sends), then:
// HELLO, STREAM_OPEN, ~1.5 s of audio, PLAY, the rest paced against the PC's STATUS, DRAIN, waits for ENDED,
// STREAM_CLOSE, BYE. With --capture it also writes session.bin and expected-1.pcm for CaptureReplayTest.
// With --opus it sends an Opus stream instead (default 256 kbit/s; 48 kHz 16-bit source only, 20 ms packets, five per
// message, frame counts as docs/pc-bridge.md "Opus streams" says); no ffmpeg needed.

using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net.Sockets;
using Concentus;
using Concentus.Enums;
using PrismaticaBridge.Core.Flac;
using PrismaticaBridge.Core.Protocol;

string host = "127.0.0.1";
int port = ProtocolConstants.TcpPort;
double seconds = 4;
int rate = 44100, bits = 16, channels = 2;
double levelDb = -30;
string? wavPath = null, captureDir = null;
int opusKbps = 0; // 0 = FLAC
string romaji = "under"; // the Japanese line's romanization (LYRICS_EXTRA): none, under, over or instead
int switchGapMs = -1; // --switch: move the session to a second connection (as the phone does between USB and Bluetooth)
for (int i = 0; i < args.Length; i++)
{
    string Next() => i + 1 < args.Length ? args[++i] : throw new ArgumentException($"{args[i]} needs a value");
    switch (args[i])
    {
        case "--opus":
            opusKbps = 256;
            if (i + 1 < args.Length && int.TryParse(args[i + 1], out int kbps)) { opusKbps = kbps; i++; }
            if (opusKbps is < 6 or > 510) { Console.Error.WriteLine("--opus: 6 to 510 kbit/s"); return 2; }
            rate = 48000;
            break;
        case "--host": host = Next(); break;
        case "--port": port = int.Parse(Next()); break;
        case "--seconds": seconds = Math.Min(30, double.Parse(Next(), System.Globalization.CultureInfo.InvariantCulture)); break;
        case "--rate": rate = int.Parse(Next()); break;
        case "--bits": bits = int.Parse(Next()); break;
        case "--channels": channels = int.Parse(Next()); break;
        case "--level": levelDb = double.Parse(Next(), System.Globalization.CultureInfo.InvariantCulture); break;
        case "--wav": wavPath = Next(); break;
        case "--capture": captureDir = Next(); break;
        case "--switch":
            // Optional: the gap between BYE 0 on the first connection and HELLO on the second (default 500 ms).
            switchGapMs = 500;
            if (i + 1 < args.Length && int.TryParse(args[i + 1], out int gap)) { switchGapMs = gap; i++; }
            break;
        case "--romaji":
            romaji = Next();
            if (romaji is not ("none" or "under" or "over" or "instead")) { Console.Error.WriteLine("--romaji: none, under, over or instead"); return 2; }
            break;
        default: Console.Error.WriteLine($"unknown option {args[i]}"); return 2;
    }
}

var sw = Stopwatch.StartNew();
void Log(string s) => Console.WriteLine($"[{sw.Elapsed.TotalSeconds,7:0.000}] {s}");

string work = Path.Combine(Path.GetTempPath(), "prism-fakephone-" + Environment.ProcessId);
Directory.CreateDirectory(work);
try
{
    // ---- Source PCM ----
    int[] source;
    if (wavPath is not null)
    {
        (source, rate, channels, bits) = ReadWav(wavPath);
        Log($"read {wavPath}: {bits}-bit {rate} Hz {channels} ch, {source.Length / channels} frames");
    }
    else
    {
        int toneFrames = (int)(seconds * rate);
        double amp = Math.Pow(10, levelDb / 20);
        long max = (1L << (bits - 1)) - 1;
        source = new int[toneFrames * channels];
        for (int n = 0; n < toneFrames; n++)
        {
            double fade = Math.Min(1, Math.Min(n, toneFrames - n) / (0.02 * rate)); // 20 ms fades, no clicks
            for (int c = 0; c < channels; c++)
                source[n * channels + c] = (int)Math.Round(amp * fade * Math.Sin(2 * Math.PI * (440.0 * (c + 1)) * n / rate) * max);
        }
        Log($"test tone: {bits}-bit {rate} Hz {channels} ch, {seconds:0.##} s at {levelDb:0.#} dBFS");
    }

    // The STREAM_AUDIO messages: first frame, frame count, codec payload.
    var frames = new List<(ulong first, int count, byte[] frame)>();
    uint preSkip = 0;
    if (opusKbps > 0)
    {
        if (rate != 48000 || bits != 16 || channels is < 1 or > 2)
        {
            Console.Error.WriteLine($"--opus needs 48 kHz 16-bit mono or stereo, not {bits}-bit {rate} Hz {channels} ch");
            return 2;
        }
        const int packetFrames = 960, packetsPerMessage = 5;
        OpusCodecFactory.AttemptToUseNativeLibrary = false;
        using var enc = OpusCodecFactory.CreateEncoder(rate, channels, OpusApplication.OPUS_APPLICATION_AUDIO);
        enc.Bitrate = opusKbps * 1000;
        enc.UseVBR = false;
        preSkip = (uint)enc.Lookahead;
        int sourceFrames = source.Length / channels;
        int packets = (int)((sourceFrames + preSkip + packetFrames - 1) / packetFrames); // the last one padded with silence
        var pcm = new float[packets * packetFrames * channels];
        for (int k = 0; k < source.Length; k++) pcm[k] = source[k] / 32768f;
        // The stream's frames after n packets: what they decode to past the pre-skip, never the last packet's padding.
        long FramesAfter(int n) => Math.Clamp((long)n * packetFrames - preSkip, 0, sourceFrames);
        var buf = new byte[OpusPayload.MaxPacketBytes];
        long bytes = 0;
        for (int p0 = 0; p0 < packets; p0 += packetsPerMessage)
        {
            int n = Math.Min(packetsPerMessage, packets - p0);
            var list = new List<ReadOnlyMemory<byte>>();
            for (int p = p0; p < p0 + n; p++)
            {
                int len = enc.Encode(pcm.AsSpan(p * packetFrames * channels, packetFrames * channels), packetFrames, buf, buf.Length);
                if (len <= 0) { Console.Error.WriteLine($"Opus encoder failed: {len}"); return 1; }
                list.Add(buf[..len]);
                bytes += len;
            }
            long first = FramesAfter(p0), after = FramesAfter(p0 + n);
            frames.Add(((ulong)first, (int)(after - first), OpusPayload.Encode(list)));
        }
        Log($"encoded {packets} Opus packets ({frames.Count} messages), {bytes} bytes ({bytes * 8.0 / (sourceFrames / (double)rate) / 1000:0} kbit/s), pre-skip {preSkip}");
    }
    else
    {
        string wav = Path.Combine(work, "in.wav"), flac = Path.Combine(work, "out.flac");
        WriteWav(wav, rate, channels, bits, source);
        var ff = Process.Start(new ProcessStartInfo("ffmpeg", $"-hide_banner -loglevel error -y -i \"{wav}\" -c:a flac -compression_level 5 -frame_size 4096 \"{flac}\"")
        { UseShellExecute = false, RedirectStandardError = true })!;
        string ffErr = ff.StandardError.ReadToEnd();
        ff.WaitForExit();
        if (ff.ExitCode != 0) { Console.Error.WriteLine("ffmpeg failed: " + ffErr); return 1; }

        byte[] file = File.ReadAllBytes(flac);
        var slices = FlacFile.SplitFrames(file, out var info);
        foreach (var s in slices)
        {
            var v = FlacFile.ToVariableBlockSize(file.AsSpan(s.Offset, s.Length), s.FirstSample, info.SampleRate, info.BitsPerSample);
            frames.Add((s.FirstSample, s.Header.BlockSize, v));
        }
        Log($"encoded {frames.Count} FLAC frames, {file.Length} bytes ({file.Length * 8.0 / (frames.Sum(f => (long)f.count) / (double)rate) / 1000:0} kbit/s)");
    }
    long totalFrames = frames.Sum(f => (long)f.count);

    // ---- Connect ----
    TcpClient Open()
    {
        var c = new TcpClient { NoDelay = true };
        c.Connect(host, port);
        Log($"connected to {host}:{port} (local port {((System.Net.IPEndPoint)c.Client.LocalEndPoint!).Port})");
        return c;
    }
    var client = Open();
    var net = client.GetStream();
    int generation = 0;

    var capture = captureDir is null ? null : new MemoryStream();
    object sendLock = new();
    void Send(BridgeMessage m)
    {
        var b = MessageCodec.Encode(m);
        lock (sendLock)
        {
            net.Write(b);
            capture?.Write(b);
        }
    }

    var inbox = new BlockingCollection<BridgeMessage>();
    Thread StartReader(NetworkStream stream, int gen)
    {
        var t = new Thread(() =>
        {
            try
            {
                var r = new MessageReader(stream);
                while (r.Read() is { } m)
                {
                    if (gen != Volatile.Read(ref generation)) continue; // the old link, draining
                    inbox.Add(m);
                }
            }
            catch (Exception e) { if (gen == Volatile.Read(ref generation)) Log($"read ended: {e.Message}"); }
            if (gen == Volatile.Read(ref generation)) inbox.CompleteAdding();
        }) { IsBackground = true };
        t.Start();
        return t;
    }
    var reader = StartReader(net, 0);

    // What the PC shows as playing (sent after WELCOME); a COMMAND from its buttons changes it as the phone would, and
    // is answered with a new NOW_PLAYING (the position isn't tracked: always 0 here).
    var nowPlaying = new NowPlayingMessage("Test Title", "Test Artist", "Test Album",
        NowPlayingFlags.Playing | NowPlayingFlags.HasNext | NowPlayingFlags.HasPrevious, RepeatMode.Off,
        (uint)Math.Round(totalFrames * 1000.0 / rate), 0,
        Extra: new NowPlayingExtra(SongFlags.SingAvailable, 100, 0, 0));
    ulong played = 0, received = 0;
    // Per song: liked, marked Not for me, the lyrics' offset (COMMAND 13, 14, 20); Sing for the session (17-19).
    var likedSongs = new HashSet<string>();
    var notForMe = new HashSet<string>();
    var lyricsOffsets = new Dictionary<string, int>();
    // The lyrics sources (as Prismatica's source sheet) and the one shown (LYRICS_SOURCES, LYRICS_SOURCE).
    (string Id, string Name)[] sources = { ("ytm", "YouTube Music"), ("lrclib", "LRCLIB"), ("musixmatch", "Musixmatch"), ("netease", "NetEase") };
    string shownSource = "lrclib";
    string SourceName(string id) => sources.FirstOrDefault(x => x.Id == id).Name ?? "FakePhone";
    bool singOn = false;
    byte singLevel = 100;
    sbyte singKey = 0;
    NowPlayingExtra ExtraFor(string songId)
    {
        var flags = SongFlags.SingAvailable | (singOn ? SongFlags.SingOn : 0) |
                    (likedSongs.Contains(songId) ? SongFlags.Liked : 0) | (notForMe.Contains(songId) ? SongFlags.NotForMe : 0);
        return new NowPlayingExtra(flags, singLevel, singKey, lyricsOffsets.GetValueOrDefault(songId));
    }
    long seekOffsetMs = 0, lastNowPlayingMs = 0;

    // A fake queue of 300 generated songs (position = queue index), as "The queue on the PC" describes: QUEUE and the
    // window around the current song after WELCOME, more on QUEUE_REQUEST in chunks of 25, COMMAND 10 / next /
    // previous move the current song (QUEUE + NOW_PLAYING).
    int queueLength = 300;
    uint queueVersion = 1;
    int queueCurrent = 150;
    // The play order: song ids by position. COMMAND 11 reorders it (and bumps the version).
    var order = Enumerable.Range(0, queueLength).ToList();
    string[] adjectives = { "Electric", "Quiet", "Golden", "Broken", "Endless", "Neon", "Paper", "Velvet", "Hollow", "Bright" };
    string[] nouns = { "Rivers", "Skyline", "Echoes", "Midnight", "Gardens", "Signals", "Harbor", "Motion", "Static", "Summer", "Glass" };
    string[] artists = { "The Lanterns", "Mira Vale", "Northbound", "Kito & The Tides", "Seven Owls", "Lumen", "Ada Frost" };
    QueueItem SongAt(int pos)
    {
        int id = order[pos];
        return new($"song-{id}", (uint)pos,
            $"{adjectives[id % adjectives.Length]} {nouns[id * 7 % nouns.Length]}{(id % 13 == 0 ? " (Extended Mix)" : "")}",
            artists[id * 3 % artists.Length], (uint)(150_000 + id * 7919 % 180_000));
    }
    int PositionOf(string uid) => order.FindIndex(id => $"song-{id}" == uid);

    void SendQueue(string why)
    {
        Send(new QueueMessage(queueVersion, (uint)queueLength, (uint)queueCurrent));
        Log($"-> QUEUE ({why}) v{queueVersion}, {queueLength} songs, current {queueCurrent}");
    }

    void SendQueueItems(int first, int count)
    {
        first = Math.Max(0, first);
        count = Math.Min(count, queueLength - first);
        for (int start = first; start < first + count; start += QueueItemsMessage.MaxItems)
        {
            int n = Math.Min(QueueItemsMessage.MaxItems, first + count - start);
            Send(new QueueItemsMessage(queueVersion, (uint)start, Enumerable.Range(start, n).Select(SongAt).ToArray()));
        }
        if (count > 0) Log($"-> QUEUE_ITEMS {first}..{first + count - 1} ({(count + QueueItemsMessage.MaxItems - 1) / QueueItemsMessage.MaxItems} messages)");
    }

    void OnQueueRequest(QueueRequestMessage r)
    {
        Log($"<- QUEUE_REQUEST v{r.Version} {r.First}..{r.First + r.Count - 1}");
        if (r.Version != queueVersion) SendQueue("the PC has another version");
        SendQueueItems((int)r.First, r.Count);
    }

    // ---- A fake library: lists (LISTS, LIST_REQUEST), search (answered after ~600 ms), lyrics, COMMAND 12 ----

    var catalog = new List<(string Id, ListKind Kind, string Title, int Count)>
    {
        ("songs", ListKind.LibrarySongs, "Songs", 1200),
        ("downloads", ListKind.Downloads, "Downloads", 80),
        ("local", ListKind.LocalFiles, "Local files", 15),
        // Home's sections (shown, in the phone's order) and Library's pills: one tab each on the PC.
        ("home:made_for_you", ListKind.HomeSection, "Made for you", 6),
        ("home:quick_picks", ListKind.HomeSection, "Quick picks", 20),
        ("lib:playlists", ListKind.LibraryPill, "Playlists", 6),
        ("lib:songs", ListKind.LibraryPill, "Songs", 1200),
        ("lib:albums", ListKind.LibraryPill, "Albums", 42),
        ("lib:artists", ListKind.LibraryPill, "Artists", 30),
        ("lib:history", ListKind.LibraryPill, "History", 100),
        // Add to playlist's choices (not a tab): the Prism playlists, then YouTube Music's.
        ("add:targets", ListKind.AddTargets, "Add to playlist", 8),
        ("pl:1", ListKind.Playlist, "Road trip", 48),
        ("pl:2", ListKind.Playlist, "Focus", 230),
        ("pl:3", ListKind.Playlist, "Late night", 12),
        ("pl:4", ListKind.Playlist, "Workout", 600),
        ("pl:5", ListKind.Playlist, "Favourites", 5),
        ("pl:6", ListKind.Playlist, "Sunday morning coffee & rain", 33),
    };
    uint listsVersion = 1;
    const string libraryStart = "lib:songs"; // the Library pill the phone opens on (its setting)
    string searchQuery = "";
    string searchPill = "SONGS";
    uint searchVersion = 0;
    (uint Id, string Query, string Pill, long DueMs)? pendingSearch = null;
    bool lyricsWanted = false;
    // Search's pills, in the order the phone shows them; the first is the one search starts on.
    var pills = new SearchPill[]
    {
        new("TOP", "Top results"), new("SONGS", "Songs"), new("VIDEOS", "Videos"), new("ALBUMS", "Albums"),
        new("ARTISTS", "Artists"), new("FEATURED_PLAYLISTS", "Featured playlists"), new("PLAYLISTS", "Community playlists"),
        new("PODCASTS", "Podcasts"), new("EPISODES", "Episodes"), new("LIVE", "Live"), new("PHONE", "On this phone"),
    };
    // The page opened last (OPEN): its title and songs' count; it shows as the list "open".
    (string Title, int Count)? openPage = null;
    uint openVersion = 0;

    /// <summary>What a pill finds: pages of this kind (or songs).</summary>
    PageKind PillPages(string pill) => pill switch
    {
        "ALBUMS" => PageKind.Album,
        "ARTISTS" => PageKind.Artist,
        "FEATURED_PLAYLISTS" or "PLAYLISTS" => PageKind.Playlist,
        "PODCASTS" => PageKind.Podcast,
        _ => PageKind.None,
    };

    /// <summary>A search result: songs; pages for the pills that find them; Top results: an album, artist, playlist first.</summary>
    ListItem SearchResult(int pos)
    {
        string q = char.ToUpper(searchQuery[0]) + searchQuery[1..];
        int seed = (searchQuery.GetHashCode() & 0x7FFF) + pos * 31;
        var kind = searchPill == "TOP" ? pos switch { 0 => PageKind.Artist, 1 => PageKind.Album, 2 => PageKind.Playlist, _ => PageKind.None } : PillPages(searchPill);
        if (kind != PageKind.None)
        {
            string artist = artists[seed % artists.Length];
            (string title, string under) = kind switch
            {
                PageKind.Artist => (pos == 0 ? q : $"{q} {nouns[seed % nouns.Length]}", "Artist"),
                PageKind.Album => ($"{adjectives[seed % adjectives.Length]} {nouns[seed / 3 % nouns.Length]}", $"Album · {artist} · {2001 + seed % 23}"),
                PageKind.Playlist => ($"{q} essentials", $"Playlist · {12 + seed % 90} songs"),
                _ => ($"The {q} hour", $"Podcast · {artist}"),
            };
            return new ListItem($"{kind.ToString().ToLowerInvariant()}:{pos}", title, under, 0, ListItem.PageFlags(kind));
        }
        var flags = pos % 7 == 3 ? ListItemFlags.Explicit : 0;
        return new ListItem($"search:{pos}", $"{q} {nouns[seed % nouns.Length]}", artists[seed % artists.Length], (uint)(120_000 + seed * 7919 % 200_000), flags);
    }

    /// <summary>Lists whose rows are pages: Library's playlists, albums and artists, Home's mixes.</summary>
    PageKind ListPages(string list) => list switch
    {
        "lib:playlists" or "home:made_for_you" => PageKind.Playlist,
        "lib:albums" => PageKind.Album,
        "lib:artists" => PageKind.Artist,
        _ => PageKind.None,
    };

    ListItem ListSong(string list, int pos)
    {
        if (list == "search") return SearchResult(pos);
        if (list == "add:targets")
        {
            string[] targets = { "Road trip", "Focus", "Late night", "Workout", "Favourites", "Sunday morning coffee & rain", "Liked music", "Chill mix" };
            string from = pos < 6 ? "Prism playlist" : "YouTube Music";
            return new ListItem(pos < 6 ? $"pl:{pos + 1}" : $"yt:VL{pos}", targets[pos % targets.Length], from, 0, 0);
        }
        int seed = (list.GetHashCode() & 0x7FFF) + pos * 31;
        if (ListPages(list) is var pageKind and not PageKind.None)
        {
            string artist = artists[seed % artists.Length];
            (string pageTitle, string under) = list switch
            {
                "home:made_for_you" => (pos switch { 0 => "My Supermix", 1 => "Discover Mix", 2 => "New Release Mix", _ => $"My Mix {pos - 2}" },
                    $"Mix · {artist}, {artists[(seed + 7) % artists.Length]} and more"),
                "lib:playlists" => (catalog.Where(l => l.Kind == ListKind.Playlist).Select(l => l.Title).ElementAtOrDefault(pos) ?? $"Playlist {pos + 1}",
                    $"Playlist · {12 + seed % 90} songs"),
                "lib:albums" => ($"{adjectives[seed % adjectives.Length]} {nouns[seed / 3 % nouns.Length]}", $"Album · {artist} · {2001 + seed % 23}"),
                _ => (artists[pos % artists.Length] + (pos >= artists.Length ? $" {pos / artists.Length + 1}" : ""), "Artist"),
            };
            return new ListItem($"{list}:{pos}", pageTitle, under, 0, ListItem.PageFlags(pageKind));
        }
        var flags = (pos % 11 == 0 ? ListItemFlags.Explicit : 0) | (list == "downloads" ? ListItemFlags.Downloaded : 0);
        string title = list == "open" ? $"{openPage?.Title} — part {pos + 1}" : $"{adjectives[seed % adjectives.Length]} {nouns[seed / 3 % nouns.Length]}";
        return new ListItem($"{list}:{pos}", title, artists[seed % artists.Length], (uint)(120_000 + seed * 7919 % 200_000), flags);
    }

    int ListCount(string list) => list switch
    {
        "search" => SearchCount(searchQuery),
        "open" => openPage?.Count ?? 0,
        _ => catalog.FirstOrDefault(l => l.Id == list).Count,
    };
    int SearchCount(string q) => q.Length == 0 || q.StartsWith("zz") ? 0 : PillPages(searchPill) != PageKind.None ? 8 : q.Length * 7 % 40 + 3;
    uint ListVersion(string list) => list switch { "search" => searchVersion, "open" => openVersion, _ => 1 };

    /// <summary>
    /// A list's songs for a filter: those with every typed word in their title or artist (as the phone's own search of a
    /// list finds them). Positions are within these.
    /// </summary>
    List<ListItem> Filtered(string list, string filter)
    {
        var all = Enumerable.Range(0, ListCount(list)).Select(p => ListSong(list, p));
        var words = filter.Split(' ', StringSplitOptions.RemoveEmptyEntries);
        return all.Where(s => words.All(w => s.Title.Contains(w, StringComparison.OrdinalIgnoreCase) || s.Artist.Contains(w, StringComparison.OrdinalIgnoreCase))).ToList();
    }

    void SendLists(string why)
    {
        var entries = catalog.Select(l => new ListEntry(l.Id, l.Kind, l.Title, (uint)l.Count)).ToList();
        if (searchQuery.Length > 0) entries.Add(new ListEntry("search", ListKind.SearchResults, searchQuery, (uint)SearchCount(searchQuery)));
        if (openPage is { } page) entries.Add(new ListEntry("open", ListKind.OpenedPage, page.Title, (uint)page.Count));
        Send(new ListsMessage(listsVersion, entries, pills, libraryStart));
        Log($"-> LISTS ({why}) v{listsVersion}, {entries.Count} lists, {pills.Length} pills, Library opens on {libraryStart}");
    }

    void SendListItems(string list, int first, int count, string filter = "")
    {
        var songs = filter.Length > 0 ? Filtered(list, filter) : null;
        int total = songs?.Count ?? ListCount(list);
        first = Math.Max(0, first);
        count = Math.Min(count, total - first);
        for (int start = first; start < first + count; start += ListItemsMessage.MaxItems)
        {
            int n = Math.Min(ListItemsMessage.MaxItems, first + count - start);
            var items = Enumerable.Range(start, n).Select(p => songs is null ? ListSong(list, p) : songs[p]).ToArray();
            Send(new ListItemsMessage(list, ListVersion(list), (uint)start, items, filter));
        }
        if (count > 0) Log($"-> LIST_ITEMS \"{list}\"{(filter.Length > 0 ? $" filtered \"{filter}\"" : "")} {first}..{first + count - 1}");
    }

    void OnListRequest(ListRequestMessage r)
    {
        Log($"<- LIST_REQUEST \"{r.ListId}\" v{r.Version} {r.First}..{r.First + r.Count - 1}{(r.Filter.Length > 0 ? $" filter \"{r.Filter}\"" : "")}");
        if (r.ListId is not ("search" or "open") && !catalog.Any(l => l.Id == r.ListId)) { Log("   (no such list)"); return; }
        int count = r.Filter.Length > 0 ? Filtered(r.ListId, r.Filter).Count : ListCount(r.ListId);
        Send(new ListInfoMessage(r.ListId, ListVersion(r.ListId), (uint)count, r.Filter));
        SendListItems(r.ListId, (int)r.First, r.Count, r.Filter);
    }

    void OnSearch(SearchMessage s)
    {
        Log($"<- SEARCH {s.QueryId} \"{s.Query}\" pill {s.Pill ?? "(none)"} (answering in 600 ms)");
        pendingSearch = (s.QueryId, s.Query, s.Pill ?? "SONGS", sw.ElapsedMilliseconds + 600);
    }

    void OnOpen(OpenMessage o)
    {
        Log($"<- OPEN \"{o.ListId}\" position {o.Position}, key \"{o.Key}\"");
        var row = ListSong(o.ListId, (int)o.Position);
        openPage = (row.Title, row.PageKind == PageKind.Artist ? 20 : 12);
        openVersion++;
        listsVersion++;
        SendLists($"opened \"{row.Title}\"");
        Send(new ListInfoMessage("open", openVersion, (uint)openPage.Value.Count));
        SendListItems("open", 0, ListItemsMessage.MaxItems);
    }

    /// <summary>A search whose time has come: LISTS naming it, its LIST_INFO and first page.</summary>
    void AnswerSearchIfDue()
    {
        if (pendingSearch is not { } s || sw.ElapsedMilliseconds < s.DueMs) return;
        pendingSearch = null;
        searchQuery = s.Query;
        searchPill = s.Pill;
        searchVersion = s.Id;
        listsVersion++;
        SendLists($"search \"{s.Query}\" ({s.Pill})");
        if (searchQuery.Length == 0) return;
        Send(new ListInfoMessage("search", searchVersion, (uint)SearchCount(searchQuery)));
        SendListItems("search", 0, ListItemsMessage.MaxItems);
    }

    /// <summary>Words spread evenly over start..end, each in parts of one character, evenly over the word's time.</summary>
    static LyricWord[] JapaneseWords(uint start, uint end, params string[] words)
    {
        int chars = words.Sum(w => w.Length);
        double perChar = (end - start) / (double)chars;
        var result = new LyricWord[words.Length];
        int at = 0;
        for (int i = 0; i < words.Length; i++)
        {
            uint ws = start + (uint)(at * perChar), we = start + (uint)((at + words[i].Length) * perChar);
            var parts = Enumerable.Range(0, words[i].Length)
                .Select(c => new LyricPart(start + (uint)((at + c) * perChar), start + (uint)((at + c + 1) * perChar), 1)).ToArray();
            result[i] = new LyricWord(ws, we, words[i]) { Parts = parts };
            at += words[i].Length;
        }
        return result;
    }

    /// <summary>Lyrics synced by word, spread over the song's length: 8 lines, the 4th with backing vocals, the 6th Japanese by character.</summary>
    LyricsMessage FakeLyrics()
    {
        string[] text =
        {
            "City lights are calling out my name", "Running through the static of the night", "Every echo sounds a little the same",
            "Hold on, hold on to the light", "Paper hearts and velvet skies", "Golden rivers in your eyes",
            "We were never meant to stay", "Endless gardens far away",
        };
        uint duration = Math.Max(nowPlaying.DurationMs, 8000);
        uint slot = duration / (uint)(text.Length + 1);
        var lines = new List<LyricLine>();
        for (int i = 0; i < text.Length; i++)
        {
            uint start = slot / 2 + (uint)i * slot, end = start + slot * 9 / 10;
            var words = text[i].Split(' ');
            uint per = (end - start) / (uint)words.Length;
            var timed = words.Select((w, k) => new LyricWord(start + (uint)k * per, start + (uint)(k + 1) * per, w)).ToArray();
            var background = i == 3 ? new[] { new LyricWord(start + per, start + 3 * per, "(hold"), new LyricWord(start + 3 * per, end, "on)") } : Array.Empty<LyricWord>();
            if (i == 5)
            {
                // A Japanese line timed by character, as Prismatica times CJK words: each word's parts are its characters.
                timed = JapaneseWords(start, end, "君の", "名前を", "呼んで");
                lines.Add(new LyricLine(start, end, "君の名前を呼んで", LyricLineFlags.None, timed, Array.Empty<LyricWord>()));
                continue;
            }
            lines.Add(new LyricLine(start, end, text[i], LyricLineFlags.None, timed, background));
        }
        return new LyricsMessage(nowPlaying.SongId, LyricsKind.SyncedByWord, SourceName(shownSource), lyricsOffsets.GetValueOrDefault(nowPlaying.SongId), lines);
    }

    void OnLyricsRequest(LyricsRequestMessage r)
    {
        Log($"<- LYRICS_REQUEST \"{r.SongId}\"");
        lyricsWanted = r.SongId != LyricsRequestMessage.Stop;
        if (!lyricsWanted) return;
        var lyrics = FakeLyrics();
        Send(lyrics);
        Log($"-> LYRICS \"{lyrics.SongId}\", {lyrics.Lines.Count} lines synced by word");
        var extra = FakeLyricsExtra(lyrics);
        Send(extra);
        Log($"-> LYRICS_EXTRA \"{extra.SongId}\", romanization {extra.Mode}{(extra.Over ? " (over)" : "")}, " +
            $"{extra.Romanized.Count} romanized line(s), furigana on {extra.Furigana.Count} line(s)");
    }

    /// <summary>
    /// The Japanese line's extras, as the phone would work them out: romaji timed word by word like the original's words
    /// (kimi no / namae wo / yonde), and furigana over 君, 名前 and 呼 (indexes in "君の名前を呼んで").
    /// </summary>
    LyricsExtraMessage FakeLyricsExtra(LyricsMessage lyrics)
    {
        const int line = 5;
        var words = lyrics.Lines[line].Words;
        string[] roman = { "kimi no", "namae wo", "yonde" };
        var romanWords = words.Select((w, k) => new LyricWord(w.StartMs, w.EndMs, roman[k])).ToArray();
        var mode = romaji switch { "none" => RomanizationMode.None, "instead" => RomanizationMode.Instead, _ => RomanizationMode.Beside };
        var romanized = mode == RomanizationMode.None
            ? Array.Empty<RomanizedLine>()
            : new[] { new RomanizedLine(line, string.Join(" ", roman), romanWords, Array.Empty<LyricWord>()) };
        var furigana = new[]
        {
            new FuriganaLine(line, new[] { new FuriganaSpan(0, 1, "きみ"), new FuriganaSpan(2, 4, "なまえ"), new FuriganaSpan(5, 6, "よ") }),
        };
        // Translations (the phone translates lyrics): the English lines into French, the Japanese line into English.
        string[] french =
        {
            "Les lumières de la ville appellent mon nom", "Courant à travers les parasites de la nuit", "Chaque écho sonne un peu pareil",
            "Tiens bon, tiens bon à la lumière", "Cœurs de papier et ciels de velours", "J'appelle ton nom",
            "Nous n'étions pas faits pour rester", "Des jardins sans fin, au loin",
        };
        var translations = french.Select((t, i) => new TranslatedLine((ushort)i, i == line ? "I call your name" : t)).ToArray();
        return new LyricsExtraMessage(lyrics.SongId, mode, romaji == "over", romanized, furigana, translations);
    }

    // ---- Song actions, notices, lyrics sources, covers ----

    void Notice(string text)
    {
        Send(new NoticeMessage(text));
        Log($"-> NOTICE \"{text}\"");
    }

    void OnSongAction(SongActionMessage a)
    {
        Log($"<- SONG_ACTION {a.Action} on \"{a.ListId}\" {a.Position} \"{a.Key}\"{(a.Argument.Length > 0 ? $" \"{a.Argument}\"" : "")}");
        string title = a.ListId switch
        {
            "now" => nowPlaying.Title,
            "queue" => PositionOf(a.Key) is int q and >= 0 ? SongAt(q).Title : "that song",
            _ => ListSong(a.ListId, (int)a.Position).Title,
        };
        switch (a.Action)
        {
            case SongAction.StartRadio: Notice($"Started a radio from {title}"); break;
            case SongAction.MoreFromArtist or SongAction.MoreFromAlbum:
                Notice(a.Action == SongAction.MoreFromArtist ? "Added 3 songs by the artist to play next" : "Added 3 songs from the album to play next");
                break;
            case SongAction.GoToArtist or SongAction.GoToAlbum or SongAction.PlaylistsWithSong:
            {
                // Opens the list "open", as OPEN does.
                string page = a.Action switch
                {
                    SongAction.GoToArtist => artists[Math.Abs(title.GetHashCode()) % artists.Length],
                    SongAction.GoToAlbum => $"{title} (Album)",
                    _ => $"Playlists with {title}",
                };
                openPage = (page, a.Action == SongAction.GoToArtist ? 20 : 12);
                openVersion++;
                listsVersion++;
                SendLists($"opened \"{page}\"");
                Send(new ListInfoMessage("open", openVersion, (uint)openPage.Value.Count));
                SendListItems("open", 0, ListItemsMessage.MaxItems);
                break;
            }
            case SongAction.AddToPlaylist:
            {
                int n = Enumerable.Range(0, ListCount("add:targets")).FirstOrDefault(i => ListSong("add:targets", i).Key == a.Argument, -1);
                Notice(n >= 0 ? $"Added to {ListSong("add:targets", n).Title}" : "Couldn't find that playlist");
                break;
            }
            case SongAction.AddToNewPlaylist: Notice($"Added to the new playlist {a.Argument}"); break;
            default: Log("   (unknown action: ignored)"); break;
        }
    }

    // The lyrics sources (as Prismatica's source sheet): each looks in turn, over about a second.
    var sourceStates = new Dictionary<string, LyricsSourceState>();
    long sourcesStartedMs = -1;
    string sourcesSong = "";

    LyricsSourceState FinalState(string id) => id switch
    {
        "ytm" => LyricsSourceState.Plain,
        "lrclib" => LyricsSourceState.SyncedByWord,
        "musixmatch" => LyricsSourceState.SyncedByLine,
        _ => LyricsSourceState.Nothing,
    };

    void SendSources(string why)
    {
        var entries = sources.Select(x => new LyricsSourceEntry(x.Id, x.Name, sourceStates.GetValueOrDefault(x.Id), x.Id == "musixmatch")).ToArray();
        Send(new LyricsSourcesMessage(sourcesSong, shownSource, entries));
        Log($"-> LYRICS_SOURCES ({why}): " + string.Join(", ", entries.Select(e => $"{e.Name} {e.State}")));
    }

    void OnLyricsSourcesRequest(LyricsSourcesRequestMessage r)
    {
        Log($"<- LYRICS_SOURCES_REQUEST \"{r.SongId}\"");
        sourcesSong = r.SongId.Length > 0 ? r.SongId : nowPlaying.SongId;
        foreach (var x in sources) sourceStates[x.Id] = LyricsSourceState.Looking;
        sourcesStartedMs = sw.ElapsedMilliseconds;
        SendSources("looking");
    }

    /// <summary>Every 300 ms after a request, one more source answers.</summary>
    void AnswerSourcesIfDue()
    {
        if (sourcesStartedMs < 0) return;
        int answered = (int)((sw.ElapsedMilliseconds - sourcesStartedMs) / 300);
        int done = sources.Count(x => sourceStates[x.Id] != LyricsSourceState.Looking);
        if (answered <= done) return;
        var nextSource = sources.First(x => sourceStates[x.Id] == LyricsSourceState.Looking);
        sourceStates[nextSource.Id] = FinalState(nextSource.Id);
        if (done + 1 == sources.Length) sourcesStartedMs = -1;
        SendSources($"{nextSource.Name} answered");
    }

    void OnLyricsSource(LyricsSourceMessage l)
    {
        Log($"<- LYRICS_SOURCE \"{l.SourceId}\" for \"{l.SongId}\"");
        shownSource = l.SourceId;
        if (sourceStates.Count > 0) SendSources("source chosen");
        if (lyricsWanted)
        {
            var lyrics = FakeLyrics();
            Send(lyrics);
            Send(FakeLyricsExtra(lyrics));
        }
        Notice($"Lyrics from {SourceName(l.SourceId)}");
    }

    /// <summary>A square gradient JPEG for a song (its colours from its id), 256 px.</summary>
    byte[] CoverJpeg(string songId)
    {
        int h = Math.Abs(songId.GetHashCode());
        Color a = Color.FromArgb(255, 60 + h % 160, 40 + h / 7 % 160, 90 + h / 49 % 150);
        Color b = Color.FromArgb(255, 20 + h / 3 % 120, 120 + h / 11 % 120, 160 + h / 13 % 90);
        using var bmp = new Bitmap(256, 256);
        using (var g = Graphics.FromImage(bmp))
        {
            using var brush = new System.Drawing.Drawing2D.LinearGradientBrush(new Rectangle(0, 0, 256, 256), a, b, 45f);
            g.FillRectangle(brush, 0, 0, 256, 256);
            g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            using var ring = new Pen(Color.FromArgb(90, Color.White), 14);
            g.DrawEllipse(ring, 58, 58, 140, 140);
            using var dot = new SolidBrush(Color.FromArgb(140, Color.White));
            g.FillEllipse(dot, 112, 112, 32, 32);
        }
        using var ms = new MemoryStream();
        bmp.Save(ms, System.Drawing.Imaging.ImageFormat.Jpeg);
        return ms.ToArray();
    }

    void SendCover(string songId)
    {
        if (songId.Length == 0) return;
        var jpeg = CoverJpeg(songId);
        Send(new CoverMessage(songId, jpeg));
        Log($"-> COVER \"{songId}\" ({jpeg.Length / 1024.0:0.0} KB)");
    }

    /// <summary>The messages of the library features, wherever they arrive. True if handled.</summary>
    bool OnLibraryMessage(BridgeMessage m)
    {
        switch (m)
        {
            case ListRequestMessage r: OnListRequest(r); return true;
            case SearchMessage s: OnSearch(s); return true;
            case OpenMessage o: OnOpen(o); return true;
            case LyricsRequestMessage l: OnLyricsRequest(l); return true;
            case SongActionMessage a: OnSongAction(a); return true;
            case LyricsSourcesRequestMessage r: OnLyricsSourcesRequest(r); return true;
            case LyricsSourceMessage l: OnLyricsSource(l); return true;
            default: return false;
        }
    }

    BridgeMessage Expect(Func<BridgeMessage, bool> match, string what, int timeoutMs = 5000)
    {
        var deadline = sw.ElapsedMilliseconds + timeoutMs;
        while (true)
        {
            long left = deadline - sw.ElapsedMilliseconds;
            if (left <= 0 || !inbox.TryTake(out var m, (int)left)) throw new TimeoutException("timed out waiting for " + what);
            if (m is CommandMessage c) { OnCommand(c); continue; }
            if (m is QueueRequestMessage qr) { OnQueueRequest(qr); continue; }
            if (OnLibraryMessage(m)) continue;
            if (m is not StatusMessage && m is not PongMessage) Log("<- " + Describe(m));
            if (match(m)) return m;
        }
    }

    Send(new HelloMessage(1, 0, "FakePhone", "test"));
    Log("-> HELLO");
    var welcome = (WelcomeMessage)Expect(m => m is WelcomeMessage, "WELCOME");
    Expect(m => m is OutputMessage, "OUTPUT");

    // The reported position: what the PC has played, plus where seeks moved it (the tone itself isn't re-sent from
    // the new place: this only checks the PC's timeline and its commands).
    long PositionMs() => Math.Clamp((long)(played * 1000 / (ulong)rate) + seekOffsetMs, 0, nowPlaying.DurationMs);
    void SendNowPlaying(string why)
    {
        nowPlaying = nowPlaying with { PositionMs = (uint)PositionMs(), Extra = ExtraFor(nowPlaying.SongId) };
        Send(nowPlaying);
        lastNowPlayingMs = sw.ElapsedMilliseconds;
        Log($"-> NOW_PLAYING ({why}) at {nowPlaying.PositionMs} ms, flags {nowPlaying.Flags}, repeat {nowPlaying.Repeat}");
    }

    void OnCommand(CommandMessage c)
    {
        string arg = c.Command switch
        {
            BridgeCommand.SeekTo or BridgeCommand.SeekBy => $" {c.Argument} ms",
            BridgeCommand.PlayQueued => $" index {c.Argument}, uid \"{c.Uid}\"",
            BridgeCommand.MoveQueued => $" index {c.Argument}, uid \"{c.Uid}\" into index {c.TargetIndex}, uid \"{c.TargetUid}\"",
            _ => "",
        };
        if (c.Command == BridgeCommand.PlayFromList)
        {
            Log($"<- COMMAND 12 (PlayFromList) \"{c.ListId}\" position {c.Argument}, key \"{c.Uid}\", {c.How}");
            if (c.How == PlayHow.ShuffleList)
            {
                Log($"   shuffling the whole list \"{c.ListId}\" ({ListCount(c.ListId)} songs)");
                return;
            }
            if (c.How != PlayHow.PlayList) return; // play next / add to queue: nothing to show here
            // The phone finds the song by its key (a filtered list's positions differ from the whole list's).
            var picked = int.TryParse(c.Uid.Split(':').LastOrDefault(), out int at) ? ListSong(c.ListId, at) : ListSong(c.ListId, (int)c.Argument);
            nowPlaying = nowPlaying with { Title = picked.Title, Artist = picked.Artist, SongId = c.Uid };
            SendCover(c.Uid);
            seekOffsetMs = -(long)(played * 1000 / (ulong)rate); // the new song starts at 0
            SendNowPlaying("playing from a list");
            if (lyricsWanted) Send(FakeLyrics()); // the phone sends the new song's lyrics by itself
            return;
        }
        if (c.Command == BridgeCommand.MoveQueued)
        {
            Log($"<- COMMAND 11 (MoveQueued){arg}");
            int from = PositionOf(c.Uid), to = PositionOf(c.TargetUid);
            if (from <= queueCurrent || to <= queueCurrent || from == to)
            {
                Log("   (not two songs to come: ignored)");
                return;
            }
            // It takes the target's place; the songs between move along by one.
            int id = order[from];
            order.RemoveAt(from);
            order.Insert(to, id);
            queueVersion++;
            SendQueue("moved a song");
            SendQueueItems(queueCurrent - 20, 71);
            return;
        }
        bool valued = c.Command is BridgeCommand.Like or BridgeCommand.NotForMe or BridgeCommand.Sing or BridgeCommand.SingLevel
            or BridgeCommand.SingKey or BridgeCommand.LyricsOffset;
        Log($"<- COMMAND {(byte)c.Command} ({c.Command}){arg}{(valued ? $" {c.Argument}" : "")}");
        string song0 = nowPlaying.SongId;
        switch (c.Command)
        {
            case BridgeCommand.Like:
                if (c.Argument == 1) likedSongs.Add(song0); else likedSongs.Remove(song0);
                Notice(c.Argument == 1 ? "Added to Liked songs" : "Removed from Liked songs");
                break;
            case BridgeCommand.NotForMe when c.Argument == 0:
                notForMe.Remove(song0);
                Notice("Not for me: undone");
                break;
            case BridgeCommand.NotForMe:
            {
                notForMe.Add(song0);
                Notice("Marked Not for me");
                // The next song plays, as the player's button.
                if (queueCurrent + 1 >= queueLength) break;
                queueCurrent++;
                SendQueue("not for me: next song");
                var nextSong = SongAt(queueCurrent);
                nowPlaying = nowPlaying with { Title = nextSong.Title, Artist = nextSong.Artist, SongId = nextSong.Uid };
                SendCover(nextSong.Uid);
                seekOffsetMs = -(long)(played * 1000 / (ulong)rate);
                break;
            }
            case BridgeCommand.RemoveQueued:
            {
                int pos = PositionOf(c.Uid);
                if (pos <= queueCurrent) { Log("   (not a song to come: ignored)"); return; }
                order.RemoveAt(pos);
                queueLength--;
                queueVersion++;
                SendQueue("removed a song");
                SendQueueItems(queueCurrent - 20, 71);
                Notice("Removed from the queue");
                return;
            }
            case BridgeCommand.ClearQueue:
            {
                int after = queueLength - queueCurrent - 1;
                if (after > 0) order.RemoveRange(queueCurrent + 1, after);
                queueLength = queueCurrent + 1;
                queueVersion++;
                SendQueue("cleared");
                SendQueueItems(queueCurrent - 20, 71);
                Notice($"Cleared {after} songs");
                break;
            }
            case BridgeCommand.Sing: singOn = c.Argument == 1; break;
            case BridgeCommand.SingLevel: singLevel = (byte)Math.Clamp(c.Argument, 0, 100); break;
            case BridgeCommand.SingKey: singKey = (sbyte)Math.Clamp(c.Argument, -6, 6); break;
            case BridgeCommand.LyricsOffset:
                lyricsOffsets[song0] = (int)Math.Clamp(c.Argument, -120_000, 120_000);
                // The phone sends LYRICS again with it.
                if (lyricsWanted) Send(FakeLyrics());
                break;
            case BridgeCommand.SeekTo: seekOffsetMs += c.Argument - PositionMs(); break;
            case BridgeCommand.SeekBy: seekOffsetMs += Math.Clamp(PositionMs() + c.Argument, 0, nowPlaying.DurationMs) - PositionMs(); break;
            case BridgeCommand.PlayQueued or BridgeCommand.Next or BridgeCommand.Previous:
            {
                int target = c.Command switch
                {
                    BridgeCommand.Next => queueCurrent + 1,
                    BridgeCommand.Previous => queueCurrent - 1,
                    // The uid decides; the index is where it was (here they never move).
                    _ => c.Argument < queueLength && SongAt((int)c.Argument).Uid == c.Uid ? (int)c.Argument : PositionOf(c.Uid),
                };
                if (target < 0 || target >= queueLength) { Log("   (no such song: ignored)"); return; }
                queueCurrent = target;
                SendQueue("moved on");
                var song = SongAt(target);
                nowPlaying = nowPlaying with { Title = song.Title, Artist = song.Artist, SongId = song.Uid };
                SendCover(song.Uid);
                if (lyricsWanted) Send(FakeLyrics() with { SongId = song.Uid });
                seekOffsetMs = -(long)(played * 1000 / (ulong)rate); // the new song starts at 0
                break;
            }
        }
        var f = (nowPlaying.Flags & ~(NowPlayingFlags.HasNext | NowPlayingFlags.HasPrevious)) |
                (queueCurrent < queueLength - 1 ? NowPlayingFlags.HasNext : NowPlayingFlags.None) | NowPlayingFlags.HasPrevious;
        nowPlaying = c.Command switch
        {
            BridgeCommand.PlayPause => nowPlaying with { Flags = f ^ NowPlayingFlags.Playing },
            BridgeCommand.Play => nowPlaying with { Flags = f | NowPlayingFlags.Playing },
            BridgeCommand.Pause => nowPlaying with { Flags = f & ~NowPlayingFlags.Playing },
            BridgeCommand.Shuffle => nowPlaying with { Flags = f ^ NowPlayingFlags.Shuffle },
            BridgeCommand.Repeat => nowPlaying with { Repeat = (RepeatMode)(((int)nowPlaying.Repeat + 1) % 3) },
            _ => nowPlaying with { Flags = f },
        };
        SendNowPlaying("answer");
    }

    var firstSong = SongAt(queueCurrent);
    nowPlaying = nowPlaying with { Title = firstSong.Title, Artist = firstSong.Artist, SongId = firstSong.Uid };
    Log($"now playing: \"{nowPlaying.Artist}\" – \"{nowPlaying.Title}\", {nowPlaying.DurationMs} ms");
    SendNowPlaying("after WELCOME");
    SendCover(nowPlaying.SongId);
    SendQueue("after WELCOME");
    SendQueueItems(queueCurrent - 20, 71); // the window: 20 before, the current one, 50 after
    SendLists("after WELCOME");

    if (switchGapMs >= 0)
    {
        // As the phone moving between Bluetooth and USB: the new link first, BYE 0 on the old, then HELLO on the new.
        Thread.Sleep(1500); // the PC shows the session for a moment
        Log($"switching links: a second connection, BYE 0 on the first, {switchGapMs} ms, HELLO on the second");
        var nextClient = Open();
        Send(new ByeMessage(ByeReason.Normal, "moving to another link"));
        Log("-> BYE 0 (first connection)");
        Interlocked.Increment(ref generation);
        var old = client;
        try { old.Client.Shutdown(SocketShutdown.Send); } catch (Exception) { }
        Thread.Sleep(switchGapMs);
        old.Dispose();
        client = nextClient;
        lock (sendLock) net = client.GetStream();
        reader = StartReader(net, generation);
        Send(new HelloMessage(1, 0, "FakePhone", "test"));
        Log("-> HELLO (second connection)");
        Expect(m => m is WelcomeMessage, "WELCOME on the second connection");
        Expect(m => m is OutputMessage, "OUTPUT on the second connection");
        SendNowPlaying("on the new link");
        SendCover(nowPlaying.SongId);
        SendQueue("on the new link");
        SendQueueItems(queueCurrent - 20, 71);
        SendLists("on the new link");
    }

    const uint id = 1;
    if (opusKbps > 0)
    {
        Send(new StreamOpenMessage(id, StreamCodec.Opus, (uint)rate, (byte)channels, 16, 0, 1000, 1f, preSkip));
        Log($"-> STREAM_OPEN {id}: Opus {opusKbps} kbit/s {rate} Hz {channels} ch, pre-skip {preSkip}, threshold 1000 ms");
    }
    else
    {
        Send(new StreamOpenMessage(id, StreamCodec.Flac, (uint)rate, (byte)channels, (byte)bits, 0, 1000, 1f));
        Log($"-> STREAM_OPEN {id}: FLAC {bits}-bit {rate} Hz {channels} ch, threshold 1000 ms");
    }

    int next = 0;
    StreamState state = StreamState.Buffering;
    var seenStates = new List<StreamState>();
    long lastPing = 0, lastStatusLog = 0;
    ulong pingToken = 0;

    void SendAudioUntil(long aheadFrames)
    {
        while (next < frames.Count && (long)frames[next].first < (long)played + aheadFrames)
        {
            var f = frames[next++];
            Send(new StreamAudioMessage(id, f.first, (uint)f.count, f.frame));
        }
    }

    void Pump(int waitMs)
    {
        AnswerSearchIfDue();
        AnswerSourcesIfDue();
        if (sw.ElapsedMilliseconds - lastPing >= 1000)
        {
            Send(new PingMessage(++pingToken));
            lastPing = sw.ElapsedMilliseconds;
        }
        if (inbox.TryTake(out var m, waitMs))
        {
            if (m is StatusMessage st)
            {
                var e = st.Streams.FirstOrDefault(x => x.StreamId == id);
                if (st.Streams.Count > 0)
                {
                    played = e.PlayedFrames;
                    received = e.ReceivedFrames;
                    if (state != e.State || sw.ElapsedMilliseconds - lastStatusLog >= 500)
                    {
                        Log($"<- STATUS played {e.PlayedFrames} ({e.PlayedFrames / (double)rate:0.000} s), received {e.ReceivedFrames}, {e.State}, underruns {e.Underruns}");
                        lastStatusLog = sw.ElapsedMilliseconds;
                    }
                    if (seenStates.Count == 0 || seenStates[^1] != e.State) seenStates.Add(e.State);
                    bool startedPlaying = e.State == StreamState.Playing && state != StreamState.Playing;
                    state = e.State;
                    // As the phone does: NOW_PLAYING when the PC starts playing, and every 10 s while it plays.
                    if (startedPlaying) SendNowPlaying("the PC started playing");
                    else if (state == StreamState.Playing && sw.ElapsedMilliseconds - lastNowPlayingMs >= 10_000) SendNowPlaying("every 10 s");
                    if (played > received) throw new Exception($"PC reports played {played} > received {received}");
                }
            }
            else if (m is CommandMessage c) OnCommand(c);
            else if (m is QueueRequestMessage qr) OnQueueRequest(qr);
            else if (OnLibraryMessage(m)) { }
            else if (m is not PongMessage) Log("<- " + Describe(m));
        }
    }

    // About 1.5 s before PLAY (over the 1 s threshold), then up to the PC's window ahead: sent in a burst, the arrival
    // rate isn't known (or reads as slow once the burst is over), so the PC waits for four thresholds or the drain.
    SendAudioUntil((long)(1.5 * rate));
    Log($"-> STREAM_AUDIO x{next} ({frames[next - 1].first + (ulong)frames[next - 1].count} frames)");
    Send(new StreamPlayMessage(id));
    Log("-> STREAM_PLAY");
    long window = welcome.MaxBufferMs * (long)rate / 1000;
    var playStart = sw.ElapsedMilliseconds;
    while (next < frames.Count)
    {
        SendAudioUntil(window);
        Pump(50);
        if (sw.ElapsedMilliseconds - playStart > 60000) throw new TimeoutException("stream never consumed its audio");
    }
    Log($"-> all {frames.Count} frames sent; STREAM_DRAIN");
    Send(new StreamDrainMessage(id));
    while (state != StreamState.Ended)
    {
        Pump(50);
        if (sw.ElapsedMilliseconds - playStart > 60000) throw new TimeoutException("no ENDED");
    }
    Log($"ENDED: played {played} of {totalFrames} frames");
    Send(new StreamCloseMessage(id));
    Log("-> STREAM_CLOSE");
    var final = (StatusMessage)Expect(m => m is StatusMessage s && s.Streams.Count == 0, "final empty STATUS");
    Log("<- final STATUS with 0 streams");
    Send(new ByeMessage(ByeReason.Normal, "fake phone done"));
    Log("-> BYE 0");
    client.Client.Shutdown(SocketShutdown.Send);
    reader.Join(3000);
    client.Dispose();

    Log($"state sequence: {string.Join(" -> ", seenStates)}");
    bool ok = played == (ulong)totalFrames && received == (ulong)totalFrames && seenStates.Contains(StreamState.Playing) && seenStates[^1] == StreamState.Ended;
    Log(ok ? "SMOKE TEST PASSED" : "SMOKE TEST FAILED");

    if (capture is not null)
    {
        Directory.CreateDirectory(captureDir!);
        File.WriteAllBytes(Path.Combine(captureDir!, "session.bin"), capture.ToArray());
        int bpsBytes = bits / 8;
        var pcm = new byte[source.Length * bpsBytes];
        for (int i = 0; i < source.Length; i++)
            for (int b = 0; b < bpsBytes; b++) pcm[i * bpsBytes + b] = (byte)(source[i] >> (8 * b));
        File.WriteAllBytes(Path.Combine(captureDir!, $"expected-{id}.pcm"), pcm);
        Log($"capture written to {captureDir}");
    }
    return ok ? 0 : 1;
}
finally
{
    try { Directory.Delete(work, true); } catch { /* temp */ }
}

static string Describe(BridgeMessage m) => m switch
{
    WelcomeMessage w => $"WELCOME v{w.Version}, max buffer {w.MaxBufferMs} ms, PC \"{w.PcName}\" {w.AppVersion}",
    OutputMessage o => $"OUTPUT \"{o.DeviceName}\" {o.SampleRate} Hz {o.Channels} ch {o.BitsPerSample}-bit",
    ByeMessage b => $"BYE {(int)b.Reason} \"{b.Message}\"",
    StatusMessage s => $"STATUS {s.Streams.Count} streams",
    _ => m.Type.ToString(),
};

static void WriteWav(string path, int rate, int channels, int bits, int[] samples)
{
    int bytesPer = bits / 8;
    using var w = new BinaryWriter(File.Create(path));
    int dataLen = samples.Length * bytesPer;
    bool ext = channels > 2 || bits > 16;
    int fmtLen = ext ? 40 : 16;
    w.Write("RIFF"u8); w.Write(4 + 8 + fmtLen + 8 + dataLen); w.Write("WAVE"u8);
    w.Write("fmt "u8); w.Write(fmtLen);
    w.Write((ushort)(ext ? 0xFFFE : 1)); w.Write((ushort)channels); w.Write(rate);
    w.Write(rate * channels * bytesPer); w.Write((ushort)(channels * bytesPer)); w.Write((ushort)bits);
    if (ext)
    {
        w.Write((ushort)22); w.Write((ushort)bits); w.Write(PrismaticaBridge.Core.Streams.ChannelMasks.Default(channels));
        w.Write(new Guid("00000001-0000-0010-8000-00aa00389b71").ToByteArray());
    }
    w.Write("data"u8); w.Write(dataLen);
    var buf = new byte[dataLen];
    for (int i = 0; i < samples.Length; i++)
        for (int b = 0; b < bytesPer; b++) buf[i * bytesPer + b] = (byte)(samples[i] >> (8 * b));
    w.Write(buf);
}

static (int[] samples, int rate, int channels, int bits) ReadWav(string path)
{
    var d = File.ReadAllBytes(path);
    if (d.Length < 12 || !d.AsSpan(0, 4).SequenceEqual("RIFF"u8) || !d.AsSpan(8, 4).SequenceEqual("WAVE"u8))
        throw new InvalidDataException("not a WAV file");
    int pos = 12, rate = 0, channels = 0, bits = 0;
    while (pos + 8 <= d.Length)
    {
        string id = System.Text.Encoding.ASCII.GetString(d, pos, 4);
        int len = BitConverter.ToInt32(d, pos + 4);
        int body = pos + 8;
        if (id == "fmt ")
        {
            channels = BitConverter.ToUInt16(d, body + 2);
            rate = BitConverter.ToInt32(d, body + 4);
            bits = BitConverter.ToUInt16(d, body + 14);
        }
        else if (id == "data")
        {
            if (bits is not (16 or 24)) throw new InvalidDataException($"{bits}-bit WAV: only 16 and 24-bit PCM");
            int bps = bits / 8;
            int count = Math.Min(len, d.Length - body) / bps;
            var s = new int[count - count % channels];
            for (int i = 0; i < s.Length; i++)
            {
                int v = 0;
                for (int b = 0; b < bps; b++) v |= d[body + i * bps + b] << (8 * b);
                s[i] = (v << (32 - bits)) >> (32 - bits);
            }
            return (s, rate, channels, bits);
        }
        pos = body + len + (len & 1);
    }
    throw new InvalidDataException("no data chunk");
}
