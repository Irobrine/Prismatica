using System.Globalization;
using System.Security.Cryptography;
using Microsoft.Data.Sqlite;

namespace PrismaticaBridge.Core.Library;

/// <summary>
/// What moving a library would do, checked before anything is touched: the folder in use, the folder picked, what the
/// source holds, and (for a copy) the room on the target drive. <see cref="Error"/> is null when the move can go ahead.
/// </summary>
public sealed record LibraryMovePlan(
    string Source,
    string Target,
    long Files,
    long Bytes,
    bool ReuseExisting,
    bool WillCopy,
    ulong? FreeBytes,
    string? Error)
{
    public bool CanMove => Error is null;
}

public enum LibraryMoveOutcome
{
    /// <summary>The library was moved and the old folder is gone.</summary>
    Moved,

    /// <summary>The target already held this very library (an earlier move that finished): the old folder was removed.</summary>
    ReusedExisting,

    /// <summary>Nothing was moved: the old library is untouched.</summary>
    Cancelled,

    /// <summary>The move failed; the old library is untouched (or, after the target was renamed into place, only its removal did).</summary>
    Failed,
}

public sealed record LibraryMoveResult(LibraryMoveOutcome Outcome, string Source, string Target, string? Error = null)
{
    public bool Succeeded => Outcome is LibraryMoveOutcome.Moved or LibraryMoveOutcome.ReusedExisting;
}

/// <summary>
/// Moves a library's whole folder (the database, audio, covers, stems: everything under <see cref="LibraryPaths"/>'s
/// root) to another folder. The store must be closed first: this type only touches files.
/// <para>
/// A move on one volume is a rename (<see cref="Directory.Move"/>), so it is quick and atomic. Across volumes the tree
/// is copied into <c>&lt;target&gt;.moving</c>, every file's length (and the database's SHA-256) is checked, the staging
/// folder is renamed into place, and only then is the old tree deleted: a failure or a cancel never leaves half a
/// library behind.
/// </para>
/// </summary>
public static class LibraryMover
{
    private const string MovingSuffix = ".moving";

    /// <summary>
    /// Checks a move of <paramref name="source"/> to <paramref name="target"/> without touching either. The chosen
    /// folder is the new library root. <paramref name="sourceLibraryId"/> is the running store's id (read from the
    /// source's database when null). <paramref name="freeSpace"/> gives a folder's free bytes (null: the drive's);
    /// <paramref name="forceCopy"/> makes it plan the copy path even on one volume (tests).
    /// </summary>
    public static LibraryMovePlan Plan(string source, string target, string? sourceLibraryId = null,
        Func<string, ulong?>? freeSpace = null, bool forceCopy = false)
    {
        string src, dst;
        try
        {
            src = Normalize(source);
            dst = Normalize(target);
        }
        catch (Exception e) when (e is ArgumentException or NotSupportedException or PathTooLongException)
        {
            return Unusable(source, target, "That isn't a folder.");
        }
        if (string.Equals(src, dst, StringComparison.OrdinalIgnoreCase))
            return Unusable(src, dst, "The library is already in that folder.");
        if (IsInside(dst, src))
            return Unusable(src, dst, "Pick a folder outside the library itself.");
        if (IsInside(src, dst))
            return Unusable(src, dst, "Pick a folder that doesn't contain the library.");
        if (!File.Exists(LibraryPaths.Database(src)))
            return Unusable(src, dst, $"There's no library in {src}.");

        string? id = sourceLibraryId ?? ReadLibraryId(src);
        if (string.IsNullOrEmpty(id))
            return Unusable(src, dst, $"The library in {src} can't be read.");

        bool reuse = false;
        if (File.Exists(LibraryPaths.Database(dst)))
        {
            string? other = ReadLibraryId(dst);
            if (string.IsNullOrEmpty(other))
                return Unusable(src, dst, "That folder has a library this bridge can't read. Pick another folder.");
            if (!string.Equals(other, id, StringComparison.Ordinal))
                return Unusable(src, dst, "That folder already has a different library in it. Pick another folder.");
            // A previous move of this very library finished (its rename happened) but the old folder wasn't removed.
            reuse = true;
        }
        else if (Directory.Exists(dst) && Directory.EnumerateFileSystemEntries(dst).Any())
        {
            return Unusable(src, dst, "That folder isn't empty. Pick a new or empty folder so the library has it to itself.");
        }

        long files = 0, bytes = 0;
        if (!reuse)
        {
            try
            {
                foreach (string file in Directory.EnumerateFiles(src, "*", SearchOption.AllDirectories))
                {
                    files++;
                    bytes += new FileInfo(file).Length;
                }
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException or System.Security.SecurityException)
            {
                return Unusable(src, dst, $"The library's files can't be read: {e.Message}");
            }
        }

        bool willCopy = !reuse && (forceCopy || !SameVolume(src, dst));
        ulong? free = null;
        if (willCopy)
        {
            free = freeSpace is not null ? freeSpace(dst) : FreeSpace(dst);
            if (free is ulong f && (ulong)bytes > f)
                return new LibraryMovePlan(src, dst, files, bytes, false, true, f,
                    $"There isn't enough room in {Path.GetPathRoot(dst)}: the library takes {Size((ulong)bytes)} and {Size(f)} is free.");
        }
        return new LibraryMovePlan(src, dst, files, bytes, reuse, willCopy, free, null);
    }

    /// <summary>
    /// Runs <paramref name="plan"/>. The progress is files copied / bytes (and the current file), or a step name when
    /// there is no count. Cancel is honoured before the old tree is touched and during a copy; the staging folder goes
    /// and the source stays.
    /// </summary>
    public static LibraryMoveResult Move(LibraryMovePlan plan,
        IProgress<(long Done, long Total, string Step)>? progress = null, CancellationToken cancel = default, bool forceCopy = false)
    {
        if (plan.Error is not null) return new LibraryMoveResult(LibraryMoveOutcome.Failed, plan.Source, plan.Target, plan.Error);
        try
        {
            cancel.ThrowIfCancellationRequested();
            if (plan.ReuseExisting)
            {
                progress?.Report((0, 0, "using the library already there"));
                RemoveSource(plan.Source);
                return new LibraryMoveResult(LibraryMoveOutcome.ReusedExisting, plan.Source, plan.Target);
            }
            if (forceCopy || plan.WillCopy)
            {
                CopyThenSwap(plan, progress, cancel);
            }
            else
            {
                progress?.Report((0, 0, "moving"));
                MoveOnOneVolume(plan.Source, plan.Target);
            }
            progress?.Report((plan.Bytes, plan.Bytes, "done"));
            return new LibraryMoveResult(LibraryMoveOutcome.Moved, plan.Source, plan.Target);
        }
        catch (OperationCanceledException)
        {
            progress?.Report((0, 0, "cancelled"));
            return new LibraryMoveResult(LibraryMoveOutcome.Cancelled, plan.Source, plan.Target);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or System.Security.SecurityException or InvalidOperationException)
        {
            return new LibraryMoveResult(LibraryMoveOutcome.Failed, plan.Source, plan.Target, e.Message);
        }
    }

    /// <summary>The library_id in a folder's database, or null when there is none (or it can't be read).</summary>
    public static string? ReadLibraryId(string root)
    {
        string database = LibraryPaths.Database(root);
        if (!File.Exists(database)) return null;
        try
        {
            var connectionString = new SqliteConnectionStringBuilder
            {
                DataSource = database,
                Mode = SqliteOpenMode.ReadOnly,
                Pooling = false,
            }.ToString();
            using var connection = new SqliteConnection(connectionString);
            connection.Open();
            using var command = connection.CreateCommand();
            command.CommandText = "SELECT value FROM meta WHERE key = 'library_id'";
            return command.ExecuteScalar() as string;
        }
        catch (Exception e) when (e is SqliteException or IOException or UnauthorizedAccessException)
        {
            return null;
        }
    }

    private static void MoveOnOneVolume(string source, string target)
    {
        if (Directory.Exists(target)) Directory.Delete(target, recursive: false);
        string? parent = Path.GetDirectoryName(target);
        if (!string.IsNullOrEmpty(parent)) Directory.CreateDirectory(parent);
        Directory.Move(source, target);
    }

    private static void CopyThenSwap(LibraryMovePlan plan,
        IProgress<(long Done, long Total, string Step)>? progress, CancellationToken cancel)
    {
        string staging = plan.Target + MovingSuffix;
        DeleteTree(staging);
        Directory.CreateDirectory(staging);
        try
        {
            long done = 0;
            foreach (string file in Directory.EnumerateFiles(plan.Source, "*", SearchOption.AllDirectories))
            {
                cancel.ThrowIfCancellationRequested();
                string relative = Path.GetRelativePath(plan.Source, file);
                string destination = Path.Combine(staging, relative);
                Directory.CreateDirectory(Path.GetDirectoryName(destination)!);
                File.Copy(file, destination, overwrite: true);
                done += new FileInfo(file).Length;
                progress?.Report((done, plan.Bytes, relative));
            }
            cancel.ThrowIfCancellationRequested();
            progress?.Report((done, plan.Bytes, "checking the copy"));
            Verify(plan.Source, staging, cancel);
            cancel.ThrowIfCancellationRequested();
            progress?.Report((done, plan.Bytes, "putting it in place"));
            if (Directory.Exists(plan.Target)) Directory.Delete(plan.Target, recursive: false);
            Directory.Move(staging, plan.Target);
        }
        catch
        {
            DeleteTree(staging);
            throw;
        }
        progress?.Report((plan.Bytes, plan.Bytes, "removing the old folder"));
        RemoveSource(plan.Source);
    }

    /// <summary>Every copied file's length matches, and the database's bytes do (SHA-256).</summary>
    private static void Verify(string source, string copy, CancellationToken cancel)
    {
        foreach (string file in Directory.EnumerateFiles(source, "*", SearchOption.AllDirectories))
        {
            cancel.ThrowIfCancellationRequested();
            string relative = Path.GetRelativePath(source, file);
            string destination = Path.Combine(copy, relative);
            if (!File.Exists(destination) || new FileInfo(destination).Length != new FileInfo(file).Length)
                throw new IOException($"the copy of {relative} doesn't match the original");
        }
        string database = LibraryPaths.Database(source);
        if (!File.Exists(database)) return;
        string copied = LibraryPaths.Database(copy);
        if (!File.Exists(copied) || !Hash(database).AsSpan().SequenceEqual(Hash(copied)))
            throw new IOException("the copied library database doesn't match the original");
    }

    private static byte[] Hash(string file)
    {
        using var stream = File.OpenRead(file);
        return SHA256.HashData(stream);
    }

    private static void RemoveSource(string source)
    {
        try
        {
            if (Directory.Exists(source)) Directory.Delete(source, recursive: true);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or System.Security.SecurityException)
        {
            // The library is in its new home already; a leftover old folder is not worth failing the move for.
        }
    }

    private static void DeleteTree(string path)
    {
        try
        {
            if (Directory.Exists(path)) Directory.Delete(path, recursive: true);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or System.Security.SecurityException)
        {
        }
    }

    /// <summary>A full path with its trailing separators removed, except a drive or share root's own separator.</summary>
    private static string Normalize(string path)
    {
        string full = Path.GetFullPath(path);
        string root = Path.GetPathRoot(full) ?? "";
        return full.Length > root.Length
            ? full.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar)
            : full;
    }

    private static bool IsInside(string child, string parent)
    {
        string prefix = parent.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;
        return child.StartsWith(prefix, StringComparison.OrdinalIgnoreCase);
    }

    private static bool SameVolume(string a, string b) =>
        string.Equals(Path.GetPathRoot(a), Path.GetPathRoot(b), StringComparison.OrdinalIgnoreCase);

    /// <summary>The free space available to <paramref name="path"/>'s volume (null when it can't be read).</summary>
    public static ulong? FreeSpaceOf(string path) => FreeSpace(path);

    private static ulong? FreeSpace(string path)
    {
        try
        {
            string root = Path.GetPathRoot(Path.GetFullPath(path))!;
            return (ulong)new DriveInfo(root).AvailableFreeSpace;
        }
        catch (Exception e) when (e is ArgumentException or IOException or UnauthorizedAccessException)
        {
            return null;
        }
    }

    private static string Size(ulong bytes) => bytes >= 1_000_000_000
        ? (bytes / 1e9).ToString("0.0", CultureInfo.InvariantCulture) + " GB"
        : (bytes / 1e6).ToString("0", CultureInfo.InvariantCulture) + " MB";

    private static LibraryMovePlan Unusable(string source, string target, string why) =>
        new(source, target, 0, 0, false, false, null, why);
}
