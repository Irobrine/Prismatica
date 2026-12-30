package com.prism.music.sync.link

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.coroutines.resume

/**
 * The phone's [SyncDiscovery]: Android's NsdManager, as Prism Connect's handoff uses it (connect/Handoff.kt), for
 * `_prismsync._tcp`. One lookup at a time (older Androids refuse a second while one runs).
 */
class AndroidSyncDiscovery(
    private val nsd: NsdManager?,
    private val scope: CoroutineScope,
    /** The home network (Android 13+ pins announcing and looking to it; older ones use every network). */
    private val network: android.net.Network? = null,
    /** How long one answer may take to resolve: longer while a forced try looks ([SyncNode.patient]). */
    private val resolveMs: () -> Long = { RESOLVE_MS },
) : SyncDiscovery {
    private val resolveLock = Mutex()

    override fun announce(name: String, port: Int, attrs: Map<String, String>): Closeable {
        val manager = nsd ?: return Closeable {}
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = SyncIds.SERVICE
            setPort(port)
            attrs.forEach { (k, v) -> setAttribute(k, v) }
            if (Build.VERSION.SDK_INT >= 33 && network != null) setNetwork(network)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) { Log.w(TAG, "announcing failed: $error") }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        if (runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }.isFailure) return Closeable {}
        return Closeable { runCatching { manager.unregisterService(listener) } }
    }

    override fun browse(onFound: (SyncFound) -> Unit, onLost: (String) -> Unit): Closeable {
        val manager = nsd ?: return Closeable {}
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                if (!info.serviceType.contains(LABEL)) return
                scope.launch { resolve(manager, info)?.let(onFound) }
            }
            override fun onServiceLost(info: NsdServiceInfo) { onLost(info.serviceName) }
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, error: Int) { Log.w(TAG, "looking failed: $error") }
            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        }
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 33 && network != null) {
                manager.discoverServices(SyncIds.SERVICE, NsdManager.PROTOCOL_DNS_SD, network, { it.run() }, listener)
            } else {
                manager.discoverServices(SyncIds.SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        }
        val usbJob = scope.launch(Dispatchers.IO) { probeUsbLoopback(onFound, onLost) }
        if (started.isFailure) return Closeable { usbJob.cancel() }
        return Closeable {
            usbJob.cancel()
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    /**
     * Probes `127.0.0.1:[SyncIds.PORT]` (forwarded by the desktop's `adb reverse tcp:47323 tcp:47323`)
     * so paired devices can connect over USB even when LAN mDNS is blocked or unavailable.
     */
    private suspend fun probeUsbLoopback(onFound: (SyncFound) -> Unit, onLost: (String) -> Unit) {
        var announced = false
        val loopback = InetAddress.getLoopbackAddress()
        while (scope.isActive) {
            val reachable = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(loopback, SyncIds.PORT), USB_PROBE_TIMEOUT_MS)
                    true
                }
            }.getOrDefault(false)
            if (reachable && !announced) {
                announced = true
                onFound(SyncFound(USB_SERVICE_NAME, listOf(loopback), SyncIds.PORT, emptyMap()))
            } else if (!reachable && announced) {
                announced = false
                onLost(USB_SERVICE_NAME)
            }
            delay(USB_PROBE_INTERVAL_MS)
        }
    }

    private suspend fun resolve(manager: NsdManager, info: NsdServiceInfo): SyncFound? = resolveLock.withLock {
        val r = withTimeoutOrNull(runCatching(resolveMs).getOrDefault(RESOLVE_MS)) {
            suspendCancellableCoroutine<NsdServiceInfo?> { cont ->
                runCatching {
                    @Suppress("DEPRECATION")
                    manager.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(i: NsdServiceInfo, error: Int) { if (cont.isActive) cont.resume(null) }
                        override fun onServiceResolved(i: NsdServiceInfo) { if (cont.isActive) cont.resume(i) }
                    })
                }.onFailure { if (cont.isActive) cont.resume(null) }
            }
        } ?: return@withLock null
        @Suppress("DEPRECATION")
        val hosts = if (Build.VERSION.SDK_INT >= 34) r.hostAddresses else listOfNotNull(r.host)
        // Only the tag is read; anything else in the record is ignored.
        val attrs = r.attributes.filterKeys { it == SyncIds.TXT_NONCE || it == SyncIds.TXT_TAGS }
            .mapValues { (_, v) -> v?.toString(Charsets.UTF_8)?.take(255).orEmpty() }
        // IPv4 first: an IPv6 link-local address without its scope can't be connected to.
        SyncFound(r.serviceName, hosts.sortedBy { if (it is java.net.Inet4Address) 0 else 1 }, r.port, attrs)
    }

    companion object {
        private const val TAG = "PrismSyncLink"
        private const val LABEL = "_prismsync"
        const val RESOLVE_MS = 6_000L
        /** A forced try's resolve ("Sync now", a first sync): one took 6.1 s on a busy network. */
        const val PATIENT_RESOLVE_MS = 10_000L
        const val USB_SERVICE_NAME = "prismatica-usb-adb"
        private const val USB_PROBE_TIMEOUT_MS = 400
        private const val USB_PROBE_INTERVAL_MS = 4_000L
    }
}
