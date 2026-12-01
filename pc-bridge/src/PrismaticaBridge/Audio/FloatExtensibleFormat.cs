using System.Runtime.InteropServices;
using NAudio.Wave;

namespace PrismaticaBridge.Audio;

/// <summary>
/// WAVEFORMATEXTENSIBLE for 32-bit IEEE float with an explicit channel mask. Written out instead of relying on
/// NAudio's WaveFormatExtensible constructor, whose sub-format for 32 bits must be KSDATAFORMAT_SUBTYPE_IEEE_FLOAT here.
/// NAudio marshals the runtime type's layout (Marshal.StructureToPtr), so the extra fields follow the WAVEFORMATEX part.
/// </summary>
[StructLayout(LayoutKind.Sequential, Pack = 2)]
public sealed class FloatExtensibleFormat : WaveFormat
{
    private static readonly Guid IeeeFloat = new("00000003-0000-0010-8000-00aa00389b71");

    private readonly short wValidBitsPerSample;
    private readonly int dwChannelMask;
    private readonly Guid subFormat;

    public FloatExtensibleFormat(int sampleRate, int channels, uint channelMask)
    {
        waveFormatTag = WaveFormatEncoding.Extensible;
        this.channels = (short)channels;
        this.sampleRate = sampleRate;
        bitsPerSample = 32;
        blockAlign = (short)(4 * channels);
        averageBytesPerSecond = sampleRate * blockAlign;
        extraSize = 22;
        wValidBitsPerSample = 32;
        dwChannelMask = unchecked((int)channelMask);
        subFormat = IeeeFloat;
    }

    public uint ChannelMask => unchecked((uint)dwChannelMask);
    public Guid SubFormat => subFormat;
    public short ValidBitsPerSample => wValidBitsPerSample;
}
