namespace PrismaticaBridge.Core.Flac;

/// <summary>FLAC's CRC-8 (poly 0x07, init 0) and CRC-16 (poly 0x8005, init 0), MSB first.</summary>
public static class FlacCrc
{
    private static readonly byte[] Table8 = BuildTable8();
    private static readonly ushort[] Table16 = BuildTable16();

    private static byte[] BuildTable8()
    {
        var t = new byte[256];
        for (int i = 0; i < 256; i++)
        {
            int c = i;
            for (int b = 0; b < 8; b++) c = (c & 0x80) != 0 ? ((c << 1) ^ 0x07) : (c << 1);
            t[i] = (byte)c;
        }
        return t;
    }

    private static ushort[] BuildTable16()
    {
        var t = new ushort[256];
        for (int i = 0; i < 256; i++)
        {
            int c = i << 8;
            for (int b = 0; b < 8; b++) c = (c & 0x8000) != 0 ? ((c << 1) ^ 0x8005) : (c << 1);
            t[i] = (ushort)c;
        }
        return t;
    }

    public static byte Crc8(ReadOnlySpan<byte> data)
    {
        byte crc = 0;
        foreach (byte b in data) crc = Table8[crc ^ b];
        return crc;
    }

    public static ushort Crc16(ReadOnlySpan<byte> data)
    {
        ushort crc = 0;
        foreach (byte b in data) crc = (ushort)((crc << 8) ^ Table16[(crc >> 8) ^ b]);
        return crc;
    }
}

/// <summary>A FLAC frame is malformed or fails its CRC.</summary>
public sealed class FlacException : Exception
{
    public FlacException(string message) : base(message) { }
}
