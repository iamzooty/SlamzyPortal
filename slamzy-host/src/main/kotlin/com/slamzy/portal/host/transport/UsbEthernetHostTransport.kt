package com.slamzy.portal.host.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

class UsbEthernetHostTransport(
    private val context: Context
) : HostTransportClient {

    override val mode: TransportMode = TransportMode.USB_ETHERNET

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        discoverUsbEthernetEndpoints().isNotEmpty()
    }

    override suspend fun connect(): TransportChannel = withContext(Dispatchers.IO) {
        val candidates = discoverUsbEthernetEndpoints()
        if (candidates.isEmpty()) {
            throw IOException("No USB Ethernet (CDC-ECM/RNDIS) interface or gateway detected")
        }

        var lastError: Throwable? = null
        for (ip in candidates) {
            try {
                return@withContext SocketTransportChannel.connectTcp(
                    mode = TransportMode.USB_ETHERNET,
                    host = ip,
                    port = ConnectionConstants.CONTROL_PORT,
                    timeoutMs = 1200
                )
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IOException(
            "Unable to reach Compute node over USB Ethernet (tried ${candidates.joinToString()})",
            lastError
        )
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

        // Filter only reachable/responding sockets when probing? Keep ordered list for fast TCP attempts.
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
        // Common USB tethering / CDC-ECM / RNDIS Compute peer addresses
        val commonLastOctets = listOf(1, 129, 2, 42, 100)
        for (last in commonLastOctets) {
            val candidate = "$prefix.$last"
            if (candidate != localIpv4) {
                out.add(candidate)
            }
        }
    }
}
