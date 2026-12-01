package com.prism.music.bridge

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln

/**
 * One stream's FLAC frames (RFC 9639), for the PC bridge (`docs/pc-bridge.md`, "Streams"): every frame stands on its own,
 * with a variable-block-size header (blocking strategy 1, the UTF-8-coded number of its first sample), the sample rate
 * and sample size coded in the header itself, its CRC-8 and CRC-16, and a byte-aligned end. No STREAMINFO is needed to
 * decode it.
 *
 * Each subframe is CONSTANT when all its samples are equal, otherwise the smallest of FIXED (order 0..4, chosen by the
 * smallest sum of |residual|), LPC (order up to 8, Tukey(0.5) window, order chosen by the expected-bits estimate) and
 * VERBATIM, after removing wasted (shared trailing zero) bits. Residuals are partitioned Rice (partition order up to 8),
 * with 5-bit parameters (RICE2) only when a parameter above 14 is needed. Stereo picks the cheapest of independent,
 * left/side, side/right and mid/side by the fixed-predictor estimate of each signal, as libFLAC does.
 *
 * Not thread-safe; reuses its buffers between frames (no per-sample allocation, only amortized growth when a frame is
 * longer than any before it).
 */
class FlacEncoder(val sampleRate: Int, val channels: Int, val bitsPerSample: Int) { // channels 1..8, bitsPerSample 16 or 24
    private val rateCode: Int
    private val rateExtra: Int
    private val sizeCode: Int

    init {
        require(channels in 1..8) { "channels must be 1..8, not $channels" }
        require(bitsPerSample == 16 || bitsPerSample == 24) { "bitsPerSample must be 16 or 24, not $bitsPerSample" }
        rateCode = rateCode(sampleRate)
        rateExtra = when (rateCode) {
            12 -> sampleRate / 1000
            13 -> sampleRate
            14 -> sampleRate / 10
            else -> 0
        }
        sizeCode = if (bitsPerSample == 16) 4 else 6
    }

    // Per-frame work buffers, grown to the longest frame seen.
    private var capacity = 0
    private val input = Array(channels) { EMPTY_INTS }
    private var mid = EMPTY_INTS
    private var side = EMPTY_INTS
    private var fixedRes = EMPTY_INTS // zigzag-coded residuals, at the index of their sample
    private var lpcRes = EMPTY_INTS
    private var window = EMPTY_DOUBLES
    private var windowSize = -1
    private var windowed = EMPTY_DOUBLES

    private val autoc = DoubleArray(MAX_LPC_ORDER + 1)
    private val lpcCoefs = DoubleArray(MAX_LPC_ORDER * MAX_LPC_ORDER) // row (order - 1), coefficient j multiplies x[i-j-1]
    private val lpcError = DoubleArray(MAX_LPC_ORDER)
    private val lpcWork = DoubleArray(MAX_LPC_ORDER)
    private val qlp = IntArray(MAX_LPC_ORDER)
    private val partSums = LongArray(1 shl MAX_PARTITION_ORDER)
    private val partScratch = IntArray(1 shl MAX_PARTITION_ORDER)
    private val fixedParams = IntArray(1 shl MAX_PARTITION_ORDER)
    private val lpcParams = IntArray(1 shl MAX_PARTITION_ORDER)

    // Outputs of the analysis helpers (fields, so nothing is boxed or allocated).
    private var fixedSum = 0L
    private var planOrder = 0
    private var planParamBits = 4
    private var fixedPartOrder = 0
    private var fixedParamBits = 4
    private var lpcOrder = 0
    private var lpcPrecision = 0
    private var lpcShift = 0
    private var lpcPartOrder = 0
    private var lpcParamBits = 4

    // Bit writer over the sink's array; capacity is reserved before a frame is written, so writes don't check bounds.
    private var buf = EMPTY_BYTES
    private var pos = 0
    private var acc = 0L
    private var nbits = 0

    /**
     * Encodes [frames] frames (1..65535) of interleaved samples from [samples] starting at index [offset]
     * (offset counts samples, i.e. frame*channels), each already within the signed range of [bitsPerSample],
     * as one FLAC frame whose header says it starts at sample [firstFrame]. Returns the number of bytes written
     * into [out] (grow-able: use the provided sink).
     *
     * The frame is appended at `out.size` (call [FlacSink.reset] first for one frame per buffer). Throws
     * [IllegalArgumentException] for a bad range, a [firstFrame] outside 0 until 2^36, or a sample out of range.
     */
    fun encodeFrame(samples: IntArray, offset: Int, frames: Int, firstFrame: Long, out: FlacSink): Int {
        require(frames in 1..MAX_BLOCK) { "frames must be 1..$MAX_BLOCK, not $frames" }
        require(offset >= 0 && offset.toLong() + frames.toLong() * channels <= samples.size) {
            "$frames frames of $channels channels from $offset don't fit in ${samples.size} samples"
        }
        require(firstFrame >= 0 && firstFrame < (1L shl 36)) { "firstFrame must be 0 until 2^36, not $firstFrame" }
        val n = frames
        val bps = bitsPerSample
        ensureCapacity(n)

        val lim = 1 shl (bps - 1)
        var bad = 0
        for (c in 0 until channels) {
            val dst = input[c]
            var s = offset + c
            for (i in 0 until n) {
                val v = samples[s]
                dst[i] = v
                bad = bad or ((v + lim) ushr bps)
                s += channels
            }
        }
        require(bad == 0) { "a sample is outside the signed $bps-bit range" }

        var assignment = channels - 1
        if (channels == 2 && n > 1) assignment = chooseStereo(n, bps)

        val start = out.size
        out.ensureCapacity(18 + channels * ((33 + n * (bps + 1)) / 8 + 2))
        buf = out.bytes
        pos = start
        writeHeader(n, firstFrame, assignment)
        acc = 0L
        nbits = 0
        when (assignment) {
            8 -> { encodeSubframe(input[0], n, bps); encodeSubframe(side, n, bps + 1) }
            9 -> { encodeSubframe(side, n, bps + 1); encodeSubframe(input[1], n, bps) }
            10 -> { encodeSubframe(mid, n, bps); encodeSubframe(side, n, bps + 1) }
            else -> for (c in 0 until channels) encodeSubframe(input[c], n, bps)
        }
        val pad = (8 - (nbits and 7)) and 7
        if (pad != 0) writeBits(0, pad)
        while (nbits >= 8) {
            nbits -= 8
            buf[pos++] = (acc ushr nbits).toByte()
        }
        val crc = crc16(buf, start, pos)
        buf[pos++] = (crc ushr 8).toByte()
        buf[pos++] = crc.toByte()
        out.size = pos
        buf = EMPTY_BYTES
        return pos - start
    }

    private fun ensureCapacity(n: Int) {
        if (n <= capacity) return
        val cap = maxOf(n, DEFAULT_BLOCK, minOf(MAX_BLOCK, capacity * 2))
        for (c in 0 until channels) input[c] = IntArray(cap)
        if (channels == 2) {
            mid = IntArray(cap)
            side = IntArray(cap)
        }
        fixedRes = IntArray(cap)
        lpcRes = IntArray(cap)
        window = DoubleArray(cap)
        windowed = DoubleArray(cap)
        windowSize = -1
        capacity = cap
    }

    /** libFLAC's choice: the assignment whose two signals have the smallest fixed-predictor estimates. */
    private fun chooseStereo(n: Int, bps: Int): Int {
        val l = input[0]
        val r = input[1]
        val m = mid
        val s = side
        for (i in 0 until n) {
            val a = l[i]
            val b = r[i]
            m[i] = (a + b) shr 1
            s[i] = a - b
        }
        val el = estimateBits(l, n, bps)
        val er = estimateBits(r, n, bps)
        val em = estimateBits(m, n, bps)
        val es = estimateBits(s, n, bps + 1)
        var best = el + er
        var assignment = 1
        if (el + es < best) { best = el + es; assignment = 8 }
        if (es + er < best) { best = es + er; assignment = 9 }
        if (em + es < best) assignment = 10
        return assignment
    }

    private fun estimateBits(x: IntArray, n: Int, bps: Int): Long {
        val order = bestFixedOrder(x, n)
        val counted = if (n >= 5) n - 4 else 1
        val s = fixedSum * 2 // zigzag doubles the magnitudes
        val k = riceParam(s, counted)
        val predicted = order.toLong() * bps + riceCost(s, counted, k) * (n - order) / counted
        // A subframe never costs more than VERBATIM, which is a bit more per sample for side: without this cap, noise
        // would pick mid/side (two ~equal predicted costs) and pay that extra bit.
        return minOf(predicted, n.toLong() * bps)
    }

    private fun writeHeader(n: Int, firstFrame: Long, assignment: Int) {
        val b = buf
        val h = pos
        var p = pos
        val bsCode = blockSizeCode(n)
        b[p++] = 0xFF.toByte()
        b[p++] = 0xF9.toByte() // sync tail, reserved 0, blocking strategy 1 (variable)
        b[p++] = ((bsCode shl 4) or rateCode).toByte()
        b[p++] = ((assignment shl 4) or (sizeCode shl 1)).toByte()
        if (firstFrame < 0x80) {
            b[p++] = firstFrame.toByte()
        } else {
            val more = when {
                firstFrame < 0x800 -> 1
                firstFrame < 0x10000 -> 2
                firstFrame < 0x200000 -> 3
                firstFrame < 0x4000000 -> 4
                firstFrame < 0x80000000L -> 5
                else -> 6
            }
            b[p++] = (((0xFF shl (7 - more)) and 0xFF) or (firstFrame ushr (6 * more)).toInt()).toByte()
            for (j in more - 1 downTo 0) b[p++] = (0x80 or ((firstFrame ushr (6 * j)).toInt() and 0x3F)).toByte()
        }
        if (bsCode == 6) {
            b[p++] = (n - 1).toByte()
        } else if (bsCode == 7) {
            b[p++] = ((n - 1) ushr 8).toByte()
            b[p++] = (n - 1).toByte()
        }
        when (rateCode) {
            12 -> b[p++] = rateExtra.toByte()
            13, 14 -> {
                b[p++] = (rateExtra ushr 8).toByte()
                b[p++] = rateExtra.toByte()
            }
        }
        b[p] = crc8(b, h, p).toByte()
        pos = p + 1
    }

    private fun encodeSubframe(x: IntArray, n: Int, sampleBits: Int) {
        val first = x[0]
        var diff = 0
        var all = 0
        for (i in 0 until n) {
            val v = x[i]
            diff = diff or (v xor first)
            all = all or v
        }
        if (diff == 0) {
            writeBits(0, 8) // CONSTANT, no wasted bits
            writeBits(first, sampleBits)
            return
        }
        val wasted = Integer.numberOfTrailingZeros(all) // all != 0 here, and < sampleBits since samples are in range
        if (wasted > 0) for (i in 0 until n) x[i] = x[i] shr wasted
        val bps = sampleBits - wasted
        val verbatimBits = n.toLong() * bps

        val fixedOrder = bestFixedOrder(x, n)
        fixedResidual(x, n, fixedOrder, fixedRes)
        val fixedBits = fixedOrder.toLong() * bps + planRice(fixedRes, n, fixedOrder, fixedParams)
        fixedPartOrder = planOrder
        fixedParamBits = planParamBits
        val lpcBits = if (n >= LPC_MIN_BLOCK) tryLpc(x, n, bps) else Long.MAX_VALUE

        val flag = if (wasted > 0) 1 else 0
        when {
            lpcBits < fixedBits && lpcBits < verbatimBits -> {
                val order = lpcOrder
                writeBits(((0x20 or (order - 1)) shl 1) or flag, 8)
                if (wasted > 0) writeBits(1, wasted)
                for (i in 0 until order) writeBits(x[i], bps)
                writeBits(lpcPrecision - 1, 4)
                writeBits(lpcShift, 5)
                for (j in 0 until order) writeBits(qlp[j], lpcPrecision)
                writeResidual(lpcRes, n, order, lpcPartOrder, lpcParamBits, lpcParams)
            }
            fixedBits < verbatimBits -> {
                writeBits(((0x08 or fixedOrder) shl 1) or flag, 8)
                if (wasted > 0) writeBits(1, wasted)
                for (i in 0 until fixedOrder) writeBits(x[i], bps)
                writeResidual(fixedRes, n, fixedOrder, fixedPartOrder, fixedParamBits, fixedParams)
            }
            else -> {
                writeBits((0x01 shl 1) or flag, 8)
                if (wasted > 0) writeBits(1, wasted)
                for (i in 0 until n) writeBits(x[i], bps)
            }
        }
    }

    /** Fixed order (0..4, below n) with the smallest sum of |residual|, left in [fixedSum]. Sums from sample 4 on. */
    private fun bestFixedOrder(x: IntArray, n: Int): Int {
        if (n < 5) {
            var best = 0
            var bestSum = Long.MAX_VALUE
            val i = n - 1
            for (order in 0 until n) {
                val r = fixedPrediction(x, i, order)
                val s = abs(r).toLong()
                if (s < bestSum) { bestSum = s; best = order }
            }
            fixedSum = bestSum
            return best
        }
        var e0 = x[3]
        var e1 = x[3] - x[2]
        var e2 = e1 - (x[2] - x[1])
        var e3 = e2 - (x[2] - 2 * x[1] + x[0])
        var t0 = 0L
        var t1 = 0L
        var t2 = 0L
        var t3 = 0L
        var t4 = 0L
        for (i in 4 until n) {
            var err = x[i]
            t0 += abs(err)
            var save = err
            err -= e0; t1 += abs(err); e0 = save; save = err
            err -= e1; t2 += abs(err); e1 = save; save = err
            err -= e2; t3 += abs(err); e2 = save; save = err
            err -= e3; t4 += abs(err); e3 = save
        }
        var order = 0
        var best = t0
        if (t1 < best) { best = t1; order = 1 }
        if (t2 < best) { best = t2; order = 2 }
        if (t3 < best) { best = t3; order = 3 }
        if (t4 < best) { best = t4; order = 4 }
        fixedSum = best
        return order
    }

    private fun fixedPrediction(x: IntArray, i: Int, order: Int): Int = when (order) {
        0 -> x[i]
        1 -> x[i] - x[i - 1]
        2 -> x[i] - 2 * x[i - 1] + x[i - 2]
        3 -> x[i] - 3 * x[i - 1] + 3 * x[i - 2] - x[i - 3]
        else -> x[i] - 4 * x[i - 1] + 6 * x[i - 2] - 4 * x[i - 3] + x[i - 4]
    }

    /** Samples are at most 25 bits signed, so an order-4 residual stays within 2^29 and its zigzag code fits an Int. */
    private fun fixedResidual(x: IntArray, n: Int, order: Int, u: IntArray) {
        when (order) {
            0 -> for (i in 0 until n) { val r = x[i]; u[i] = (r shl 1) xor (r shr 31) }
            1 -> for (i in 1 until n) { val r = x[i] - x[i - 1]; u[i] = (r shl 1) xor (r shr 31) }
            2 -> for (i in 2 until n) { val r = x[i] - 2 * x[i - 1] + x[i - 2]; u[i] = (r shl 1) xor (r shr 31) }
            3 -> for (i in 3 until n) {
                val r = x[i] - 3 * x[i - 1] + 3 * x[i - 2] - x[i - 3]
                u[i] = (r shl 1) xor (r shr 31)
            }
            else -> for (i in 4 until n) {
                val r = x[i] - 4 * x[i - 1] + 6 * x[i - 2] - 4 * x[i - 3] + x[i - 4]
                u[i] = (r shl 1) xor (r shr 31)
            }
        }
    }

    /** Builds an LPC candidate into [lpcRes] and the lpc* fields; returns its exact size in bits, or Long.MAX_VALUE. */
    private fun tryLpc(x: IntArray, n: Int, bps: Int): Long {
        if (windowSize != n) computeWindow(n)
        val w = window
        val d = windowed
        for (i in 0 until n) d[i] = x[i] * w[i]
        var maxOrder = minOf(MAX_LPC_ORDER, n - 1)
        for (lag in 0..maxOrder) {
            var s = 0.0
            for (i in lag until n) s += d[i] * d[i - lag]
            autoc[lag] = s
        }
        if (!(autoc[0] > 0.0)) return Long.MAX_VALUE
        maxOrder = levinson(maxOrder)
        if (maxOrder == 0) return Long.MAX_VALUE

        // libFLAC's table for short blocks, where the coefficients' own bits matter; on long blocks the finest
        // quantization (15 bits, then limited below so the prediction stays in Int) is worth its few extra bits.
        var precision = when {
            n <= 192 -> 7
            n <= 384 -> 8
            n <= 576 -> 9
            n <= 1152 -> 10
            n <= 2304 -> 12
            else -> 15
        }
        val errorScale = 0.5 / n
        var order = 1
        var bestBits = Double.MAX_VALUE
        for (o in 1..maxOrder) {
            val err = lpcError[o - 1]
            val perSample = when {
                err > 0.0 -> maxOf(0.0, 0.5 * ln(errorScale * err) / LN2)
                err < 0.0 -> 1e32
                else -> 0.0
            }
            val bits = perSample * (n - o) + o * (bps + precision)
            if (bits < bestBits) { bestBits = bits; order = o }
        }
        // Up to 17 bits, keep |sum of products| below 2^29 so the prediction runs in Int; wider signals use Long.
        val intPath = bps <= 17
        if (intPath) precision = minOf(precision, 31 - bps - (32 - Integer.numberOfLeadingZeros(order - 1)))
        if (!quantize(order, precision)) return Long.MAX_VALUE
        val shift = lpcShift
        val q = qlp
        val u = lpcRes
        if (intPath) {
            var mag = 0
            for (i in order until n) {
                var s = 0
                for (j in 0 until order) s += q[j] * x[i - j - 1]
                val r = x[i] - (s shr shift)
                mag = mag or (r xor (r shr 31))
                u[i] = (r shl 1) xor (r shr 31)
            }
            if (mag >= RESIDUAL_LIMIT) return Long.MAX_VALUE
        } else {
            for (i in order until n) {
                var s = 0L
                for (j in 0 until order) s += q[j].toLong() * x[i - j - 1]
                val r = x[i] - (s shr shift)
                if (r >= RESIDUAL_LIMIT || r <= -RESIDUAL_LIMIT) return Long.MAX_VALUE
                val ri = r.toInt()
                u[i] = (ri shl 1) xor (ri shr 31)
            }
        }
        lpcOrder = order
        lpcPrecision = precision
        val bits = order.toLong() * bps + 4 + 5 + order.toLong() * precision + planRice(u, n, order, lpcParams)
        lpcPartOrder = planOrder
        lpcParamBits = planParamBits
        return bits
    }

    /** Tukey(0.5), as libFLAC computes it. */
    private fun computeWindow(n: Int) {
        val w = window
        for (i in 0 until n) w[i] = 1.0
        val np = (0.25 * n).toInt() - 1
        if (np > 0) {
            for (i in 0..np) {
                w[i] = 0.5 - 0.5 * cos(Math.PI * i / np)
                w[n - np - 1 + i] = 0.5 - 0.5 * cos(Math.PI * (i + np) / np)
            }
        }
        windowSize = n
    }

    /** Levinson-Durbin over [autoc] (libFLAC's); returns the highest order it could compute. */
    private fun levinson(maxOrder: Int): Int {
        val lpc = lpcWork
        var err = autoc[0]
        for (i in 0 until maxOrder) {
            var r = -autoc[i + 1]
            for (j in 0 until i) r -= lpc[j] * autoc[i - j]
            r /= err
            lpc[i] = r
            var j = 0
            while (j < (i shr 1)) {
                val tmp = lpc[j]
                lpc[j] += r * lpc[i - 1 - j]
                lpc[i - 1 - j] += r * tmp
                j++
            }
            if ((i and 1) != 0) lpc[j] += lpc[j] * r
            err *= (1.0 - r * r)
            for (k in 0..i) lpcCoefs[i * MAX_LPC_ORDER + k] = -lpc[k]
            lpcError[i] = err
            if (!(err > 0.0)) return i + 1
        }
        return maxOrder
    }

    /** libFLAC's quantization with error feedback; false if the coefficients would need a negative shift. */
    private fun quantize(order: Int, precision: Int): Boolean {
        val row = (order - 1) * MAX_LPC_ORDER
        var cmax = 0.0
        for (j in 0 until order) {
            val c = abs(lpcCoefs[row + j])
            if (c.isNaN() || c.isInfinite()) return false
            if (c > cmax) cmax = c
        }
        if (cmax <= 0.0) return false
        val p = precision - 1
        val qmax = (1 shl p) - 1
        val qmin = -(1 shl p)
        var shift = p - (Math.getExponent(cmax) + 1) // frexp exponent of cmax
        if (shift > 15) shift = 15
        if (shift < 0) return false
        val scale = (1 shl shift).toDouble()
        var error = 0.0
        for (j in 0 until order) {
            error += lpcCoefs[row + j] * scale
            var q = Math.round(error).toInt()
            if (q > qmax) q = qmax else if (q < qmin) q = qmin
            error -= q
            qlp[j] = q
        }
        lpcShift = shift
        return true
    }

    /**
     * Picks the partition order (up to 8, while partitions divide n and the first holds a residual) and Rice
     * parameters for the zigzag residuals u[order until n], estimating each order's size from partition sums; the
     * choice is left in [planOrder], [planParamBits] and [params]. Returns the exact size of the residual section.
     */
    private fun planRice(u: IntArray, n: Int, order: Int, params: IntArray): Long {
        var maxP = 0
        while (maxP < MAX_PARTITION_ORDER && (n and ((2 shl maxP) - 1)) == 0 && (n shr (maxP + 1)) > order) maxP++
        val sums = partSums
        var parts = 1 shl maxP
        var size = n shr maxP
        var i = order
        for (j in 0 until parts) {
            val end = (j + 1) * size
            var s = 0L
            while (i < end) { s += u[i]; i++ }
            sums[j] = s
        }
        var bestCost = Long.MAX_VALUE
        var bestP = 0
        var bestBits = 4
        var p = maxP
        while (true) {
            var cost = 0L
            var maxK = 0
            for (j in 0 until parts) {
                val c = if (j == 0) size - order else size
                val k = riceParam(sums[j], c)
                partScratch[j] = k
                if (k > maxK) maxK = k
                cost += riceCost(sums[j], c, k)
            }
            val pb = if (maxK > 14) 5 else 4
            cost += parts.toLong() * pb
            if (cost < bestCost) {
                bestCost = cost
                bestP = p
                bestBits = pb
                System.arraycopy(partScratch, 0, params, 0, parts)
            }
            if (p == 0) break
            parts = parts shr 1
            size = size shl 1
            for (j in 0 until parts) sums[j] = sums[2 * j] + sums[2 * j + 1]
            p--
        }
        planOrder = bestP
        planParamBits = bestBits
        parts = 1 shl bestP
        size = n shr bestP
        var bits = 6L + parts.toLong() * bestBits
        i = order
        for (j in 0 until parts) {
            val k = params[j]
            val begin = i
            val end = (j + 1) * size
            var q = 0L
            while (i < end) { q += u[i] ushr k; i++ }
            bits += q + (end - begin).toLong() * (k + 1)
        }
        return bits
    }

    private fun writeResidual(u: IntArray, n: Int, order: Int, partOrder: Int, paramBits: Int, params: IntArray) {
        writeBits(if (paramBits == 5) 1 else 0, 2)
        writeBits(partOrder, 4)
        var a = acc
        var nb = nbits
        val b = buf
        var p = pos
        val parts = 1 shl partOrder
        val size = n shr partOrder
        var i = order
        for (j in 0 until parts) {
            val k = params[j]
            a = (a shl paramBits) or k.toLong()
            nb += paramBits
            if (nb >= 32) {
                nb -= 32
                val w = (a ushr nb).toInt()
                b[p] = (w ushr 24).toByte(); b[p + 1] = (w ushr 16).toByte(); b[p + 2] = (w ushr 8).toByte(); b[p + 3] = w.toByte()
                p += 4
            }
            val end = (j + 1) * size
            val mask = (1 shl k) - 1
            val one = 1 shl k
            while (i < end) {
                val v = u[i]
                var q = v ushr k
                if (q + k < 32) {
                    val bits = q + 1 + k
                    a = (a shl bits) or (one or (v and mask)).toLong()
                    nb += bits
                    if (nb >= 32) {
                        nb -= 32
                        val w = (a ushr nb).toInt()
                        b[p] = (w ushr 24).toByte(); b[p + 1] = (w ushr 16).toByte(); b[p + 2] = (w ushr 8).toByte(); b[p + 3] = w.toByte()
                        p += 4
                    }
                } else {
                    while (q >= 32) {
                        a = a shl 32
                        b[p] = (a ushr (nb + 24)).toByte(); b[p + 1] = (a ushr (nb + 16)).toByte()
                        b[p + 2] = (a ushr (nb + 8)).toByte(); b[p + 3] = (a ushr nb).toByte()
                        p += 4
                        q -= 32
                    }
                    a = (a shl (q + 1)) or 1L
                    nb += q + 1
                    if (nb >= 32) {
                        nb -= 32
                        val w = (a ushr nb).toInt()
                        b[p] = (w ushr 24).toByte(); b[p + 1] = (w ushr 16).toByte(); b[p + 2] = (w ushr 8).toByte(); b[p + 3] = w.toByte()
                        p += 4
                    }
                    a = (a shl k) or (v and mask).toLong()
                    nb += k
                    if (nb >= 32) {
                        nb -= 32
                        val w = (a ushr nb).toInt()
                        b[p] = (w ushr 24).toByte(); b[p + 1] = (w ushr 16).toByte(); b[p + 2] = (w ushr 8).toByte(); b[p + 3] = w.toByte()
                        p += 4
                    }
                }
                i++
            }
        }
        acc = a
        nbits = nb
        pos = p
    }

    /** Writes the low [bits] (0..32) bits of [value]. */
    private fun writeBits(value: Int, bits: Int) {
        acc = (acc shl bits) or (value.toLong() and ((1L shl bits) - 1))
        nbits += bits
        if (nbits >= 32) {
            nbits -= 32
            val w = (acc ushr nbits).toInt()
            val b = buf
            val p = pos
            b[p] = (w ushr 24).toByte(); b[p + 1] = (w ushr 16).toByte(); b[p + 2] = (w ushr 8).toByte(); b[p + 3] = w.toByte()
            pos = p + 4
        }
    }

    companion object {
        const val DEFAULT_BLOCK = 4096
        const val MAX_BLOCK = 65535
        private const val MAX_LPC_ORDER = 8
        private const val LPC_MIN_BLOCK = 64
        private const val MAX_PARTITION_ORDER = 8
        private const val MAX_RICE = 30
        private const val RESIDUAL_LIMIT = 1 shl 30
        private val LN2 = ln(2.0)
        private val EMPTY_INTS = IntArray(0)
        private val EMPTY_DOUBLES = DoubleArray(0)
        private val EMPTY_BYTES = ByteArray(0)

        private val CRC8 = IntArray(256) { i ->
            var c = i
            repeat(8) { c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF }
            c
        }
        private val CRC16 = IntArray(256) { i ->
            var c = i shl 8
            repeat(8) { c = if (c and 0x8000 != 0) ((c shl 1) xor 0x8005) and 0xFFFF else (c shl 1) and 0xFFFF }
            c
        }

        private fun crc8(b: ByteArray, from: Int, to: Int): Int {
            var c = 0
            for (i in from until to) c = CRC8[c xor (b[i].toInt() and 0xFF)]
            return c
        }

        private fun crc16(b: ByteArray, from: Int, to: Int): Int {
            var c = 0
            for (i in from until to) c = ((c shl 8) xor CRC16[(c ushr 8) xor (b[i].toInt() and 0xFF)]) and 0xFFFF
            return c
        }

        /** Rice parameter near log2 of the mean, the best of three by [riceCost]. */
        private fun riceParam(sum: Long, count: Int): Int {
            if (sum <= 0L) return 0
            val mean = sum / count
            val k0 = if (mean <= 0L) 0 else 63 - java.lang.Long.numberOfLeadingZeros(mean)
            var best = -1
            var bestCost = Long.MAX_VALUE
            for (k in maxOf(0, k0 - 1)..minOf(MAX_RICE, k0 + 1)) {
                val c = riceCost(sum, count, k)
                if (c < bestCost) { bestCost = c; best = k }
            }
            return best
        }

        /** Estimated bits of [count] codes summing to [sum] with parameter k (sum(u >> k) ≈ (sum >> k) - count/2). */
        private fun riceCost(sum: Long, count: Int, k: Int): Long =
            count.toLong() * (k + 1) + (sum ushr k) - (if (k > 0) (count shr 1).toLong() else 0L)

        private fun blockSizeCode(n: Int): Int = when (n) {
            192 -> 1
            576 -> 2
            1152 -> 3
            2304 -> 4
            4608 -> 5
            256 -> 8
            512 -> 9
            1024 -> 10
            2048 -> 11
            4096 -> 12
            8192 -> 13
            16384 -> 14
            32768 -> 15
            else -> if (n <= 256) 6 else 7
        }

        private fun rateCode(rate: Int): Int = when (rate) {
            88200 -> 1
            176400 -> 2
            192000 -> 3
            8000 -> 4
            16000 -> 5
            22050 -> 6
            24000 -> 7
            32000 -> 8
            44100 -> 9
            48000 -> 10
            96000 -> 11
            else -> when {
                rate <= 0 -> throw IllegalArgumentException("sample rate must be positive, not $rate")
                rate % 1000 == 0 && rate / 1000 <= 255 -> 12
                rate <= 65535 -> 13
                rate % 10 == 0 && rate / 10 <= 65535 -> 14
                else -> throw IllegalArgumentException("a FLAC frame header can't carry the sample rate $rate Hz")
            }
        }

        /** "fLaC" + a STREAMINFO block (last-metadata flag set), for writing a .flac file in tests and tools. MD5 all zero. */
        fun streamHeader(sampleRate: Int, channels: Int, bitsPerSample: Int, minBlock: Int, maxBlock: Int, totalFrames: Long): ByteArray {
            require(sampleRate in 1..655350) { "sample rate $sampleRate" }
            require(channels in 1..8) { "channels $channels" }
            require(bitsPerSample in 4..32) { "bits per sample $bitsPerSample" }
            require(minBlock in 1..MAX_BLOCK && maxBlock in minBlock..MAX_BLOCK) { "block sizes $minBlock..$maxBlock" }
            require(totalFrames >= 0 && totalFrames < (1L shl 36)) { "total frames $totalFrames" }
            val out = ByteArray(4 + 4 + 34)
            "fLaC".forEachIndexed { i, c -> out[i] = c.code.toByte() }
            out[4] = 0x80.toByte() // last metadata block, type 0 (STREAMINFO)
            out[7] = 34
            out[8] = (minBlock ushr 8).toByte(); out[9] = minBlock.toByte()
            out[10] = (maxBlock ushr 8).toByte(); out[11] = maxBlock.toByte()
            // min/max frame size (12..17) stay 0: unknown
            val packed = (sampleRate.toLong() shl 44) or ((channels - 1).toLong() shl 41) or
                ((bitsPerSample - 1).toLong() shl 36) or totalFrames
            for (i in 0 until 8) out[18 + i] = (packed ushr (56 - 8 * i)).toByte()
            // MD5 (26..41) stays 0: not computed
            return out
        }
    }
}

/** A growable byte buffer the encoder writes a frame into: `bytes` valid from 0 until `size`. */
class FlacSink(initialCapacity: Int = 16 * 1024) {
    var bytes: ByteArray = ByteArray(initialCapacity)
    var size: Int = 0

    fun reset() {
        size = 0
    }

    /** Makes room for [extra] more bytes after [size], keeping the content. */
    fun ensureCapacity(extra: Int) {
        val need = size + extra
        if (need > bytes.size) bytes = bytes.copyOf(maxOf(need, bytes.size * 2))
    }

    fun toByteArray(): ByteArray = bytes.copyOf(size)
}
