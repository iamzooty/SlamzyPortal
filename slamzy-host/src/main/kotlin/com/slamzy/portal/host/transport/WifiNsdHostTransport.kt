package com.slamzy.portal.host.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.Executors

class WifiNsdHostTransport(
    private val context: Context,
    private val onLog: (String) -> Unit = {}
) : HostTransportClient {

    override val mode: TransportMode = TransportMode.WIFI_NSD

    @Volatile
    var manualHostOverride: String? = null

    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        if (!manualHostOverride.isNullOrBlank()) return@withContext true
        hasActiveWifiOrHotspotInterface()
    }

    override suspend fun connect(): TransportChannel = withContext(Dispatchers.IO) {
        val manualIp = manualHostOverride?.trim().orEmpty()
        if (manualIp.isNotEmpty()) {
            onLog("Wi-Fi: Connecting directly to manual IP $manualIp:${ConnectionConstants.CONTROL_PORT}...")
            return@withContext SocketTransportChannel.connectTcp(
                mode = TransportMode.WIFI_NSD,
                host = manualIp,
                port = ConnectionConstants.CONTROL_PORT,
                timeoutMs = 3000
            )
        }

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = runCatching {
            wifiManager?.createMulticastLock("slamzy_portal_nsd")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        try {
            onLog(
                "Wi-Fi: Discovering ${ConnectionConstants.MDNS_NSD_TYPE} " +
                    "+ UDP:${ConnectionConstants.WIFI_DISCOVERY_UDP_PORT}..."
            )
            val resolved = discoverNodeEndpoint(timeoutMs = 8_000L)
                ?: throw IOException(
                    "No Compute node found on Wi-Fi (${ConnectionConstants.MDNS_NSD_TYPE} / UDP:${ConnectionConstants.WIFI_DISCOVERY_UDP_PORT}). " +
                        "You can also enter the Node's IP manually."
                )

            onLog("Wi-Fi: Connecting TCP to ${resolved.first}:${resolved.second}...")
            SocketTransportChannel.connectTcp(
                mode = TransportMode.WIFI_NSD,
                host = resolved.first,
                port = resolved.second,
                timeoutMs = 3000
            )
        } finally {
            runCatching {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            }
        }
    }

    private fun hasActiveWifiOrHotspotInterface(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return true
                }
            }
        }

        // Also detect Host-as-hotspot interfaces (ap0 / swlan0 / wlan*)
        return collectWifiBroadcastTargets().isNotEmpty()
    }

    private suspend fun discoverNodeEndpoint(timeoutMs: Long): Pair<String, Int>? = coroutineScope {
        val winner = CompletableDeferred<Pair<String, Int>?>()
        val manager = nsdManager

        val nsdJob = if (manager != null) {
            launch(Dispatchers.IO) {
                val found = discoverViaNsd(manager, timeoutMs)
                if (found != null && !winner.isCompleted) {
                    winner.complete(found)
                }
            }
        } else {
            null
        }

        val udpJob = launch(Dispatchers.IO) {
            val found = discoverViaUdpBroadcast(timeoutMs)
            if (found != null && !winner.isCompleted) {
                winner.complete(found)
            }
        }

        try {
            withTimeoutOrNull(timeoutMs) {
                winner.await()
            }
        } finally {
            nsdJob?.cancel()
            udpJob.cancel()
        }
    }

    private suspend fun discoverViaNsd(
        manager: NsdManager,
        timeoutMs: Long
    ): Pair<String, Int>? {
        val result = CompletableDeferred<Pair<String, Int>?>()
        val activeCleanups = Collections.synchronizedList(ArrayList<() -> Unit>())

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}

            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                result.complete(null)
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (result.isCompleted) return
                val serviceType = serviceInfo.serviceType ?: ""
                if (!serviceType.contains(ConnectionConstants.MDNS_NSD_TYPE)) return
                resolveEndpoint(manager, serviceInfo, nsdCallbackExecutor, activeCleanups) { host, port ->
                    if (!result.isCompleted) {
                        onLog("Wi-Fi NSD: Resolved mDNS endpoint $host:$port")
                        result.complete(host to port)
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
        }

        try {
            manager.discoverServices(
                ConnectionConstants.MDNS_NSD_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                discoveryListener
            )
            return withTimeoutOrNull(timeoutMs) { result.await() }
        } finally {
            runCatching { manager.stopServiceDiscovery(discoveryListener) }
            val cleanupsSnapshot = synchronized(activeCleanups) {
                val copy = activeCleanups.toList()
                activeCleanups.clear()
                copy
            }
            cleanupsSnapshot.forEach { cleanup -> runCatching { cleanup() } }
        }
    }

    private fun resolveEndpoint(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
        executor: java.util.concurrent.ExecutorService,
        activeCleanups: MutableList<() -> Unit>,
        onResolved: (String, Int) -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            lateinit var unregister: () -> Unit
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    activeCleanups.remove(unregister)
                }

                override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                    val ipv4 = updatedInfo.hostAddresses.firstOrNull {
                        it is Inet4Address && !it.isLoopbackAddress
                    } ?: return
                    val host = ipv4.hostAddress ?: return
                    val port = if (updatedInfo.port > 0) updatedInfo.port else ConnectionConstants.CONTROL_PORT
                    onResolved(host, port)
                    unregister()
                }

                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {
                    activeCleanups.remove(unregister)
                }
            }
            unregister = {
                activeCleanups.remove(unregister)
                runCatching { manager.unregisterServiceInfoCallback(callback) }
                Unit
            }
            activeCleanups.add(unregister)
            val registered = runCatching {
                manager.registerServiceInfoCallback(serviceInfo, executor, callback)
            }.isSuccess
            if (!registered) {
                activeCleanups.remove(unregister)
            }
        } else {
            @Suppress("DEPRECATION")
            manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {}
                override fun onServiceResolved(info: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val hostAddr = info.host ?: return
                    if (hostAddr !is Inet4Address || hostAddr.isLoopbackAddress) return
                    val host = hostAddr.hostAddress ?: return
                    val port = if (info.port > 0) info.port else ConnectionConstants.CONTROL_PORT
                    onResolved(host, port)
                }
            })
        }
    }

    private suspend fun discoverViaUdpBroadcast(timeoutMs: Long): Pair<String, Int>? =
        withContext(Dispatchers.IO) {
            val targets = collectWifiBroadcastTargets()
            val probeTargets = LinkedHashSet<InetAddress>(targets)
            runCatching { probeTargets.add(InetAddress.getByName("255.255.255.255")) }

            val probeBytes = UDP_DISCOVERY_PROBE.toByteArray(StandardCharsets.UTF_8)
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 400
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val rxBuf = ByteArray(1024)
                var lastProbeAt = 0L

                while (isActive && System.currentTimeMillis() < deadline) {
                    val now = System.currentTimeMillis()
                    if (now - lastProbeAt >= 500L) {
                        lastProbeAt = now
                        for (dest in probeTargets) {
                            runCatching {
                                socket.send(
                                    DatagramPacket(
                                        probeBytes,
                                        probeBytes.size,
                                        dest,
                                        ConnectionConstants.WIFI_DISCOVERY_UDP_PORT
                                    )
                                )
                            }
                        }
                    }

                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    val gotPacket = try {
                        socket.receive(pkt)
                        true
                    } catch (_: Throwable) {
                        false
                    }
                    if (gotPacket && pkt.length > 0) {
                        val text = String(pkt.data, pkt.offset, pkt.length, StandardCharsets.UTF_8)
                        val senderIp = pkt.address?.hostAddress
                        val parsed = parseDiscoveryReply(text, senderIp)
                        if (parsed != null) {
                            onLog("Wi-Fi UDP: Discovered Node at ${parsed.first}:${parsed.second}")
                            return@withContext parsed
                        }
                    }
                }
                null
            } finally {
                runCatching { socket?.close() }
            }
        }

    companion object {
        const val UDP_DISCOVERY_PROBE = "SLAMZY_DISCOVER_V1"
        private val PORT_REGEX = Regex("""(?:port\s*[=:]\s*|:)(\d{2,5})""", RegexOption.IGNORE_CASE)

        // Shared daemon executor: Android 14+ NsdManager delivers onServiceInfoCallbackUnregistered
        // asynchronously after unregisterServiceInfoCallback(), so shutting down a per-call executor
        // crashes ConnectivityThread with RejectedExecutionException.
        private val nsdCallbackExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "slamzy-nsd-callback").apply { isDaemon = true }
        }

        internal fun collectWifiBroadcastTargets(): List<InetAddress> {
            val broadcasts = LinkedHashSet<InetAddress>()
            runCatching {
                val nifs = NetworkInterface.getNetworkInterfaces()
                while (nifs.hasMoreElements()) {
                    val nif = nifs.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.lowercase()
                    val isWifiOrAp = name.startsWith("wlan") ||
                        name.startsWith("ap") ||
                        name.startsWith("swlan") ||
                        name.startsWith("wifi")
                    if (!isWifiOrAp) continue

                    for (ifa in nif.interfaceAddresses) {
                        val addr = ifa.address
                        val bcast = ifa.broadcast
                        if (addr is Inet4Address && !addr.isLoopbackAddress && bcast is Inet4Address) {
                            broadcasts.add(bcast)
                        }
                    }
                }
            }
            return broadcasts.toList()
        }

        internal fun parseDiscoveryReply(payload: String, senderIp: String?): Pair<String, Int>? {
            if (senderIp.isNullOrBlank()) return null
            val trimmed = payload.trim()
            if (!trimmed.startsWith("SLAMZY", ignoreCase = true)) return null
            val portMatch = PORT_REGEX.find(trimmed)
            val parsedPort = portMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.takeIf { it in 1024..65535 }
                ?: ConnectionConstants.CONTROL_PORT
            return senderIp to parsedPort
        }
    }
}
