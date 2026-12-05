package com.prism.music.bridge

import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred

/**
 * A song's file going to the PC (LIB_FILE_DATA, docs/pc-library-sync.md "Protocol"), in the link's Upload lane: the
 * link's writer asks for the next piece when its pacing allows (after audio, at least one every 50 ms), and gets the
 * file's bytes from [startOffset] on, at most [pieceBytes] (1 MiB) a piece, in order, until [size]. Only ever added to
 * a wired session (the sync checks).
 *
 * [open] opens the file at an offset (on the writer's thread, once). [onSent] hears each piece handed over (the offset
 * after it, and its length). [finished] completes when the last piece has been handed over, and fails when the file
 * can't be read or ends early; [stop] ends it after the piece being read (a pause, a cancel).
 */
class PcLibraryUpload(
    val transfer: Int,
    val size: Long,
    startOffset: Long,
    private val open: (Long) -> InputStream,
    private val pieceBytes: Int = BridgeLibraryProtocol.MAX_FILE_DATA,
    private val onSent: (offset: Long, bytes: Int) -> Unit = { _, _ -> },
) : BridgeLink.Upload {
    init {
        require(pieceBytes in 1..BridgeLibraryProtocol.MAX_FILE_DATA) { "a piece of $pieceBytes bytes" }
        require(startOffset in 0..size) { "offset $startOffset of $size" }
    }

    /** The offset after the last piece handed over. */
    @Volatile var offset: Long = startOffset
        private set

    /** All of the file handed over (the offset reached), or why not. */
    val finished = CompletableDeferred<Long>()

    private var input: InputStream? = null
    private var stopped = false
    private var buffer: ByteArray? = null

    @Synchronized
    override fun next(): ByteArray? {
        if (stopped) { close(); return null }
        if (offset >= size) { close(); finished.complete(offset); return null }
        return try {
            val inp = input ?: open(offset).also { input = it }
            val want = minOf(pieceBytes.toLong(), size - offset).toInt()
            val buf = buffer?.takeIf { it.size >= want } ?: ByteArray(want).also { buffer = it }
            var got = 0
            while (got < want) {
                val n = inp.read(buf, got, want - got)
                if (n < 0) break
                got += n
            }
            if (got == 0) throw IOException("the file ended at $offset of $size bytes")
            val m = BridgeLibraryProtocol.libFileData(transfer, offset, buf, 0, got)
            offset += got
            runCatching { onSent(offset, got) }
            if (offset >= size) { close(); finished.complete(offset) }
            m
        } catch (e: Exception) {
            close()
            finished.completeExceptionally(e)
            null
        }
    }

    /** Sends nothing more (the piece being read still goes); the file is let go. Any thread. */
    @Synchronized
    fun stop() {
        stopped = true
        close()
        finished.cancel()
    }

    private fun close() {
        runCatching { input?.close() }
        input = null
        buffer = null
    }
}
