using PrismaticaBridge.Core.Library;

namespace PrismaticaBridge.Tests;

public class LibraryPathsTests
{
    private const string Root = @"C:\lib";

    [Fact]
    public void AudioGoesUnderTwoHexOfTheFormsSha256()
    {
        // sha256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
        Assert.Equal("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", LibraryPaths.FormHash("abc"));
        Assert.Equal(Path.Combine(Root, "audio", "ba", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad.webm"),
            LibraryPaths.Audio(Root, "abc", "webm"));
        Assert.Equal(LibraryPaths.Audio(Root, "abc", "webm") + ".part", LibraryPaths.Part(LibraryPaths.Audio(Root, "abc", "webm")));
    }

    [Fact]
    public void ArtIsTheKeysSha1()
    {
        // sha1("abc") = a9993e364706816aba3e25717850c26c9cd0d89d
        Assert.Equal(Path.Combine(Root, "art", "a9993e364706816aba3e25717850c26c9cd0d89d.jpg"), LibraryPaths.Art(Root, "abc"));
    }

    [Fact]
    public void StemsAreNamedByTheFormHash()
    {
        string hash = LibraryPaths.FormHash("f1");
        Assert.Equal(Path.Combine(Root, "stems", hash + ".v.pcm"), LibraryPaths.Stems(Root, "f1", vocals: true));
        Assert.Equal(Path.Combine(Root, "stems", hash + ".i.pcm"), LibraryPaths.Stems(Root, "f1", vocals: false));
    }

    [Theory]
    [InlineData("webm", "webm")]
    [InlineData(".M4A", "m4a")]
    [InlineData("flac", "flac")]
    [InlineData("", "bin")]
    [InlineData("..\\evil", "bin")]
    [InlineData("a/b", "bin")]
    [InlineData("mp3 ", "mp3")]
    [InlineData("waytoolongextension", "bin")]
    public void ExtensionsFromThePhoneAreMadeSafe(string given, string expected) =>
        Assert.Equal(expected, LibraryPaths.SafeExtension(given));

    [Fact]
    public void RootDefaultsToLocalAppData()
    {
        string expected = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PrismaticaBridge", "library");
        Assert.Equal(expected, LibraryPaths.DefaultRoot());
        Assert.Equal(expected, LibraryPaths.ResolveRoot(null));
        Assert.Equal(expected, LibraryPaths.ResolveRoot("  "));
        Assert.Equal(Path.GetFullPath(@"D:\Music\lib"), LibraryPaths.ResolveRoot(@"D:\Music\lib"));
        Assert.Equal(Path.Combine(Root, "library.db"), LibraryPaths.Database(Root));
    }
}
