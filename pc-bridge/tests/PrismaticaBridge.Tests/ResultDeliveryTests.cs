using System.Collections.Concurrent;
using System.Security.Cryptography;
using Microsoft.Data.Sqlite;
using PrismaticaBridge.Core.Library;
using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public sealed class ResultDeliveryTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "prism-results-" + Guid.NewGuid().ToString("N"));
    private readonly LibraryStore _store;
    private readonly ResultDelivery _delivery;

    public ResultDeliveryTests()
    {
        _store = new LibraryStore(_root, _ => 100UL * 1024 * 1024 * 1024);
        _delivery = new ResultDelivery(_store);
    }

    public void Dispose()
    {
        _delivery.Dispose();
        _store.Dispose();
        SqliteConnection.ClearAllPools();
        try { Directory.Delete(_root, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
    }

    private void AddSong(string songId, string hash = "h1")
    {
        string formId = "form-" + songId;
        _store.UpsertSong(new LibSongMessage(songId, formId, 1, "T", new[] { new LibArtist("A", "a") }, "Al", "al", 1000, LibSongFlags.None, -14f, -1f, 2));
        byte[] data = { 1, 2, 3, (byte)songId.Length };
        StoredForm part = _store.BeginForm(new LibFileMessage(1, songId, formId, "audio/webm", "webm", (ulong)data.Length, SHA256.HashData(data), 1000, Array.Empty<float>()));
        File.WriteAllBytes(part.Path, data);
        _store.CompleteForm(formId, "fp", 48000, 2, 48000, 0, FormState.Complete);
        _store.UpsertLyrics(new LibLyricsMessage(songId, new byte[] { 1 }, ReadOnlyMemory<byte>.Empty, hash, "key", "ja", LibAlignWants.Align, 7,
            new[] { new LibPlanPiece(0, 1000, new[] { new LibPlanUnit("a", "", 0, 0, 1, 0) }) }));
    }

    private static LibResultMessage Result(string songId, string hash = "h1", ulong created = 1000) =>
        new(songId, hash, "key", "ja", false, "fp", "aligner-1", "", 7, created,
            new[] { new AlignedPiece(0.9f, new[] { new UnitTime(0, 100) }, new byte[] { 200 }) }, null, new[] { 0.5f, 0.25f });

    private async Task Deliver(ResultFakeLink link, BridgeMessage message)
    {
        Assert.True(_delivery.OnMessage(link, message));
        await _delivery.FlushAsync();
    }

    [Fact]
    public async Task NothingWaitingGetsNoAnswer()
    {
        var link = new ResultFakeLink();
        await Deliver(link, new LibResultRequestMessage(""));
        await Deliver(link, new LibResultRequestMessage("s1"));
        Assert.Empty(link.Sent);
    }

    [Fact]
    public async Task TheNextWaitingAndASongsResultAreSent()
    {
        AddSong("s1");
        AddSong("s2");
        _store.AddResult(Result("s2", created: 2000));
        _store.AddResult(Result("s1", created: 1000));
        var link = new ResultFakeLink();

        await Deliver(link, new LibResultRequestMessage(""));
        Assert.Equal(Result("s1", created: 1000), Assert.Single(link.Sent));
        await Deliver(link, new LibResultRequestMessage("s2"));
        Assert.Equal(Result("s2", created: 2000), link.Sent.Last());
        Assert.Equal(2, _delivery.Sent);
        // Sending isn't delivering: both still wait until the phone answers.
        Assert.Equal(2u, _store.Usage().ResultsWaiting);
    }

    [Theory]
    [InlineData(LibResultAckResult.Stored)]
    [InlineData(LibResultAckResult.Stale)]
    [InlineData(LibResultAckResult.KeptOwn)]
    public async Task AnAckMarksItDeliveredAndItIsNotTimedAgain(LibResultAckResult answer)
    {
        AddSong("s1");
        AddSong("s2");
        _store.AddResult(Result("s1"));
        Assert.Equal(new[] { "s2" }, _store.SongsToAlign(10));
        Assert.Equal(1u, _store.UsageWaiting());
        var link = new ResultFakeLink();

        await Deliver(link, new LibResultRequestMessage(""));
        await Deliver(link, new LibResultAckMessage("s1", answer));
        Assert.Null(_store.WaitingResult("s1"));
        Assert.Null(_store.WaitingResult(""));
        Assert.Equal(0u, _store.UsageWaiting());
        // Whatever the phone did, the same keys aren't queued again …
        Assert.Equal(new[] { "s2" }, _store.SongsToAlign(10));
        Assert.Equal(1, _delivery.Acknowledged);

        // … but lyrics the phone sends again with new keys are.
        _store.UpsertLyrics(new LibLyricsMessage("s1", new byte[] { 2 }, ReadOnlyMemory<byte>.Empty, "h2", "key", "ja", LibAlignWants.Align, 8,
            new[] { new LibPlanPiece(0, 1000, new[] { new LibPlanUnit("a", "", 0, 0, 1, 0) }) }));
        Assert.Equal(new[] { "s1", "s2" }, _store.SongsToAlign(10));
    }

    [Fact]
    public async Task AnAckForNothingChangesNothing()
    {
        AddSong("s1");
        int changes = 0;
        _store.Changed += () => Interlocked.Increment(ref changes);
        var link = new ResultFakeLink();
        await Deliver(link, new LibResultAckMessage("s1", LibResultAckResult.Stale));
        await Deliver(link, new LibResultAckMessage("", LibResultAckResult.Stale));
        Assert.Equal(0, changes);
    }

    [Fact]
    public async Task APhoneWithoutTheLibraryIsNotAnswered()
    {
        AddSong("s1");
        _store.AddResult(Result("s1"));
        var link = new ResultFakeLink { PhoneFlags = 0 };
        await Deliver(link, new LibResultRequestMessage(""));
        await Deliver(link, new LibResultAckMessage("s1", LibResultAckResult.Stored));
        Assert.Empty(link.Sent);
        Assert.NotNull(_store.WaitingResult("s1"));
    }

    [Fact]
    public void OtherMessagesAreLeftToOtherExtensions()
    {
        var link = new ResultFakeLink();
        Assert.False(_delivery.OnMessage(link, new LibSoundMessage("{}")));
        Assert.Equal(0, ((IBridgeExtension)_delivery).WelcomeFlags);
    }

    [Fact]
    public async Task LibraryCarriesTheResultsWaiting()
    {
        long now = 10_000;
        using var server = new LibrarySyncServer(_store, null, null, () => now, null, purgeTimer: false);
        var link = new ResultFakeLink();
        server.OnWelcome(link);
        await server.FlushAsync();
        Assert.Equal(0u, link.Sent.OfType<LibraryMessage>().Last().ResultsWaiting);

        AddSong("s1");
        _store.AddResult(Result("s1"));
        now += 2000;
        server.OnTick(link, now);
        await server.FlushAsync();
        Assert.Equal(1u, link.Sent.OfType<LibraryMessage>().Last().ResultsWaiting);

        await Deliver(link, new LibResultRequestMessage(""));
        await Deliver(link, new LibResultAckMessage("s1", LibResultAckResult.Stored));
        now += 2000;
        server.OnTick(link, now);
        await server.FlushAsync();
        Assert.Equal(0u, link.Sent.OfType<LibraryMessage>().Last().ResultsWaiting);
    }

    [Fact]
    public async Task OfflineResultsReachThePhone()
    {
        // The aligner's result (fake engine) goes out as LIB_RESULT, encodes, and an ack ends its wait.
        AddSong("s1");
        var engine = new OfflineFakeEngine();
        using var aligner = new OfflineAligner(_store, engine, Path.Combine(_root, "work"), () => false, null, new OfflineFakeDecoders(),
            () => DateTimeOffset.FromUnixTimeMilliseconds(5000), start: false);
        aligner.Enqueue("s1");
        Assert.True(aligner.RunOnce());

        var link = new ResultFakeLink();
        await Deliver(link, new LibResultRequestMessage("s1"));
        var sent = Assert.IsType<LibResultMessage>(Assert.Single(link.Sent));
        Assert.Equal(5000ul, sent.CreatedUnixMs);
        byte[] encoded = MessageCodec.Encode(sent);
        var decoded = MessageCodec.Decode(encoded[0], encoded.AsMemory(ProtocolConstants.HeaderSize));
        Assert.Equal(sent, decoded);

        await Deliver(link, new LibResultAckMessage("s1", LibResultAckResult.Stored));
        Assert.Equal(0u, _store.UsageWaiting());
        Assert.False(aligner.RunOnce());
        Assert.Equal(OfflineAlignerState.Idle, aligner.Snapshot.State);
    }
}

internal static class ResultStoreExtensions
{
    public static uint UsageWaiting(this LibraryStore store) => store.Usage().ResultsWaiting;
}

internal sealed class ResultFakeLink : IExtensionLink
{
    private readonly ConcurrentQueue<BridgeMessage> _sent = new();

    public int Id => 1;
    public string PhoneName => "Phone";
    public ushort PhoneFlags { get; init; } = ProtocolConstants.FlagLibrary;
    public bool IsWired => true;
    public long QueuedBytes => 0;
    public bool IsClosed { get; set; }

    public IReadOnlyList<BridgeMessage> Sent => _sent.ToArray();

    public bool Send(BridgeMessage message)
    {
        if (IsClosed) return false;
        _sent.Enqueue(message);
        return true;
    }
}
