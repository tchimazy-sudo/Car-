package com.example.lan

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.LinkedList
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredRoom(
    val serviceName: String,
    val roomCode: String,
    val hostIp: String,
    val port: Int,
)

/**
 * Handles Android NSD (mDNS) registration and discovery for _garagederby._tcp.
 * Serializes resolveService calls to avoid FAILURE_ALREADY_ACTIVE on Android.
 */
class LanDiscoveryManager(
    context: Context,
    private val onRoomsChanged: (List<DiscoveredRoom>) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    companion object {
        const val SERVICE_TYPE = "_garagederby._tcp."
        const val SERVICE_PREFIX = "GDA-"
    }

    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null

    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null

    private val foundRooms = LinkedHashMap<String, DiscoveredRoom>()
    private val resolveQueue = LinkedList<NsdServiceInfo>()
    private val resolving = AtomicBoolean(false)

    private fun acquireLock() {
        runCatching {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("gda_nsd_lock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        }
    }

    private fun releaseLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
    }

    fun registerHost(roomCode: String, port: Int) {
        unregisterHost()
        acquireLock()
        val info = NsdServiceInfo().apply {
            serviceName = "$SERVICE_PREFIX$roomCode"
            serviceType = SERVICE_TYPE
            this.port = port
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                onStatus("Advertising room $roomCode on Wi-Fi")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                onStatus("mDNS advertise unavailable (code $errorCode). Share IP manually.")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        regListener = listener
        runCatching {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            onStatus("Could not advertise via NSD. Share IP manually.")
        }
    }

    fun unregisterHost() {
        regListener?.let { listener ->
            runCatching { nsdManager.unregisterService(listener) }
        }
        regListener = null
        if (discListener == null) releaseLock()
    }

    fun startDiscovery() {
        stopDiscovery()
        acquireLock()
        synchronized(foundRooms) { foundRooms.clear() }
        onRoomsChanged(emptyList())
        onStatus("Searching Wi-Fi for rooms...")

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                onStatus("Scanning Wi-Fi network...")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_garagederby")) return
                if (!service.serviceName.startsWith(SERVICE_PREFIX)) return
                enqueueResolve(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                synchronized(foundRooms) {
                    if (foundRooms.remove(service.serviceName) != null) {
                        onRoomsChanged(foundRooms.values.toList())
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                onStatus("Discovery failed (code $errorCode). Enter host IP below.")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        discListener = listener
        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            onStatus("Wi-Fi discovery unavailable. Enter host IP below.")
        }
    }

    fun stopDiscovery() {
        discListener?.let { listener ->
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
        discListener = null
        synchronized(resolveQueue) { resolveQueue.clear() }
        resolving.set(false)
        if (regListener == null) releaseLock()
    }

    fun stopAll() {
        unregisterHost()
        stopDiscovery()
        releaseLock()
    }

    private fun enqueueResolve(service: NsdServiceInfo) {
        synchronized(resolveQueue) {
            resolveQueue.add(service)
        }
        processNextResolve()
    }

    @Suppress("DEPRECATION")
    private fun processNextResolve() {
        if (!resolving.compareAndSet(false, true)) return
        val next = synchronized(resolveQueue) { resolveQueue.poll() }
        if (next == null) {
            resolving.set(false)
            return
        }
        runCatching {
            nsdManager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        resolving.set(false)
                        processNextResolve()
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val ip = serviceInfo.host?.hostAddress
                        val name = serviceInfo.serviceName ?: ""
                        if (!ip.isNullOrBlank()) {
                            val code = name.removePrefix(SERVICE_PREFIX).ifBlank { name }
                            val room = DiscoveredRoom(
                                serviceName = name,
                                roomCode = code,
                                hostIp = ip,
                                port = serviceInfo.port,
                            )
                            val snapshot = synchronized(foundRooms) {
                                foundRooms[name] = room
                                foundRooms.values.toList()
                            }
                            onRoomsChanged(snapshot)
                        }
                        resolving.set(false)
                        processNextResolve()
                    }
                },
            )
        }.onFailure {
            resolving.set(false)
            processNextResolve()
        }
    }

    fun getLocalWifiIp(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            var fallback: String? = null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val n = iface.name.lowercase()
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (n.contains("wlan") || n.contains("wifi") || n.contains("ap")) {
                            return host
                        }
                        if (fallback == null && !host.startsWith("10.0.2.")) {
                            fallback = host
                        }
                    }
                }
            }
            fallback ?: "127.0.0.1"
        }.getOrDefault("127.0.0.1")
    }
}
