using PrismaticaBridge.Core;

namespace PrismaticaBridge.Tests;

public class VolumeCurveTests
{
    [Theory]
    [InlineData(0, 0.0)]
    [InlineData(100, 1.0)]
    [InlineData(50, 0.125)]
    [InlineData(37, 0.050653)]
    [InlineData(40, 0.064)]
    public void SliderToScalar_IsCubed(int percent, double scalar)
    {
        Assert.Equal(scalar, VolumeCurve.ToScalar(percent), 5);
    }

    [Fact]
    public void ScalarToSlider_InvertsEveryStep()
    {
        for (int p = 0; p <= 100; p++) Assert.Equal(p, VolumeCurve.ToPercent(VolumeCurve.ToScalar(p)));
    }

    [Fact]
    public void OutOfRange_IsClamped()
    {
        Assert.Equal(1f, VolumeCurve.ToScalar(150));
        Assert.Equal(0f, VolumeCurve.ToScalar(-5));
        Assert.Equal(100, VolumeCurve.ToPercent(3f));
        Assert.Equal(0, VolumeCurve.ToPercent(-1f));
        Assert.Equal(VolumeCurve.DefaultPercent, VolumeCurve.ToPercent(float.NaN));
    }

    [Fact]
    public void VolumeMixerValues_ReadBackThroughTheCurve()
    {
        Assert.Equal(37, VolumeCurve.ToPercent(0.05f)); // the Mixer at 5 %
        Assert.Equal(46, VolumeCurve.ToPercent(0.10f));
        Assert.Equal(79, VolumeCurve.ToPercent(0.50f));
    }

    [Fact]
    public void Migration_KeepsTheOldLoudness()
    {
        // An old settings.json: only the linear "Volume" (the scalar itself).
        int percent = VolumeCurve.FromSettings(null, 0.05f);
        Assert.Equal(37, percent);
        Assert.InRange(VolumeCurve.ToScalar(percent), 0.048f, 0.052f);
        Assert.Equal(100, VolumeCurve.FromSettings(null, 1f));
        Assert.Equal(0, VolumeCurve.FromSettings(null, 0f));
    }

    [Fact]
    public void Migration_OnlyOnce_AndFreshInstallDefault()
    {
        Assert.Equal(37, VolumeCurve.FromSettings(37, 0.0507f)); // already migrated: the slider wins
        Assert.Equal(60, VolumeCurve.FromSettings(60, 0.05f));   // the saved slider wins over the scalar beside it
        Assert.Equal(40, VolumeCurve.FromSettings(null, null));  // fresh install
        Assert.Equal(40, VolumeCurve.FromSettings(null, float.NaN));
        Assert.Equal(100, VolumeCurve.FromSettings(250, null));
    }
}
