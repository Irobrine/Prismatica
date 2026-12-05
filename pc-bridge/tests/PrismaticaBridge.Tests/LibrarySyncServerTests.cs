using System.Collections.Concurrent;
using System.Security.Cryptography;
using Microsoft.Data.Sqlite;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Media;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

/// <summary>
/// <see cref="LibrarySyncServer"/> (package 5) against a temp store and a fake link: files (whole, resumed, mismatched,
/// out of order, refused, no room, undecodable), lists, removal, LIBRARY's pace, inventory pages, status and controls.
/// The decode check uses a synthetic decoder, or FFmpeg on the media fixtures (skipped without it).
/// </summary>
public sealed class LibrarySyncServerTests : IDisposable
{
    private static readonly DateTimeOffset T0 = new(2026, 12, 1, 12, 0, 0, TimeSpan.Zero);

    private readonly string _root = Path.Combine(Path.GetTempPath(), "prism-libsync-" + Guid.NewGuid().ToString("N"));
    private readonly SyntheticDecoders _decoders = new();
    private ulong? _free = 100UL * 1024 * 1024 * 1024;
    private long _now = 10_000;
    private DateTimeOffset _wall = T0;
    private LibraryStore _store;
    private LibrarySyncServer _server;

    public LibrarySyncServerTests()
    {
        _store = new LibraryStore(_root, _ => _free);
        _server = NewServer(_decoders);
    }

    private LibrarySyncServer NewServer(IAudioFileDecoderFactory? decoders, IBridgeLog? log = null) =>
        new(_store, log, decoders, () => _now, () => _wall, purgeTimer: false);

    private void Restart(IAudioFileDecoderFactory? decoders, IBridgeLog? log = null)
    {
        _server.Dispose();
        _store.Dispose();
        SqliteConnection.ClearAllPools();
        _store = new LibraryStore(_root, _ => _free);
        _server = NewServer(decoders, log);
    }

    public void Dispose()
    {
        _server.Dispose();
        _store.Dispose();
        SqliteConnection.ClearAllPools();
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    // ---- Helpers

    private FakeLink Connect(bool wired = true, int id = 1)
    {
        var link = new FakeLink(id, wired);
        _server.OnWelcome(link);
        return link;
    }

    private async Task Deliver(FakeLink link, params BridgeMessage[] messages)
    {
        foreach (BridgeMessage m in messages) Assert.True(_server.OnMessage(link, m), m.Type.ToString());
        await _server.FlushAsync();
    }

    private static LibSongMessage SongMsg(string id, string form = "f1") =>
        new(id, form, 1, "Title " + id, new[] { new LibArtist("Artist", "a1") }, "Album", "al1", 2000, LibSongFlags.None, -14f, -1f, 2);

    private static LibFileMessage FileMsg(uint transfer, byte[] data, string form = "f1", string ext = "bin", IReadOnlyList<float>? energy = null,
        byte[]? sha = null, ulong? size = null) =>
        new(transfer, "s1", form, "audio/test", ext, size ?? (ulong)data.Length, sha ?? SHA256.HashData(data), 2000,
            energy ?? SyntheticDecoders.Energy);

    private static IEnumerable<LibFileDataMessage> Pieces(uint transfer, byte[] data, int from, int to, int piece)
    {
        for (int at = from; at < to; at += piece)
            yield return new LibFileDataMessage(transfer, (ulong)at, data.AsMemory(at, Math.Min(piece, to - at)));
    }

    private async Task Send(FakeLink link, uint transfer, byte[] data, int from, int to, int piece = 256 * 1024) =>
        await Deliver(link, Pieces(transfer, data, from, to, piece).ToArray<BridgeMessage>());

    private static byte[] Random(int n) => RandomNumberGenerator.GetBytes(n);

    /// <summary>The checks run beside the receiver: a DONE comes once its check is done, not at the last piece.</summary>
    private static LibFileDoneMessage WaitDone(FakeLink link, uint transfer, LibFileResult? result = null)
    {
        Eventually(() => link.All<LibFileDoneMessage>().Any(d => d.Transfer == transfer && (result is null || d.Result == result)),
            $"LIB_FILE_DONE for transfer {transfer}");
        LibFileDoneMessage done = link.All<LibFileDoneMessage>().Last(d => d.Transfer == transfer);
        if (result is LibFileResult expected) Assert.Equal(expected, done.Result);
        return done;
    }

    private static void Eventually(Func<bool> condition, string what, int timeoutMs = 10_000)
    {
        var sw = System.Diagnostics.Stopwatch.StartNew();
        while (!condition())
        {
            if (sw.ElapsedMilliseconds > timeoutMs) Assert.Fail("timed out waiting for " + what);
            Thread.Sleep(10);
        }
    }

    /// <summary>Stores a file as a whole form without the sync's decode check (as an older build left it).</summary>
    private void StoreHeld(string songId, string formId, byte[] data, string ext,
        FormState state = FormState.Undecodable, DecodeCheck check = DecodeCheck.NotPlaced)
    {
        _store.UpsertSong(SongMsg(songId, formId));
        var file = new LibFileMessage(1, songId, formId, "audio/test", ext, (ulong)data.Length, SHA256.HashData(data), 2000,
            Array.Empty<float>());
        StoredForm part = _store.BeginForm(file);
        File.WriteAllBytes(part.Path, data);
        _store.FormReceived(formId, (ulong)data.Length);
        _store.CompleteForm(formId, "", 0, 0, 0, 0, state, check);
    }

    private LibHaveEntry Entry(string songId) => _store.Inventory(0, 100).Entries.Single(e => e.SongId == songId);

    // ---- Files

    [Fact]
    public async Task AWholeFileIsStoredCheckedAndPlaced()
    {
        FakeLink link = Connect();
        byte[] data = Random(1_500_000);
        await Deliver(link, SongMsg("s1"), FileMsg(7, data));
        Assert.Equal(new LibFileAckMessage(7, LibFileAckResult.Send, 0), link.Last<LibFileAckMessage>());
        await Send(link, 7, data, 0, data.Length);

        LibFileDoneMessage done = WaitDone(link, 7, LibFileResult.Stored);
        StoredForm form = _store.Form("f1")!;
        Assert.Equal(FormState.Complete, form.State);
        Assert.Equal(data, File.ReadAllBytes(form.Path));
        Assert.Equal(new LibFileDoneMessage(7, LibFileResult.Stored, Fingerprint.Of(form.Path)!, 48000, 1, (ulong)SyntheticDecoders.Frames), done);
        Assert.Equal(64, done.Fingerprint.Length);
        Assert.Equal(DecodeCheck.OffsetFound, _store.FormDecodeCheck("f1"));
        Assert.True(_store.IsCopyable("f1"));
        LibHaveEntry entry = Entry("s1");
        Assert.True(entry.Flags.HasFlag(LibHaveFlags.AudioComplete));
        Assert.False(entry.Flags.HasFlag(LibraryInventoryFlags.HeldNotPlayable));
        Assert.Null(_server.Snapshot.Receiving);

        // Asked again: stored already.
        await Deliver(link, FileMsg(8, data));
        Assert.Equal(new LibFileAckMessage(8, LibFileAckResult.StoredAlready, 0), link.Last<LibFileAckMessage>());
    }

    [Fact]
    public async Task ADropMidFileResumesFromTheKeptPart()
    {
        FakeLink link = Connect();
        byte[] data = Random(3_000_000);
        await Deliver(link, FileMsg(1, data));
        await Send(link, 1, data, 0, 1_200_004, 300_001);
        _server.OnClosed(link);
        await _server.FlushAsync();
        Assert.Equal(1_200_004UL, _store.Form("f1")!.Received);
        Assert.Equal(FormState.Partial, _store.Form("f1")!.State);

        FakeLink again = Connect(id: 2);
        await Deliver(again, FileMsg(1, data));
        Assert.Equal(new LibFileAckMessage(1, LibFileAckResult.Send, 1_200_004), again.Last<LibFileAckMessage>());
        await Send(again, 1, data, 1_200_004, data.Length, 1_000_000);
        WaitDone(again, 1, LibFileResult.Stored);
        Assert.Equal(data, File.ReadAllBytes(_store.Form("f1")!.Path));
    }

    [Fact]
    public async Task ARestartMidFileResumesToo()
    {
        FakeLink link = Connect();
        byte[] data = Random(900_000);
        await Deliver(link, FileMsg(3, data));
        await Send(link, 3, data, 0, 333_333, 111_111);
        Restart(_decoders);

        FakeLink again = Connect(id: 2);
        await Deliver(again, FileMsg(4, data));
        Assert.Equal(new LibFileAckMessage(4, LibFileAckResult.Send, 333_333), again.Last<LibFileAckMessage>());
        await Send(again, 4, data, 333_333, data.Length);
        WaitDone(again, 4, LibFileResult.Stored);
        Assert.Equal(data, File.ReadAllBytes(_store.Form("f1")!.Path));
    }

    [Fact]
    public async Task TheStoresReceivedBytesFollowEveryFewMegabytes()
    {
        FakeLink link = Connect();
        byte[] data = Random(6 * 1024 * 1024 + 5);
        await Deliver(link, FileMsg(1, data));
        await Send(link, 1, data, 0, 3 * 1024 * 1024, 1024 * 1024);
        Assert.Equal(0UL, _store.Form("f1")!.Received);
        await Send(link, 1, data, 3 * 1024 * 1024, 4 * 1024 * 1024, 1024 * 1024);
        Assert.Equal(4UL * 1024 * 1024, _store.Form("f1")!.Received);
        Assert.Equal(4UL * 1024 * 1024, _server.Snapshot.Receiving!.Received);
        // Or after a while.
        _now += LibrarySyncServer.RecordEveryMs;
        await Send(link, 1, data, 4 * 1024 * 1024, 4 * 1024 * 1024 + 10, 10);
        Assert.Equal(4UL * 1024 * 1024 + 10, _store.Form("f1")!.Received);
    }

    [Fact]
    public async Task AMismatchedFileIsDropped()
    {
        FakeLink link = Connect();
        byte[] data = Random(50_000);
        await Deliver(link, FileMsg(2, data, sha: SHA256.HashData(Random(10))));
        await Send(link, 2, data, 0, data.Length);
        Assert.Equal(new LibFileDoneMessage(2, LibFileResult.Sha256Mismatch, "", 0, 0, 0), link.Last<LibFileDoneMessage>());
        Assert.Null(_store.Form("f1"));
        Assert.Empty(Directory.GetFiles(Path.Combine(_root, LibraryPaths.AudioFolder), "*", SearchOption.AllDirectories));
    }

    [Fact]
    public async Task NoRoomIsAnsweredAndLibrarySaysDiskFull()
    {
        FakeLink link = Connect();
        await _server.FlushAsync();
        _store.Cap = 1000;
        await Deliver(link, FileMsg(1, Random(5000)));
        Assert.Equal(new LibFileAckMessage(1, LibFileAckResult.NoRoom, 0), link.Last<LibFileAckMessage>());
        Assert.Null(_store.Form("f1"));
        _now += LibrarySyncServer.LibraryIntervalMs;
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Equal(LibraryState.DiskFull, link.Last<LibraryMessage>().State);
    }

    [Fact]
    public async Task FilesAreRefusedOverWifiWithBadSizesOrWhileAnotherComes()
    {
        FakeLink wifi = Connect(wired: false);
        byte[] data = Random(1000);
        await Deliver(wifi, FileMsg(1, data));
        Assert.Equal(new LibFileAckMessage(1, LibFileAckResult.Refused, 0), wifi.Last<LibFileAckMessage>());
        Assert.Null(_store.Form("f1"));
        _server.OnClosed(wifi);

        FakeLink link = Connect(id: 2);
        await Deliver(link, FileMsg(2, data, size: 0));
        Assert.Equal(LibFileAckResult.Refused, link.Last<LibFileAckMessage>().Result);
        await Deliver(link, FileMsg(3, data, sha: new byte[31]));
        Assert.Equal(LibFileAckResult.Refused, link.Last<LibFileAckMessage>().Result);
        await Deliver(link, FileMsg(4, data, size: LibrarySyncServer.MaxFileSize + 1));
        Assert.Equal(LibFileAckResult.Refused, link.Last<LibFileAckMessage>().Result);

        // One at a time: a second while the first is coming is refused…
        await Deliver(link, FileMsg(5, data));
        Assert.Equal(LibFileAckResult.Send, link.Last<LibFileAckMessage>().Result);
        await Deliver(link, FileMsg(6, data, form: "f2"));
        Assert.Equal(new LibFileAckMessage(6, LibFileAckResult.Refused, 0), link.Last<LibFileAckMessage>());
        // …until the first stalls.
        _now += LibrarySyncServer.StallMs;
        await Deliver(link, FileMsg(7, data, form: "f2"));
        Assert.Equal(new LibFileAckMessage(7, LibFileAckResult.Send, 0), link.Last<LibFileAckMessage>());
        await Send(link, 7, data, 0, data.Length);
        WaitDone(link, 7, LibFileResult.Stored);
    }

    [Fact]
    public async Task APieceOutOfOrderEndsTheTransferAndKeepsWhatCameInOrder()
    {
        FakeLink link = Connect();
        byte[] data = Random(10_000);
        await Deliver(link, FileMsg(1, data));
        await Send(link, 1, data, 0, 1000);
        await Send(link, 1, data, 5000, 6000);
        Assert.Equal(new LibFileDoneMessage(1, LibFileResult.Cancelled, "", 0, 0, 0), link.Last<LibFileDoneMessage>());
        Assert.Equal(1000UL, _store.Form("f1")!.Received);
        Assert.Equal(1000, new FileInfo(_store.Form("f1")!.Path).Length);

        // Pieces of the ended transfer are dropped.
        await Send(link, 1, data, 1000, 2000);
        Assert.Single(link.All<LibFileDoneMessage>());
        Assert.Equal(1000, new FileInfo(_store.Form("f1")!.Path).Length);

        // A piece past the size ends it too.
        await Deliver(link, FileMsg(1, data));
        Assert.Equal(new LibFileAckMessage(1, LibFileAckResult.Send, 1000), link.Last<LibFileAckMessage>());
        await Deliver(link, new LibFileDataMessage(1, 1000, new byte[9001]));
        Assert.Equal(2, link.All<LibFileDoneMessage>().Count);

        await Deliver(link, FileMsg(1, data));
        await Send(link, 1, data, 1000, data.Length);
        WaitDone(link, 1, LibFileResult.Stored);
        Assert.Equal(data, File.ReadAllBytes(_store.Form("f1")!.Path));
    }

    [Fact]
    public async Task AnUndecodableFileIsHeldWithoutBitZero()
    {
        _decoders.Fail = true;
        FakeLink link = Connect();
        byte[] data = Random(4000);
        await Deliver(link, SongMsg("s1"), FileMsg(1, data, ext: "webm"));
        await Send(link, 1, data, 0, data.Length);
        LibFileDoneMessage done = WaitDone(link, 1, LibFileResult.CantDecode);
        Assert.Equal(FormState.Undecodable, _store.Form("f1")!.State);
        Assert.False(_store.IsCopyable("f1"));
        LibHaveEntry entry = Entry("s1");
        Assert.False(entry.Flags.HasFlag(LibHaveFlags.AudioComplete));
        Assert.True(entry.Flags.HasFlag(LibraryInventoryFlags.HeldNotPlayable));
        // Not sent again each run.
        await Deliver(link, FileMsg(2, data, ext: "webm"));
        Assert.Equal(LibFileAckResult.StoredAlready, link.Last<LibFileAckMessage>().Result);
    }

    [Fact]
    public async Task AFileWhoseFrameZeroIsNotPlacedIsHeldButNotCopyable()
    {
        FakeLink link = Connect();
        byte[] data = Random(4000);
        await Deliver(link, SongMsg("s1"), FileMsg(1, data, energy: Enumerable.Repeat(0.1f, 100).ToArray()));
        await Send(link, 1, data, 0, data.Length);
        LibFileDoneMessage done = WaitDone(link, 1, LibFileResult.Stored);
        Assert.Equal((ulong)SyntheticDecoders.Frames, done.Frames);
        Assert.Equal(FormState.Complete, _store.Form("f1")!.State);
        Assert.Equal(DecodeCheck.NotPlaced, _store.FormDecodeCheck("f1"));
        Assert.False(_store.IsCopyable("f1"));
        LibHaveEntry entry = Entry("s1");
        Assert.False(entry.Flags.HasFlag(LibHaveFlags.AudioComplete));
        Assert.True(entry.Flags.HasFlag(LibraryInventoryFlags.HeldNotPlayable));
        // Still offered to the offline aligner (it decodes).
        await Deliver(link, new LibLyricsMessage("s1", new byte[] { 1 }, ReadOnlyMemory<byte>.Empty, "h", "k", "ja", LibAlignWants.Align, 1,
            Array.Empty<LibPlanPiece>()));
        Assert.Equal(new[] { "s1" }, _store.SongsToAlign(10));
    }

    [SkippableTheory]
    [InlineData("flac.flac", "flac")]
    [InlineData("opus.webm", "webm")]
    public async Task AFixtureIsStoredWithItsFingerprintAndFrames(string file, string ext)
    {
        MediaFixtures.RequireFfmpeg();
        Restart(decoders: null);
        var (src, ch, rate) = MediaFixtures.Source();
        float[] energy = DecodeProbe.Envelope(src, ch, rate, 100);
        byte[] data = File.ReadAllBytes(MediaFixtures.Media(file));
        FakeLink link = Connect();
        await Deliver(link, SongMsg("s1"), FileMsg(1, data, ext: ext, energy: energy));
        await Send(link, 1, data, 0, data.Length, 100_000);
        LibFileDoneMessage done = WaitDone(link, 1, LibFileResult.Stored);
        Assert.Equal(Fingerprint.Of(MediaFixtures.Media(file)), done.Fingerprint);
        Assert.Equal(48000u, done.Rate);
        Assert.Equal(2, done.Channels);
        if (file == "flac.flac") Assert.Equal(120000UL, done.Frames);
        else Assert.InRange(done.Frames, 120000UL - 8, 120000UL + 8);
        Assert.True(_store.IsCopyable("f1"));
        Assert.True(Entry("s1").Flags.HasFlag(LibHaveFlags.AudioComplete));
    }

    [SkippableFact]
    public async Task JunkWithAWebmNameDoesntDecode()
    {
        MediaFixtures.RequireFfmpeg();
        Restart(decoders: null);
        byte[] data = Random(20_000);
        FakeLink link = Connect();
        await Deliver(link, SongMsg("s1"), FileMsg(1, data, ext: "webm"));
        await Send(link, 1, data, 0, data.Length);
        WaitDone(link, 1, LibFileResult.CantDecode);
        Assert.False(Entry("s1").Flags.HasFlag(LibHaveFlags.AudioComplete));
        Assert.True(Entry("s1").Flags.HasFlag(LibraryInventoryFlags.HeldNotPlayable));
    }

    // ---- Decode recheck (start-up)

    [SkippableFact]
    public async Task AStartRechecksFilesTheNewDecodersNowPlace()
    {
        MediaFixtures.RequireFfmpeg();
        StoreHeld("s-flac", "f-flac", File.ReadAllBytes(MediaFixtures.Media("flac.flac")), "flac");
        StoreHeld("s-silent", "f-silent", File.ReadAllBytes(MediaFixtures.Media("silent-start.flac")), "flac",
            FormState.Complete, DecodeCheck.NotPlaced);
        StoreHeld("s-wav", "f-wav", File.ReadAllBytes(MediaFixtures.Media("wav-broken-list.wav")), "wav");
        StoreHeld("s-junk", "f-junk", Random(20_000), "webm");
        uint before = _store.Usage().InventoryRevision;

        var log = new ListLog();
        Restart(decoders: null, log: log);
        await _server.RecheckAsync();

        // The FLAC now decodes: Complete and placed at 0 with the decoder's figures.
        StoredForm flac = _store.Form("f-flac")!;
        Assert.Equal(FormState.Complete, flac.State);
        Assert.Equal(DecodeCheck.OffsetFound, _store.FormDecodeCheck("f-flac"));
        Assert.Equal(0, flac.DecoderOffset);
        Assert.Equal(48000u, flac.SampleRate);
        Assert.Equal(2, flac.Channels);
        Assert.Equal(120000UL, flac.Frames);
        Assert.True(_store.IsCopyable("f-flac"));
        Assert.True(Entry("s-flac").Flags.HasFlag(LibHaveFlags.AudioComplete));

        // A complete form whose frame 0 wasn't placed is placed too (lossless needs no correlation).
        Assert.Equal(FormState.Complete, _store.Form("f-silent")!.State);
        Assert.Equal(DecodeCheck.OffsetFound, _store.FormDecodeCheck("f-silent"));
        Assert.True(_store.IsCopyable("f-silent"));

        // A malformed WAV the in-house decoder walks.
        StoredForm wav = _store.Form("f-wav")!;
        Assert.Equal(FormState.Complete, wav.State);
        Assert.Equal(0, wav.DecoderOffset);
        Assert.True(_store.IsCopyable("f-wav"));

        // A genuinely bad file is left as it was, with the decoder's reason in the log.
        StoredForm bad = _store.Form("f-junk")!;
        Assert.Equal(FormState.Undecodable, bad.State);
        Assert.Equal(DecodeCheck.NotPlaced, _store.FormDecodeCheck("f-junk"));
        Assert.False(_store.IsCopyable("f-junk"));
        Assert.Contains(log.Lines, l => l.StartsWith("I ") && l.Contains("s-junk") && l.Contains("still doesn't play from this PC"));

        // Only the three repairs grew the inventory's revision.
        Assert.Equal(before + 3, _store.Usage().InventoryRevision);
        Assert.Equal(new LibraryRecheckSnapshot(4, 3, 4, false), _server.Recheck);
    }

    [SkippableFact]
    public async Task ASecondStartRechecksNothingOnceTheFileIsPlaced()
    {
        MediaFixtures.RequireFfmpeg();
        StoreHeld("s-flac", "f-flac", File.ReadAllBytes(MediaFixtures.Media("flac.flac")), "flac");

        var log = new ListLog();
        Restart(decoders: null, log: log);
        await _server.RecheckAsync();
        Assert.Equal(DecodeCheck.OffsetFound, _store.FormDecodeCheck("f-flac"));
        uint revision = _store.Usage().InventoryRevision;

        log = new ListLog();
        Restart(decoders: null, log: log);
        await _server.RecheckAsync();
        Assert.Equal(0, _server.Recheck.Total);
        Assert.Equal(0, _server.Recheck.Checked);
        Assert.False(_server.Recheck.Running);
        Assert.Equal(revision, _store.Usage().InventoryRevision);
        Assert.DoesNotContain(log.Lines, l => l.Contains("rechecked"));
    }

    // ---- Lists, songs, removal, lyrics, art, sound

    [Fact]
    public async Task AListIsReplacedOnceItsLastPartIsIn()
    {
        FakeLink link = Connect();
        await Deliver(link, SongMsg("x"), SongMsg("y"), SongMsg("a"), SongMsg("b"), SongMsg("c"),
            new LibListsMessage(1, new[] { new LibListEntry("l1", LibListKind.Playlist, "Mine", 3) }),
            new LibListSongsMessage("l1", 1, 2, 0, new[] { "x", "y" }));
        Assert.Equal(new[] { "x", "y" }, _store.ListSongs("l1"));
        Assert.Equal("Mine", _store.Lists().Single().Title);

        // Parts in any order: replaced only when every place is in.
        await Deliver(link, new LibListSongsMessage("l1", 2, 3, 2, new[] { "c" }));
        Assert.Equal(new[] { "x", "y" }, _store.ListSongs("l1"));
        await Deliver(link, new LibListSongsMessage("l1", 2, 3, 0, new[] { "a", "b" }));
        Assert.Equal(new[] { "a", "b", "c" }, _store.ListSongs("l1"));

        // A new revision starts over; an empty list is replaced at once.
        await Deliver(link, new LibListSongsMessage("l1", 3, 2, 0, new[] { "x" }), new LibListSongsMessage("l1", 4, 0, 0, Array.Empty<string>()));
        Assert.Empty(_store.ListSongs("l1"));
    }

    [Fact]
    public async Task RemovedSongsAreHiddenThenPurgedAfterTheGrace()
    {
        FakeLink link = Connect();
        await Deliver(link, SongMsg("s1", "f1"), SongMsg("s2", "f2"), new LibRemoveMessage(new[] { "s1" }));
        Assert.Equal(_wall, _store.Song("s1")!.RemovedAt);
        Assert.Equal(1u, _store.Inventory(0, 10).Total);

        _wall += TimeSpan.FromDays(29);
        Assert.Equal(0, await _server.PurgeAsync());
        _wall += TimeSpan.FromDays(2);
        Assert.Equal(1, await _server.PurgeAsync());
        Assert.Null(_store.Song("s1"));
        Assert.NotNull(_store.Song("s2"));
    }

    [Fact]
    public async Task SongsLyricsArtAndSoundAreStored()
    {
        FakeLink link = Connect();
        var lyrics = new LibLyricsMessage("s1", new byte[] { 1, 2 }, new byte[] { 3 }, "h", "k", "ja", LibAlignWants.AlignOnVocals, 9,
            new[] { new LibPlanPiece(0, 1000, new[] { new LibPlanUnit("か", "", 0, 0, 1, 0) }) });
        await Deliver(link, SongMsg("s1"), new LibArtMessage("s1", new byte[] { 0xFF, 0xD8, 0xFF, 0xD9 }), lyrics, new LibSoundMessage("{\"schema\":1}"));
        Assert.Equal("Title s1", _store.Song("s1")!.Title);
        Assert.Equal(new byte[] { 0xFF, 0xD8, 0xFF, 0xD9 }, File.ReadAllBytes(_store.ArtPath("s1")!));
        StoredLyrics stored = _store.Lyrics("s1")!;
        Assert.Equal(9u, stored.PlanHash);
        Assert.Equal(lyrics.Pieces, stored.Plan);
        Assert.Equal("{\"schema\":1}", _store.Sound());
        LibHaveEntry entry = Entry("s1");
        Assert.Equal(LibHaveFlags.Cover | LibHaveFlags.Lyrics, entry.Flags);
        Assert.Equal("h", entry.LyricsHash);
    }

    // ---- LIBRARY and LIB_HAVE

    [Fact]
    public async Task LibraryGoesAfterWelcomeAndAtMostOnceASecond()
    {
        FakeLink link = Connect();
        await _server.FlushAsync();
        LibraryMessage first = link.Single<LibraryMessage>();
        Assert.Equal(LibraryProtocol.Schema, first.Schema);
        Assert.Equal(_store.LibraryId, first.LibraryId);
        Assert.Equal(LibraryState.Ready, first.State);
        Assert.Equal(0u, first.SongsHeld);

        await Deliver(link, SongMsg("s1"));
        _now += 500;
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Single(link.All<LibraryMessage>());

        _now += 500;
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Equal(2, link.All<LibraryMessage>().Count);
        Assert.Equal(1u, link.Last<LibraryMessage>().SongsHeld);

        // Nothing changed: nothing goes; two changes inside a second: one LIBRARY.
        _now += 5000;
        _server.OnTick(link, _now);
        await Deliver(link, SongMsg("s2", "f2"));
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Equal(3, link.All<LibraryMessage>().Count);
        await Deliver(link, SongMsg("s3", "f3"), SongMsg("s4", "f4"));
        _now += 999;
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Equal(3, link.All<LibraryMessage>().Count);
        _now += 1;
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Equal(4, link.All<LibraryMessage>().Count);
        Assert.Equal(4u, link.Last<LibraryMessage>().SongsHeld);
        _now += 5000;
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Equal(4, link.All<LibraryMessage>().Count);
    }

    [Fact]
    public async Task APhoneWithoutTheFlagGetsNoLibrary()
    {
        var link = new FakeLink(1, true) { PhoneFlags = 0 };
        _server.OnWelcome(link);
        await _server.FlushAsync();
        Assert.Empty(link.All<LibraryMessage>());
        Assert.False(_server.Snapshot.PhoneConnected);
        Assert.Equal(ProtocolConstants.FlagLibrary, ((IBridgeExtension)_server).WelcomeFlags);
    }

    [Fact]
    public async Task TheInventoryIsAnsweredInPages()
    {
        FakeLink link = Connect();
        await Deliver(link, Enumerable.Range(0, 7).Select(i => (BridgeMessage)SongMsg("s" + i, "f" + i)).ToArray());
        await Deliver(link, new LibHaveRequestMessage(9, 2, 3));
        LibHaveMessage page = link.Last<LibHaveMessage>();
        Assert.Equal(9u, page.Request);
        Assert.Equal(7u, page.Total);
        Assert.Equal(2u, page.First);
        Assert.Equal(new[] { "s2", "s3", "s4" }, page.Entries.Select(e => e.SongId));
        Assert.Equal(_store.Usage().InventoryRevision, page.Revision);

        await Deliver(link, new LibHaveRequestMessage(10, 5, 1000));
        Assert.Equal(new[] { "s5", "s6" }, link.Last<LibHaveMessage>().Entries.Select(e => e.SongId));
        await Deliver(link, new LibHaveRequestMessage(11, 70, 10));
        Assert.Empty(link.Last<LibHaveMessage>().Entries);
    }

    // ---- Status and controls

    [Fact]
    public async Task StatusIsKeptAndControlsGoToThePhone()
    {
        Assert.False(_server.Start());
        int changes = 0;
        _server.Changed += () => Interlocked.Increment(ref changes);
        FakeLink link = Connect();
        Assert.True(_server.Snapshot.PhoneConnected);
        Assert.Equal("Phone", _server.Snapshot.PhoneName);
        Assert.True(_server.Snapshot.Wired);

        var status = new LibStatusMessage(1, LibSyncState.Sending, 3, 10, 0, 1000, 5000, "Song", "file", 0.5f);
        await Deliver(link, status);
        Assert.Equal(status, _server.Snapshot.Status);
        Assert.True(changes >= 2);

        Assert.True(_server.Start(LibScope.Liked | LibScope.Downloads));
        Assert.True(_server.Pause());
        Assert.True(_server.Resume());
        Assert.Equal(new[]
        {
            new LibControlMessage(LibControl.Start, LibScope.Liked | LibScope.Downloads),
            new LibControlMessage(LibControl.Pause),
            new LibControlMessage(LibControl.Resume),
        }, link.All<LibControlMessage>());

        // Cancel ends the file coming in and drops its part.
        byte[] data = Random(5000);
        await Deliver(link, FileMsg(1, data));
        await Send(link, 1, data, 0, 1000);
        Assert.NotNull(_server.Snapshot.Receiving);
        Assert.True(_server.Cancel());
        await _server.FlushAsync();
        Assert.Equal(new LibControlMessage(LibControl.Cancel), link.Last<LibControlMessage>());
        Assert.Equal(new LibFileDoneMessage(1, LibFileResult.Cancelled, "", 0, 0, 0), link.Last<LibFileDoneMessage>());
        Assert.Null(_store.Form("f1"));
        Assert.Null(_server.Snapshot.Receiving);

        _server.OnClosed(link);
        Assert.False(_server.Snapshot.PhoneConnected);
        Assert.False(_server.Pause());
    }

    [Fact]
    public async Task APausedPhoneEndsTheTransferAndKeepsThePart()
    {
        FakeLink link = Connect();
        byte[] data = Random(5000);
        await Deliver(link, FileMsg(1, data));
        await Send(link, 1, data, 0, 2000);
        await Deliver(link, new LibStatusMessage(1, LibSyncState.Paused, 0, 1, 0, 2000, 5000, "", "", 0.4f));
        Assert.Equal(2000UL, _store.Form("f1")!.Received);
        Assert.Empty(link.All<LibFileDoneMessage>());

        // Another transfer is taken at once (the paused one isn't open any more).
        await Deliver(link, FileMsg(2, data));
        Assert.Equal(new LibFileAckMessage(2, LibFileAckResult.Send, 2000), link.Last<LibFileAckMessage>());
    }

    // ---- Pipelined checks

    [Fact]
    public async Task TwoFilesAreCheckedOutOfOrderAndEachGetsItsDone()
    {
        // The big file's check takes about 15× the small one's: the small DONE comes first.
        _decoders.DelayPerByteMs = 0.0005;
        FakeLink link = Connect();
        byte[] big = Random(1_500_000), small = Random(100_000);
        await Deliver(link, FileMsg(1, big, form: "f1"));
        await Send(link, 1, big, 0, big.Length, 1_000_000);
        await Deliver(link, FileMsg(2, small, form: "f2"));
        await Send(link, 2, small, 0, small.Length);

        Eventually(() => link.All<LibFileDoneMessage>().Count == 2, "both DONEs");
        LibFileDoneMessage[] dones = link.All<LibFileDoneMessage>().ToArray();
        Assert.All(dones, d => Assert.Equal(LibFileResult.Stored, d.Result));
        Assert.Equal(new uint[] { 1, 2 }, dones.Select(d => d.Transfer).OrderBy(t => t));
        Assert.Equal(2u, dones[0].Transfer); // the small one, though it came second
        Assert.Equal(FormState.Complete, _store.Form("f1")!.State);
        Assert.Equal(FormState.Complete, _store.Form("f2")!.State);
    }

    [Fact]
    public async Task TheReceiverWaitsWhileTheCheckQueueIsFull()
    {
        using var gate = new ManualResetEventSlim(false);
        _decoders.BeforeOpen = _ => gate.Wait(TimeSpan.FromSeconds(20));
        FakeLink link = Connect();
        for (int i = 0; i < LibrarySyncServer.MaxPendingChecks; i++)
        {
            byte[] data = Random(1000);
            await Deliver(link, FileMsg((uint)(i + 1), data, form: $"f{i}"));
            await Send(link, (uint)(i + 1), data, 0, data.Length);
        }
        Assert.Equal(LibrarySyncServer.MaxPendingChecks, link.All<LibFileAckMessage>().Count);

        // One more than the queue holds: the receiver holds its LIB_FILE (no ACK) until a check frees a slot.
        byte[] ninth = Random(1000);
        Assert.True(_server.OnMessage(link, FileMsg(99, ninth, form: "f9")));
        await Task.Delay(200);
        Assert.DoesNotContain(link.All<LibFileAckMessage>(), a => a.Transfer == 99);

        gate.Set();
        Eventually(() => link.All<LibFileAckMessage>().Any(a => a.Transfer == 99), "the held ACK");
        Assert.Equal(LibFileAckResult.Send, link.All<LibFileAckMessage>().Last(a => a.Transfer == 99).Result);
        Eventually(() => link.All<LibFileDoneMessage>().Count >= LibrarySyncServer.MaxPendingChecks, "the checks finishing");
    }

    [Fact]
    public async Task ADisconnectWhileCheckingStillCompletesTheForm()
    {
        using var gate = new ManualResetEventSlim(false);
        _decoders.BeforeOpen = _ => gate.Wait(TimeSpan.FromSeconds(10));
        FakeLink link = Connect();
        byte[] data = Random(5000);
        await Deliver(link, FileMsg(1, data));
        await Send(link, 1, data, 0, data.Length);
        _server.OnClosed(link);
        await _server.FlushAsync();
        gate.Set();

        Eventually(() => _store.Form("f1")?.State == FormState.Complete, "the form completed after the drop");
        Assert.Equal(DecodeCheck.OffsetFound, _store.FormDecodeCheck("f1"));
        Assert.True(_store.IsCopyable("f1"));
    }

    [Fact]
    public async Task CancellingDuringTheChecksLeavesWholeFilesAlone()
    {
        using var gate = new ManualResetEventSlim(false);
        _decoders.BeforeOpen = _ => gate.Wait(TimeSpan.FromSeconds(10));
        FakeLink link = Connect();
        byte[] data = Random(5000);
        await Deliver(link, FileMsg(1, data));
        await Send(link, 1, data, 0, data.Length);
        Assert.True(_server.Cancel());
        await _server.FlushAsync();
        // The bytes were all in before the cancel: its check goes on and the file is kept.
        gate.Set();
        Eventually(() => _store.Form("f1")?.State == FormState.Complete, "the completed file");
        Assert.Equal(data, File.ReadAllBytes(_store.Form("f1")!.Path));
    }

    // ---- Stems (LIB_STEM_*)

    /// <summary>A form stored whole (so it has a rate), with files of separated vocals written for it, then offered.</summary>
    private async Task<FakeLink> ConnectWithStem(byte[] stem, bool wired = true, int id = 1, ushort flags = ProtocolConstants.FlagLibrary)
    {
        var link = new FakeLink(id, wired) { PhoneFlags = flags };
        _server.OnWelcome(link);
        byte[] audio = Random(2000);
        await Deliver(link, SongMsg("s1", "f1"), FileMsg(1, audio, form: "f1"));
        await Send(link, 1, audio, 0, audio.Length);
        WaitDone(link, 1, LibFileResult.Stored); // its rate comes from the finished check
        Directory.CreateDirectory(Path.GetDirectoryName(_store.StemsPath("f1", vocals: true))!);
        File.WriteAllBytes(_store.StemsPath("f1", vocals: true), stem);
        _store.SetStems("f1", (ulong)stem.Length, T0);
        _server.OnTick(link, ++_now);
        await _server.FlushAsync();
        return link;
    }

    [Fact]
    public async Task StemsAreOfferedStreamedAndMarkedSent()
    {
        byte[] stem = Random(10_000);
        FakeLink link = await ConnectWithStem(stem);
        LibStemOfferMessage offer = link.Single<LibStemOfferMessage>();
        Assert.Equal("s1", offer.SongId);
        Assert.Equal("f1", offer.FormId);
        Assert.Equal(48_000u, offer.Rate);
        Assert.Equal(2, offer.Channels);
        Assert.Equal((ulong)stem.Length / 4, offer.Frames);
        Assert.Equal((ulong)stem.Length, offer.Bytes);
        Assert.Equal(new LibraryDeliveryPending(0, 1), _server.PendingDelivery());

        // Pieces from 0, in order, then stored: never offered again.
        await Deliver(link, new LibStemRequestMessage(offer.Offer, 0));
        LibStemDataMessage piece = link.Last<LibStemDataMessage>();
        Assert.Equal(0UL, piece.Offset);
        Assert.Equal(stem, piece.Data.ToArray());
        await Deliver(link, new LibStemEndMessage(offer.Offer, LibStemResult.Stored));
        Assert.Equal(0u, _store.StemsToSendCount());
        Assert.Single(link.All<LibStemOfferMessage>());
        Assert.Equal(new LibraryDeliveryPending(0, 0), _server.PendingDelivery());
    }

    [Fact]
    public async Task AStemResumesFromTheOffsetAsked()
    {
        byte[] stem = Random(20_000);
        FakeLink link = await ConnectWithStem(stem);
        LibStemOfferMessage offer = link.Single<LibStemOfferMessage>();

        await Deliver(link, new LibStemRequestMessage(offer.Offer, 7000));
        LibStemDataMessage piece = link.Last<LibStemDataMessage>();
        Assert.Equal(7000UL, piece.Offset);
        Assert.Equal(stem.AsSpan(7000).ToArray(), piece.Data.ToArray());
    }

    [Fact]
    public async Task StemsAreNotOfferedOnWifiOrToAnOlderPhone()
    {
        byte[] stem = Random(5000);
        FakeLink wired = await ConnectWithStem(stem);
        Assert.Single(wired.All<LibStemOfferMessage>());
        _server.OnClosed(wired);
        await _server.FlushAsync();

        FakeLink wifi = new(2, wired: false);
        _server.OnWelcome(wifi);
        _server.OnTick(wifi, ++_now);
        await _server.FlushAsync();
        Assert.Empty(wifi.All<LibStemOfferMessage>());
        _server.OnClosed(wifi);
        await _server.FlushAsync();

        // An older phone doesn't speak the library messages at all.
        var older = new FakeLink(3, wired: true) { PhoneFlags = 0 };
        _server.OnWelcome(older);
        _server.OnTick(older, ++_now);
        await _server.FlushAsync();
        Assert.Empty(older.All<LibStemOfferMessage>());
    }

    [Fact]
    public async Task StemsWaitForTheCableBeforeTheyAreOffered()
    {
        // The PC holds a stem before the phone's session is wired (as at HELLO, where the wired connector isn't up yet).
        byte[] stem = Random(8000);
        FakeLink seed = await ConnectWithStem(stem);
        _server.OnClosed(seed);
        await _server.FlushAsync();

        var link = new FakeLink(2, wired: false);
        _server.OnWelcome(link);
        _server.OnTick(link, ++_now);
        await _server.FlushAsync();
        Assert.Empty(link.All<LibStemOfferMessage>());

        // The cable comes up: the tick offers it then.
        link.IsWired = true;
        _server.OnTick(link, ++_now);
        await _server.FlushAsync();
        Assert.Single(link.All<LibStemOfferMessage>());
    }

    [Fact]
    public async Task ADeclinedStemIsOfferedAgainAfterTheBackoff()
    {
        FakeLink link = await ConnectWithStem(Random(6000));
        LibStemOfferMessage first = link.Single<LibStemOfferMessage>();
        await Deliver(link, new LibStemEndMessage(first.Offer, LibStemResult.Cancelled));
        // Not at once (no new offer until the backoff, or a manual send).
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Single(link.All<LibStemOfferMessage>());

        _now += LibrarySyncServer.StemDeclinedRetryMs;
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Equal(2, link.All<LibStemOfferMessage>().Count);
        Assert.NotEqual(first.Offer, link.Last<LibStemOfferMessage>().Offer);
        Assert.Equal("s1", link.Last<LibStemOfferMessage>().SongId);
    }

    [Fact]
    public async Task AStemThePhoneHasNoRoomForIsNotOfferedAgain()
    {
        FakeLink link = await ConnectWithStem(Random(6000));
        LibStemOfferMessage first = link.Single<LibStemOfferMessage>();
        await Deliver(link, new LibStemEndMessage(first.Offer, LibStemResult.NoRoom));

        _now += LibrarySyncServer.StemDeclinedRetryMs * 4;
        _server.OnTick(link, _now);
        await _server.FlushAsync();
        Assert.Single(link.All<LibStemOfferMessage>());
        // Still due (a new session tries again), but not this one.
        Assert.Equal(1u, _store.StemsToSendCount());
    }

    [Fact]
    public async Task ASessionsRequestOnBluetoothStreamsOnItsCable()
    {
        byte[] stem = Random(8000);
        FakeLink seed = await ConnectWithStem(stem);
        _server.OnClosed(seed);
        await _server.FlushAsync();

        // The same phone on two links: Bluetooth (where it asks) and the cable (where the pieces go).
        var bt = new FakeLink(2, wired: false) { SessionId = 7 };
        var usb = new FakeLink(3, wired: true) { SessionId = 7 };
        _server.OnWelcome(bt);
        _server.OnTick(bt, ++_now);
        await _server.FlushAsync();
        Assert.Empty(bt.All<LibStemOfferMessage>()); // no cable of the session yet
        _server.OnWelcome(usb);
        _server.OnTick(bt, ++_now); // ticked on the Bluetooth link; the offer goes on the session's cable
        await _server.FlushAsync();
        LibStemOfferMessage offer = usb.Single<LibStemOfferMessage>();
        Assert.Empty(bt.All<LibStemOfferMessage>());

        await Deliver(bt, new LibStemRequestMessage(offer.Offer, 0));
        await _server.FlushAsync();
        LibStemDataMessage piece = usb.Single<LibStemDataMessage>();
        Assert.Equal(0UL, piece.Offset);
        Assert.Empty(bt.All<LibStemDataMessage>());

        // A request for an offer the session doesn't have is ignored (logged at INFO by the server).
        await Deliver(bt, new LibStemRequestMessage(offer.Offer + 100, 0));
        await _server.FlushAsync();
        Assert.Single(usb.All<LibStemDataMessage>());
        // The offer is still the session's: END from Bluetooth settles it.
        await Deliver(bt, new LibStemEndMessage(offer.Offer, LibStemResult.Stored));
        Assert.Equal(0u, _store.StemsToSendCount());
        Assert.Single(usb.All<LibStemOfferMessage>());
    }

    [Fact]
    public async Task ASessionsStemsGoWhenItsLastConnectionCloses()
    {
        byte[] stem = Random(4000);
        FakeLink seed = await ConnectWithStem(stem);
        _server.OnClosed(seed);
        await _server.FlushAsync();

        var bt = new FakeLink(4, wired: false) { SessionId = 9 };
        var usb = new FakeLink(5, wired: true) { SessionId = 9 };
        _server.OnWelcome(bt);
        _server.OnWelcome(usb);
        _server.OnTick(usb, ++_now);
        await _server.FlushAsync();
        LibStemOfferMessage offer = usb.Single<LibStemOfferMessage>();
        await Deliver(usb, new LibStemEndMessage(offer.Offer, LibStemResult.NoRoom));

        // One link closes: the session lives, so its no-room state still holds the stem back.
        _server.OnClosed(bt);
        await _server.FlushAsync();
        _now += LibrarySyncServer.StemDeclinedRetryMs * 2;
        _server.OnTick(usb, _now);
        await _server.FlushAsync();
        Assert.Single(usb.All<LibStemOfferMessage>());

        // The last one closes: the session's state goes, and a fresh one offers the stem again.
        _server.OnClosed(usb);
        await _server.FlushAsync();
        var again = new FakeLink(6, wired: true) { SessionId = 9 };
        _server.OnWelcome(again);
        _server.OnTick(again, ++_now);
        await _server.FlushAsync();
        Assert.Single(again.All<LibStemOfferMessage>());
        Assert.Equal("s1", again.Single<LibStemOfferMessage>().SongId);
    }

    [Fact]
    public async Task NudgeSendsLibraryAgainAndReoffersWhatWasSkipped()
    {
        FakeLink link = await ConnectWithStem(Random(4000));
        LibStemOfferMessage first = link.Single<LibStemOfferMessage>();
        // Declined (no room): skipped for this connection, not recorded as sent.
        await Deliver(link, new LibStemEndMessage(first.Offer, LibStemResult.NoRoom));
        Assert.Equal(1u, _store.StemsToSendCount());
        int librariesBefore = link.All<LibraryMessage>().Count;

        Assert.True(_server.CanControl);
        Assert.True(_server.Nudge());
        await _server.FlushAsync();
        Assert.Equal(librariesBefore + 1, link.All<LibraryMessage>().Count);
        // Offered again, under a new number.
        LibStemOfferMessage second = link.All<LibStemOfferMessage>().Last();
        Assert.Equal(first.SongId, second.SongId);
        Assert.NotEqual(first.Offer, second.Offer);
        Assert.True(_server.SendLibraryNow());
        await _server.FlushAsync();
        Assert.Equal(librariesBefore + 2, link.All<LibraryMessage>().Count);
    }

    [Fact]
    public async Task PauseAndResumeDeliverySendTheirControls()
    {
        FakeLink link = Connect();
        await _server.FlushAsync();
        Assert.True(_server.PauseDelivery());
        Assert.Equal(new LibControlMessage(LibControl.PauseDelivery), link.Last<LibControlMessage>());
        Assert.True(_server.Delivery.Paused);
        Assert.True(_server.ResumeDelivery());
        Assert.Equal(new LibControlMessage(LibControl.ResumeDelivery), link.Last<LibControlMessage>());
        Assert.False(_server.Delivery.Paused);

        _server.OnClosed(link);
        Assert.False(_server.PauseDelivery());
    }

    [Fact]
    public async Task AStemStopsWhileDeliveryIsPausedAndGoesOnAfter()
    {
        byte[] stem = Random(400_000);
        FakeLink link = await ConnectWithStem(stem);
        LibStemOfferMessage offer = link.Single<LibStemOfferMessage>();
        Assert.True(_server.PauseDelivery());
        // Paused: the request is answered with no pieces.
        await Deliver(link, new LibStemRequestMessage(offer.Offer, 0));
        Assert.Empty(link.All<LibStemDataMessage>().Where(p => p.Offer == offer.Offer));
        Assert.Equal(0UL, _server.Delivery.StemSent);
        // Resumed: they go, from where it stopped (0).
        Assert.True(_server.ResumeDelivery());
        await _server.FlushAsync();
        LibStemDataMessage piece = link.Last<LibStemDataMessage>();
        Assert.Equal(0UL, piece.Offset);
        Assert.Equal(400_000, piece.Data.Length);
        // The whole stem went: its line is gone and the offer waits for the phone's END.
        Assert.False(_server.Delivery.StemActive);
        await Deliver(link, new LibStemEndMessage(offer.Offer, LibStemResult.Stored));
    }

    // ---- Fakes

    private sealed class ListLog : IBridgeLog
    {
        public readonly List<string> Lines = new();
        public void Info(string message) { lock (Lines) Lines.Add("I " + message); }
        public void Warn(string message) { lock (Lines) Lines.Add("W " + message); }
        public void Error(string message, Exception? exception = null) { lock (Lines) Lines.Add("E " + message); }
    }

    private sealed class FakeLink(int id, bool wired) : IExtensionLink
    {
        private readonly ConcurrentQueue<BridgeMessage> _sent = new();

        public int Id { get; } = id;
        /// <summary>One session per connection by default; a test makes two links one session by setting the same id.</summary>
        public long SessionId { get; init; } = id;
        public string PhoneName => "Phone";
        public ushort PhoneFlags { get; init; } = ProtocolConstants.FlagLibrary;
        public bool IsWired { get; set; } = wired;
        public long QueuedBytes => 0;
        public bool IsClosed { get; set; }

        public bool Send(BridgeMessage message)
        {
            if (IsClosed) return false;
            _sent.Enqueue(message);
            return true;
        }

        public List<T> All<T>() where T : BridgeMessage => _sent.OfType<T>().ToList();

        public T Last<T>() where T : BridgeMessage => All<T>().Last();

        public T Single<T>() where T : BridgeMessage => All<T>().Single();
    }

    /// <summary>
    /// "Decodes" any file as 2 s of mono 48 kHz noise bursts (sharp edges: frame 0 is placed exactly), or fails like a
    /// file FFmpeg can't open.
    /// </summary>
    private sealed class SyntheticDecoders : IAudioFileDecoderFactory
    {
        public const int Rate = 48000;
        public const int Frames = Rate * 2;
        public static readonly float[] Pcm = MakePcm();
        public static readonly float[] Energy = DecodeProbe.Envelope(Pcm, 1, Rate);

        public volatile bool Fail;
        /// <summary>Called on the checking thread before a file is decoded (a test blocks or counts here).</summary>
        public Action<string>? BeforeOpen;
        /// <summary>Each file's check takes this long per byte of its size (out-of-order tests).</summary>
        public double DelayPerByteMs;

        private static float[] MakePcm()
        {
            var pcm = new float[Frames];
            var rng = new System.Random(7);
            for (int i = 0; i < pcm.Length; i++)
                pcm[i] = i / 1700 % 3 == 0 ? (float)(rng.NextDouble() * 2 - 1) * 0.5f : 0.01f * (float)(rng.NextDouble() - 0.5);
            return pcm;
        }

        public IAudioFileDecoder Open(string path, long decoderOffset)
        {
            BeforeOpen?.Invoke(path);
            if (DelayPerByteMs > 0)
            {
                int ms = (int)Math.Min(15_000, new FileInfo(path).Length * DelayPerByteMs);
                if (ms > 0) Thread.Sleep(ms);
            }
            return Fail ? throw new InvalidDataException("not audio") : new Decoder(decoderOffset);
        }

        private sealed class Decoder(long offset) : IAudioFileDecoder
        {
            private long _at = offset;
            public int SampleRate => Rate;
            public int Channels => 1;
            public long Frames => Math.Max(0, SyntheticDecoders.Frames - DecoderOffset);
            public long DecoderOffset { get; } = offset;
            public void Seek(long frame) => _at = Math.Max(0, frame) + DecoderOffset;

            public int Read(Span<float> destination, int frames)
            {
                int n = (int)Math.Clamp(Pcm.Length - _at, 0, frames);
                Pcm.AsSpan((int)_at, n).CopyTo(destination);
                _at += n;
                return n;
            }

            public void Dispose() { }
        }
    }
}
