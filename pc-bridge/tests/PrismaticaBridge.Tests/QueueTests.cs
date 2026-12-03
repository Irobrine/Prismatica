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

public class QueuePickAndMoveTests
{
    private static QueueItem Song(int id, int pos) => new($"u{id}", (uint)pos, $"Title {id}", "Artist", 200_000);

    /// <summary>A mirror of version 1: 20 songs, ids = positions, all loaded, current 5.</summary>
    private static QueueMirror Mirror()
    {
        var q = new QueueMirror();
        q.Apply(new QueueMessage(1, 20, 5));
        q.Apply(new QueueItemsMessage(1, 0, Enumerable.Range(0, 20).Select(i => Song(i, i)).ToArray()));
        return q;
    }

    private static string[] Uids(QueueMirror q, int first, int last) =>
        Enumerable.Range(first, last - first + 1).Select(p => q.Snapshot!.ItemAt(p)?.Uid ?? "?").ToArray();

    // ---- Pick (instant highlight) ----

    [Fact]
    public void Pick_ShowsAtOnce_ThenTheNextQueueWins()
    {
        var q = Mirror();
        q.Pick("u12", 12, 1000);
        Assert.Equal(12, q.Snapshot!.Highlighted);
        Assert.Equal(5, q.Snapshot.Current); // the phone's own is unchanged
        q.Apply(new QueueMessage(1, 20, 12)); // the phone confirms
        Assert.Equal(12, q.Snapshot!.Highlighted);
        Assert.Equal(-2, q.Snapshot.ShownCurrent);
    }

    [Fact]
    public void Pick_AnyQueueAfterIt_IsTheTruth()
    {
        var q = Mirror();
        q.Pick("u12", 12, 1000);
        q.Apply(new QueueMessage(1, 20, 6)); // the phone went elsewhere (or ignored it)
        Assert.Equal(6, q.Snapshot!.Highlighted);
        var same = Mirror();
        same.Pick("u12", 12, 1000);
        same.Apply(new QueueMessage(1, 20, 5)); // even a QUEUE that changes nothing ends the pick
        Assert.Equal(5, same.Snapshot!.Highlighted);
    }

    [Fact]
    public void Pick_DroppedAfter3s_WithoutAnswer()
    {
        var q = Mirror();
        q.Pick("u12", 12, 1000);
        q.Expire(3999);
        Assert.Equal(12, q.Snapshot!.Highlighted);
        q.Expire(1000 + QueueMirror.PickTimeoutMs);
        Assert.Equal(5, q.Snapshot!.Highlighted);
    }

    [Fact]
    public void Pick_FollowsTheUid_IntoANewVersion_WithoutTheOldCurrent()
    {
        var q = Mirror();
        q.Pick("u12", 12, 1000);
        // Reshuffled after the jump: version 2, and its current isn't the old 5.
        q.Apply(new QueueMessage(2, 20, 0));
        Assert.Equal(0, q.Snapshot!.Highlighted); // the new list's current until the uid is found, never 5
        q.Apply(new QueueItemsMessage(2, 0, new[] { Song(7, 0), Song(3, 1), Song(12, 2) }));
        Assert.Equal(2, q.Snapshot!.Highlighted); // the picked song, where it is now
        q.Apply(new QueueMessage(2, 20, 2)); // the phone's next QUEUE of that version: its truth
        Assert.Equal(-2, q.Snapshot!.ShownCurrent);
        Assert.Equal(2, q.Snapshot.Highlighted);
    }

    [Fact]
    public void Pick_OutOfRange_OrWithoutQueue_DoesNothing()
    {
        var empty = new QueueMirror();
        empty.Pick("u1", 1, 0);
        Assert.Null(empty.Snapshot);
        var q = Mirror();
        q.Pick("u99", 99, 0);
        Assert.Equal(5, q.Snapshot!.Highlighted);
    }

    // ---- Move (optimistic reorder) ----

    [Theory]
    [InlineData(8, 12, new[] { 7, 9, 10, 11, 12, 8, 13 })]  // down: the ones between move up
    [InlineData(12, 8, new[] { 7, 12, 8, 9, 10, 11, 13 })]  // up: the ones between move down
    public void Move_ShowsTheNewOrderAtOnce(int from, int to, int[] idsAt7To13)
    {
        var q = Mirror();
        Assert.True(q.Move(from, to, 1000));
        Assert.True(q.Snapshot!.MovePending);
        Assert.Equal(idsAt7To13.Select(i => $"u{i}").ToArray(), Uids(q, 7, 13));
        Assert.Equal(20, q.Snapshot.Items.Count);
    }

    [Theory]
    [InlineData(3, 10)]  // a song already played
    [InlineData(5, 10)]  // the current one
    [InlineData(10, 4)]  // to a place already played
    [InlineData(10, 10)] // onto itself
    [InlineData(10, 25)] // past the end
    public void Move_OnlySongsToCome_ToPlacesToCome(int from, int to)
    {
        var q = Mirror();
        long rev = q.Snapshot!.Revision;
        Assert.False(q.Move(from, to, 0));
        Assert.Equal(rev, q.Snapshot!.Revision);
        Assert.False(q.Snapshot.MovePending);
    }

    [Fact]
    public void Move_NotLoaded_CantMove()
    {
        var q = new QueueMirror();
        q.Apply(new QueueMessage(1, 50, 0));
        q.Apply(new QueueItemsMessage(1, 0, Enumerable.Range(0, 10).Select(i => Song(i, i)).ToArray()));
        Assert.False(q.Move(3, 30, 0));
        Assert.False(q.Move(30, 3, 0));
    }

    [Fact]
    public void Move_UndoneAfter3s_WithoutAnswer()
    {
        var q = Mirror();
        q.Move(8, 12, 1000);
        q.Expire(3999);
        Assert.True(q.Snapshot!.MovePending);
        q.Expire(1000 + QueueMirror.MoveTimeoutMs);
        Assert.False(q.Snapshot!.MovePending);
        Assert.Equal(Enumerable.Range(7, 7).Select(i => $"u{i}").ToArray(), Uids(q, 7, 13));
    }

    [Fact]
    public void Move_StaysThroughTheSameVersion_TheNewVersionReplacesIt_WithoutFlickerBack()
    {
        var q = Mirror();
        q.Move(8, 12, 1000);
        // The queue moving on (same version) before the phone's answer: still shown moved.
        q.Apply(new QueueMessage(1, 20, 6));
        Assert.True(q.Snapshot!.MovePending);
        Assert.Equal("u8", q.Snapshot.ItemAt(12)?.Uid);

        // The phone's answer: version 2, items not sent yet. The moved order stays as a stand-in, nothing jumps back.
        q.Apply(new QueueMessage(2, 20, 6));
        var s = q.Snapshot!;
        Assert.False(s.MovePending);
        Assert.Empty(s.Items);
        Assert.Equal("u8", s.ItemAt(12)?.Uid);
        Assert.Equal("u9", s.ItemAt(8)?.Uid);
        // ...but still asked for (stand-ins aren't loaded).
        Assert.Equal(new[] { (0, 20) }, q.MissingRanges(0, 19, 2000));

        // The phone's own items replace the stand-ins position by position.
        q.Apply(new QueueItemsMessage(2, 8, new[] { Song(9, 8), Song(10, 9) }));
        Assert.Equal("u9", q.Snapshot!.ItemAt(8)?.Uid);
        Assert.Equal("u8", q.Snapshot.ItemAt(12)?.Uid);
        // A later, unrelated new version drops the stand-ins.
        q.Apply(new QueueMessage(3, 20, 6));
        Assert.Null(q.Snapshot!.ItemAt(12));
    }

    [Fact]
    public void Move_ItemsArrivingMeanwhile_AreShownMovedToo()
    {
        var q = new QueueMirror();
        q.Apply(new QueueMessage(1, 30, 0));
        q.Apply(new QueueItemsMessage(1, 0, Enumerable.Range(0, 10).Select(i => Song(i, i)).ToArray()));
        q.Move(2, 9, 0);
        q.Apply(new QueueItemsMessage(1, 10, new[] { Song(10, 10) })); // after the moved range: unaffected
        Assert.Equal("u10", q.Snapshot!.ItemAt(10)?.Uid);
        Assert.Equal("u2", q.Snapshot.ItemAt(9)?.Uid);
        Assert.Equal("u3", q.Snapshot.ItemAt(2)?.Uid);
    }

    [Fact]
    public void TwoMoves_BeforeTheAnswer_Compose()
    {
        var q = Mirror();
        q.Move(8, 12, 0);  // 7 9 10 11 12 8 13
        q.Move(12, 9, 0);  // 7 9 8 10 11 12 13
        Assert.Equal(new[] { "u7", "u9", "u8", "u10", "u11", "u12", "u13" }, Uids(q, 7, 13));
    }

    [Theory]
    [InlineData(8, 12, 8, 12)]
    [InlineData(8, 12, 9, 8)]
    [InlineData(8, 12, 12, 11)]
    [InlineData(8, 12, 13, 13)]
    [InlineData(12, 8, 8, 9)]
    [InlineData(12, 8, 11, 12)]
    [InlineData(12, 8, 7, 7)]
    public void MovedPosition_Maps(int from, int to, int k, int expected) =>
        Assert.Equal(expected, QueueMirror.MovedPosition(k, from, to));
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
        _server.EndSwitchGrace(_clock); // the phone could come back on another link for a few seconds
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
    public void MoveQueued_SendsCommand11_AndShowsTheMove_PlayQueued_HighlightsAtOnce()
    {
        Assert.False(_server.MoveQueued(10, 12));
        using var phone = new TestPhone(_server);
        phone.Hello();
        phone.Send(new QueueMessage(4, 50, 5));
        phone.Send(Items(4, 0, 25));
        Sync(phone, 1);

        Assert.False(_server.MoveQueued(3, 12)); // a song already played
        Assert.True(_server.MoveQueued(10, 12));
        Assert.Equal(new CommandMessage(BridgeCommand.MoveQueued, 10, "u10", 12, "u12"), phone.Next());
        var q = _server.GetSnapshot().Queue!;
        Assert.True(q.MovePending);
        Assert.Equal("u10", q.ItemAt(12)?.Uid);

        Assert.True(_server.PlayQueued(20, "u20", 20));
        Assert.Equal(new CommandMessage(BridgeCommand.PlayQueued, 20, "u20"), phone.Next());
        Assert.Equal(20, _server.GetSnapshot().Queue!.Highlighted);
        _clock.NowMs = QueueMirror.PickTimeoutMs; // nothing from the phone: both undone
        q = _server.GetSnapshot().Queue!;
        Assert.Equal(5, q.Highlighted);
        Assert.False(q.MovePending);
        Assert.Equal("u12", q.ItemAt(12)?.Uid);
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
