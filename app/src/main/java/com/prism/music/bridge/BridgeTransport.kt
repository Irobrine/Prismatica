package com.prism.music.bridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * A connection to the PC: an ordered, reliable byte stream, whatever carries it. The bridge's audio, flow control and
 * timing know nothing else about it, so Wi-Fi or USB only need another [BridgeConnector].
 */
interface BridgeTransport : Closeable {
    val input: InputStream
    val output: OutputStream
}

/** Opens [BridgeTransport]s to one PC. */
interface BridgeConnector {
    /** The PC as the listener knows it (its Bluetooth name, an address). */
    val label: String

    /** Which PC this is (its address): the same key is the same PC, whatever it's called. */
    val key: String get() = label

    /** A cable (USB through adb): no bandwidth to save, so the audio goes lossless whatever the Opus setting. */
    val wired: Boolean get() = false

    /** Connects, blocking. Throws [IOException] when it can't (the PC off, out of range, its app not running). */
    @Throws(IOException::class)
    fun connect(): BridgeTransport

    /** Ends a [connect] in progress from another thread (it then throws). */
    fun cancel()
}

/**
 * Bluetooth Classic RFCOMM to [device], at Prismatica Bridge's service UUID (found by SDP). Authenticated and encrypted,
 * which needs the phone and PC to be paired. Callers hold BLUETOOTH_CONNECT (Android 12+).
 */
@SuppressLint("MissingPermission")
class RfcommConnector(private val device: BluetoothDevice, override val label: String) : BridgeConnector {
    @Volatile private var socket: BluetoothSocket? = null

    override fun connect(): BridgeTransport {
        val s = device.createRfcommSocketToServiceRecord(BridgeProtocol.SERVICE_UUID)
        socket = s
        try {
            s.connect()
        } catch (e: IOException) {
            runCatching { s.close() }
            throw e
        } finally {
            socket = null
        }
        return object : BridgeTransport {
            override val input: InputStream = s.inputStream
            override val output: OutputStream = s.outputStream
            override fun close() = s.close()
        }
    }

    override fun cancel() {
        runCatching { socket?.close() }
    }
}

/**
 * TCP to [host]:[port]: the USB cable ([wired]: the PC's port reached through `adb reverse`, docs/pc-bridge.md "Wired"),
 * testing against Prismatica Bridge's `--tcp`, and Wi-Fi later.
 */
class TcpConnector(
    private val host: String,
    private val port: Int = BridgeProtocol.TCP_PORT,
    override val wired: Boolean = false,
    private val name: String? = null,
) : BridgeConnector {
    override val label: String get() = name ?: "$host:$port"
    @Volatile private var socket: Socket? = null

    override fun connect(): BridgeTransport {
        val s = Socket()
        socket = s
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 10_000)
        } catch (e: IOException) {
            runCatching { s.close() }
            throw e
        } finally {
            socket = null
        }
        return object : BridgeTransport {
            override val input: InputStream = s.getInputStream()
            override val output: OutputStream = s.getOutputStream()
            override fun close() = s.close()
        }
    }

    override fun cancel() {
        runCatching { socket?.close() }
    }
}
