using System.Text.Json;
using PrismaticaBridge.Core.Media;

namespace PrismaticaBridge.Tests;

/// <summary>
/// <see cref="Fingerprint"/> against the phone's <c>EnhanceKeys.fingerprint</c>: the vectors FingerprintVectorsTest.kt
/// writes to tests/fixtures/fingerprint/ (files and vectors.json).
/// </summary>
public class FingerprintTests
{
    private static string Dir => Path.Combine(MediaFixtures.FixturesRoot, "fingerprint");

    public static IEnumerable<object[]> Vectors()
    {
        using var doc = JsonDocument.Parse(File.ReadAllText(Path.Combine(Dir, "vectors.json")));
        foreach (var v in doc.RootElement.GetProperty("vectors").EnumerateArray())
            yield return new object[] { v.GetProperty("file").GetString()!, v.GetProperty("size").GetInt32(), v.GetProperty("fingerprint").GetString()! };
    }

    [Theory]
    [MemberData(nameof(Vectors))]
    public void FileMatchesThePhone(string file, int size, string expected)
    {
        string path = Path.Combine(Dir, file);
        Assert.Equal(size, new FileInfo(path).Length);
        Assert.Equal(expected, Fingerprint.Of(path));
    }

    [Theory]
    [MemberData(nameof(Vectors))]
    public void GeneratedContentMatchesThePhone(string file, int size, string expected)
    {
        _ = file;
        using var ms = new MemoryStream(Content(size));
        Assert.Equal(expected, Fingerprint.Of(ms));
    }

    [Fact]
    public void MissingFileHasNone() => Assert.Null(Fingerprint.Of(Path.Combine(Dir, "no-such-file.bin")));

    [Fact]
    public void LengthCounts()
    {
        // Same leading bytes, different lengths: different fingerprints.
        Assert.NotEqual(Fingerprint.Of(new MemoryStream(new byte[10])), Fingerprint.Of(new MemoryStream(new byte[11])));
    }

    /// <summary>FingerprintVectorsTest.content: byte i = ((i × 2654435761 + n × 40503) >>> 11) &amp; 0xFF.</summary>
    private static byte[] Content(int size)
    {
        var b = new byte[size];
        for (int i = 0; i < size; i++) b[i] = (byte)(((ulong)i * 2654435761UL + (ulong)size * 40503UL) >> 11);
        return b;
    }
}
