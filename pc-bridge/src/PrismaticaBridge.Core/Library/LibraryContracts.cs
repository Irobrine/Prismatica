using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Core.Library;

// The contracts the library packages share (docs/pc-library-sync.md, "Work packages"): the store (package 1), the
// decoder (2), the render pipeline (4) and the player's backend (7). Interfaces only: each package implements its own,
// and tests use fakes.

/// <summary>Where a stored form's file is.</summary>
public enum FormState : byte
{
    /// <summary>Coming in: the <c>.part</c> file holds <see cref="StoredForm.Received"/> bytes.</summary>
    Partial = 0,
    /// <summary>Whole, its SHA-256 checked, decoded at both ends and its offset measured.</summary>
    Complete = 1,
    /// <summary>Whole, but the PC can't decode it (or can't place its frame 0): it plays inline.</summary>
    Undecodable = 2,
}

/// <summary>
/// A song as the store keeps it (table <c>songs</c>): its details from LIB_SONG, the form heard, and when it left every
/// synced list (null: it's in one).
/// </summary>
public sealed record StoredSong(
    string SongId,
    string FormId,
    string Title,
    IReadOnlyList<LibArtist> Artists,
    string Album,
    string AlbumId,
    uint DurationMs,
    LibSongFlags Flags,
    uint DetailsRevision,
    float Lufs,
    float PeakDb,
    byte LoudnessSource,
    DateTimeOffset? RemovedAt);

/// <summary>
/// A form's file (table <c>forms</c>): where it is, what it is, its keys (a full SHA-256 for integrity, the port of
/// <c>EnhanceKeys.fingerprint</c> for the phone's caches), what the decoder makes of it, and how much of it is in.
/// </summary>
public sealed record StoredForm(
    string FormId,
    string Path,
    string Mime,
    ulong Size,
    ReadOnlyMemory<byte> Sha256,
    string Fingerprint,
    uint SampleRate,
    byte Channels,
    ulong Frames,
    /// <summary>Frames to drop (positive) or pad (negative) after FFmpeg's frame 0 to land on ExoPlayer's.</summary>
    long DecoderOffset,
    FormState State,
    ulong Received);

/// <summary>
/// A song's lyrics as LIB_LYRICS brought them (table <c>lyrics</c>): the LYRICS and LYRICS_EXTRA bodies kept as bytes
/// (parse them with <see cref="MessageCodec.Decode"/> under types 0x36 and 0x38), and what to time.
/// </summary>
public sealed record StoredLyrics(
    string SongId,
    string LyricsHash,
    string AudioKey,
    string Language,
    ReadOnlyMemory<byte> DisplayBody,
    ReadOnlyMemory<byte> ExtraBody,
    uint PlanHash,
    IReadOnlyList<LibPlanPiece> Plan,
    LibAlignWants Wants);

/// <summary>The library's figures for LIBRARY.</summary>
public readonly record struct LibraryUsage(ulong BytesUsed, ulong BytesFree, ulong Cap, uint SongsHeld, uint InventoryRevision, uint ResultsWaiting);

/// <summary>
/// A form's separated vocals the phone hasn't fetched yet (LIB_STEM_OFFER): whose song, at what rate, how long (16-bit
/// stereo: 4 bytes a frame) and where the file is.
/// </summary>
public sealed record StemToSend(string SongId, string FormId, uint Rate, byte Channels, ulong Frames, ulong Bytes, string Path);

/// <summary>What the connected phone still has to fetch: timed lyrics waiting, and sets of vocals not yet sent.</summary>
public readonly record struct LibraryDeliveryPending(uint Results, uint Stems)
{
    public bool Any => Results > 0 || Stems > 0;
}

/// <summary>A page of the inventory for LIB_HAVE: of <see cref="Revision"/>, <see cref="Total"/> entries in all.</summary>
public sealed record InventoryPage(uint Revision, uint Total, uint First, IReadOnlyList<LibHaveEntry> Entries);

/// <summary>
/// The PC's copy of the phone's library (package 1: SQLite under <c>library\</c>). Thread-safe; every write is one
/// transaction, so a crash leaves either all of it or none. The inventory's revision grows with any change the phone
/// would compare against (a song's details, a form completed, lyrics, a result waiting, a removal).
/// </summary>
public interface ILibraryStore : IDisposable
{
    /// <summary>This library's id (a GUID, kept with it): the phone keeps its sync state per id.</summary>
    string LibraryId { get; }

    /// <summary>The folder the library lives in.</summary>
    string Root { get; }

    /// <summary>The most bytes the library may take (the listener's cap, by default 80 % of the free space).</summary>
    ulong Cap { get; set; }

    /// <summary>Raised (on any thread) after a change: LIBRARY and the window follow it.</summary>
    event Action? Changed;

    /// <summary>The figures LIBRARY carries.</summary>
    LibraryUsage Usage();

    /// <summary>Whether <paramref name="bytes"/> more fit under the cap and on the disk.</summary>
    bool HasRoomFor(ulong bytes);

    /// <summary>Entries <paramref name="first"/>.. of the inventory (at most <paramref name="count"/>), in a stable order.</summary>
    InventoryPage Inventory(uint first, int count);

    // ---- Songs and lists

    /// <summary>Adds or updates a song's details (a song that comes back after a removal is no longer removed).</summary>
    void UpsertSong(LibSongMessage song);

    StoredSong? Song(string songId);

    /// <summary>Songs matching every word of <paramref name="query"/> in title, artists or album (FTS5), the best first; removed songs never.</summary>
    IReadOnlyList<StoredSong> Search(string query, int limit);

    /// <summary>Replaces the synced lists (their ids, kinds, titles, order).</summary>
    void ReplaceLists(LibListsMessage lists);

    /// <summary>Replaces one list's songs, once its last LIB_LIST_SONGS part is in.</summary>
    void ReplaceListSongs(string listId, uint revision, IReadOnlyList<string> songIds);

    IReadOnlyList<LibListEntry> Lists();

    /// <summary>A list's song ids in order (removed songs left out).</summary>
    IReadOnlyList<string> ListSongs(string listId);

    /// <summary>Marks songs removed now (hidden at once); their files go after the grace (<see cref="PurgeRemoved"/>).</summary>
    void MarkRemoved(IReadOnlyList<string> songIds, DateTimeOffset now);

    /// <summary>Deletes the files and rows of songs removed before <paramref name="olderThan"/> (30 days); returns how many.</summary>
    int PurgeRemoved(DateTimeOffset olderThan);

    // ---- Forms (the audio files)

    StoredForm? Form(string formId);

    /// <summary>
    /// Starts (or resumes) a form's file from LIB_FILE: the <c>.part</c> path to write and how many bytes it already
    /// holds (the offset LIB_FILE_ACK sends). A different SHA-256 than a kept <c>.part</c>'s starts it again.
    /// </summary>
    StoredForm BeginForm(LibFileMessage file);

    /// <summary>Records bytes written to a form's <c>.part</c> (for resuming after a drop or a restart).</summary>
    void FormReceived(string formId, ulong received);

    /// <summary>The file is whole and checked: renames the <c>.part</c> and records what the decoder found.</summary>
    StoredForm CompleteForm(string formId, string fingerprint, uint sampleRate, byte channels, ulong frames, long decoderOffset, FormState state);

    /// <summary>
    /// Records a whole form's decode check run again (the decoders changed since it was stored): a
    /// <see cref="DecodeCheck.OffsetFound"/> answer makes it <see cref="FormState.Complete"/> with the decoder's figures;
    /// any other answer leaves its state as it was. The inventory's revision grows only when a value changes.
    /// </summary>
    void SetDecodeCheck(string formId, DecodeCheck check, long decoderOffset, uint sampleRate, byte channels, ulong frames);

    /// <summary>Drops a form's <c>.part</c> (a cancelled run, a SHA-256 mismatch).</summary>
    void DropPartial(string formId);

    // ---- Covers, lyrics, sound

    /// <summary>Stores a song's cover (512 px JPEG); an empty one removes it.</summary>
    void SetArt(string songId, ReadOnlyMemory<byte> jpeg);

    /// <summary>The cover's file, or null.</summary>
    string? ArtPath(string songId);

    void UpsertLyrics(LibLyricsMessage lyrics);

    StoredLyrics? Lyrics(string songId);

    /// <summary>Songs whose lyrics want timing and have no result for their current keys (the offline aligner's queue).</summary>
    /// <summary>
    /// Songs whose lyrics still want timing here: whole copyable audio, no result for their keys. With
    /// <paramref name="onlyWithoutWordTiming"/> those already timed word by word are left out.
    /// </summary>
    IReadOnlyList<string> SongsToAlign(int limit, bool onlyWithoutWordTiming = false);

    /// <summary>Stores the phone's sound settings (LIB_SOUND's JSON).</summary>
    void SetSound(string json);

    /// <summary>The phone's sound settings as last sent, or null.</summary>
    string? Sound();

    // ---- Lyrics results (timed on the PC, waiting for the phone)

    /// <summary>Stores a result for the phone (replacing one for the same song and keys).</summary>
    void AddResult(LibResultMessage result);

    /// <summary>The result waiting for <paramref name="songId"/> ("": the next one waiting), or null.</summary>
    LibResultMessage? WaitingResult(string songId);

    /// <summary>The phone answered LIB_RESULT_ACK: the result is delivered (it no longer waits), whatever the phone did with it.</summary>
    void ResultDelivered(string songId, LibResultAckResult answer);
}

/// <summary>
/// One stored file decoded to float PCM (package 2: FFmpeg), at its own rate and channels, sample-accurately: frame 0 is
/// ExoPlayer's frame 0 once <see cref="DecoderOffset"/> is applied (Opus pre-skip, MP4 edit lists and gapless info
/// honoured first). Not thread-safe: one reader at a time.
/// </summary>
public interface IAudioFileDecoder : IDisposable
{
    int SampleRate { get; }
    int Channels { get; }

    /// <summary>The file's length in frames (after the offset), as well as the container tells it.</summary>
    long Frames { get; }

    /// <summary>The offset applied (from the store's form, measured at sync time).</summary>
    long DecoderOffset { get; }

    /// <summary>Moves to <paramref name="frame"/> (the next <see cref="Read"/> starts exactly there).</summary>
    void Seek(long frame);

    /// <summary>
    /// Reads up to <paramref name="frames"/> interleaved frames into <paramref name="destination"/> (at least
    /// frames × <see cref="Channels"/> floats); returns how many, 0 at the end.
    /// </summary>
    int Read(Span<float> destination, int frames);
}

/// <summary>Opens stored files for decoding.</summary>
public interface IAudioFileDecoderFactory
{
    /// <summary>Opens <paramref name="path"/> with <paramref name="decoderOffset"/>; throws when it can't be decoded.</summary>
    IAudioFileDecoder Open(string path, long decoderOffset);
}

/// <summary>
/// One render stream on the PC (package 4, docs/pc-library-sync.md "Render streams"): copy pieces decoded from the
/// store, inline pieces as the phone sent them, the phone's effects at their frames, Sonic, never past the grant.
/// Fed on the connection's reader thread, pulled on the output's thread.
/// </summary>
public interface IRenderPipeline : IDisposable
{
    uint StreamId { get; }
    int SampleRate { get; }
    int Channels { get; }

    /// <summary>From the piece's pre-Sonic frame on, it plays this (until the next piece or <see cref="Drain"/>).</summary>
    void AddPiece(RstreamPieceMessage piece);

    /// <summary>An inline piece's PCM (decoded from STREAM_AUDIO), interleaved, from pre-Sonic frame <paramref name="firstFrame"/>.</summary>
    void AddInline(ulong firstFrame, ReadOnlySpan<float> pcm, int frames);

    /// <summary>Effects from pre-Sonic frame <paramref name="at"/> on (<see cref="LibraryProtocol.Now"/>: now).</summary>
    void ApplyFx(ulong at, IReadOnlyList<RenderFx> fx);

    /// <summary>The phone has produced <paramref name="outputFrames"/> output frames: the most that may be rendered.</summary>
    void Grant(ulong outputFrames);

    /// <summary>No more pieces: pad or trim to the grant, so the frames played reach it exactly.</summary>
    void Drain();

    /// <summary>Output frames granted so far.</summary>
    ulong Granted { get; }

    /// <summary>Output frames rendered so far (never more than <see cref="Granted"/>).</summary>
    ulong Rendered { get; }

    /// <summary>
    /// Renders up to <paramref name="frames"/> output frames into <paramref name="destination"/>, interleaved; returns
    /// how many (fewer when the grant or the decoded audio runs out).
    /// </summary>
    int Render(Span<float> destination, int frames);

    /// <summary>A copy piece can't be played here (form not held, undecodable, no stems for Sing): RSTREAM_MISS goes to the phone.</summary>
    event Action<RstreamMissMessage>? Miss;
}

/// <summary>Opens render pipelines.</summary>
public interface IRenderPipelineFactory
{
    IRenderPipeline Open(RstreamOpenMessage open);
}

/// <summary>
/// What the PC's window plays and shows (package 7, "The player on the PC"): the phone's mirrors while it's connected
/// (<c>PhoneBackend</c>), or the PC's own library and player (<c>LocalBackend</c>). Both give the same snapshots, so the
/// window's tabs, lists, search and lyrics work unchanged. Calls return false when they can't be done now.
/// </summary>
public interface IPlayerBackend
{
    /// <summary>"On this PC", or the phone's name.</summary>
    string Name { get; }

    /// <summary>The PC's own player (not the phone's).</summary>
    bool IsLocal { get; }

    /// <summary>Raised (on any thread) when anything in <see cref="GetSnapshot"/> changed.</summary>
    event Action? Changed;

    /// <summary>The catalog (lists and what's loaded of them), the queue, what's playing, its lyrics and cover.</summary>
    BridgeSnapshot GetSnapshot();

    /// <summary>A playback button (as COMMAND's).</summary>
    bool SendCommand(BridgeCommand command, long argument = 0, string uid = "", long targetIndex = 0, string targetUid = "");

    bool RequestList(string listId, int first, int count);
    bool SetListFilter(string listId, string filter);
    bool OpenPage(string listId, int position, string key);
    bool Search(string query, string? pill = null);
    bool PlayFromList(string listId, int position, string key, PlayHow how);
    bool PlayQueued(uint queueIndex, string uid, int position = -1);
    bool MoveQueued(int from, int to);
    bool RemoveQueued(uint queueIndex, string uid);
    bool RequestQueue(int first, int count);
    bool SongAction(string listId, int position, string key, SongAction action, string argument = "");
    bool SongActions(string listId, SongAction action, string argument, IReadOnlyList<SongRef> songs);

    /// <summary>Lyrics wanted for <paramref name="songId"/> ("" the song playing).</summary>
    bool RequestLyrics(string songId);

    bool StopLyrics();
}
