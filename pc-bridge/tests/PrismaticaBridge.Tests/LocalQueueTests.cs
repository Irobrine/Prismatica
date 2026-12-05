using PrismaticaBridge.Core.Protocol;
using PrismaticaBridge.Local;

namespace PrismaticaBridge.Tests;

public class LocalQueueTests
{
    internal static LocalTrack Track(string id, uint ms = 1000) => new(id, "f-" + id, "Title " + id, "Artist", "Album", "", ms);

    private static LocalQueue Queue(int n, int start = 0, int seed = 1)
    {
        var q = new LocalQueue(new Random(seed));
        q.Replace(Enumerable.Range(0, n).Select(i => Track("s" + i)).ToList(), start);
        return q;
    }

    private static string[] Ids(LocalQueue q) => q.Items.Select(e => e.Track.SongId).ToArray();

    [Fact]
    public void Replace_starts_at_the_song_picked()
    {
        var q = Queue(5, start: 2);
        Assert.Equal(2, q.Current);
        Assert.Equal("s2", q.CurrentEntry!.Track.SongId);
        Assert.Equal(5, q.Items.Select(e => e.Uid).Distinct().Count());
    }

    [Fact]
    public void Next_and_previous_follow_repeat()
    {
        var q = Queue(3, start: 2);
        Assert.Equal(-1, q.NextOf(2, auto: false));
        Assert.False(q.HasNext);
        q.CycleRepeat();
        Assert.Equal(RepeatMode.All, q.Repeat);
        Assert.Equal(0, q.NextOf(2, auto: false));
        Assert.Equal(2, q.PreviousOf(0));
        q.CycleRepeat();
        Assert.Equal(RepeatMode.One, q.Repeat);
        // Repeat one: the song again when it ends by itself, the next one when asked.
        Assert.Equal(1, q.NextOf(1, auto: true));
        Assert.Equal(2, q.NextOf(1, auto: false));
        q.CycleRepeat();
        Assert.Equal(RepeatMode.Off, q.Repeat);
        Assert.Equal(-1, q.PreviousOf(0));
    }

    [Fact]
    public void Shuffle_keeps_the_current_song_and_off_brings_the_order_back()
    {
        var q = Queue(20, start: 5);
        var before = Ids(q);
        q.SetShuffle(true);
        Assert.Equal("s5", q.CurrentEntry!.Track.SongId);
        Assert.Equal(before.Take(6), Ids(q).Take(6)); // what came before (and the current song) stays
        Assert.NotEqual(before, Ids(q));
        Assert.Equal(before.OrderBy(x => x), Ids(q).OrderBy(x => x));
        q.Select(10);
        string current = q.CurrentEntry!.Track.SongId;
        q.SetShuffle(false);
        Assert.Equal(before, Ids(q));
        Assert.Equal(current, q.CurrentEntry!.Track.SongId);
    }

    [Fact]
    public void Replace_with_shuffle_on_plays_the_picked_song_first()
    {
        var q = new LocalQueue(new Random(3));
        q.SetShuffle(true);
        q.Replace(Enumerable.Range(0, 10).Select(i => Track("s" + i)).ToList(), 7);
        Assert.Equal(0, q.Current);
        Assert.Equal("s7", q.CurrentEntry!.Track.SongId);
        Assert.Equal(10, q.Count);
    }

    [Fact]
    public void Play_next_goes_after_the_current_song_and_add_to_queue_at_the_end()
    {
        var q = Queue(3, start: 1);
        q.InsertNext(new[] { Track("n1"), Track("n2") });
        q.Append(new[] { Track("e") });
        Assert.Equal(new[] { "s0", "s1", "n1", "n2", "s2", "e" }, Ids(q));
        Assert.Equal(1, q.Current);
        // Shuffle off later keeps them where they were put.
        q.SetShuffle(true);
        q.SetShuffle(false);
        Assert.Equal(new[] { "s0", "s1", "n1", "n2", "s2", "e" }, Ids(q));
    }

    [Fact]
    public void Adding_to_an_empty_queue_makes_a_current_song()
    {
        var q = new LocalQueue();
        q.Append(new[] { Track("a") });
        Assert.Equal(0, q.Current);
        var r = new LocalQueue();
        r.InsertNext(new[] { Track("b") });
        Assert.Equal(0, r.Current);
    }

    [Fact]
    public void Move_remove_and_clear()
    {
        var q = Queue(5, start: 1);
        uint v = q.Version;
        Assert.True(q.Move(4, 0));
        Assert.Equal(new[] { "s4", "s0", "s1", "s2", "s3" }, Ids(q));
        Assert.Equal(2, q.Current); // the current song moved along
        Assert.True(q.Version > v);
        Assert.False(q.Remove(2)); // never the current song
        Assert.True(q.Remove(0));
        Assert.Equal(1, q.Current);
        Assert.Equal(new[] { "s0", "s1", "s2", "s3" }, Ids(q));
        q.ClearAfterCurrent();
        Assert.Equal(new[] { "s0", "s1" }, Ids(q));
        Assert.False(q.Move(0, 9));
    }
}
