using Microsoft.Data.Sqlite;
using PrismaticaBridge.Core.Library;

namespace PrismaticaBridge.Tests;

public sealed class LibraryMoverTests : IDisposable
{
    private readonly string _base = Path.Combine(Path.GetTempPath(), "prism-move-" + Guid.NewGuid().ToString("N"));

    public LibraryMoverTests() => Directory.CreateDirectory(_base);

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        try { Directory.Delete(_base, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    private string Dir(string name) => Path.Combine(_base, name);

    /// <summary>A fake library: a real SQLite database holding <paramref name="id"/>, plus the files given.</summary>
    private static string MakeLibrary(string root, string id, params (string Relative, string Text)[] files)
    {
        Directory.CreateDirectory(root);
        string database = LibraryPaths.Database(root);
        using (var connection = new SqliteConnection(new SqliteConnectionStringBuilder
               {
                   DataSource = database,
                   Pooling = false,
               }.ToString()))
        {
            connection.Open();
            using var command = connection.CreateCommand();
            command.CommandText = "CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT NOT NULL); " +
                                  "INSERT INTO meta(key, value) VALUES('library_id', $id);";
            command.Parameters.AddWithValue("$id", id);
            command.ExecuteNonQuery();
        }
        foreach (var (relative, text) in files)
        {
            string path = Path.Combine(root, relative);
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            File.WriteAllText(path, text);
        }
        SqliteConnection.ClearAllPools();
        return root;
    }

    [Fact]
    public void ReadLibraryId_WorksOnALibraryTheStoreMade()
    {
        string root = Dir("store-made");
        string id;
        using (var store = new LibraryStore(root, _ => 100UL * 1024 * 1024 * 1024))
        {
            id = store.LibraryId;
            store.UpsertSong(new PrismaticaBridge.Core.Protocol.LibSongMessage(
                "s1", "form-s1", 1, "Song", Array.Empty<PrismaticaBridge.Core.Protocol.LibArtist>(), "Album", "", 1000,
                PrismaticaBridge.Core.Protocol.LibSongFlags.None, 0f, 0f, 1));
        }

        Assert.Equal(id, LibraryMover.ReadLibraryId(root));
    }

    [Fact]
    public void Move_OnOneVolume_RenamesTheWholeTree()
    {
        string source = MakeLibrary(Dir("source"), "id-1",
            ("audio/aa/a.webm", "audio bytes"), ("art/b.jpg", "cover bytes"), ("stems/c.v.pcm", "stem bytes"));
        string target = Dir("target");

        LibraryMovePlan plan = LibraryMover.Plan(source, target, "id-1");

        Assert.True(plan.CanMove, plan.Error);
        Assert.False(plan.ReuseExisting);
        Assert.False(plan.WillCopy, "temp folders are on one volume: a rename needs no copy");
        Assert.Equal(4L, plan.Files); // library.db plus the three files

        LibraryMoveResult result = LibraryMover.Move(plan);

        Assert.Equal(LibraryMoveOutcome.Moved, result.Outcome);
        Assert.False(Directory.Exists(source), "the old tree is gone after a rename");
        Assert.True(File.Exists(Path.Combine(target, "audio", "aa", "a.webm")));
        Assert.True(File.Exists(Path.Combine(target, "art", "b.jpg")));
        Assert.True(File.Exists(Path.Combine(target, "stems", "c.v.pcm")));
        Assert.Equal("id-1", LibraryMover.ReadLibraryId(target));
    }

    [Fact]
    public void Move_AcrossVolumes_CopiesChecksAndOnlyThenRemovesTheSource()
    {
        string source = MakeLibrary(Dir("source"), "id-2",
            ("audio/aa/a.webm", "audio bytes"), ("art/b.jpg", "cover bytes"), ("stems/c.v.pcm", "stem bytes"));
        string target = Dir("target");
        LibraryMovePlan plan = LibraryMover.Plan(source, target, "id-2", forceCopy: true);

        Assert.True(plan.CanMove, plan.Error);
        Assert.True(plan.WillCopy);

        var reports = new List<(long Done, long Total, string Step)>();
        LibraryMoveResult result = LibraryMover.Move(plan, new ListProgress(reports), forceCopy: true);

        Assert.Equal(LibraryMoveOutcome.Moved, result.Outcome);
        Assert.False(Directory.Exists(source), "the source goes once the copy is in place");
        Assert.False(Directory.Exists(target + ".moving"), "the staging folder is renamed away");
        Assert.Equal("audio bytes", File.ReadAllText(Path.Combine(target, "audio", "aa", "a.webm")));
        Assert.Equal("id-2", LibraryMover.ReadLibraryId(target));
        Assert.Equal(plan.Bytes, reports[^1].Done);
        Assert.Equal(plan.Bytes, reports[^1].Total);
    }

    [Fact]
    public void Plan_WithoutRoom_FailsBeforeTouchingAnything()
    {
        string source = MakeLibrary(Dir("source"), "id-3", ("audio/a.webm", "ten bytes!"));
        string target = Dir("target");

        LibraryMovePlan plan = LibraryMover.Plan(source, target, "id-3", _ => 1, forceCopy: true);

        Assert.False(plan.CanMove);
        Assert.Contains("room", plan.Error, StringComparison.OrdinalIgnoreCase);
        Assert.False(Directory.Exists(target));
        Assert.True(Directory.Exists(source));
    }

    [Fact]
    public void Plan_IntoTheLibraryItself_IsRefused()
    {
        string source = MakeLibrary(Dir("source"), "id-4", ("audio/a.webm", "x"));

        LibraryMovePlan plan = LibraryMover.Plan(source, Path.Combine(source, "audio", "inside"), "id-4");

        Assert.False(plan.CanMove);
        Assert.Contains("outside the library", plan.Error, StringComparison.OrdinalIgnoreCase);
    }

    [Fact]
    public void Plan_OntoANonEmptyFolder_IsRefused()
    {
        string source = MakeLibrary(Dir("source"), "id-5", ("audio/a.webm", "x"));
        string target = Dir("target");
        Directory.CreateDirectory(target);
        File.WriteAllText(Path.Combine(target, "something.txt"), "not a library");

        LibraryMovePlan plan = LibraryMover.Plan(source, target, "id-5");

        Assert.False(plan.CanMove);
        Assert.Contains("isn't empty", plan.Error, StringComparison.OrdinalIgnoreCase);
    }

    [Fact]
    public void Plan_OnAnotherLibrary_IsRefused()
    {
        string source = MakeLibrary(Dir("source"), "id-6", ("audio/a.webm", "x"));
        string target = MakeLibrary(Dir("target"), "someone-else", ("audio/keep.webm", "y"));

        LibraryMovePlan plan = LibraryMover.Plan(source, target, "id-6");

        Assert.False(plan.CanMove);
        Assert.Contains("different library", plan.Error, StringComparison.OrdinalIgnoreCase);
        Assert.True(File.Exists(Path.Combine(target, "audio", "keep.webm")), "the other library is untouched");
    }

    [Fact]
    public void Move_OntoTheSameLibrary_ReusesItAndRemovesTheOldCopy()
    {
        string source = MakeLibrary(Dir("source"), "id-7", ("audio/old.webm", "old"));
        string target = MakeLibrary(Dir("target"), "id-7", ("audio/kept.webm", "kept"));

        LibraryMovePlan plan = LibraryMover.Plan(source, target, "id-7");
        Assert.True(plan.CanMove, plan.Error);
        Assert.True(plan.ReuseExisting);

        LibraryMoveResult result = LibraryMover.Move(plan);

        Assert.Equal(LibraryMoveOutcome.ReusedExisting, result.Outcome);
        Assert.False(Directory.Exists(source), "the old copy goes");
        Assert.True(File.Exists(Path.Combine(target, "audio", "kept.webm")), "the copy there is kept as it is");
        Assert.Equal("id-7", LibraryMover.ReadLibraryId(target));
    }

    [Fact]
    public void Cancel_DuringTheCopy_LeavesTheSourceWholeAndNoStaging()
    {
        string source = MakeLibrary(Dir("source"), "id-8",
            ("audio/a.webm", "aaaa"), ("audio/b.webm", "bbbb"), ("art/c.jpg", "cccc"));
        string target = Dir("target");
        LibraryMovePlan plan = LibraryMover.Plan(source, target, "id-8", forceCopy: true);
        using var cancelled = new CancellationTokenSource();

        LibraryMoveResult result = LibraryMover.Move(plan, new CancelOnFirstReport(cancelled), cancelled.Token, forceCopy: true);

        Assert.Equal(LibraryMoveOutcome.Cancelled, result.Outcome);
        Assert.True(Directory.Exists(source), "the old library is untouched");
        Assert.True(File.Exists(Path.Combine(source, "audio", "a.webm")));
        Assert.True(File.Exists(Path.Combine(source, "audio", "b.webm")));
        Assert.True(File.Exists(Path.Combine(source, "art", "c.jpg")));
        Assert.False(Directory.Exists(target), "nothing was put in place");
        Assert.False(Directory.Exists(target + ".moving"), "the half copy is gone");
    }

    private sealed class ListProgress(List<(long Done, long Total, string Step)> reports)
        : IProgress<(long Done, long Total, string Step)>
    {
        public void Report((long Done, long Total, string Step) value) => reports.Add(value);
    }

    private sealed class CancelOnFirstReport(CancellationTokenSource cancelled)
        : IProgress<(long Done, long Total, string Step)>
    {
        public void Report((long Done, long Total, string Step) value) => cancelled.Cancel();
    }
}
