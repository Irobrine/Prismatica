using System.Collections.Immutable;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class LibraryStartCodecTests
{
    private static readonly ListEntry[] Lists =
    {
        new("songs", ListKind.LibrarySongs, "Songs", 1200),
        new("home:made_for_you", ListKind.HomeSection, "Für dich", 6),
        new("lib:playlists", ListKind.LibraryPill, "Playlists", 6),
        new("lib:songs", ListKind.LibraryPill, "Titel", 1200),
    };

    private static ListsMessage RoundTrip(ListsMessage m) =>
        Assert.IsType<ListsMessage>(new MessageReader(new MemoryStream(MessageCodec.Encode(m))).Read());

    [Fact]
    public void TheNewKinds_AndTheStartPill_RoundTrip()
    {
        var m = new ListsMessage(3, Lists, new[] { new SearchPill("TOP", "Top results") }, "lib:songs");
        var back = RoundTrip(m);
        Assert.Equal(m, back);
        Assert.Equal("lib:songs", back.LibraryStart);
        Assert.Equal(ListKind.HomeSection, back.Lists[1].Kind);
        Assert.Equal(ListKind.LibraryPill, back.Lists[2].Kind);
    }

    [Fact]
    public void TheStartPill_IsTheTrailingString_AfterThePills()
    {
        var bytes = MessageCodec.Encode(new ListsMessage(1, Array.Empty<ListEntry>(), new[] { new SearchPill("A", "a") }, "lib:x"));
        // ... u8 1 pill, "A", "a", then str "lib:x".
        Assert.Equal(new byte[] { 1, 1, 0, (byte)'A', 1, 0, (byte)'a', 5, 0, (byte)'l', (byte)'i', (byte)'b', (byte)':', (byte)'x' }, bytes[^14..]);
    }

    [Fact]
    public void WithoutSearchPills_AnEmptyPillBlockComesFirst()
    {
        var back = RoundTrip(new ListsMessage(1, Lists, null, "lib:playlists"));
        Assert.Equal("lib:playlists", back.LibraryStart);
        Assert.Empty(back.Pills!); // the block had to be there (fields are in order): no pills
    }

    [Fact]
    public void AnOlderPhone_WithoutTheField_OrWithoutPills_ReadsAsNone()
    {
        var withPills = RoundTrip(new ListsMessage(1, Lists, new[] { new SearchPill("TOP", "Top results") }));
        Assert.Null(withPills.LibraryStart);
        Assert.Single(withPills.Pills!);
        var oldest = RoundTrip(new ListsMessage(1, Lists));
        Assert.Null(oldest.Pills);
        Assert.Null(oldest.LibraryStart);
    }

    [Fact]
    public void TheCatalog_PassesTheStartPillOn()
    {
        var catalog = new ListCatalog();
        catalog.Apply(new ListsMessage(1, Lists, null, "lib:songs"));
        Assert.Equal("lib:songs", catalog.Snapshot(0).LibraryStart);
        catalog.Apply(new ListsMessage(2, Lists));
        Assert.Null(catalog.Snapshot(0).LibraryStart);
    }
}

public class PillTabTests
{
    private static CatalogSnapshot Catalog(string? start, params ListEntry[] lists) =>
        new(1, lists, ImmutableDictionary<string, ListSnapshot>.Empty, new SearchSnapshot("", SearchStatus.None)) { LibraryStart = start };

    private static readonly ListEntry[] All =
    {
        new("songs", ListKind.LibrarySongs, "Songs", 1200),
        new("home:quick_picks", ListKind.HomeSection, "Quick picks", 20),
        new("lib:playlists", ListKind.LibraryPill, "Playlists", 6),
        new("lib:songs", ListKind.LibraryPill, "Songs", 1200),
        new("home:made_for_you", ListKind.HomeSection, "Made for you", 6),
        new("lib:albums", ListKind.LibraryPill, "Albums", 42),
        new("lib:artists", ListKind.LibraryPill, "Artists", 30),
        new("lib:history", ListKind.LibraryPill, "History", 100),
    };

    [Fact]
    public void Pills_AreTheTabsKind_InListsOrder()
    {
        var c = Catalog(null, All);
        Assert.Equal(new[] { "lib:playlists", "lib:songs", "lib:albums", "lib:artists", "lib:history" },
            new PillTab(ListKind.LibraryPill).PillsOf(c).Select(p => p.Id));
        Assert.Equal(new[] { "home:quick_picks", "home:made_for_you" }, new PillTab(ListKind.HomeSection).PillsOf(c).Select(p => p.Id));
    }

    [Fact]
    public void Library_StartsOnThePhonesStartPill()
    {
        var tab = new PillTab(ListKind.LibraryPill);
        Assert.Equal("lib:songs", tab.Current(Catalog("lib:songs", All)));
        Assert.Equal("lib:songs", tab.DefaultPill(Catalog("lib:songs", All)));
    }

    [Fact]
    public void Library_WithoutTheField_OrAStartItDoesntList_StartsOnTheFirst()
    {
        var tab = new PillTab(ListKind.LibraryPill);
        Assert.Equal("lib:playlists", tab.Current(Catalog(null, All)));
        Assert.Equal("lib:playlists", tab.Current(Catalog("lib:podcasts", All)));
    }

    [Fact]
    public void Home_StartsOnItsFirstSection_WhateverLibrarysStart()
    {
        var tab = new PillTab(ListKind.HomeSection);
        Assert.Equal("home:quick_picks", tab.Current(Catalog("lib:songs", All)));
    }

    [Fact]
    public void APickedPill_IsKept_WhileThePhoneListsIt()
    {
        var tab = new PillTab(ListKind.LibraryPill);
        tab.Pick("lib:albums");
        Assert.Equal("lib:albums", tab.Current(Catalog("lib:songs", All)));
        // Gone for now: the default; back again: the pick.
        var without = All.Where(l => l.Id != "lib:albums").ToArray();
        Assert.Equal("lib:songs", tab.Current(Catalog("lib:songs", without)));
        Assert.Equal("lib:albums", tab.Current(Catalog("lib:songs", All)));
    }

    [Fact]
    public void AnOlderPhone_NoPills_NoTab()
    {
        var old = Catalog(null, new ListEntry("songs", ListKind.LibrarySongs, "Songs", 1200));
        Assert.Empty(new PillTab(ListKind.LibraryPill).PillsOf(old));
        Assert.Null(new PillTab(ListKind.HomeSection).Current(old));
        Assert.Empty(new PillTab(ListKind.HomeSection).PillsOf(null));
    }
}
