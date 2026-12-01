using System.Numerics;

namespace PrismaticaBridge.Core.Streams;

/// <summary>WAVE <c>SPEAKER_*</c> channel masks.</summary>
public static class ChannelMasks
{
    /// <summary>
    /// The default mask for a channel count, in FLAC's (and WAVE's) channel order: mono = FC; stereo = FL FR;
    /// 3 = FL FR FC; 4 = FL FR BL BR; 5 = FL FR FC BL BR; 6 = 5.1 (FL FR FC LFE BL BR); 7 = FL FR FC LFE BC SL SR;
    /// 8 = 7.1 (FL FR FC LFE BL BR SL SR).
    /// </summary>
    public static uint Default(int channels) => channels switch
    {
        1 => 0x4,
        2 => 0x3,
        3 => 0x7,
        4 => 0x33,
        5 => 0x37,
        6 => 0x3F,
        7 => 0x70F,
        8 => 0x63F,
        _ => 0,
    };

    /// <summary>The mask from STREAM_OPEN, or the default when it is 0 or doesn't name exactly that many speakers.</summary>
    public static uint Resolve(uint requested, int channels) =>
        requested != 0 && BitOperations.PopCount(requested) == channels ? requested : Default(channels);
}
