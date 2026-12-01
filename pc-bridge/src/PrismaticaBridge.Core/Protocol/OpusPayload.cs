using System.Buffers.Binary;

namespace PrismaticaBridge.Core.Protocol;

/// <summary>
/// The codec payload of an Opus STREAM_AUDIO (docs/pc-bridge.md, "Messages"): <c>u16</c> packet count, then per packet
/// <c>u16</c> length and the packet.
/// </summary>
public static class OpusPayload
{
    /// <summary>Largest Opus packet: 1275 bytes per frame, at most three frames' worth in practice (RFC 6716, 3.4).</summary>
    public const int MaxPacketBytes = 1275 * 3;

    public static byte[] Encode(IReadOnlyList<ReadOnlyMemory<byte>> packets)
    {
        if (packets.Count > ushort.MaxValue) throw new ArgumentException("too many packets", nameof(packets));
        int size = 2 + packets.Sum(p => 2 + p.Length);
        var bytes = new byte[size];
        BinaryPrimitives.WriteUInt16LittleEndian(bytes, (ushort)packets.Count);
        int pos = 2;
        foreach (var p in packets)
        {
            if (p.Length is 0 or > MaxPacketBytes) throw new ArgumentException($"packet of {p.Length} bytes", nameof(packets));
            BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(pos), (ushort)p.Length);
            p.Span.CopyTo(bytes.AsSpan(pos + 2));
            pos += 2 + p.Length;
        }
        return bytes;
    }

    /// <summary>
    /// Splits the payload into its packets (slices of <paramref name="payload"/>, not copies). Throws
    /// <see cref="ProtocolException"/> for a packet of 0 or more than <see cref="MaxPacketBytes"/> bytes, or a payload
    /// that isn't exactly the packets it announces.
    /// </summary>
    public static List<ReadOnlyMemory<byte>> Parse(ReadOnlyMemory<byte> payload)
    {
        var span = payload.Span;
        if (span.Length < 2) throw new ProtocolException("Opus audio: no packet count");
        int count = BinaryPrimitives.ReadUInt16LittleEndian(span);
        // Each packet takes at least 3 bytes: refuse counts the payload can't hold before allocating.
        if (count * 3 > span.Length - 2) throw new ProtocolException($"Opus audio: {count} packets don't fit in {span.Length} bytes");
        var packets = new List<ReadOnlyMemory<byte>>(count);
        int pos = 2;
        for (int i = 0; i < count; i++)
        {
            if (span.Length - pos < 2) throw new ProtocolException($"Opus audio: packet {i} has no length");
            int length = BinaryPrimitives.ReadUInt16LittleEndian(span[pos..]);
            if (length is 0 or > MaxPacketBytes) throw new ProtocolException($"Opus audio: packet {i} of {length} bytes");
            pos += 2;
            if (span.Length - pos < length) throw new ProtocolException($"Opus audio: packet {i} is truncated");
            packets.Add(payload.Slice(pos, length));
            pos += length;
        }
        if (pos != span.Length) throw new ProtocolException($"Opus audio: {span.Length - pos} bytes after the last packet");
        return packets;
    }
}
