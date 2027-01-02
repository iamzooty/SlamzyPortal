package com.slamzy.portal.host.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class UsbEthernetHostTransport(
    private val context: Context
) : HostTransportClient {

    companion object {
        private const val PROBE_CONNECT_TIMEOUT_MS = 500
    }

    override val mode: TransportMode = TransportMode.USB_ETHERNET

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        discoverUsbEthernetEndpoints().isNotEmpty()
    }

    override suspend fun connect(): TransportChannel = withContext(Dispatchers.IO) {
        val candidates = discoverUsbEthernetEndpoints()
        if (candidates.isEmpty()) {
            throw IOException("No USB Ethernet (CDC-ECM/RNDIS) interface or gateway detected")
        }

        val winner = probeEndpointsConcurrently(candidates)
        if (winner != null) {
            return@withContext winner
        }
        throw IOException(
            "Unable to reach Compute node over USB Ethernet (probed ${candidates.joinToString()})"
        )
    }

    private suspend fun probeEndpointsConcurrently(candidates: List<String>): SocketTransportChannel? =
        coroutineScope {
            val result = CompletableDeferred<SocketTransportChannel?>()
            val remaining = AtomicInteger(candidates.size)
            val claimed = AtomicBoolean(false)

            val jobs = candidates.map { ip ->
                launch(Dispatchers.IO) {
                    val channel = runCatching {
                        SocketTransportChannel.connectTcp(
                            mode = TransportMode.USB_ETHERNET,
                            host = ip,
                            port = ConnectionConstants.CONTROL_PORT,
                            timeoutMs = PROBE_CONNECT_TIMEOUT_MS
                        )
                    }.getOrNull()

                    if (channel != null) {
                        if (claimed.compareAndSet(false, true)) {
                            result.complete(channel)
                        } else {
                            runCatching { channel.close() }
                        }
                    } else if (remaining.decrementAndGet() == 0 && !result.isCompleted) {
                        result.complete(null)
                    }
                }
            }

            try {
                result.await()
            } finally {
                jobs.forEach { it.cancel() }
            }
        }

    private fun discoverUsbEthernetEndpoints(): List<String> {
        val candidates = linkedSetOf<String>()

        // 1. Inspect ConnectivityManager LinkProperties.routes & linkAddresses for USB/Ethernet networks
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val networks = cm.allNetworks
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                val isEthernetOrUsb = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)
                if (!isEthernetOrUsb) continue

                val linkProps = cm.getLinkProperties(network) ?: continue
                collectCandidatesFromLinkProperties(linkProps, candidates)
            }
        }

        // 2. Inspect NetworkInterface names directly (rndis*, usb*, eth*, ncm*)
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                val looksLikeUsbNet = name.startsWith("rndis") ||
                    name.startsWith("usb") ||
                    name.startsWith("ncm") ||
                    name.startsWith("eth")
                if (!looksLikeUsbNet) continue

                for (addr in nif.interfaceAddresses) {
                    val inet = addr.address
                    if (inet is Inet4Address && !inet.isLoopbackAddress) {
                        deriveSubnetPeerCandidates(inet.hostAddress ?: continue, candidates)
                    }
                }
            }
        } catch (_: Throwable) {
        }

        return candidates.toList()
    }

    private fun collectCandidatesFromLinkProperties(
        linkProps: LinkProperties,
        out: MutableSet<String>
    ) {
        for (route in linkProps.routes) {
            val gw = route.gateway
            if (gw is Inet4Address && !gw.isAnyLocalAddress && !gw.isLoopbackAddress) {
                gw.hostAddress?.let { out.add(it) }
            }
        }
        for (linkAddr in linkProps.linkAddresses) {
            val addr = linkAddr.address
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                addr.hostAddress?.let { deriveSubnetPeerCandidates(it, out) }
            }
        }
    }

    private fun deriveSubnetPeerCandidates(localIpv4: String, out: MutableSet<String>) {
        val parts = localIpv4.split('.')
        if (parts.size != 4) return
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val commonLastOctets = listOf(1, 129, 2, 42, 100)
        for (last in commonLastOctets) {
            val candidate = "$prefix.$last"
            if (candidate != localIpv4) {
                out.add(candidate)
            }
        }
    }
}
