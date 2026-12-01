package com.prism.music.bridge

/**
 * A small, independent FLAC frame decoder (RFC 9639) for the tests: one frame at a time, no STREAMINFO. It checks the
 * sync code, the CRC-8 and CRC-16 (computed bit by bit, not with the encoder's tables), the reserved bits, the shortest
 * UTF-8 coding of the sample number and the zero padding, and throws [IllegalStateException] on anything malformed.
 */
internal object FlacTestDecoder {
    class Frame(
        val firstSample: Long,
        val blockSize: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        /** 0..7 independent (channels - 1), 8 left/side, 9 side/right, 10 mid/side. */
        val channelAssignment: Int,
        val channels: Int,
        /** Interleaved. */
        val samples: IntArray,
        /** Subframe type codes (the 6-bit field): 0 constant, 1 verbatim, 8..12 fixed, 32..63 LPC. */
        val subframeTypes: IntArray,
        val length: Int,
    )

    fun decode(data: ByteArray, offset: Int = 0, end: Int = data.size): Frame {
        val r = Reader(data, offset, end)
        check(r.bits(8) == 0xFFL) { "no sync" }
        val b1 = r.bits(8).toInt()
        check(b1 and 0xFE == 0xF8) { "bad sync or reserved bit: ${Integer.toHexString(b1)}" }
        check(b1 and 1 == 1) { "not a variable-block-size frame" }
        val bsCode = r.bits(4).toInt()
        val rateCode = r.bits(4).toInt()
        val chan = r.bits(4).toInt()
        val sizeCode = r.bits(3).toInt()
        check(r.bits(1) == 0L) { "reserved bit" }
        val number = readUtf8(r)
        val n = when (bsCode) {
            0 -> error("reserved block size code")
            1 -> 192
            in 2..5 -> 576 shl (bsCode - 2)
            6 -> r.bits(8).toInt() + 1
            7 -> r.bits(16).toInt() + 1
            else -> 256 shl (bsCode - 8)
        }
        val rate = when (rateCode) {
            0 -> error("sample rate from STREAMINFO")
            1 -> 88200; 2 -> 176400; 3 -> 192000; 4 -> 8000; 5 -> 16000; 6 -> 22050
            7 -> 24000; 8 -> 32000; 9 -> 44100; 10 -> 48000; 11 -> 96000
            12 -> r.bits(8).toInt() * 1000
            13 -> r.bits(16).toInt()
            14 -> r.bits(16).toInt() * 10
            else -> error("invalid sample rate code")
        }
        val bps = when (sizeCode) {
            1 -> 8; 2 -> 12; 4 -> 16; 5 -> 20; 6 -> 24; 7 -> 32
            else -> error("sample size from STREAMINFO or reserved: $sizeCode")
        }
        check(r.aligned())
        val headerEnd = r.bytePos()
        check(r.bits(8).toInt() == crc8(data, offset, headerEnd)) { "CRC-8 mismatch" }
        val channels = when {
            chan <= 7 -> chan + 1
            chan <= 10 -> 2
            else -> error("reserved channel assignment")
        }
        val ch = Array(channels) { LongArray(n) }
        val types = IntArray(channels)
        for (c in 0 until channels) {
            val sideChannel = (chan == 8 && c == 1) || (chan == 9 && c == 0) || (chan == 10 && c == 1)
            types[c] = subframe(r, ch[c], n, bps + if (sideChannel) 1 else 0)
        }
        while (!r.aligned()) check(r.bits(1) == 0L) { "nonzero padding" }
        val crcEnd = r.bytePos()
        check(r.bits(16).toInt() == crc16(data, offset, crcEnd)) { "CRC-16 mismatch" }
        val out = IntArray(n * channels)
        for (i in 0 until n) {
            var a: Long
            var b: Long
            when (chan) {
                8 -> { a = ch[0][i]; b = a - ch[1][i] }
                9 -> { b = ch[1][i]; a = ch[0][i] + b }
                10 -> {
                    val s = ch[1][i]
                    val m = (ch[0][i] shl 1) or (s and 1)
                    a = (m + s) shr 1; b = (m - s) shr 1
                }
                else -> {
                    for (c in 0 until channels) out[i * channels + c] = fit(ch[c][i], bps)
                    continue
                }
            }
            out[i * 2] = fit(a, bps)
            out[i * 2 + 1] = fit(b, bps)
        }
        return Frame(number, n, rate, bps, chan, channels, out, types, r.bytePos() - offset)
    }

    private fun fit(v: Long, bps: Int): Int {
        check(v >= -(1L shl (bps - 1)) && v < (1L shl (bps - 1))) { "decoded sample $v outside $bps bits" }
        return v.toInt()
    }

    private fun readUtf8(r: Reader): Long {
        val b = r.bits(8).toInt()
        if (b < 0x80) return b.toLong()
        var ones = 0
        while (ones < 8 && (b shl ones) and 0x80 != 0) ones++
        check(ones in 2..7) { "bad UTF-8 lead byte ${Integer.toHexString(b)}" }
        var v = (b and (0x7F shr ones)).toLong()
        repeat(ones - 1) {
            val c = r.bits(8).toInt()
            check(c and 0xC0 == 0x80) { "bad UTF-8 continuation" }
            v = (v shl 6) or (c and 0x3F).toLong()
        }
        val min = longArrayOf(0, 0, 0x80, 0x800, 0x10000, 0x200000, 0x4000000, 0x80000000L)[ones]
        check(v >= min) { "UTF-8 number $v not in its shortest form" }
        return v
    }

    private fun subframe(r: Reader, x: LongArray, n: Int, frameBps: Int): Int {
        check(r.bits(1) == 0L) { "subframe pad bit" }
        val type = r.bits(6).toInt()
        var wasted = 0
        if (r.bits(1) == 1L) {
            wasted = 1
            while (r.bits(1) == 0L) wasted++
        }
        val bps = frameBps - wasted
        check(bps >= 1) { "wasted bits $wasted of $frameBps" }
        when {
            type == 0 -> { val v = r.signed(bps); x.fill(v) }
            type == 1 -> for (i in 0 until n) x[i] = r.signed(bps)
            type in 8..12 -> {
                val order = type - 8
                check(order <= n)
                for (i in 0 until order) x[i] = r.signed(bps)
                residual(r, x, n, order)
                for (i in order until n) x[i] += when (order) {
                    0 -> 0L
                    1 -> x[i - 1]
                    2 -> 2 * x[i - 1] - x[i - 2]
                    3 -> 3 * x[i - 1] - 3 * x[i - 2] + x[i - 3]
                    else -> 4 * x[i - 1] - 6 * x[i - 2] + 4 * x[i - 3] - x[i - 4]
                }
            }
            type >= 32 -> {
                val order = (type and 31) + 1
                check(order <= n)
                for (i in 0 until order) x[i] = r.signed(bps)
                val precision = r.bits(4).toInt() + 1
                check(precision != 16) { "invalid LPC precision" }
                val shift = r.signed(5).toInt()
                check(shift >= 0) { "negative LPC shift" }
                val coefs = LongArray(order) { r.signed(precision) }
                residual(r, x, n, order)
                for (i in order until n) {
                    var s = 0L
                    for (j in 0 until order) s += coefs[j] * x[i - j - 1]
                    x[i] += s shr shift
                }
            }
            else -> error("reserved subframe type $type")
        }
        if (wasted > 0) for (i in 0 until n) x[i] = x[i] shl wasted
        return type
    }

    /** Reads the residual into x[order until n]. */
    private fun residual(r: Reader, x: LongArray, n: Int, order: Int) {
        val method = r.bits(2).toInt()
        check(method <= 1) { "reserved residual coding method" }
        val pBits = if (method == 0) 4 else 5
        val escape = (1 shl pBits) - 1
        val partOrder = r.bits(4).toInt()
        val parts = 1 shl partOrder
        check(n % parts == 0) { "block size $n not divisible into $parts partitions" }
        val size = n / parts
        // Strict: the encoder always leaves the first partition at least one residual (some decoders insist).
        check(size > order) { "partition of $size samples for order $order" }
        var i = order
        for (j in 0 until parts) {
            val k = r.bits(pBits).toInt()
            val end = (j + 1) * size
            if (k == escape) {
                val raw = r.bits(5).toInt()
                while (i < end) { x[i] = if (raw == 0) 0 else r.signed(raw); i++ }
            } else {
                while (i < end) {
                    var q = 0L
                    while (r.bits(1) == 0L) q++
                    val u = (q shl k) or r.bits(k)
                    val v = (u ushr 1) xor -(u and 1)
                    check(v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) { "residual $v beyond 32 bits" }
                    x[i] = v
                    i++
                }
            }
        }
    }

    fun crc8(b: ByteArray, from: Int, to: Int): Int {
        var c = 0
        for (i in from until to) {
            c = c xor (b[i].toInt() and 0xFF)
            repeat(8) { c = if (c and 0x80 != 0) (c shl 1) xor 0x07 else c shl 1; c = c and 0xFF }
        }
        return c
    }

    fun crc16(b: ByteArray, from: Int, to: Int): Int {
        var c = 0
        for (i in from until to) {
            c = c xor ((b[i].toInt() and 0xFF) shl 8)
            repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x8005 else c shl 1; c = c and 0xFFFF }
        }
        return c
    }

    private class Reader(val data: ByteArray, start: Int, val end: Int) {
        private var bit = start.toLong() * 8

        fun bits(n: Int): Long {
            var v = 0L
            repeat(n) {
                val byte = (bit ushr 3).toInt()
                check(byte < end) { "read past the end of the frame" }
                v = (v shl 1) or ((data[byte].toInt() shr (7 - (bit and 7).toInt())) and 1).toLong()
                bit++
            }
            return v
        }

        fun signed(n: Int): Long {
            val v = bits(n)
            return if (n > 0 && (v ushr (n - 1)) and 1L == 1L) v - (1L shl n) else v
        }

        fun aligned() = bit and 7 == 0L
        fun bytePos() = (bit ushr 3).toInt()
    }
}
