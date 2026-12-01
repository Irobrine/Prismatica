using System.Numerics;
using System.Runtime.CompilerServices;

namespace PrismaticaBridge.Core.Flac;

/// <summary>MSB-first bit reader over a span, with a 64-bit left-aligned cache.</summary>
internal ref struct BitReader
{
    private readonly ReadOnlySpan<byte> _data;
    private int _bytePos;
    private ulong _cache;
    private int _cacheBits;

    public BitReader(ReadOnlySpan<byte> data)
    {
        _data = data;
        _bytePos = 0;
        _cache = 0;
        _cacheBits = 0;
    }

    /// <summary>Bits consumed from the start of the span.</summary>
    public readonly long BitPosition => (long)_bytePos * 8 - _cacheBits;

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    private void Refill()
    {
        while (_cacheBits <= 56 && _bytePos < _data.Length)
        {
            _cache |= (ulong)_data[_bytePos++] << (56 - _cacheBits);
            _cacheBits += 8;
        }
    }

    /// <summary>Reads n (0..57) bits as an unsigned value.</summary>
    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    public ulong ReadBits(int n)
    {
        if (n == 0) return 0;
        if ((uint)n > 57) throw new ArgumentOutOfRangeException(nameof(n), "at most 57 bits per read");
        if (_cacheBits < n)
        {
            Refill();
            if (_cacheBits < n) throw new FlacException("frame is truncated");
        }
        ulong v = _cache >> (64 - n);
        _cache = n == 64 ? 0 : _cache << n;
        _cacheBits -= n;
        return v;
    }

    public uint ReadUInt(int n) => (uint)ReadBits(n);

    /// <summary>Reads n (1..57) bits as a two's complement signed value; n == 0 gives 0.</summary>
    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    public long ReadSigned(int n)
    {
        if (n == 0) return 0;
        ulong raw = ReadBits(n);
        return (long)(raw << (64 - n)) >> (64 - n);
    }

    public bool ReadBit() => ReadBits(1) != 0;

    /// <summary>Counts 0 bits up to the next 1 bit (consumed). Throws when the count exceeds <paramref name="limit"/>.</summary>
    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    public ulong ReadUnary(ulong limit)
    {
        ulong count = 0;
        while (true)
        {
            if (_cacheBits == 0)
            {
                Refill();
                if (_cacheBits == 0) throw new FlacException("frame is truncated");
            }
            int lz = BitOperations.LeadingZeroCount(_cache);
            if (lz < _cacheBits)
            {
                count += (ulong)lz;
                int used = lz + 1;
                _cache = used == 64 ? 0 : _cache << used;
                _cacheBits -= used;
                if (count > limit) throw new FlacException("Rice value out of range");
                return count;
            }
            count += (ulong)_cacheBits;
            _cache = 0;
            _cacheBits = 0;
            if (count > limit) throw new FlacException("Rice value out of range");
        }
    }

    public void AlignToByte()
    {
        int skip = (int)(BitPosition & 7);
        if (skip != 0) ReadBits(8 - skip);
    }

    /// <summary>Byte offset; only meaningful when byte aligned.</summary>
    public readonly int BytePosition => (int)(BitPosition >> 3);
}
