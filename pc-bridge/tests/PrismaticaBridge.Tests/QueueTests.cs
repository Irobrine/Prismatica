using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Core.Session;

namespace PrismaticaBridge.Tests;

public class QueueMirrorTests
{
    private static QueueItem Song(int p) => new($"u{p}", (uint)p, $"Title {p}", "Artist", 200_000);

    private static QueueItemsMessage Items(uint version, int first, int n) =>
        new(version, (uint)first, Enumerable.Range(first, n).Select(Song).ToArray());

    [Fact]
    public void Queue_ThenItems_FillPositions()
    {
        var q = new QueueMirror();
        Assert.Null(q.Snapshot);
        Assert.False(q.Apply(Items(1, 0, 5))); // no QUEUE yet: dropped
        Assert.True(q.Apply(new QueueMessage(1, 300, 150)));
        Assert.True(q.Apply(Items(1, 130, 25)));
        var s = q.Snapshot!;
        Assert.Equal(300, s.Count);
        Assert.Equal(150, s.Current);
        Assert.Equal(25, s.Items.Count);
        Assert.Equal(Song(140), s.ItemAt(140));
        Assert.Null(s.ItemAt(129));
    }

    [Fact]
    public void MovingOn_KeepsItems_NewVersion_DropsThem()
    {
        var q = new QueueMirror();
        q.Apply(new QueueMessage(1, 300, 150));
        q.Apply(Items(1, 140, 20));
        long rev = q.Snapshot!.Revision;
        Assert.True(q.Apply(new QueueMessage(1, 300, 151))); // next song: same list
        Assert.Equal(151, q.Snapshot!.Current);
        Assert.Equal(20, q.Snapshot.Items.Count);
        Assert.NotEqual(rev, q.Snapshot.Revision);
        Assert.False(q.Apply(new QueueMessage(1, 300, 151))); // nothing new

        Assert.True(q.Apply(new QueueMessage(2, 310, 3))); // reshuffled
        Assert.Empty(q.Snapshot!.Items);
        Assert.False(q.Apply(Items(1, 0, 10))); // a late answer for version 1: dropped
        Assert.Empty(q.Snapshot!.Items);
        Assert.True(q.Apply(Items(2, 0, 10)));
        Assert.Equal(10, q.Snapshot!.Items.Count);
    }

    [Fact]
    public void NoCurrent_AndItemsPastTheEnd()
    {
        var q = new QueueMirror();
        q.Apply(new QueueMessage(1, 10, QueueMessage.NoCurrent));
        Assert.Equal(-1, q.Snapshot!.Current);
        q.Apply(Items(1, 5, 10)); // 5..14 of a 10-song queue: only 5..9 kept
        Assert.Equal(new[] { 5, 6, 7, 8, 9 }, q.Snapshot!.Items.Keys.OrderBy(k => k));
        q.Apply(new QueueMessage(1, 10, 12)); // a current past the end means none
        Assert.Equal(-1, q.Snapshot!.Current);
    }

    [Fact]
    public void MissingRanges_SkipLoadedAndPending_SplitAt100_ClampToTheQueue()
    {
        var q = new QueueMirror();
        Assert.Empty(q.MissingRanges(0, 50, 0)); // no queue yet
        q.Apply(new QueueMessage(1, 300, 150));
        q.Apply(Items(1, 130, 71)); // 130..200 loaded
        Assert.Equal(new[] { (100, 30), (201, 50) }, q.MissingRanges(100, 250, 0));
        Assert.Equal(new[] { (0, 100), (100, 30) }, q.MissingRanges(-10, 140, 0));
        Assert.Equal(new[] { (280, 20) }, q.MissingRanges(280, 1000, 0));

        q.MarkRequested(100, 30, 1000);
        Assert.Equal(new[] { (201, 50) }, q.MissingRanges(100, 250, 2000)); // pending: not again
        q.Apply(Items(1, 100, 10)); // part answered
        Assert.Equal(new[] { (201, 50) }, q.MissingRanges(100, 250, 3000));
        // An unanswered request is asked again after the timeout.
        Assert.Equal(new[] { (110, 20), (201, 50) }, q.MissingRanges(100, 250, 1000 + QueueMirror.PendingTimeoutMs));
    }

    [Fact]
    public void NewVersion_ForgetsPending()
    {
        var q = new QueueMirror();
        q.Apply(new QueueMessage(1, 50, 0));
        q.MarkRequested(0, 50, 0);
        Assert.Empty(q.MissingRanges(0, 49, 10));
        q.Apply(new QueueMessage(2, 50, 0));
        Assert.Equal(new[] { (0, 50) }, q.MissingRanges(0, 49, 10));
    }

    [Fact]
    public void ThreadSafe_UnderConcurrentUpdatesAndReads()
    {
        var q = new QueueMirror();
        q.Apply(new QueueMessage(1, 10_000, 0));
        Parallel.Invoke(
            () => { for (int i = 0; i < 400; i++) q.Apply(Items(1, i * 25, 25)); },
            () => { for (int i = 0; i < 2000; i++) _ = q.MissingRanges(0, 9_999, i); },
            () => { for (int i = 0; i < 2000; i++) _ = q.Snapshot!.Items.Count; },
            () => { for (int i = 0; i < 400; i++) q.Apply(new QueueMessage(1, 10_000, (uint)i)); });
        Assert.Equal(10_000, q.Snapshot!.Items.Count);
        Assert.Empty(q.MissingRanges(0, 9_999, 0));
    }
}

public class QueueSessionTests : IDisposable
{
    private readonly ManualClock _clock = new();
    private readonly BridgeServer _server;

    public QueueSessionTests()
    {
        _server = new BridgeServer(new BridgeServerOptions { TickIntervalMs = 0 }, new FakeAudio(), _clock);
    }

    public void Dispose() => _server.Shutdown(TimeSpan.FromMilliseconds(200));

    private static void Sync(TestPhone phone, ulong token)
    {
        phone.Send(new PingMessage(token));
        while (phone.Next() is not PongMessage pong || pong.Token != token) { }
    }

    private static QueueItemsMessage Items(uint version, int first, int n) =>
        new(version, (uint)first, Enumerable.Range(first, n).Select(p => new QueueItem($"u{p}", (uint)p, $"T{p}", "A", 1000)).ToArray());

    [Fact]
    public void Queue_InTheSnapshot_ClearedWhenTheConnectionEnds()
    {
        var phone = new TestPhone(_server);
        phone.Hello();
        Assert.Null(_server.GetSnapshot().Queue);
        phone.Send(new QueueMessage(3, 300, 150));
        for (int f = 130; f < 200; f += 25) phone.Send(Items(3, f, Math.Min(25, 200 - f)));
        Sync(phone, 1);
        var q = _server.GetSnapshot().Queue!;
        Assert.Equal(3u, q.Version);
        Assert.Equal(150, q.Current);
        Assert.Equal(70, q.Items.Count);

        phone.Dispose();
        SpinWait.SpinUntil(() => !_server.IsConnected, 5000);
        Assert.Null(_server.GetSnapshot().Queue);

        using var again = new TestPhone(_server);
        again.Hello();
        Assert.Null(_server.GetSnapshot().Queue); // nothing carried over
    }

    [Fact]
    public void RequestQueueRange_AsksOnlyForWhatsMissing_InRequestsOf100_AndNotTwice()
    {
        using var phone = new TestPhone(_server);
        phone.Hello();
        Assert.Equal(0, _server.RequestQueueRange(0, 50)); // no queue known yet
        phone.Send(new QueueMessage(3, 1000, 500));
        phone.Send(Items(3, 490, 25));
        Sync(phone, 1);

        Assert.Equal(3, _server.RequestQueueRange(300, 600));
        Assert.Equal(new QueueRequestMessage(3, 300, 100), phone.Next());
        Assert.Equal(new QueueRequestMessage(3, 400, 90), phone.Next());   // up to 489
        Assert.Equal(new QueueRequestMessage(3, 515, 86), phone.Next());   // 515..600
        Assert.Equal(0, _server.RequestQueueRange(300, 600));              // all pending
        phone.ExpectNothingQueued();

        _clock.NowMs = QueueMirror.PendingTimeoutMs; // no answer for 5 s: asked again
        Assert.Equal(3, _server.RequestQueueRange(300, 600));
        phone.Next(); phone.Next(); phone.Next();
    }

    [Fact]
    public void RequestQueue_ClampsTo100_AndToTheQueue_NoOpWhenNotConnected()
    {
        Assert.False(_server.RequestQueue(0, 10));
        using var phone = new TestPhone(_server);
        phone.Hello();
        Assert.False(_server.RequestQueue(0, 10)); // connected, no queue yet
        phone.Send(new QueueMessage(9, 120, 0));
        Sync(phone, 1);
        Assert.True(_server.RequestQueue(0, 500));
        Assert.Equal(new QueueRequestMessage(9, 0, 100), phone.Next());
        Assert.True(_server.RequestQueue(110, 50));
        Assert.Equal(new QueueRequestMessage(9, 110, 10), phone.Next());
        Assert.False(_server.RequestQueue(120, 5)); // past the end
        phone.ExpectNothingQueued();
    }

    [Fact]
    public void PlayQueued_SendsCommand10_WithIndexAndUid()
    {
        Assert.False(_server.PlayQueued(3, "x"));
        using var phone = new TestPhone(_server);
        phone.Hello();
        Assert.True(_server.PlayQueued(42, "song-42"));
        Assert.Equal(new CommandMessage(BridgeCommand.PlayQueued, 42, "song-42"), phone.Next());
        // A uid given to another command isn't sent.
        Assert.True(_server.SendCommand(BridgeCommand.Next, 0, "ignored"));
        Assert.Equal(new CommandMessage(BridgeCommand.Next), phone.Next());
    }
}
