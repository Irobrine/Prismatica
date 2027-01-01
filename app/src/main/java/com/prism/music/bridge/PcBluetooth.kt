package com.prism.music.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.prism.music.sync.link.PcStreamWire
import java.io.IOException

/** The old Bridge's Bluetooth Classic mode: a paired PC is picked from the phone's bonded devices and connects over RFCOMM. */
object PcBluetooth {
    data class Paired(val address: String, val name: String, val computer: Boolean)

    fun permitted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun enabled(context: Context): Boolean = runCatching { adapter(context)?.isEnabled == true }.getOrDefault(false)

    private fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    /** Paired devices, computers first; empty without Bluetooth permission or with Bluetooth off. */
    @SuppressLint("MissingPermission")
    fun paired(context: Context): List<Paired> {
        if (!permitted(context)) return emptyList()
        val a = adapter(context) ?: return emptyList()
        if (!a.isEnabled) return emptyList()
        val devices = runCatching { a.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        return devices.map { d ->
            val name = runCatching { d.name }.getOrNull().orEmpty().ifBlank { d.address }
            val computer = runCatching {
                d.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER
            }.getOrDefault(false)
            Paired(d.address, name, computer)
        }.sortedWith(compareBy({ !it.computer }, { it.name.lowercase() }))
    }

    /** A paired PC whose Bluetooth name matches the sync-paired computer's name (seamless fallback when Wi-Fi/USB is absent). */
    fun findByName(context: Context, name: String): Paired? {
        if (name.isBlank()) return null
        return paired(context).firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    /** Opens a secure RFCOMM socket to [address] at the bridge's service UUID. Blocking; call off the main thread. */
    @SuppressLint("MissingPermission")
    @Throws(IOException::class)
    fun connect(context: Context, address: String): BluetoothSocket {
        if (!permitted(context)) throw IOException("Prismatica isn't allowed to use Bluetooth")
        val a = adapter(context) ?: throw IOException("this phone has no Bluetooth")
        if (!a.isEnabled) throw IOException("Bluetooth is off")
        runCatching { a.cancelDiscovery() }
        val device = a.getRemoteDevice(address)
        val socket = device.createRfcommSocketToServiceRecord(PcStreamWire.BLUETOOTH_SERVICE_UUID)
        try {
            socket.connect()
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw if (e is IOException) e else IOException(e.message ?: "Bluetooth connection failed", e)
        }
        return socket
    }
}
