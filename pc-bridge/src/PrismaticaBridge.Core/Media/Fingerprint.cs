using System.Security.Cryptography;

namespace PrismaticaBridge.Core.Media;

/// <summary>
/// The port of the phone's <c>EnhanceKeys.fingerprint</c> (EnhanceStore.kt), byte for byte, so the PC computes the same
/// key over the same file: SHA-256 over the length (8 bytes, little-endian), the first 128 KB (the whole file when
/// shorter), and for files over 1 MiB also 128 KB from the middle (from length / 2 − 64 KB) and the last 128 KB; as
/// 64 lowercase hex digits. Vectors from the Kotlin side: tests/fixtures/fingerprint/vectors.json.
/// </summary>
public static class Fingerprint
{
    private const int Block = 128 * 1024;

    /// <summary>The fingerprint of <paramref name="path"/>, or null when it isn't a file.</summary>
    public static string? Of(string path)
    {
        if (!File.Exists(path)) return null;
        using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite, 1, FileOptions.RandomAccess);
        return Of(stream);
    }

    /// <summary>The fingerprint of a seekable stream's whole content (its position is moved).</summary>
    public static string Of(Stream stream)
    {
        long len = stream.Length;
        using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        Span<byte> lenBytes = stackalloc byte[8];
        for (int i = 0; i < 8; i++) lenBytes[i] = (byte)((ulong)len >> (8 * i));
        sha.AppendData(lenBytes);

        var buf = new byte[Block];
        stream.Position = 0;
        sha.AppendData(buf, 0, ReadFully(stream, buf, (int)Math.Min(Block, len)));
        if (len > 1024 * 1024)
        {
            foreach (long at in new[] { len / 2 - 64 * 1024, len - Block })
            {
                stream.Position = Math.Max(0, at);
                sha.AppendData(buf, 0, ReadFully(stream, buf, Block));
            }
        }
        return Convert.ToHexString(sha.GetHashAndReset()).ToLowerInvariant();
    }

    private static int ReadFully(Stream s, byte[] buf, int count)
    {
        int got = 0;
        while (got < count)
        {
            int n = s.Read(buf, got, count - got);
            if (n <= 0) break;
            got += n;
        }
        return got;
    }
}
