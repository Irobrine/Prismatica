using System.Security.Cryptography;
using Microsoft.Data.Sqlite;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;

namespace PrismaticaBridge.Tests;

public sealed class LibraryStoreTests : IDisposable
{
    private static readonly DateTimeOffset T0 = new(2026, 12, 1, 12, 0, 0, TimeSpan.Zero);

    private readonly string _root = Path.Combine(Path.GetTempPath(), "prism-libstore-" + Guid.NewGuid().ToString("N"));
    private ulong? _free = 100UL * 1024 * 1024 * 1024;
    private LibraryStore _store;

    public LibraryStoreTests() => _store = Open();

    private LibraryStore Open() => new(_root, _ => _free);

    private void Reopen()
    {
        _store.Dispose();
        _store = Open();
    }

    public void Dispose()
    {
        _store.Dispose();
        SqliteConnection.ClearAllPools();
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    private static LibSongMessage SongMsg(string id, string title = "Title", string artist = "Artist", string album = "Album",
        string form = "", uint rev = 1, float lufs = -14f) =>
        new(id, form.Length == 0 ? "form-" + id : form, rev, title, new[] { new LibArtist(artist, "a-" + artist) }, album, "al-" + album,
            180_000, LibSongFlags.None, lufs, -1f, 2);

    private static byte[] Sha(byte[] data) => SHA256.HashData(data);

    private static LibFileMessage FileMsg(string songId, string formId, byte[] data, string ext = "webm") =>
        new(1, songId, formId, "audio/webm", ext, (ulong)data.Length, Sha(data), 1000, Array.Empty<float>());

    private StoredForm StoreFile(string songId, string formId, byte[] data)
    {
        StoredForm part = _store.BeginForm(FileMsg(songId, formId, data));
        File.WriteAllBytes(part.Path, data);
        _store.FormReceived(formId, (ulong)data.Length);
        return _store.CompleteForm(formId, "fp", 48000, 2, 48000, 312, FormState.Complete);
    }

    private static LibLyricsMessage LyricsMsg(string songId, string hash = "h1", LibAlignWants wants = LibAlignWants.Align, uint planHash = 7,
        byte[]? body = null) =>
        new(songId, body ?? new byte[] { 1, 2, 3 }, new byte[] { 4 }, hash, "key", "ja", wants, planHash,
            new[] { new LibPlanPiece(0, 5000, new[] { new LibPlanUnit("か", "", 0, 0, 1, 0), new LibPlanUnit("さ", "傘", 0, 1, 2, 1) }) });

    private static LibResultMessage ResultMsg(string songId, string hash = "h1", uint planHash = 7, ulong created = 1000) =>
        new(songId, hash, "key", "ja", false, "fp", "qwen", "", planHash, created,
            new[] { new AlignedPiece(0.9f, new[] { new UnitTime(0, 100), new UnitTime(100, 200) }) }, null, new[] { 0.5f, 0.25f });

    // ---- Songs

    [Fact]
    public void SongsAreAddedAndUpdated()
    {
        _store.UpsertSong(SongMsg("s1", "First", lufs: float.NaN));
        StoredSong? s = _store.Song("s1");
        Assert.NotNull(s);
        Assert.Equal("First", s!.Title);
        Assert.Equal("form-s1", s.FormId);
        Assert.Equal(new[] { new LibArtist("Artist", "a-Artist") }, s.Artists);
        Assert.True(float.IsNaN(s.Lufs));
        Assert.Equal(-1f, s.PeakDb);
        Assert.Null(s.RemovedAt);

        _store.UpsertSong(SongMsg("s1", "Second", rev: 2));
        s = _store.Song("s1")!;
        Assert.Equal("Second", s.Title);
        Assert.Equal(2u, s.DetailsRevision);
        Assert.Equal(-14f, s.Lufs);
        Assert.Null(_store.Song("nope"));
        Assert.Single(_store.Search("second", 10));
        Assert.Empty(_store.Search("first", 10));
    }

    [Fact]
    public void ChangedIsRaisedAfterAWrite()
    {
        int changes = 0;
        _store.Changed += () => changes++;
        _store.UpsertSong(SongMsg("s1"));
        Assert.Equal(1, changes);
    }

    // ---- Forms

    [Fact]
    public void AFormComesInResumesAndCompletes()
    {
        byte[] data = RandomNumberGenerator.GetBytes(10_000);
        _store.UpsertSong(SongMsg("s1"));
        StoredForm part = _store.BeginForm(FileMsg("s1", "form-s1", data));
        Assert.Equal(FormState.Partial, part.State);
        Assert.EndsWith(".webm.part", part.Path);
        Assert.Equal(0UL, part.Received);
        Assert.True(File.Exists(part.Path));

        // Half arrives, then the link drops and the bridge restarts.
        File.WriteAllBytes(part.Path, data[..4000]);
        _store.FormReceived("form-s1", 4000);
        Reopen();
        Assert.Equal(4000UL, _store.Form("form-s1")!.Received);
        StoredForm resumed = _store.BeginForm(FileMsg("s1", "form-s1", data));
        Assert.Equal(FormState.Partial, resumed.State);
        Assert.Equal(4000UL, resumed.Received);

        using (var f = new FileStream(resumed.Path, FileMode.Append)) f.Write(data, 4000, data.Length - 4000);
        StoredForm done = _store.CompleteForm("form-s1", "fp", 48000, 2, 1234, -5, FormState.Complete);
        Assert.Equal(FormState.Complete, done.State);
        Assert.False(File.Exists(resumed.Path));
        Assert.Equal(data, File.ReadAllBytes(done.Path));
        Assert.Equal((ulong)data.Length, done.Size);
        Assert.Equal(-5, done.DecoderOffset);
        Assert.Equal(1234UL, done.Frames);

        // Asked again with the same bytes: stored already.
        StoredForm again = _store.BeginForm(FileMsg("s1", "form-s1", data));
        Assert.Equal(FormState.Complete, again.State);

        LibHaveEntry entry = _store.Inventory(0, 10).Entries.Single();
        Assert.True(entry.Flags.HasFlag(LibHaveFlags.AudioComplete));
        Assert.Equal(Sha(data), entry.Sha256.ToArray());
    }

    [Fact]
    public void ADifferentFileForAFormStartsAgain()
    {
        byte[] one = RandomNumberGenerator.GetBytes(500);
        byte[] two = RandomNumberGenerator.GetBytes(600);
        _store.UpsertSong(SongMsg("s1"));
        StoredForm first = StoreFile("s1", "form-s1", one);

        StoredForm part = _store.BeginForm(FileMsg("s1", "form-s1", two));
        Assert.Equal(FormState.Partial, part.State);
        Assert.Equal(0UL, part.Received);
        Assert.False(File.Exists(first.Path));
        Assert.False(_store.Inventory(0, 10).Entries.Single().Flags.HasFlag(LibHaveFlags.AudioComplete));

        // A kept .part with another SHA-256 starts again too.
        File.WriteAllBytes(part.Path, two[..100]);
        StoredForm other = _store.BeginForm(FileMsg("s1", "form-s1", one));
        Assert.Equal(0UL, other.Received);
        Assert.Equal(0, new FileInfo(other.Path).Length);
    }

    [Fact]
    public void OnlyAPlacedFormIsCopyableAndAHeldOneIsMarked()
    {
        byte[] data = RandomNumberGenerator.GetBytes(300);
        _store.UpsertSong(SongMsg("s1"));
        StoredForm part = _store.BeginForm(FileMsg("s1", "form-s1", data));
        File.WriteAllBytes(part.Path, data);
        Assert.Null(_store.FormDecodeCheck("form-s1"));

        // Checking: renamed, but held by no bit; a LIB_FILE for it starts again (a crash during the check).
        StoredForm whole = _store.CompleteForm("form-s1", "", 0, 0, 0, 0, FormState.Undecodable, DecodeCheck.Pending);
        Assert.True(File.Exists(whole.Path));
        Assert.Equal(DecodeCheck.Pending, _store.FormDecodeCheck("form-s1"));
        Assert.Equal(LibHaveFlags.None, _store.Inventory(0, 1).Entries.Single().Flags);
        StoredForm again = _store.BeginForm(FileMsg("s1", "form-s1", data));
        Assert.Equal(FormState.Partial, again.State);
        Assert.Equal(0UL, again.Received);
        File.WriteAllBytes(again.Path, data);

        // Decodes, frame 0 not placed: held (bit 5), not copyable (no bit 0).
        _store.CompleteForm("form-s1", "fp", 48000, 2, 100, 0, FormState.Complete, DecodeCheck.NotPlaced);
        Assert.False(_store.IsCopyable("form-s1"));
        Assert.Equal(LibraryInventoryFlags.HeldNotPlayable, _store.Inventory(0, 1).Entries.Single().Flags);
        Assert.Equal(FormState.Complete, _store.BeginForm(FileMsg("s1", "form-s1", data)).State);

        // Undecodable: the same, whatever it's asked.
        _store.CompleteForm("form-s1", "fp", 0, 0, 0, 0, FormState.Undecodable, DecodeCheck.OffsetFound);
        Assert.Equal(DecodeCheck.NotPlaced, _store.FormDecodeCheck("form-s1"));
        Assert.Equal(LibraryInventoryFlags.HeldNotPlayable, _store.Inventory(0, 1).Entries.Single().Flags);

        // Placed: bit 0 only.
        _store.CompleteForm("form-s1", "fp", 48000, 2, 100, 12, FormState.Complete, DecodeCheck.OffsetFound);
        Assert.True(_store.IsCopyable("form-s1"));
        Assert.Equal(LibHaveFlags.AudioComplete, _store.Inventory(0, 1).Entries.Single().Flags);
        Assert.False(_store.IsCopyable("nope"));
    }

    [Fact]
    public void RecheckingAFormRecordsTheDecodersAnswerAndBumpsOnlyOnAChange()
    {
        byte[] data = RandomNumberGenerator.GetBytes(300);
        _store.UpsertSong(SongMsg("s1"));
        StoredForm part = _store.BeginForm(FileMsg("s1", "form-s1", data));
        File.WriteAllBytes(part.Path, data);
        _store.CompleteForm("form-s1", "", 0, 0, 0, 0, FormState.Undecodable, DecodeCheck.NotPlaced);
        uint revision = _store.Usage().InventoryRevision;

        // It decodes now: Complete, placed, with the decoder's figures, and the revision grows once.
        _store.SetDecodeCheck("form-s1", DecodeCheck.OffsetFound, 0, 48000, 2, 120000);
        StoredForm form = _store.Form("form-s1")!;
        Assert.Equal(FormState.Complete, form.State);
        Assert.Equal(DecodeCheck.OffsetFound, _store.FormDecodeCheck("form-s1"));
        Assert.Equal(0, form.DecoderOffset);
        Assert.Equal(48000u, form.SampleRate);
        Assert.Equal(2, form.Channels);
        Assert.Equal(120000UL, form.Frames);
        Assert.True(_store.IsCopyable("form-s1"));
        Assert.Equal(revision + 1, _store.Usage().InventoryRevision);

        // The same answer again writes nothing and doesn't grow the revision.
        revision = _store.Usage().InventoryRevision;
        _store.SetDecodeCheck("form-s1", DecodeCheck.OffsetFound, 0, 48000, 2, 120000);
        Assert.Equal(revision, _store.Usage().InventoryRevision);

        // A failing answer leaves the state as it was (it only records the check).
        _store.SetDecodeCheck("form-s1", DecodeCheck.NotPlaced, 0, 0, 0, 0);
        Assert.Equal(FormState.Complete, _store.Form("form-s1")!.State);
        Assert.Equal(DecodeCheck.NotPlaced, _store.FormDecodeCheck("form-s1"));
        Assert.Equal(revision + 1, _store.Usage().InventoryRevision);
    }

    [Fact]
    public void OnlyHeldFormsNeedRechecking()
    {
        byte[] data = RandomNumberGenerator.GetBytes(100);
        _store.UpsertSong(SongMsg("s1"));
        StoredForm part = _store.BeginForm(FileMsg("s1", "form-s1", data));
        File.WriteAllBytes(part.Path, data);
        // Still coming in: not checked.
        Assert.Empty(_store.FormsToRecheck());

        _store.CompleteForm("form-s1", "fp", 48000, 2, 100, 0, FormState.Complete, DecodeCheck.NotPlaced);
        StoredFormRecheck held = Assert.Single(_store.FormsToRecheck());
        Assert.Equal("s1", held.SongId);
        Assert.Equal("form-s1", held.Form.FormId);

        _store.CompleteForm("form-s1", "fp", 48000, 2, 100, 0, FormState.Complete, DecodeCheck.OffsetFound);
        Assert.Empty(_store.FormsToRecheck());
    }

    [Fact]
    public void DroppingAPartialRemovesItsFileAndRow()
    {
        byte[] data = RandomNumberGenerator.GetBytes(100);
        StoredForm part = _store.BeginForm(FileMsg("s1", "f1", data));
        File.WriteAllBytes(part.Path, data[..50]);
        _store.DropPartial("f1");
        Assert.Null(_store.Form("f1"));
        Assert.False(File.Exists(part.Path));
    }

    // ---- Lists

    [Fact]
    public void ListsAndTheirSongsAreReplaced()
    {
        foreach (string id in new[] { "a", "b", "c" }) _store.UpsertSong(SongMsg(id));
        _store.ReplaceLists(new LibListsMessage(1, new[]
        {
            new LibListEntry("liked", LibListKind.Liked, "Liked", 2),
            new LibListEntry("p1", LibListKind.Playlist, "Mix", 3),
        }));
        _store.ReplaceListSongs("liked", 1, new[] { "b", "a" });
        _store.ReplaceListSongs("p1", 1, new[] { "c", "a", "b" });
        Assert.Equal(new[] { "liked", "p1" }, _store.Lists().Select(l => l.ListId));
        Assert.Equal(new[] { "b", "a" }, _store.ListSongs("liked"));
        Assert.Equal(new[] { "a", "b" }, _store.ListSongsPage("p1", 1, 5).Select(s => s.SongId));

        _store.ReplaceListSongs("liked", 2, new[] { "c" });
        Assert.Equal(new[] { "c" }, _store.ListSongs("liked"));

        _store.ReplaceLists(new LibListsMessage(2, new[] { new LibListEntry("p1", LibListKind.Playlist, "Renamed", 3) }));
        Assert.Equal("Renamed", _store.Lists().Single().Title);
        Assert.Empty(_store.ListSongs("liked"));
        Assert.Equal(3, _store.ListSongs("p1").Count);

        _store.MarkRemoved(new[] { "a" }, T0);
        Assert.Equal(new[] { "c", "b" }, _store.ListSongs("p1"));
    }

    // ---- Inventory

    [Fact]
    public void InventoryPagesAreStableAndTheRevisionGrows()
    {
        uint r0 = _store.Usage().InventoryRevision;
        for (int i = 9; i >= 0; i--) _store.UpsertSong(SongMsg("s" + i, rev: (uint)i));
        uint r1 = _store.Usage().InventoryRevision;
        Assert.True(r1 > r0);

        InventoryPage p1 = _store.Inventory(0, 4);
        InventoryPage p2 = _store.Inventory(4, 4);
        InventoryPage p3 = _store.Inventory(8, 4);
        Assert.Equal(10u, p1.Total);
        Assert.Equal(r1, p1.Revision);
        Assert.Equal(4u, p2.First);
        Assert.Equal(2, p3.Entries.Count);
        Assert.Equal(Enumerable.Range(0, 10).Select(i => "s" + i),
            p1.Entries.Concat(p2.Entries).Concat(p3.Entries).Select(e => e.SongId));
        LibHaveEntry e3 = p1.Entries[3];
        Assert.Equal(3u, e3.DetailsRevision);
        Assert.Equal("form-s3", e3.FormId);
        Assert.Equal(new byte[32], e3.Sha256.ToArray());
        Assert.Equal(LibHaveFlags.None, e3.Flags);
        Assert.Equal("", e3.LyricsHash);

        // Lyrics, a cover and a result show in the flags, and each bumps the revision.
        _store.UpsertLyrics(LyricsMsg("s3"));
        _store.SetArt("s3", new byte[] { 0xFF, 0xD8, 1 });
        _store.AddResult(ResultMsg("s3"));
        e3 = _store.Inventory(3, 1).Entries.Single();
        Assert.Equal(LibHaveFlags.Lyrics | LibHaveFlags.Cover | LibHaveFlags.ResultWaiting, e3.Flags);
        Assert.Equal("h1", e3.LyricsHash);
        Assert.Equal(r1 + 3, _store.Usage().InventoryRevision);

        // Lists and sound don't change the inventory.
        _store.ReplaceLists(new LibListsMessage(1, Array.Empty<LibListEntry>()));
        _store.SetSound("{}");
        Assert.Equal(r1 + 3, _store.Usage().InventoryRevision);

        _store.MarkRemoved(new[] { "s0" }, T0);
        InventoryPage after = _store.Inventory(0, 500);
        Assert.Equal(9u, after.Total);
        Assert.DoesNotContain(after.Entries, e => e.SongId == "s0");
        Assert.Equal(r1 + 4, after.Revision);
    }

    // ---- Search

    [Fact]
    public void SearchFindsLatinByPrefixAndJapaneseByAnyPart()
    {
        _store.UpsertSong(SongMsg("en1", "Bohemian Rhapsody", "Queen", "A Night at the Opera"));
        _store.UpsertSong(SongMsg("en2", "Rhapsody in Blue", "Gershwin", "Classics"));
        _store.UpsertSong(SongMsg("ja1", "夜に駆ける", "YOASOBI", "THE BOOK"));
        _store.UpsertSong(SongMsg("ja2", "アイドル", "YOASOBI", "アイドル"));
        _store.UpsertSong(SongMsg("ja3", "ﾊﾟﾌﾟﾘｶ", "Foorin", "パプリカ")); // half-width kana title
        _store.UpsertSong(SongMsg("fr1", "Café crème", "Zoé", "Été"));

        Assert.Equal(new[] { "en1" }, _store.Search("bohem", 10).Select(s => s.SongId));
        Assert.Equal(new[] { "en1" }, _store.Search("QUEEN rhap", 10).Select(s => s.SongId));
        Assert.Equal(new[] { "en1", "en2" }, _store.Search("rhapsody", 10).Select(s => s.SongId).OrderBy(x => x));
        Assert.Equal(new[] { "ja1" }, _store.Search("駆け", 10).Select(s => s.SongId));
        Assert.Equal(new[] { "ja1" }, _store.Search("夜", 10).Select(s => s.SongId));
        Assert.Equal(new[] { "ja2" }, _store.Search("ドル", 10).Select(s => s.SongId));
        Assert.Equal(new[] { "ja3" }, _store.Search("パプリカ", 10).Select(s => s.SongId));
        Assert.Equal(new[] { "ja1", "ja2" }, _store.Search("yoasobi", 10).Select(s => s.SongId).OrderBy(x => x));
        Assert.Equal(new[] { "fr1" }, _store.Search("cafe", 10).Select(s => s.SongId));
        Assert.Empty(_store.Search("", 10));
        Assert.Empty(_store.Search("\"*) OR (", 10));
        Assert.Empty(_store.Search("nothing", 10));
        Assert.Single(_store.Search("rhapsody", 1));

        // A title match ranks above an album match.
        _store.UpsertSong(SongMsg("t", "Opera", "X", "Y"));
        Assert.Equal("t", _store.Search("opera", 10).First().SongId);

        _store.MarkRemoved(new[] { "ja1" }, T0);
        Assert.Empty(_store.Search("駆け", 10));
    }

    // ---- Removal

    [Fact]
    public void RemovedSongsAreHiddenAtOnceAndPurgedAfterTheGrace()
    {
        byte[] data = RandomNumberGenerator.GetBytes(1000);
        _store.UpsertSong(SongMsg("gone"));
        _store.UpsertSong(SongMsg("back"));
        StoredForm form = StoreFile("gone", "form-gone", data);
        StoreFile("back", "form-back", data);
        _store.SetArt("gone", new byte[] { 1, 2, 3 });
        string art = _store.ArtPath("gone")!;
        _store.UpsertLyrics(LyricsMsg("gone"));

        _store.MarkRemoved(new[] { "gone", "back" }, T0);
        Assert.NotNull(_store.Song("gone")!.RemovedAt);
        Assert.Equal(0u, _store.Usage().SongsHeld);

        // The phone has "back" again: it's no longer removed.
        _store.UpsertSong(SongMsg("back", rev: 2));
        Assert.Null(_store.Song("back")!.RemovedAt);

        Assert.Equal(0, _store.PurgeExpired(T0 + TimeSpan.FromDays(29)));
        Assert.True(File.Exists(form.Path));

        Assert.Equal(1, _store.PurgeExpired(T0 + TimeSpan.FromDays(31)));
        Assert.Null(_store.Song("gone"));
        Assert.Null(_store.Form("form-gone"));
        Assert.Null(_store.Lyrics("gone"));
        Assert.Null(_store.ArtPath("gone"));
        Assert.False(File.Exists(form.Path));
        Assert.False(File.Exists(art));
        Assert.NotNull(_store.Form("form-back"));
        Assert.True(File.Exists(_store.Form("form-back")!.Path));
    }

    [Fact]
    public void AListBringsARemovedSongBack()
    {
        _store.UpsertSong(SongMsg("s"));
        _store.MarkRemoved(new[] { "s" }, T0);
        _store.ReplaceListSongs("liked", 1, new[] { "s" });
        Assert.Null(_store.Song("s")!.RemovedAt);
    }

    [Fact]
    public void AFormSharedWithAKeptSongSurvivesThePurge()
    {
        byte[] data = RandomNumberGenerator.GetBytes(100);
        _store.UpsertSong(SongMsg("a", form: "shared"));
        _store.UpsertSong(SongMsg("b", form: "shared"));
        StoredForm f = StoreFile("a", "shared", data);
        _store.MarkRemoved(new[] { "a" }, T0);
        Assert.Equal(1, _store.PurgeRemoved(T0 + TimeSpan.FromSeconds(1)));
        Assert.True(File.Exists(f.Path));
        Assert.NotNull(_store.Form("shared"));
    }

    [Fact]
    public void ASongsOldFormGoesWhenItChangesForm()
    {
        byte[] data = RandomNumberGenerator.GetBytes(100);
        _store.UpsertSong(SongMsg("a", form: "old"));
        StoredForm f = StoreFile("a", "old", data);
        _store.UpsertSong(SongMsg("a", form: "new", rev: 2));
        Assert.Null(_store.Form("old"));
        Assert.False(File.Exists(f.Path));
    }

    // ---- Cap and usage

    [Fact]
    public void UsageCountsAudioArtStemsAndPartials()
    {
        _store.UpsertSong(SongMsg("s1"));
        StoreFile("s1", "form-s1", new byte[1000]);
        _store.SetArt("s1", new byte[200]);
        _store.SetStems("form-s1", 3000, T0);
        StoredForm part = _store.BeginForm(FileMsg("s2", "f2", new byte[5000]));
        _store.FormReceived("f2", 700);

        LibraryUsage u = _store.Usage();
        Assert.Equal(1000UL + 200 + 3000 + 700, u.BytesUsed);
        Assert.Equal(_free, u.BytesFree);
        Assert.Equal(1u, u.SongsHeld);
        Assert.True(_store.Inventory(0, 1).Entries.Single().Flags.HasFlag(LibHaveFlags.Stems));
        Assert.True(_store.HasStems("form-s1"));
        Assert.Equal(_store.StemsPath("form-s1", true), LibraryPaths.Stems(_store.Root, "form-s1", true));
    }

    [Fact]
    public void TheCapAndTheDiskDecideWhetherAFileFits()
    {
        Assert.Equal((ulong)(_free!.Value * LibraryStore.DefaultCapShare), _store.Cap);
        _store.UpsertSong(SongMsg("s1"));
        StoreFile("s1", "form-s1", new byte[1000]);
        _store.Cap = 1500;
        Assert.Equal(LibraryState.Ready, _store.State);
        Assert.True(_store.HasRoomFor(500));
        Assert.False(_store.HasRoomFor(501));
        Assert.Equal(LibraryState.DiskFull, _store.State);

        _store.Cap = 10_000;
        Assert.Equal(LibraryState.Ready, _store.State);
        _free = 100;
        Assert.False(_store.HasRoomFor(101));
        Assert.True(_store.HasRoomFor(100));

        _store.Cap = 500; // below what's used already
        Assert.False(_store.HasRoomFor(0));
        Reopen();
        Assert.Equal(500UL, _store.Cap);
    }

    [Fact]
    public void StemsAreEvictedLeastRecentlyUsedFirst()
    {
        _store.SetStems("a", 100, T0);
        _store.SetStems("b", 100, T0 + TimeSpan.FromMinutes(1));
        _store.SetStems("c", 100, T0 + TimeSpan.FromMinutes(2));
        _store.TouchStems("a", T0 + TimeSpan.FromMinutes(3));
        File.WriteAllBytes(_store.StemsPath("b", true), new byte[10]);
        Assert.Equal(1, _store.EvictStems(250));
        Assert.False(_store.HasStems("b"));
        Assert.False(File.Exists(_store.StemsPath("b", true)));
        Assert.True(_store.HasStems("a"));
        Assert.Equal(0, _store.EvictStems(250));
    }

    // ---- Lyrics and results

    [Fact]
    public void LyricsAndTheirPlanRoundTrip()
    {
        LibLyricsMessage m = LyricsMsg("s1");
        _store.UpsertLyrics(m);
        StoredLyrics l = _store.Lyrics("s1")!;
        Assert.Equal("h1", l.LyricsHash);
        Assert.Equal("key", l.AudioKey);
        Assert.Equal("ja", l.Language);
        Assert.Equal(new byte[] { 1, 2, 3 }, l.DisplayBody.ToArray());
        Assert.Equal(new byte[] { 4 }, l.ExtraBody.ToArray());
        Assert.Equal(7u, l.PlanHash);
        Assert.Equal(LibAlignWants.Align, l.Wants);
        Assert.Equal(m.Pieces, l.Plan);
        Assert.Null(_store.Lyrics("none"));
    }

    [Fact]
    public void ResultsQueueWaitAndAreDelivered()
    {
        _store.UpsertSong(SongMsg("s1"));
        _store.UpsertSong(SongMsg("s2"));
        _store.UpsertLyrics(LyricsMsg("s1"));
        _store.UpsertLyrics(LyricsMsg("s2", wants: LibAlignWants.No));
        Assert.Empty(_store.SongsToAlign(10)); // no audio yet
        StoreFile("s1", "form-s1", new byte[100]);
        StoreFile("s2", "form-s2", new byte[100]);
        Assert.Equal(new[] { "s1" }, _store.SongsToAlign(10));

        _store.AddResult(ResultMsg("s1", created: 5));
        Assert.Empty(_store.SongsToAlign(10));
        Assert.Equal(1u, _store.Usage().ResultsWaiting);
        LibResultMessage r = _store.WaitingResult("")!;
        Assert.Equal("s1", r.SongId);
        Assert.Equal(7u, r.PlanHash);
        Assert.Equal(new[] { 0.5f, 0.25f }, r.Rms);
        Assert.Equal(new[] { new UnitTime(0, 100), new UnitTime(100, 200) }, r.ByReadings.Single().Times);
        Assert.NotNull(_store.WaitingResult("s1"));
        Assert.Null(_store.WaitingResult("s2"));

        // A newer result replaces the one waiting.
        _store.AddResult(ResultMsg("s1", created: 9));
        Assert.Equal(1u, _store.Usage().ResultsWaiting);
        Assert.Equal(9UL, _store.WaitingResult("s1")!.CreatedUnixMs);

        _store.ResultDelivered("s1", LibResultAckResult.Stored);
        Assert.Null(_store.WaitingResult(""));
        Assert.Equal(0u, _store.Usage().ResultsWaiting);
        Assert.Empty(_store.SongsToAlign(10));

        // New lyrics (another hash) want timing again.
        _store.UpsertLyrics(LyricsMsg("s1", hash: "h2"));
        Assert.Equal(new[] { "s1" }, _store.SongsToAlign(10));
    }

    [Fact]
    public void SongsToAlignCanLeaveOutTheOnesAlreadyWordByWord()
    {
        _store.UpsertSong(SongMsg("s1"));
        _store.UpsertSong(SongMsg("s2"));
        StoreFile("s1", "form-s1", new byte[100]);
        StoreFile("s2", "form-s2", new byte[100]);
        // s1's lyrics came word by word; s2's only by line.
        _store.UpsertLyrics(LyricsMsg("s1", body: LyricsBody("s1", LyricsKind.SyncedByWord)));
        _store.UpsertLyrics(LyricsMsg("s2", body: LyricsBody("s2", LyricsKind.SyncedByLine)));
        Assert.Equal(new[] { "s1", "s2" }, _store.SongsToAlign(10));
        Assert.Equal(new[] { "s2" }, _store.SongsToAlign(10, onlyWithoutWordTiming: true));

        // The phone sending s1's lyrics again as lined ones makes it wanted there too.
        _store.UpsertLyrics(LyricsMsg("s1", hash: "h2", body: LyricsBody("s1", LyricsKind.SyncedByLine)));
        Assert.Equal(new[] { "s1", "s2" }, _store.SongsToAlign(10, onlyWithoutWordTiming: true));
    }

    /// <summary>A LYRICS body (the message's payload) of the kind given, with one line.</summary>
    private static byte[] LyricsBody(string songId, LyricsKind kind) => MessageCodec.Encode(
        new LyricsMessage(songId, kind, "test", 0,
            new[] { new LyricLine(0, 1000, "line", 0, Array.Empty<LyricWord>(), Array.Empty<LyricWord>()) }));

    [Fact]
    public void ArtAndSoundAreKept()
    {
        Assert.Null(_store.ArtPath("s1"));
        _store.SetArt("s1", new byte[] { 9, 8, 7 });
        string path = _store.ArtPath("s1")!;
        Assert.Equal(new byte[] { 9, 8, 7 }, File.ReadAllBytes(path));
        _store.SetArt("s1", ReadOnlyMemory<byte>.Empty);
        Assert.Null(_store.ArtPath("s1"));
        Assert.False(File.Exists(path));

        Assert.Null(_store.Sound());
        _store.SetSound("{\"schema\":1}");
        Reopen();
        Assert.Equal("{\"schema\":1}", _store.Sound());
    }

    // ---- Browsing

    [Fact]
    public void AlbumsAndArtistsGroupTheSongs()
    {
        _store.UpsertSong(SongMsg("1", "B song", "Ann", "Alpha"));
        _store.UpsertSong(SongMsg("2", "A song", "Ann", "Alpha"));
        _store.UpsertSong(SongMsg("3", "C song", "Bob", "Beta"));
        Assert.Equal(3, _store.SongCount());
        Assert.Equal(new[] { "2", "1", "3" }, _store.Songs(0, 10).Select(s => s.SongId));
        Assert.Equal(new[] { ("al-Alpha", 2), ("al-Beta", 1) }, _store.Albums().Select(a => (a.AlbumId, a.SongCount)));
        Assert.Equal("Ann", _store.Albums()[0].Artist);
        Assert.Equal(new[] { "1", "2" }, _store.AlbumSongs("al-Alpha").Select(s => s.SongId));
        Assert.Equal(new[] { ("a-Ann", 2), ("a-Bob", 1) }, _store.Artists().Select(a => (a.ArtistId, a.SongCount)));
        Assert.Equal(new[] { "3" }, _store.ArtistSongs("a-Bob").Select(s => s.SongId));
    }

    // ---- Crashes, concurrency, persistence

    [Fact]
    public void AWriteCutShortLeavesTheOldState()
    {
        _store.UpsertSong(SongMsg("a"));
        _store.ReplaceListSongs("liked", 1, new[] { "a" });
        uint revision = _store.Usage().InventoryRevision;

        _store.Fault = point => throw new IOException("crash at " + point);
        Assert.Throws<IOException>(() => _store.ReplaceListSongs("liked", 2, new[] { "x", "y" }));
        Assert.Throws<IOException>(() => _store.UpsertSong(SongMsg("b", "Brand new")));
        _store.Fault = null;

        Assert.Equal(new[] { "a" }, _store.ListSongs("liked"));
        Assert.Null(_store.Song("b"));
        Assert.Empty(_store.Search("brand", 10));
        Assert.Equal(revision, _store.Usage().InventoryRevision);

        // And the store goes on working.
        _store.UpsertSong(SongMsg("b", "Brand new"));
        Assert.Single(_store.Search("brand", 10));
    }

    [Fact]
    public async Task ReadersAndWritersCanWorkAtOnce()
    {
        var writers = Enumerable.Range(0, 4).Select(w => Task.Run(() =>
        {
            for (int i = 0; i < 40; i++)
            {
                _store.UpsertSong(SongMsg($"w{w}-{i}", $"Song {w} {i}"));
                if (i % 10 == 0) _store.ReplaceListSongs("l" + w, (uint)i, Enumerable.Range(0, i).Select(k => $"w{w}-{k}").ToList());
            }
        }));
        var readers = Enumerable.Range(0, 4).Select(_ => Task.Run(() =>
        {
            for (int i = 0; i < 40; i++)
            {
                InventoryPage page = _store.Inventory(0, 500);
                Assert.Equal((int)page.Total, page.Entries.Count);
                _store.Search("song", 20);
                _store.Usage();
            }
        }));
        await Task.WhenAll(writers.Concat(readers));
        Assert.Equal(160u, _store.Inventory(0, 500).Total);
        Assert.Equal(160u, _store.Usage().InventoryRevision);
    }

    [Fact]
    public void TheLibraryKeepsItsIdAndContentsAcrossRestarts()
    {
        string id = _store.LibraryId;
        Assert.True(Guid.TryParse(id, out _));
        _store.UpsertSong(SongMsg("s1", "Kept"));
        uint revision = _store.Usage().InventoryRevision;
        Reopen();
        Assert.Equal(id, _store.LibraryId);
        Assert.Equal("Kept", _store.Song("s1")!.Title);
        Assert.Equal(revision, _store.Usage().InventoryRevision);
        Assert.Single(_store.Search("kept", 10));
    }

    [Fact]
    public void AVersionZeroDatabaseIsMigratedAndANewerOneRefused()
    {
        _store.Dispose();
        SqliteConnection.ClearAllPools();
        string root = Path.Combine(_root, "old");
        Directory.CreateDirectory(root);
        string db = LibraryPaths.Database(root);
        using (var c = new SqliteConnection($"Data Source={db};Pooling=False"))
        {
            c.Open();
            using var cmd = c.CreateCommand();
            cmd.CommandText = "CREATE TABLE leftover(x); PRAGMA user_version = 0;";
            cmd.ExecuteNonQuery();
        }
        using (var migrated = new LibraryStore(root, _ => 1000))
        {
            migrated.UpsertSong(SongMsg("s"));
            Assert.NotNull(migrated.Song("s"));
        }
        SqliteConnection.ClearAllPools();
        using (var c = new SqliteConnection($"Data Source={db};Pooling=False"))
        {
            c.Open();
            using var cmd = c.CreateCommand();
            cmd.CommandText = "PRAGMA user_version";
            Assert.Equal((long)LibrarySchema.Version, (long)cmd.ExecuteScalar()!);
            cmd.CommandText = $"PRAGMA user_version = {LibrarySchema.Version + 1}";
            cmd.ExecuteNonQuery();
        }
        Assert.Throws<InvalidOperationException>(() => new LibraryStore(root, _ => 1000));
        SqliteConnection.ClearAllPools();
        _store = Open();
    }
}
