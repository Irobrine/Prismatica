using PrismaticaBridge.Core.Library;

namespace PrismaticaBridge.Tests;

/// <summary>
/// The delivery to the phone's figures (docs/pc-library-sync.md, "Delivery to the phone"): a batch of timed lyrics begun
/// at connection, one per LIB_RESULT_ACK, grown by results timed meanwhile; a stem's bytes; pause and resume.
/// </summary>
public class LibraryDeliveryTests
{
    [Fact]
    public void TheBarCountsAcksOfTheBatchAndGrowsWithNewResults()
    {
        var d = new LibraryDelivery();
        d.Begin(40);
        Assert.Equal(40u, d.Snapshot.TimedTotal);
        Assert.Equal(0u, d.Snapshot.TimedDone);
        Assert.True(d.Snapshot.TimedActive);
        Assert.Equal(0.0, d.Snapshot.TimedBar);
        Assert.False(d.Snapshot.StemActive);

        for (int i = 0; i < 12; i++) d.Acked();
        Assert.Equal(12u, d.Snapshot.TimedDone);
        Assert.Equal(0.3, d.Snapshot.TimedBar!.Value);

        // A result timed while the delivery is going: the total grows, the done stays.
        d.Adjust(29); // 40 - 12 = 28 expected; one more waits
        Assert.Equal(41u, d.Snapshot.TimedTotal);
        Assert.Equal(12u, d.Snapshot.TimedDone);
        d.Acked();
        Assert.Equal(13u, d.Snapshot.TimedDone);

        // The rest goes; the bar ends full and no longer active.
        for (int i = 13; i < 41; i++) d.Acked();
        Assert.Equal(41u, d.Snapshot.TimedTotal);
        Assert.Equal(41u, d.Snapshot.TimedDone);
        Assert.False(d.Snapshot.TimedActive);
        Assert.Equal(1.0, d.Snapshot.TimedBar);
        // An ack past the batch doesn't run it over.
        d.Acked();
        Assert.Equal(41u, d.Snapshot.TimedDone);
    }

    [Fact]
    public void AnEmptyBatchHasNoBar()
    {
        var d = new LibraryDelivery();
        d.Begin(0);
        Assert.Equal(0u, d.Snapshot.TimedTotal);
        Assert.False(d.Snapshot.HasTimed);
        Assert.Null(d.Snapshot.TimedBar);
        Assert.False(d.Snapshot.Active);
    }

    [Fact]
    public void TheStemLineFollowsItsBytes()
    {
        var d = new LibraryDelivery();
        d.Begin(0);
        d.StemStarted("s1", 38_000_000);
        Assert.True(d.Snapshot.StemActive);
        Assert.Equal("s1", d.Snapshot.StemSongId);
        Assert.Equal(0.0, d.Snapshot.StemBar);
        d.StemProgress(15_960_000);
        Assert.Equal(0.42, d.Snapshot.StemBar!.Value, 2);
        Assert.Equal(15_960_000UL, d.Snapshot.StemSent);
        // Never past the size.
        d.StemProgress(99_000_000);
        Assert.Equal(38_000_000UL, d.Snapshot.StemSent);
        d.StemEnded();
        Assert.False(d.Snapshot.StemActive);
        Assert.Null(d.Snapshot.StemBar);
        Assert.Equal("", d.Snapshot.StemSongId);
    }

    [Fact]
    public void PauseKeepsWhatWasDoneAndResumeCarriesOn()
    {
        var d = new LibraryDelivery();
        d.Begin(3);
        d.Acked();
        d.StemStarted("s1", 1000);
        d.StemProgress(400);
        d.Pause();
        Assert.True(d.Snapshot.Paused);
        // Pausing changes nothing else: the line stays where it was.
        Assert.Equal(1u, d.Snapshot.TimedDone);
        Assert.Equal(400UL, d.Snapshot.StemSent);
        Assert.True(d.Snapshot.Active);
        d.Resume();
        Assert.False(d.Snapshot.Paused);
        d.StemProgress(1000);
        d.Acked();
        d.Acked();
        Assert.Equal(3u, d.Snapshot.TimedDone);
        Assert.False(d.Snapshot.TimedActive);
        // A new phone (or a disconnect) starts afresh.
        d.Begin(2);
        Assert.Equal(0u, d.Snapshot.TimedDone);
        Assert.Equal(2u, d.Snapshot.TimedTotal);
        Assert.False(d.Snapshot.Paused);
        Assert.False(d.Snapshot.StemActive);
        d.Clear();
        Assert.Equal(LibraryDeliverySnapshot.None, d.Snapshot);
    }

    [Fact]
    public void AFewerWaitingResultsShrinkTheBar()
    {
        var d = new LibraryDelivery();
        d.Begin(5);
        d.Acked();
        // Two results went another way (a purge?): the bar stays at what was done plus what really waits.
        d.Adjust(2);
        Assert.Equal(1u, d.Snapshot.TimedDone);
        Assert.Equal(3u, d.Snapshot.TimedTotal);
    }
}
