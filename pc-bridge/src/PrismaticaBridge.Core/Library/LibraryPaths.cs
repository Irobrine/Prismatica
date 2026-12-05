using System.Security.Cryptography;
using System.Text;

namespace PrismaticaBridge.Core.Library;

/// <summary>
/// Where the library's files are (docs/pc-library-sync.md, "Architecture"):
/// <code>
/// library\library.db
/// library\audio\&lt;2 hex&gt;\&lt;sha256(formId)&gt;.&lt;ext&gt;    (.part while it comes)
/// library\art\&lt;sha1(songId|albumId)&gt;.jpg
/// library\stems\&lt;formHash&gt;.v.pcm / .i.pcm
/// </code>
/// Pure functions: nothing here touches the disk. Relative paths (as the database keeps them) use the platform's
/// separator, so the library folder can move.
/// </summary>
public static class LibraryPaths
{
    public const string DatabaseName = "library.db";
    public const string AudioFolder = "audio";
    public const string ArtFolder = "art";
    public const string StemsFolder = "stems";
    public const string PartSuffix = ".part";

    /// <summary>The default library folder: <c>%LOCALAPPDATA%\PrismaticaBridge\library</c>.</summary>
    public static string DefaultRoot() =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PrismaticaBridge", "library");

    /// <summary>The folder to use: <paramref name="configured"/> when set (the bridge's Settings), else the default.</summary>
    public static string ResolveRoot(string? configured) =>
        string.IsNullOrWhiteSpace(configured) ? DefaultRoot() : Path.GetFullPath(configured);

    public static string Database(string root) => Path.Combine(root, DatabaseName);

    /// <summary>A form's hash: lowercase hex SHA-256 of its id's UTF-8 (names its audio file and its stems).</summary>
    public static string FormHash(string formId) => Hex(SHA256.HashData(Encoding.UTF8.GetBytes(formId)));

    /// <summary>
    /// A file extension the phone sent, made safe for a file name: lowercase ASCII letters and digits only, 1–10 of
    /// them, without the dot; anything else gives <c>bin</c>.
    /// </summary>
    public static string SafeExtension(string? extension)
    {
        string e = (extension ?? "").Trim().TrimStart('.').ToLowerInvariant();
        if (e.Length is 0 or > 10) return "bin";
        foreach (char c in e)
            if (!(c is >= 'a' and <= 'z' || c is >= '0' and <= '9')) return "bin";
        return e;
    }

    /// <summary><c>audio\&lt;2 hex&gt;\&lt;sha256(formId)&gt;.&lt;ext&gt;</c>, relative to the root.</summary>
    public static string AudioRelative(string formId, string extension)
    {
        string hash = FormHash(formId);
        return Path.Combine(AudioFolder, hash[..2], hash + "." + SafeExtension(extension));
    }

    public static string Audio(string root, string formId, string extension) => Path.Combine(root, AudioRelative(formId, extension));

    /// <summary>The file a form's bytes go to while they come in.</summary>
    public static string Part(string path) => path + PartSuffix;

    /// <summary><c>art\&lt;sha1(key)&gt;.jpg</c>, relative to the root; the key is a song id or an album id.</summary>
    public static string ArtRelative(string key) =>
        Path.Combine(ArtFolder, Hex(SHA1.HashData(Encoding.UTF8.GetBytes(key))) + ".jpg");

    public static string Art(string root, string key) => Path.Combine(root, ArtRelative(key));

    /// <summary><c>stems\&lt;formHash&gt;.v.pcm</c> (vocals) or <c>.i.pcm</c> (instrumental), relative to the root.</summary>
    public static string StemsRelative(string formId, bool vocals) =>
        Path.Combine(StemsFolder, FormHash(formId) + (vocals ? ".v.pcm" : ".i.pcm"));

    public static string Stems(string root, string formId, bool vocals) => Path.Combine(root, StemsRelative(formId, vocals));

    /// <summary>A relative path the database keeps, made absolute under <paramref name="root"/>.</summary>
    public static string Resolve(string root, string relative) => Path.Combine(root, relative);

    private static string Hex(byte[] bytes) => Convert.ToHexString(bytes).ToLowerInvariant();
}
