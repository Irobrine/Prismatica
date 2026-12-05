using PrismaticaBridge.Core.Library;

namespace PrismaticaBridge.Tests;

/// <summary>The sync line's speed: a smoothed rate from the phone's LIB_STATUS bytesDone (docs/pc-library-sync.md).</summary>
public sealed class TransferRateTests
{
    [Fact]
    public void TwoReportsGiveTheRate()
    {
        var rate = new TransferRate();
        Assert.Equal(0, rate.PerSecond(0, 0)); // one sample: nothing to compare yet
        Assert.Equal(1_000_000, rate.PerSecond(1000, 1_000_000), 3);
    }

    [Fact]
    public void TheRateIsSmoothedOverTheWindow()
    {
        var rate = new TransferRate(windowMs: 3000);
        rate.PerSecond(0, 0);
        rate.PerSecond(1000, 1_000_000);
        Assert.Equal(1_000_000, rate.PerSecond(1000, 1_000_000), 3);
        // More time with the same bytes lowers the rate toward what has really come in.
        Assert.Equal(500_000, rate.PerSecond(2000, 1_000_000), 3);
        // The window slides: the oldest sample falls out, so only the last three seconds count.
        Assert.Equal(4_000_000.0 / 3, rate.PerSecond(4000, 5_000_000), 3);
    }

    [Fact]
    public void ANewRunStartsAfresh()
    {
        var rate = new TransferRate();
        rate.PerSecond(0, 0);
        rate.PerSecond(1000, 1_000_000);
        Assert.Equal(1_500_000, rate.PerSecond(2000, 3_000_000), 3);

        // The phone starts another run: its bytes go back.
        Assert.Equal(0, rate.PerSecond(3000, 0));
        Assert.Equal(500_000, rate.PerSecond(4000, 500_000), 3);
    }

    [Fact]
    public void ResetForgetsTheRate()
    {
        var rate = new TransferRate();
        rate.PerSecond(0, 0);
        rate.PerSecond(1000, 1_000_000);
        rate.Reset();
        Assert.Equal(0, rate.PerSecond(2000, 2_000_000)); // idle: one sample, no rate
    }
}
