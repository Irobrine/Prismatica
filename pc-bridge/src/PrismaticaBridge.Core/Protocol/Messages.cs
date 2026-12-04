namespace PrismaticaBridge.Core.Protocol;

/// <summary>Message type bytes of protocol version 1 (docs/pc-bridge.md, "Messages").</summary>
public enum MessageType : byte
{
    Hello = 0x01,
    Welcome = 0x02,
    Bye = 0x03,
    Ping = 0x04,
    Pong = 0x05,
    Output = 0x06,
    /// <summary>Phone → PC: a line for the PC's log (the phone's own view of the link), docs/pc-bridge.md.</summary>
    Log = 0x07,
    /// <summary>Phone → PC: what's playing, its state and position (docs/pc-bridge.md).</summary>
    NowPlaying = 0x08,
    /// <summary>PC → phone: a playback button pressed on the PC (docs/pc-bridge.md).</summary>
    Command = 0x09,
    /// <summary>Phone → PC: the queue's version, length and current position ("The queue on the PC").</summary>
    Queue = 0x0A,
    /// <summary>Phone → PC: up to 25 of the queue's songs.</summary>
    QueueItems = 0x0B,
    /// <summary>PC → phone: positions of the queue it wants (scrolled into view).</summary>
    QueueRequest = 0x0C,
    StreamOpen = 0x10,
    /// <summary>Phone → PC: the lists the PC can show as tabs ("Lists, search and lyrics on the PC").</summary>
    Lists = 0x30,
    /// <summary>Phone → PC: a list's version and length.</summary>
    ListInfo = 0x31,
    /// <summary>Phone → PC: up to 25 of a list's songs.</summary>
    ListItems = 0x32,
    /// <summary>PC → phone: positions of a list it wants.</summary>
    ListRequest = 0x33,
    /// <summary>PC → phone: search songs (results come as the list "search").</summary>
    Search = 0x34,
    /// <summary>PC → phone: send lyrics (for a song id; "-": stop).</summary>
    LyricsRequest = 0x35,
    /// <summary>Phone → PC: a song's lyrics, plain or synced by line or word.</summary>
    Lyrics = 0x36,
    /// <summary>PC → phone: open a page from a list (an album, artist, playlist or show found by search).</summary>
    Open = 0x37,
    /// <summary>Phone → PC: a song's romanization and furigana, as the phone shows them.</summary>
    LyricsExtra = 0x38,
    /// <summary>PC → phone: a song menu's action on a list's row, a queued song or the song playing.</summary>
    SongAction = 0x39,
    /// <summary>Phone → PC: a short message for the listener.</summary>
    Notice = 0x3A,
    /// <summary>PC → phone: look for a song's lyrics in every source.</summary>
    LyricsSourcesRequest = 0x3B,
    /// <summary>Phone → PC: what each lyrics source has for a song.</summary>
    LyricsSources = 0x3C,
    /// <summary>PC → phone: use this source's lyrics for the song.</summary>
    LyricsSource = 0x3D,
    /// <summary>Phone → PC: a song's cover (JPEG).</summary>
    Cover = 0x3E,
    StreamAudio = 0x11,
    StreamPlay = 0x12,
    StreamPause = 0x13,
    StreamGain = 0x14,
    StreamDrain = 0x15,
    StreamClose = 0x16,
    Status = 0x20,
    /// <summary>PC → phone: one action for several songs of a list or the queue.</summary>
    SongActions = 0x3F,
    /// <summary>PC → phone: the PC's lyrics engine and what it can do ("Lyrics enhancement on the PC").</summary>
    Engine = 0x40,
    /// <summary>Phone → PC: a separation or alignment job; its audio follows in JOB_AUDIO.</summary>
    Job = 0x41,
    /// <summary>Phone → PC: a job's audio, 16-bit PCM.</summary>
    JobAudio = 0x42,
    /// <summary>Phone → PC: stop a job.</summary>
    JobCancel = 0x43,
    /// <summary>PC → phone: how far a job is.</summary>
    JobProgress = 0x44,
    /// <summary>PC → phone: part of a separated stem, 16-bit PCM.</summary>
    JobStem = 0x45,
    /// <summary>PC → phone: an alignment's times.</summary>
    JobAligned = 0x46,
    /// <summary>PC → phone: a job ended (done, failed, cancelled).</summary>
    JobDone = 0x47,
    /// <summary>Phone → PC: what the phone's enhancement queue is doing.</summary>
    EnhanceStatus = 0x48,
    /// <summary>PC → phone: pause, resume or cancel the phone's enhancement queue.</summary>
    EnhanceControl = 0x49,
}

/// <summary>BYE reasons.</summary>
public enum ByeReason : byte
{
    Normal = 0,
    DisconnectedByUser = 1,
    Replaced = 2,
    UnsupportedVersion = 3,
    ShuttingDown = 4,
}

/// <summary>Stream states reported in STATUS.</summary>
public enum StreamState : byte
{
    Buffering = 0,
    Playing = 1,
    Paused = 2,
    Ended = 3,
    Starved = 4,
}

/// <summary>Codec byte of STREAM_OPEN.</summary>
public enum StreamCodec : byte
{
    Flac = 1,
    /// <summary>Opus at 48 kHz, 1–2 channels (docs/pc-bridge.md, "Opus streams (low bitrate)").</summary>
    Opus = 2,
}

/// <summary>Bits of NOW_PLAYING's flags byte.</summary>
[Flags]
public enum NowPlayingFlags : byte
{
    None = 0,
    Playing = 1 << 0,
    Shuffle = 1 << 1,
    HasNext = 1 << 2,
    /// <summary>There is a previous song, or a position to go back to.</summary>
    HasPrevious = 1 << 3,
}

/// <summary>NOW_PLAYING's second flags byte (added later).</summary>
[Flags]
public enum SongFlags : byte
{
    None = 0,
    Liked = 1 << 0,
    NotForMe = 1 << 1,
    SingOn = 1 << 2,
    /// <summary>Sing can be used (its engine is on the phone, and the song isn't live or an episode).</summary>
    SingAvailable = 1 << 3,
}

/// <summary>NOW_PLAYING's trailing fields: the song's flags, Sing's level (0–100) and key (semitones), the lyrics' offset (ms).</summary>
public readonly record struct NowPlayingExtra(SongFlags Flags, byte SingLevel = 100, sbyte SingKey = 0, int LyricsOffsetMs = 0);

/// <summary>NOW_PLAYING's repeat byte.</summary>
public enum RepeatMode : byte
{
    Off = 0,
    All = 1,
    One = 2,
}

/// <summary>COMMAND's command byte.</summary>
public enum BridgeCommand : byte
{
    PlayPause = 1,
    Play = 2,
    Pause = 3,
    Next = 4,
    Previous = 5,
    /// <summary>Shuffle on/off.</summary>
    Shuffle = 6,
    /// <summary>Repeat off → all → one → off.</summary>
    Repeat = 7,
    /// <summary>Seek to <see cref="CommandMessage.Argument"/> ms (sent as u32).</summary>
    SeekTo = 8,
    /// <summary>Seek by <see cref="CommandMessage.Argument"/> ms, negative back (sent as i32).</summary>
    SeekBy = 9,
    /// <summary>
    /// Play a queued song: <see cref="CommandMessage.Argument"/> is its queue index (u32), <see cref="CommandMessage.Uid"/>
    /// its uid (the phone plays the song with that uid, at that index if it's still there).
    /// </summary>
    PlayQueued = 10,
    /// <summary>
    /// Move a queued song: <see cref="CommandMessage.Argument"/>/<see cref="CommandMessage.Uid"/> the song,
    /// <see cref="CommandMessage.TargetIndex"/>/<see cref="CommandMessage.TargetUid"/> the song whose place it takes
    /// (the songs between move along by one, as a drag in Prismatica's Up next).
    /// </summary>
    MoveQueued = 11,
    /// <summary>
    /// Play from a list: <see cref="CommandMessage.ListId"/>, the position (<see cref="CommandMessage.Argument"/>), the
    /// song's key (<see cref="CommandMessage.Uid"/>) and <see cref="CommandMessage.How"/>.
    /// </summary>
    PlayFromList = 12,
    /// <summary>Like the song playing (u32 1) or not (0).</summary>
    Like = 13,
    /// <summary>Not for me (u32 1: marked, the next song plays; 0: undone).</summary>
    NotForMe = 14,
    /// <summary>Remove a queued song: u32 queue index and <c>str</c> uid, as <see cref="PlayQueued"/>; never the song playing.</summary>
    RemoveQueued = 15,
    /// <summary>Clear the queue after the song playing (no argument).</summary>
    ClearQueue = 16,
    /// <summary>Sing on (u32 1) or off (0).</summary>
    Sing = 17,
    /// <summary>Sing's level, u32 0–100 (0 the voice out, 100 the whole song).</summary>
    SingLevel = 18,
    /// <summary>Sing's key, i32 semitones −6…+6.</summary>
    SingKey = 19,
    /// <summary>The lyrics' offset for this song, i32 ms ±120000 (positive shows them earlier).</summary>
    LyricsOffset = 20,
}

/// <summary>COMMAND 12's "how".</summary>
public enum PlayHow : byte
{
    /// <summary>Play the list from this song, as tapping it in that screen does.</summary>
    PlayList = 0,
    /// <summary>Play this song next.</summary>
    PlayNext = 1,
    /// <summary>Add it to the end of the queue.</summary>
    AddToQueue = 2,
    /// <summary>Shuffle the whole list, as its Shuffle button does (position 0, empty key; the phone loads it first if needed).</summary>
    ShuffleList = 3,
}

public static class ProtocolConstants
{
    public const ushort Version = 1;
    public const int HeaderSize = 5;
    /// <summary>The largest payload a sender may produce.</summary>
    public const int MaxPayload = 4 * 1024 * 1024;
    /// <summary>A length above this means the byte stream is broken; the receiver closes the connection.</summary>
    public const int BrokenPayload = 8 * 1024 * 1024;
    /// <summary>The most PCM bytes one JOB_AUDIO or JOB_STEM carries.</summary>
    public const int MaxJobPcm = 1024 * 1024;
    public const int TcpPort = 47820;
    public static readonly Guid ServiceUuid = new("b8f1d1a4-5e3c-4c0e-9a3b-7d2f6c41e9a7");
    public const string ServiceName = "Prismatica Audio Bridge";
    /// <summary>The phone's doorbell (RFCOMM): the PC connecting there and hanging up has the phone connect now.</summary>
    public static readonly Guid DoorbellUuid = new("b8f1d1a4-5e3c-4c0e-9a3b-7d2f6c41e9a8");
    public static ReadOnlySpan<byte> Magic => "PRSM"u8;
}

/// <summary>Base of every protocol message.</summary>
public abstract record BridgeMessage
{
    public abstract MessageType Type { get; }
}

public sealed record HelloMessage(ushort Version, ushort Flags, string PhoneName, string AppVersion) : BridgeMessage
{
    public override MessageType Type => MessageType.Hello;
}

public sealed record WelcomeMessage(ushort Version, ushort Flags, uint MaxBufferMs, string PcName, string AppVersion) : BridgeMessage
{
    public override MessageType Type => MessageType.Welcome;
}

public sealed record ByeMessage(ByeReason Reason, string Message) : BridgeMessage
{
    public override MessageType Type => MessageType.Bye;
}

public sealed record PingMessage(ulong Token) : BridgeMessage
{
    public override MessageType Type => MessageType.Ping;
}

public sealed record LogMessage(string Text) : BridgeMessage
{
    public override MessageType Type => MessageType.Log;
}

public sealed record PongMessage(ulong Token) : BridgeMessage
{
    public override MessageType Type => MessageType.Pong;
}

/// <summary>
/// NOW_PLAYING: an empty <see cref="Title"/> means nothing is playing. <see cref="DurationMs"/> 0 is unknown or live;
/// <see cref="PositionMs"/> is the position when the phone sent it (it moves on by itself while playing).
/// </summary>
public sealed record NowPlayingMessage(
    string Title,
    string Artist,
    string Album,
    NowPlayingFlags Flags,
    RepeatMode Repeat,
    uint DurationMs,
    uint PositionMs,
    /// <summary>The song's id (for LYRICS_REQUEST); added later, "" from a phone that doesn't send it.</summary>
    string SongId = "",
    /// <summary>Like, Not for me, Sing and the lyrics' offset (added later; null from an older phone).</summary>
    NowPlayingExtra? Extra = null) : BridgeMessage
{
    public override MessageType Type => MessageType.NowPlaying;

    public bool Liked => Extra?.Flags.HasFlag(SongFlags.Liked) == true;
    public bool NotForMe => Extra?.Flags.HasFlag(SongFlags.NotForMe) == true;
    public bool SingOn => Extra?.Flags.HasFlag(SongFlags.SingOn) == true;
    public bool SingAvailable => Extra?.Flags.HasFlag(SongFlags.SingAvailable) == true;

    public bool IsPlaying => (Flags & NowPlayingFlags.Playing) != 0;
    public bool Shuffle => (Flags & NowPlayingFlags.Shuffle) != 0;
    public bool HasNext => (Flags & NowPlayingFlags.HasNext) != 0;
    public bool HasPrevious => (Flags & NowPlayingFlags.HasPrevious) != 0;
    public bool IsEmpty => Title.Length == 0;
}

/// <summary>
/// COMMAND. <see cref="Argument"/> is sent only for the commands that take one: <see cref="BridgeCommand.SeekTo"/>
/// (u32 position ms, clamped to 0..u32 max), <see cref="BridgeCommand.SeekBy"/> (i32 ms, clamped) and
/// <see cref="BridgeCommand.PlayQueued"/> (u32 queue index, then <see cref="Uid"/> as <c>str</c>) and
/// <see cref="BridgeCommand.MoveQueued"/> (u32 index and <c>str</c> uid of the song, then u32 <see cref="TargetIndex"/>
/// and <c>str</c> <see cref="TargetUid"/> of the song whose place it takes) and <see cref="BridgeCommand.PlayFromList"/>
/// (<c>str</c> <see cref="ListId"/>, u32 position, <c>str</c> key in <see cref="Uid"/>, u8 <see cref="How"/>);
/// otherwise 0 and "".
/// </summary>
public sealed record CommandMessage(
    BridgeCommand Command,
    long Argument = 0,
    string Uid = "",
    long TargetIndex = 0,
    string TargetUid = "",
    string ListId = "",
    PlayHow How = PlayHow.PlayList) : BridgeMessage
{
    public override MessageType Type => MessageType.Command;

    public static bool TakesArgument(BridgeCommand command) =>
        command is BridgeCommand.SeekTo or BridgeCommand.SeekBy or BridgeCommand.PlayQueued or BridgeCommand.MoveQueued
            or BridgeCommand.PlayFromList or BridgeCommand.Like or BridgeCommand.NotForMe or BridgeCommand.RemoveQueued
            or BridgeCommand.Sing or BridgeCommand.SingLevel or BridgeCommand.SingKey or BridgeCommand.LyricsOffset;

    /// <summary>The commands whose argument goes as a u32 (the others with one: i32, or as their own layout).</summary>
    public static bool UnsignedArgument(BridgeCommand command) =>
        command is BridgeCommand.SeekTo or BridgeCommand.PlayQueued or BridgeCommand.MoveQueued or BridgeCommand.Like
            or BridgeCommand.NotForMe or BridgeCommand.RemoveQueued or BridgeCommand.Sing or BridgeCommand.SingLevel;

    /// <summary>The commands whose argument goes as an i32.</summary>
    public static bool SignedArgument(BridgeCommand command) =>
        command is BridgeCommand.SeekBy or BridgeCommand.SingKey or BridgeCommand.LyricsOffset;

    /// <summary>The commands with a uid after the index.</summary>
    public static bool TakesUid(BridgeCommand command) =>
        command is BridgeCommand.PlayQueued or BridgeCommand.MoveQueued or BridgeCommand.RemoveQueued;
}

// ---- Lists, search and lyrics (docs/pc-bridge.md, "Lists, search and lyrics on the PC") ----

/// <summary>LISTS' kind byte.</summary>
public enum ListKind : byte
{
    LibrarySongs = 1,
    Downloads = 2,
    LocalFiles = 3,
    Playlist = 4,
    SearchResults = 5,
    /// <summary>A page opened from search (OPEN): one at a time, replaced by the next.</summary>
    OpenedPage = 6,
    /// <summary>A pill of Library (lib:playlists, lib:songs, lib:albums, lib:artists, lib:history): one tab, these its pills.</summary>
    LibraryPill = 7,
    /// <summary>
    /// <c>add:targets</c>: the playlists a song can be added to (Add to playlist's menu), not shown as a tab.
    /// </summary>
    AddTargets = 9,
    /// <summary>A section of Home (home:made_for_you, home:quick_picks; those shown, in the phone's order).</summary>
    HomeSection = 8,
}

/// <summary>One of search's pills (LISTS): its id (sent back in SEARCH) and the label the phone shows.</summary>
public readonly record struct SearchPill(string Id, string Label);

/// <summary>One list of LISTS. <see cref="Count"/> is a hint (<see cref="UnknownCount"/>: not known yet); LIST_INFO has the truth.</summary>
public readonly record struct ListEntry(string Id, ListKind Kind, string Title, uint Count)
{
    public const uint UnknownCount = 0xFFFFFFFF;
}

/// <summary>
/// LISTS: the lists the PC can show as tabs, in the app's order. <see cref="Pills"/>: search's pills in the
/// listener's order (the first is the one search starts on); null from an older phone that doesn't send them.
/// <see cref="LibraryStart"/>: the Library pill the phone opens on (its setting); null from an older phone.
/// </summary>
public sealed record ListsMessage(uint Version, IReadOnlyList<ListEntry> Lists, IReadOnlyList<SearchPill>? Pills = null,
    string? LibraryStart = null) : BridgeMessage
{
    public override MessageType Type => MessageType.Lists;

    public bool Equals(ListsMessage? other) =>
        other is not null && Version == other.Version && Lists.SequenceEqual(other.Lists) &&
        (Pills is null ? other.Pills is null : other.Pills is not null && Pills.SequenceEqual(other.Pills)) &&
        LibraryStart == other.LibraryStart;

    public override int GetHashCode() => HashCode.Combine(Version, Lists.Count, Pills?.Count ?? -1);
}

/// <summary>LIST_INFO: a list's version (changes when its songs change) and length, for <see cref="Filter"/> ("" the whole list).</summary>
public sealed record ListInfoMessage(string ListId, uint Version, uint Count, string Filter = "") : BridgeMessage
{
    public override MessageType Type => MessageType.ListInfo;
}

[Flags]
public enum ListItemFlags : byte
{
    None = 0,
    Explicit = 1 << 0,
    Downloaded = 1 << 1,
    /// <summary>Not a song but a page that opens (OPEN); what it is: <see cref="ListItem.PageKind"/> (bits 4–6).</summary>
    Page = 1 << 2,
}

/// <summary>What a page row (<see cref="ListItemFlags.Page"/>) opens.</summary>
public enum PageKind : byte
{
    None = 0,
    Album = 1,
    Artist = 2,
    Playlist = 3,
    Podcast = 4,
}

/// <summary>
/// A row of a list: a song (<see cref="Key"/> identifies it in that list, for COMMAND 12) or, with
/// <see cref="ListItemFlags.Page"/>, a page that opens (its key is the page's id, <see cref="Artist"/> what the phone
/// shows under it, no duration).
/// </summary>
public readonly record struct ListItem(string Key, string Title, string Artist, uint DurationMs, ListItemFlags Flags)
{
    public bool IsPage => (Flags & ListItemFlags.Page) != 0;

    public PageKind PageKind => IsPage ? (PageKind)(((byte)Flags >> 4) & 0x7) : PageKind.None;

    /// <summary>The flags of a page of <paramref name="kind"/>.</summary>
    public static ListItemFlags PageFlags(PageKind kind) => ListItemFlags.Page | (ListItemFlags)(((byte)kind & 0x7) << 4);
}

/// <summary>LIST_ITEMS: songs at positions <see cref="First"/>.. of a list's version (within <see cref="Filter"/>), at most <see cref="MaxItems"/>.</summary>
public sealed record ListItemsMessage(string ListId, uint Version, uint First, IReadOnlyList<ListItem> Items, string Filter = "") : BridgeMessage
{
    public const int MaxItems = 25;

    public override MessageType Type => MessageType.ListItems;

    public bool Equals(ListItemsMessage? other) =>
        other is not null && ListId == other.ListId && Version == other.Version && First == other.First && Filter == other.Filter &&
        Items.SequenceEqual(other.Items);

    public override int GetHashCode() => HashCode.Combine(ListId, Version, First, Items.Count);
}

/// <summary>
/// LIST_REQUEST: positions of a list the PC wants (<see cref="Version"/> the one it has, 0 none), at most
/// <see cref="MaxCount"/>, of the songs matching <see cref="Filter"/> ("" the whole list).
/// </summary>
public sealed record ListRequestMessage(string ListId, uint Version, uint First, ushort Count, string Filter = "") : BridgeMessage
{
    public const int MaxCount = 100;

    public override MessageType Type => MessageType.ListRequest;
}

/// <summary>
/// SEARCH: <see cref="QueryId"/> grows with each search; an empty <see cref="Query"/> clears. <see cref="Pill"/>: the
/// pill to search with (null: not sent, as to an older phone, which searches songs).
/// </summary>
public sealed record SearchMessage(uint QueryId, string Query, string? Pill = null) : BridgeMessage
{
    public override MessageType Type => MessageType.Search;
}

/// <summary>OPEN: the page at <see cref="Position"/> of a list (a row with <see cref="ListItemFlags.Page"/>) is opened.</summary>
public sealed record OpenMessage(string ListId, uint Position, string Key) : BridgeMessage
{
    public override MessageType Type => MessageType.Open;
}

/// <summary>LYRICS_REQUEST: lyrics for <see cref="SongId"/> ("" the song playing; <see cref="Stop"/>: lyrics hidden, send none).</summary>
public sealed record LyricsRequestMessage(string SongId) : BridgeMessage
{
    public const string Stop = "-";

    public override MessageType Type => MessageType.LyricsRequest;
}

public enum LyricsKind : byte
{
    None = 0,
    Plain = 1,
    SyncedByLine = 2,
    SyncedByWord = 3,
}

[Flags]
public enum LyricLineFlags : byte
{
    None = 0,
    /// <summary>A gap between parts (an instrumental break).</summary>
    Gap = 1 << 0,
    /// <summary>Sung on the other side (a duet's other voice).</summary>
    OtherSide = 1 << 1,
}

/// <summary>
/// A part of a word with its own times: a syllable or character, as Prismatica fills Japanese or Chinese lyrics.
/// <see cref="Length"/> is in UTF-16 units of the word's text; a word's parts cover its text exactly, in order.
/// </summary>
public readonly record struct LyricPart(uint StartMs, uint EndMs, ushort Length);

/// <summary>A word with its times (ms, before the offset), and its parts when it is timed in parts (else null).</summary>
public readonly record struct LyricWord(uint StartMs, uint EndMs, string Text)
{
    public IReadOnlyList<LyricPart>? Parts { get; init; }

    public bool Equals(LyricWord other) =>
        StartMs == other.StartMs && EndMs == other.EndMs && Text == other.Text &&
        (Parts is null ? other.Parts is null : other.Parts is not null && Parts.SequenceEqual(other.Parts));

    public override int GetHashCode() => HashCode.Combine(StartMs, EndMs, Text, Parts?.Count ?? -1);

    /// <summary>Whether parts cover the text exactly (at least one, lengths adding up to its length).</summary>
    public static bool PartsFit(string text, IReadOnlyList<LyricPart> parts) =>
        parts.Count > 0 && parts.Sum(p => p.Length) == text.Length;
}

/// <summary>A line: its times, text, flags, its words (synced by word) and background words (the backing vocals).</summary>
public sealed record LyricLine(uint StartMs, uint EndMs, string Text, LyricLineFlags Flags, IReadOnlyList<LyricWord> Words, IReadOnlyList<LyricWord> Background)
{
    public bool Equals(LyricLine? other) =>
        other is not null && StartMs == other.StartMs && EndMs == other.EndMs && Text == other.Text && Flags == other.Flags &&
        Words.SequenceEqual(other.Words) && Background.SequenceEqual(other.Background);

    public override int GetHashCode() => HashCode.Combine(StartMs, EndMs, Text);
}

/// <summary>How the phone shows romanization (LYRICS_EXTRA).</summary>
public enum RomanizationMode : byte
{
    None = 0,
    /// <summary>The romanized line shown beside the line (under it, or over it with <see cref="LyricsExtraMessage.Over"/>).</summary>
    Beside = 1,
    /// <summary>The romanized line shown instead of it (then no furigana).</summary>
    Instead = 2,
}

/// <summary>A line's romanization: its text and words (timed as the original's: they're sung as it is).</summary>
public sealed record RomanizedLine(ushort Line, string Text, IReadOnlyList<LyricWord> Words, IReadOnlyList<LyricWord> Background)
{
    public bool Equals(RomanizedLine? other) =>
        other is not null && Line == other.Line && Text == other.Text && Words.SequenceEqual(other.Words) && Background.SequenceEqual(other.Background);

    public override int GetHashCode() => HashCode.Combine(Line, Text);
}

/// <summary>A reading over the characters [<see cref="Start"/>, <see cref="End"/>) of a line's text as LYRICS sent it (a kanji run).</summary>
public readonly record struct FuriganaSpan(ushort Start, ushort End, string Reading);

/// <summary>The furigana of one line.</summary>
public sealed record FuriganaLine(ushort Line, IReadOnlyList<FuriganaSpan> Spans)
{
    public bool Equals(FuriganaLine? other) => other is not null && Line == other.Line && Spans.SequenceEqual(other.Spans);

    public override int GetHashCode() => HashCode.Combine(Line, Spans.Count);
}

/// <summary>
/// LYRICS_EXTRA: romanization (how it's shown, and per line its text and words) and furigana (per line, readings over
/// character ranges), worked out by the phone as it shows them, for <see cref="SongId"/>'s lyrics.
/// </summary>
public sealed record LyricsExtraMessage(
    string SongId,
    RomanizationMode Mode,
    bool Over,
    IReadOnlyList<RomanizedLine> Romanized,
    IReadOnlyList<FuriganaLine> Furigana,
    /// <summary>Each line's translation (added later; null from a phone that doesn't send them), shown as the romanization is.</summary>
    IReadOnlyList<TranslatedLine>? Translations = null) : BridgeMessage
{
    public override MessageType Type => MessageType.LyricsExtra;

    public bool Equals(LyricsExtraMessage? other) =>
        other is not null && SongId == other.SongId && Mode == other.Mode && Over == other.Over &&
        Romanized.SequenceEqual(other.Romanized) && Furigana.SequenceEqual(other.Furigana) &&
        (Translations is null ? other.Translations is null : other.Translations is not null && Translations.SequenceEqual(other.Translations));

    /// <summary>Line <paramref name="line"/>'s translation, or null.</summary>
    public string? TranslationOf(int line) => Translations?.FirstOrDefault(t => t.Line == line)?.Text;

    public override int GetHashCode() => HashCode.Combine(SongId, Mode, Romanized.Count, Furigana.Count);

    public RomanizedLine? RomanizedOf(int line) => Romanized.FirstOrDefault(r => r.Line == line);

    public IReadOnlyList<FuriganaSpan> FuriganaOf(int line) =>
        Furigana.FirstOrDefault(f => f.Line == line)?.Spans ?? Array.Empty<FuriganaSpan>();
}

/// <summary>LYRICS: <see cref="OffsetMs"/> (the listener's lyric shift) is added to every line and word time.</summary>
public sealed record LyricsMessage(string SongId, LyricsKind Kind, string Source, int OffsetMs, IReadOnlyList<LyricLine> Lines) : BridgeMessage
{
    public override MessageType Type => MessageType.Lyrics;

    public bool Equals(LyricsMessage? other) =>
        other is not null && SongId == other.SongId && Kind == other.Kind && Source == other.Source && OffsetMs == other.OffsetMs &&
        Lines.SequenceEqual(other.Lines);

    public override int GetHashCode() => HashCode.Combine(SongId, Kind, Lines.Count);
}

/// <summary>QUEUE: <see cref="Current"/> is <see cref="NoCurrent"/> when nothing plays.</summary>
public sealed record QueueMessage(uint Version, uint Count, uint Current) : BridgeMessage
{
    public const uint NoCurrent = 0xFFFFFFFF;

    public override MessageType Type => MessageType.Queue;
}

/// <summary>One song of the queue. <see cref="Uid"/> is stable while it stays queued; <see cref="QueueIndex"/> is the phone's own, for COMMAND 10.</summary>
public readonly record struct QueueItem(string Uid, uint QueueIndex, string Title, string Artist, uint DurationMs);

/// <summary>QUEUE_ITEMS: the songs at positions <see cref="First"/>.. of queue <see cref="Version"/>, at most <see cref="MaxItems"/>.</summary>
public sealed record QueueItemsMessage(uint Version, uint First, IReadOnlyList<QueueItem> Items) : BridgeMessage
{
    public const int MaxItems = 25;

    public override MessageType Type => MessageType.QueueItems;

    public bool Equals(QueueItemsMessage? other) =>
        other is not null && Version == other.Version && First == other.First && Items.SequenceEqual(other.Items);

    public override int GetHashCode() => HashCode.Combine(Version, First, Items.Count);
}

/// <summary>QUEUE_REQUEST: the PC wants positions <see cref="First"/>.. (<see cref="Count"/> of them, at most <see cref="MaxCount"/>).</summary>
public sealed record QueueRequestMessage(uint Version, uint First, ushort Count) : BridgeMessage
{
    public const int MaxCount = 100;

    public override MessageType Type => MessageType.QueueRequest;
}

public sealed record OutputMessage(string DeviceName, uint SampleRate, ushort Channels, ushort BitsPerSample) : BridgeMessage
{
    public override MessageType Type => MessageType.Output;
}

public sealed record StreamOpenMessage(
    uint StreamId,
    StreamCodec Codec,
    uint SampleRate,
    byte Channels,
    byte BitsPerSample,
    uint ChannelMask,
    uint StartThresholdMs,
    float InitialGain,
    /// <summary>Opus only: decoded frames to drop at the stream's start (the encoder's look-ahead). Not sent for FLAC.</summary>
    uint PreSkip = 0) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamOpen;
}

/// <summary>
/// STREAM_AUDIO: after the stream id, first frame and frame count, the codec's payload in <see cref="Frame"/>: exactly
/// one FLAC frame, or for Opus the packet list (<see cref="OpusPayload"/>).
/// </summary>
public sealed record StreamAudioMessage(uint StreamId, ulong FirstFrame, uint FrameCount, ReadOnlyMemory<byte> Frame) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamAudio;
}

public sealed record StreamPlayMessage(uint StreamId) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamPlay;
}

public sealed record StreamPauseMessage(uint StreamId) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamPause;
}

public sealed record StreamGainMessage(uint StreamId, float Gain) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamGain;
}

public sealed record StreamDrainMessage(uint StreamId) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamDrain;
}

public sealed record StreamCloseMessage(uint StreamId) : BridgeMessage
{
    public override MessageType Type => MessageType.StreamClose;
}

public readonly record struct StreamStatusEntry(uint StreamId, ulong PlayedFrames, ulong ReceivedFrames, StreamState State, uint Underruns);

public sealed record StatusMessage(IReadOnlyList<StreamStatusEntry> Streams) : BridgeMessage
{
    public override MessageType Type => MessageType.Status;

    public bool Equals(StatusMessage? other) => other is not null && Streams.SequenceEqual(other.Streams);

    public override int GetHashCode() => Streams.Count;
}

/// <summary>A message of a type this version doesn't know. Receivers skip it.</summary>
public sealed record UnknownMessage(byte RawType, ReadOnlyMemory<byte> Payload) : BridgeMessage
{
    public override MessageType Type => (MessageType)RawType;
}

/// <summary>The byte stream violates the protocol: the connection must be closed.</summary>
public sealed class ProtocolException : Exception
{
    public ProtocolException(string message) : base(message) { }
    public ProtocolException(string message, Exception inner) : base(message, inner) { }
}

// ---- Song actions, notices, lyrics sources, covers (docs/pc-bridge.md 0x39–0x3E) ----

/// <summary>A line's translation (LYRICS_EXTRA, added later).</summary>
public sealed record TranslatedLine(ushort Line, string Text);

/// <summary>SONG_ACTION's action: as in Prismatica's song menu.</summary>
public enum SongAction : byte
{
    StartRadio = 1,
    GoToArtist = 2,
    GoToAlbum = 3,
    MoreFromArtist = 4,
    MoreFromAlbum = 5,
    PlaylistsWithSong = 6,
    /// <summary>Argument: a playlist id from the list <c>add:targets</c>.</summary>
    AddToPlaylist = 7,
    /// <summary>Argument: the new playlist's name.</summary>
    AddToNewPlaylist = 8,
    /// <summary>SONG_ACTIONS only: the songs play next.</summary>
    PlayNext = 9,
    /// <summary>SONG_ACTIONS only: the songs go to the end of the queue.</summary>
    AddToQueue = 10,
    /// <summary>SONG_ACTIONS only: time the songs' lyrics word by word. Argument: <see cref="SongActionsMessage.SyncAll"/> or <see cref="SongActionsMessage.SyncUnsynced"/>.</summary>
    SyncLyrics = 11,
    /// <summary>SONG_ACTIONS only, in the queue: the songs leave it (never the one playing).</summary>
    RemoveFromQueue = 12,
}

/// <summary>One song of a SONG_ACTIONS: its position and key in the list (in the queue: its queue index and uid).</summary>
public readonly record struct SongRef(uint Position, string Key);

/// <summary>SONG_ACTIONS: one action for several songs of one list (or the queue), picked together on the PC.</summary>
public sealed record SongActionsMessage(string ListId, SongAction Action, string Argument, IReadOnlyList<SongRef> Songs) : BridgeMessage
{
    /// <summary>Sync lyrics: every song with lyrics.</summary>
    public const string SyncAll = "all";
    /// <summary>Sync lyrics: only songs whose lyrics aren't already timed word by word.</summary>
    public const string SyncUnsynced = "unsynced";

    public override MessageType Type => MessageType.SongActions;

    public bool Equals(SongActionsMessage? other) =>
        other is not null && ListId == other.ListId && Action == other.Action && Argument == other.Argument && Songs.SequenceEqual(other.Songs);

    public override int GetHashCode() => HashCode.Combine(ListId, Action, Songs.Count);
}

/// <summary>
/// SONG_ACTION: <see cref="ListId"/> a list's id, <see cref="SongActionMessage.QueueListId"/> for a queued song (position
/// its queue index, key its uid) or <see cref="SongActionMessage.NowListId"/> for the song playing (key empty).
/// </summary>
public sealed record SongActionMessage(string ListId, uint Position, string Key, SongAction Action, string Argument = "") : BridgeMessage
{
    public const string QueueListId = "queue";
    public const string NowListId = "now";

    public override MessageType Type => MessageType.SongAction;
}

/// <summary>NOTICE: a short message for the listener, shown for a few seconds.</summary>
public sealed record NoticeMessage(string Text) : BridgeMessage
{
    public override MessageType Type => MessageType.Notice;
}

/// <summary>LYRICS_SOURCES_REQUEST: look for a song's lyrics in each source (empty song id: the song playing).</summary>
public sealed record LyricsSourcesRequestMessage(string SongId) : BridgeMessage
{
    public override MessageType Type => MessageType.LyricsSourcesRequest;
}

/// <summary>What a lyrics source has for a song (LYRICS_SOURCES).</summary>
public enum LyricsSourceState : byte
{
    NotLooked = 0,
    Looking = 1,
    Nothing = 2,
    Plain = 3,
    SyncedByLine = 4,
    SyncedByWord = 5,
}

/// <summary>One source in LYRICS_SOURCES.</summary>
public readonly record struct LyricsSourceEntry(string Id, string Name, LyricsSourceState State, bool Censored);

/// <summary>LYRICS_SOURCES: each source's state for <see cref="SongId"/>, in the listener's order; <see cref="Shown"/> the one shown ("" none).</summary>
public sealed record LyricsSourcesMessage(string SongId, string Shown, IReadOnlyList<LyricsSourceEntry> Sources) : BridgeMessage
{
    public override MessageType Type => MessageType.LyricsSources;

    public bool Equals(LyricsSourcesMessage? other) =>
        other is not null && SongId == other.SongId && Shown == other.Shown && Sources.SequenceEqual(other.Sources);

    public override int GetHashCode() => HashCode.Combine(SongId, Shown, Sources.Count);
}

/// <summary>LYRICS_SOURCE: these lyrics for the song from now on.</summary>
public sealed record LyricsSourceMessage(string SongId, string SourceId) : BridgeMessage
{
    public override MessageType Type => MessageType.LyricsSource;
}

/// <summary>COVER: a song's cover, a square JPEG of at most 256 px; empty: no cover.</summary>
public sealed record CoverMessage(string SongId, ReadOnlyMemory<byte> Jpeg) : BridgeMessage
{
    public override MessageType Type => MessageType.Cover;

    public bool HasCover => Jpeg.Length > 0;

    public bool Equals(CoverMessage? other) => other is not null && SongId == other.SongId && Jpeg.Span.SequenceEqual(other.Jpeg.Span);

    public override int GetHashCode() => HashCode.Combine(SongId, Jpeg.Length);
}

/// <summary>ENGINE's state: the PC's lyrics engine ("Lyrics enhancement on the PC").</summary>
public enum EngineState : byte
{
    NotSetUp = 0,
    SettingUp = 1,
    Starting = 2,
    Ready = 3,
    Failed = 4,
}

/// <summary>What the engine does (ENGINE), only while ready.</summary>
[Flags]
public enum EngineAbilities : byte
{
    None = 0,
    Separate = 1,
    Align = 2,
}

/// <summary>ENGINE: the PC's lyrics engine, its models' versions and a line for the listener.</summary>
public sealed record EngineMessage(EngineState State, EngineAbilities Abilities, string SeparatorVersion, string AlignerVersion, string Detail) : BridgeMessage
{
    public override MessageType Type => MessageType.Engine;
}

public enum JobKind : byte
{
    Separate = 1,
    Align = 2,
}

/// <summary>One piece of an alignment: the part of the song (ms) and the units sung in it.</summary>
public sealed record AlignPiece(uint FromMs, uint ToMs, IReadOnlyList<string> Units)
{
    public bool Equals(AlignPiece? other) => other is not null && FromMs == other.FromMs && ToMs == other.ToMs && Units.SequenceEqual(other.Units);

    public override int GetHashCode() => HashCode.Combine(FromMs, ToMs, Units.Count);
}

/// <summary>JOB: a separation or alignment; its audio (16-bit PCM) follows in JOB_AUDIO.</summary>
public sealed record JobMessage(uint JobId, JobKind Kind, uint SampleRate, byte Channels, ulong Frames, IReadOnlyList<AlignPiece> Pieces, string Title = "") : BridgeMessage
{
    public override MessageType Type => MessageType.Job;

    public bool Equals(JobMessage? other) =>
        other is not null && JobId == other.JobId && Kind == other.Kind && SampleRate == other.SampleRate &&
        Channels == other.Channels && Frames == other.Frames && Pieces.SequenceEqual(other.Pieces) && Title == other.Title;

    public override int GetHashCode() => HashCode.Combine(JobId, Kind, Frames);
}

/// <summary>JOB_AUDIO: a job's audio from a frame on, 16-bit little-endian interleaved PCM.</summary>
public sealed record JobAudioMessage(uint JobId, ulong FirstFrame, ReadOnlyMemory<byte> Pcm) : BridgeMessage
{
    public override MessageType Type => MessageType.JobAudio;

    public bool Equals(JobAudioMessage? other) => other is not null && JobId == other.JobId && FirstFrame == other.FirstFrame && Pcm.Span.SequenceEqual(other.Pcm.Span);

    public override int GetHashCode() => HashCode.Combine(JobId, FirstFrame, Pcm.Length);
}

/// <summary>JOB_CANCEL: stop a job.</summary>
public sealed record JobCancelMessage(uint JobId) : BridgeMessage
{
    public override MessageType Type => MessageType.JobCancel;
}

public enum JobStage : byte
{
    WaitingForEngine = 1,
    Working = 2,
    Sending = 3,
}

/// <summary>JOB_PROGRESS: how far a job is within its stage (0–1).</summary>
public sealed record JobProgressMessage(uint JobId, JobStage Stage, float Progress) : BridgeMessage
{
    public override MessageType Type => MessageType.JobProgress;
}

public enum JobStemKind : byte
{
    Vocals = 1,
    Instrumental = 2,
}

/// <summary>JOB_STEM: part of a separated stem from a frame on, 16-bit PCM at the job's rate and channels.</summary>
public sealed record JobStemMessage(uint JobId, JobStemKind Stem, ulong FirstFrame, ReadOnlyMemory<byte> Pcm) : BridgeMessage
{
    public override MessageType Type => MessageType.JobStem;

    public bool Equals(JobStemMessage? other) =>
        other is not null && JobId == other.JobId && Stem == other.Stem && FirstFrame == other.FirstFrame && Pcm.Span.SequenceEqual(other.Pcm.Span);

    public override int GetHashCode() => HashCode.Combine(JobId, Stem, FirstFrame, Pcm.Length);
}

/// <summary>A unit's time in song ms.</summary>
public readonly record struct UnitTime(uint StartMs, uint EndMs);

/// <summary>
/// One piece's alignment: the model's confidence and a time per unit, and (added later) how sure it was of each unit,
/// 0–255 for 0–1; null when not sent.
/// </summary>
public sealed record AlignedPiece(float Confidence, IReadOnlyList<UnitTime> Times, IReadOnlyList<byte>? Certainty = null)
{
    public bool Equals(AlignedPiece? other) =>
        other is not null && Confidence.Equals(other.Confidence) && Times.SequenceEqual(other.Times) &&
        (Certainty ?? Array.Empty<byte>()).SequenceEqual(other.Certainty ?? Array.Empty<byte>());

    public override int GetHashCode() => HashCode.Combine(Confidence, Times.Count);
}

/// <summary>JOB_ALIGNED: an alignment's times, piece by piece as the JOB had them.</summary>
public sealed record JobAlignedMessage(uint JobId, IReadOnlyList<AlignedPiece> Pieces) : BridgeMessage
{
    public override MessageType Type => MessageType.JobAligned;

    public bool Equals(JobAlignedMessage? other) => other is not null && JobId == other.JobId && Pieces.SequenceEqual(other.Pieces);

    public override int GetHashCode() => HashCode.Combine(JobId, Pieces.Count);
}

public enum JobResult : byte
{
    Done = 0,
    Failed = 1,
    Cancelled = 2,
    NoEngine = 3,
}

/// <summary>
/// ENHANCE_STATUS: what the phone's enhancement queue is doing: the song and the job's kind (0 none, 1 lyrics, 2 vocals,
/// 3 instrumental), the step in words, how far (negative: unknown), the run's jobs done and in all, and what's being got
/// ready before jobs are queued (a batch's lyrics being looked at).
/// </summary>
public sealed record EnhanceStatusMessage(string Song, byte Kind, string Step, float Progress, ushort Done, ushort Total, string Note, bool Paused = false) : BridgeMessage
{
    public override MessageType Type => MessageType.EnhanceStatus;

    /// <summary>Nothing under way (nor waiting, paused).</summary>
    public bool Idle => Kind == 0 && Note.Length == 0 && !Paused;

    /// <summary>Jobs still to do (the one running among them).</summary>
    public int Left => Math.Max(0, Total - Done);

    /// <summary>The window's line: "Phone: separating vocals (3 of 20): Song — Artist, sending the song to the PC".</summary>
    public string Describe()
    {
        if (Kind == 0)
        {
            if (Note.Length > 0) return $"Phone: {Note}";
            return Paused ? $"Phone: paused, {Left} {(Left == 1 ? "job" : "jobs")} waiting" : "";
        }
        if (Paused) return $"Phone: pausing after this job ({Song})";
        string what = Kind switch { 1 => "syncing lyrics", 2 => "separating vocals", 3 => "making an instrumental", _ => "enhancing" };
        string count = Total > 1 ? $" ({Math.Min(Done + 1, (int)Total)} of {Total})" : "";
        string step = Step.Length > 0 ? $", {Step}" : "";
        string pct = Progress >= 0 ? $" {Progress:0%}" : "";
        return $"Phone: {what}{count}: {Song}{step}{pct}";
    }
}

public enum EnhanceControl : byte
{
    Pause = 1,
    Resume = 2,
    /// <summary>Everything queued, and the job running (stopped where it is).</summary>
    Cancel = 3,
}

/// <summary>ENHANCE_CONTROL: the PC's Pause, Resume or Cancel for the phone's enhancement queue.</summary>
public sealed record EnhanceControlMessage(EnhanceControl Control) : BridgeMessage
{
    public override MessageType Type => MessageType.EnhanceControl;
}

/// <summary>JOB_DONE: the last message of a job.</summary>
public sealed record JobDoneMessage(uint JobId, JobResult Result, string Message) : BridgeMessage
{
    public override MessageType Type => MessageType.JobDone;
}
