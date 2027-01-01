package desktop.sync

import com.prism.music.sync.link.PcStreamWire
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** The old Prismatica Bridge's Bluetooth Classic mode: a Windows RFCOMM listener advertised by SDP, feeding the playback server. */
class BluetoothAudioServer(
    private val playback: PlaybackStreamServer,
    private val log: (String) -> Unit = { System.err.println(it) },
) : Closeable {
    private val running = AtomicBoolean(true)
    @Volatile private var listener: RfcommListener? = null
    private val thread = Thread({ loop() }, "prism-bluetooth-audio").apply { isDaemon = true; start() }

    private fun loop() {
        if (!isWindows()) {
            log("bluetooth: not Windows; Bluetooth audio listener not started")
            return
        }
        while (running.get()) {
            try {
                val l = RfcommListener(log)
                listener = l
                log("bluetooth: listening on RFCOMM channel ${l.channel} (${PcStreamWire.BLUETOOTH_SERVICE_NAME})")
                while (running.get()) {
                    val conn = l.accept()
                    Thread({ serve(conn) }, "prism-bluetooth-conn-${conn.remoteAddress}").apply { isDaemon = true; start() }
                }
            } catch (e: Throwable) {
                if (running.get()) {
                    log("bluetooth: ${e.message ?: e.javaClass.simpleName}; retrying")
                    try { Thread.sleep(5_000) } catch (_: InterruptedException) { return }
                }
            } finally {
                runCatching { listener?.close() }
                listener = null
            }
        }
    }

    private fun serve(conn: RfcommListener.Connection) {
        val peerId = "bt:" + conn.remoteAddress.ifBlank { "phone" }
        var peerName = "Bluetooth phone"
        try {
            while (running.get()) {
                val frame = conn.readFrame() ?: break
                if (frame.isEmpty() || frame[0] != PcStreamWire.TAG) continue
                val reply = playback.handleFrame(peerId, peerName, frame)
                conn.writeFrame(reply)
                // The phone tells us its friendly name in NOW_PLAYING; keep it for the player UI.
                conn.lastDeviceName?.takeIf { it.isNotBlank() }?.let { peerName = it }
            }
        } catch (e: Throwable) {
            if (running.get()) log("bluetooth: connection from ${conn.remoteAddress} ended: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            conn.close()
            playback.peerClosed(peerId)
        }
    }

    override fun close() {
        if (!running.getAndSet(false)) return
        runCatching { listener?.close() }
        listener = null
    }

    private fun isWindows(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")
}

/** Winsock RFCOMM server via JNA (the old bridge's RfcommListener.cs): AF_BTH / BTHPROTO_RFCOMM plus an SDP record. */
private class RfcommListener(private val log: (String) -> Unit) : Closeable {
    private val ws: Ws2Lib = Ws2Lib.instance
    private val socket: Long
    val channel: Int
    private val keep: MutableList<Memory> = ArrayList()
    private var registered = false
    private var closed = false

    class Connection(private val ws: Ws2Lib, private val socket: Long, val remoteAddress: String) : Closeable {
        @Volatile var lastDeviceName: String? = null
        private var deviceNameSeen = false

        fun readFrame(): ByteArray? {
            val head = readExact(4) ?: return null
            val len = ((head[0].toInt() and 0xFF) shl 24) or ((head[1].toInt() and 0xFF) shl 16) or
                ((head[2].toInt() and 0xFF) shl 8) or (head[3].toInt() and 0xFF)
            if (len !in 1..PcStreamWire.MAX_FRAME_BYTES) throw IOException("bad Bluetooth frame length $len")
            return readExact(len) ?: throw IOException("truncated Bluetooth frame")
        }

        private fun readExact(len: Int): ByteArray? {
            val mem = Memory(maxOf(len, 1).toLong())
            val out = ByteArray(len)
            var got = 0
            while (got < len) {
                val n = ws.recv(socket, mem.share(got.toLong()), len - got, 0)
                if (n <= 0) return if (got == 0) null else throw IOException("Bluetooth read ended")
                mem.read(got.toLong(), out, got, n)
                got += n
            }
            if (deviceNameSeen) return out
            // Peek at a NOW_PLAYING frame for the phone's friendly name (the server sees the same request).
            runCatching {
                val req = PcStreamWire.decodeRequest(out).first
                if (req.op == PcStreamWire.OP_NOW_PLAYING && req.deviceName.isNotBlank()) {
                    lastDeviceName = req.deviceName
                    deviceNameSeen = true
                }
            }
            return out
        }

        fun writeFrame(frame: ByteArray) {
            val len = frame.size
            val mem = Memory((4L + len).toLong())
            mem.setByte(0, ((len ushr 24) and 0xFF).toByte())
            mem.setByte(1, ((len ushr 16) and 0xFF).toByte())
            mem.setByte(2, ((len ushr 8) and 0xFF).toByte())
            mem.setByte(3, (len and 0xFF).toByte())
            mem.write(4, frame, 0, frame.size)
            var sent = 0
            val total = 4 + len
            while (sent < total) {
                val n = ws.send(socket, mem.share(sent.toLong()), total - sent, 0)
                if (n <= 0) throw IOException("Bluetooth write failed (${ws.WSAGetLastError()})")
                sent += n
            }
        }

        override fun close() {
            runCatching { ws.closesocket(socket) }
        }
    }

    init {
        socket = ws.socket(AF_BTH, SOCK_STREAM, BTHPROTO_RFCOMM)
        if (socket < 0 || socket == -1L) throw IOException("creating RFCOMM socket failed (${ws.WSAGetLastError()})")
        try {
            setOption(SO_BTH_AUTHENTICATE, "authentication")
            setOption(SO_BTH_ENCRYPT, "encryption")
            val bindAddr = Memory(30)
            writeSockaddr(bindAddr, 0uL, null, -1)
            keep += bindAddr
            val br = ws.bind(socket, bindAddr, 30)
            if (br != 0) throw IOException("RFCOMM bind failed (${ws.WSAGetLastError()}); is Bluetooth on?")
            if (ws.listen(socket, 4) != 0) throw IOException("RFCOMM listen failed (${ws.WSAGetLastError()})")
            val local = Memory(30)
            val len = IntByReference(30)
            if (ws.getsockname(socket, local, len) != 0) throw IOException("RFCOMM getsockname failed (${ws.WSAGetLastError()})")
            keep += local
            channel = (local.getInt(26).toLong() and 0xFFFFFFFFL).toInt()
            registerSdp(local.getByteArray(0, 30))
        } catch (e: Throwable) {
            runCatching { ws.closesocket(socket) }
            throw if (e is IOException) e else IOException(e.message ?: "RFCOMM listener failed", e)
        }
    }

    private fun setOption(option: Int, what: String) {
        val mem = Memory(4)
        mem.setInt(0, 1)
        keep += mem
        if (ws.setsockopt(socket, SOL_RFCOMM, option, mem, 4) != 0) log("bluetooth: requiring $what failed (${ws.WSAGetLastError()})")
    }

    private fun registerSdp(localSockaddr: ByteArray) {
        val sockaddr = Memory(30)
        sockaddr.write(0, localSockaddr, 0, 30)
        keep += sockaddr
        val serviceName = Memory(((PcStreamWire.BLUETOOTH_SERVICE_NAME.length + 1) * 2).toLong())
        serviceName.setWideString(0, PcStreamWire.BLUETOOTH_SERVICE_NAME)
        keep += serviceName
        val comment = Memory((("Lossless audio from Prismatica on your phone".length + 1) * 2).toLong())
        comment.setWideString(0, "Lossless audio from Prismatica on your phone")
        keep += comment
        val uuid = Memory(16)
        uuid.write(0, uuidBytes(PcStreamWire.BLUETOOTH_SERVICE_UUID), 0, 16)
        keep += uuid
        val csAddr = Memory(40)
        csAddr.clear()
        csAddr.setPointer(0, sockaddr)
        csAddr.setInt(8, 30)
        csAddr.setPointer(16, Pointer.NULL)
        csAddr.setInt(24, 0)
        csAddr.setInt(32, SOCK_STREAM)
        csAddr.setInt(36, BTHPROTO_RFCOMM)
        keep += csAddr
        val query = Memory(120)
        query.clear()
        query.setInt(0, 120)
        query.setPointer(8, serviceName)
        query.setPointer(16, uuid)
        query.setPointer(32, comment)
        query.setInt(40, NS_BTH)
        query.setInt(64, 0)
        query.setInt(88, 1)
        query.setPointer(96, csAddr)
        keep += query
        val r = ws.WSASetServiceW(query, RNRSERVICE_REGISTER, 0)
        if (r != 0) throw IOException("SDP registration failed (${ws.WSAGetLastError()})")
        registered = true
    }

    fun accept(): Connection {
        val addr = Memory(30)
        val len = IntByReference(30)
        val s = ws.accept(socket, addr, len)
        if (s < 0 || s == -1L) throw IOException("RFCOMM accept failed (${ws.WSAGetLastError()})")
        val remote = formatAddress(addr.getLong(2))
        log("bluetooth: connection from $remote")
        return Connection(ws, s, remote)
    }

    override fun close() {
        if (closed) return
        closed = true
        if (registered) {
            registered = false
            // Query structure and all its pointers are still in [keep].
            keep.lastOrNull()?.let { query ->
                val r = ws.WSASetServiceW(query, RNRSERVICE_DELETE, 0)
                if (r != 0) log("bluetooth: removing SDP record reported ${ws.WSAGetLastError()}")
            }
        }
        runCatching { ws.closesocket(socket) }
    }

    private companion object {
        const val AF_BTH = 32
        const val SOCK_STREAM = 1
        const val BTHPROTO_RFCOMM = 3
        const val SOL_RFCOMM = 3
        const val SO_BTH_AUTHENTICATE = 0x80000001.toInt()
        const val SO_BTH_ENCRYPT = 0x2
        const val NS_BTH = 16
        const val RNRSERVICE_REGISTER = 0
        const val RNRSERVICE_DELETE = 2

        fun writeSockaddr(mem: Memory, address: ULong, uuid: ByteArray?, port: Int) {
            mem.clear()
            mem.setShort(0, AF_BTH.toShort())
            mem.setLong(2, address.toLong())
            if (uuid != null) mem.write(10, uuid, 0, 16)
            mem.setInt(26, port)
        }

        fun uuidBytes(uuid: UUID): ByteArray {
            val out = ByteArray(16)
            val msb = uuid.mostSignificantBits
            val lsb = uuid.leastSignificantBits
            val d1 = (msb ushr 32).toInt()
            val d2 = ((msb ushr 16) and 0xFFFF).toInt()
            val d3 = (msb and 0xFFFF).toInt()
            out[0] = (d1 and 0xFF).toByte(); out[1] = ((d1 ushr 8) and 0xFF).toByte()
            out[2] = ((d1 ushr 16) and 0xFF).toByte(); out[3] = ((d1 ushr 24) and 0xFF).toByte()
            out[4] = (d2 and 0xFF).toByte(); out[5] = ((d2 ushr 8) and 0xFF).toByte()
            out[6] = (d3 and 0xFF).toByte(); out[7] = ((d3 ushr 8) and 0xFF).toByte()
            for (i in 0 until 8) out[8 + i] = ((lsb ushr (56 - i * 8)) and 0xFF).toByte()
            return out
        }

        fun formatAddress(raw: Long): String {
            if (raw == 0L) return ""
            val b = StringBuilder()
            for (i in 0..5) {
                if (i > 0) b.append(':')
                val v = ((raw ushr (8 * (5 - i))) and 0xFF).toInt()
                b.append(v.toString(16).uppercase().padStart(2, '0'))
            }
            return b.toString()
        }
    }
}

private interface Ws2Lib : Library {
    fun socket(domain: Int, type: Int, protocol: Int): Long
    fun setsockopt(s: Long, level: Int, optname: Int, optval: Pointer, optlen: Int): Int
    fun bind(s: Long, name: Pointer, namelen: Int): Int
    fun listen(s: Long, backlog: Int): Int
    fun getsockname(s: Long, name: Pointer, namelen: IntByReference): Int
    fun accept(s: Long, addr: Pointer, addrlen: IntByReference): Long
    fun recv(s: Long, buf: Pointer, len: Int, flags: Int): Int
    fun send(s: Long, buf: Pointer, len: Int, flags: Int): Int
    fun closesocket(s: Long): Int
    fun WSAStartup(version: Int, data: Pointer): Int
    fun WSAGetLastError(): Int
    fun WSASetServiceW(lpqsRegInfo: Pointer, essOperation: Int, dwControlFlags: Int): Int

    companion object {
        val instance: Ws2Lib by lazy {
            val lib = Native.load("ws2_32", Ws2Lib::class.java)
            val data = Memory(512)
            val r = lib.WSAStartup(0x0202, data)
            if (r != 0) throw IOException("WSAStartup failed ($r)")
            lib
        }
    }
}

