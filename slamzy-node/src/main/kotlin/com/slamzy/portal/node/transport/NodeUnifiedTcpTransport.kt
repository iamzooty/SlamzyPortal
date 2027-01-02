package com.slamzy.portal.node.transport

import android.os.Build
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Responds to UDP broadcast discovery probes on port [ConnectionConstants.WIFI_DISCOVERY_UDP_PORT]
 * (38404) so Host devices on hotspot (`ap0`) or LAN subnets can discover the Node even when
 * mDNS/NsdManager multicast is filtered.
 */
class WifiDiscoveryResponder(
    private val udpPort: Int = ConnectionConstants.WIFI_DISCOVERY_UDP_PORT,
    private val tcpPort: Int = ConnectionConstants.CONTROL_PORT,
    private val deviceName: String = Build.MODEL ?: "SlamzyNode",
    private val onStatus: (String) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val t = Thread({
            try {
                val ds = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1_000
                    bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), udpPort))
                }
                socket = ds
                onStatus("Discovery: UDP responder listening on 0.0.0.0:$udpPort")

                val buf = ByteArray(1024)
                val responsePayload = buildDiscoveryResponse(tcpPort, deviceName)
                    .toByteArray(StandardCharsets.UTF_8)

                while (running.get()) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        ds.receive(packet)
                        val query = String(packet.data, 0, packet.length, StandardCharsets.UTF_8).trim()
                        if (query.startsWith(DISCOVERY_PROBE_PREFIX)) {
                            val reply = DatagramPacket(
                                responsePayload,
                                responsePayload.size,
                                packet.address,
                                packet.port
                            )
                            ds.send(reply)
                        }
                    } catch (_: SocketTimeoutException) {
                        // loop while running
                    } catch (e: Exception) {
                        if (running.get()) {
                            onStatus("Discovery responder warning: ${e.message}")
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    onStatus("Discovery responder failed on port $udpPort: ${t.message}")
                }
            } finally {
                runCatching { socket?.close() }
                socket = null
            }
        }, "slamzy-wifi-discovery-udp")
        thread = t
        t.start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { socket?.close() }
        socket = null
        thread?.interrupt()
        thread = null
    }

    companion object {
        const val DISCOVERY_PROBE_PREFIX = "SLAMZY_DISCOVER"

        fun buildDiscoveryResponse(tcpPort: Int, deviceName: String): String {
            val safeName = deviceName.replace('|', '_').replace('\n', ' ').replace(' ', '_').trim()
            return "SLAMZY_PORTAL_V1 port=$tcpPort service=${ConnectionConstants.MDNS_NSD_TYPE} name=$safeName"
        }
    }
}

/**
 * Unified concurrent TCP server bound to `0.0.0.0:38400` serving BOTH USB Ethernet (`rndis*`,
 * `usb*`, `ncm*`, `eth*` -> [TransportMode.USB_ETHERNET]) and Local Wi-Fi / Hotspot
 * (`wlan*`, `ap*`, etc. -> [TransportMode.WIFI_NSD]).
 *
 * Resolves `channel.mode` per accepted socket via [NetworkInterface.getByInetAddress] so
 * [NodeSessionCoordinator] uses the exact transport mode of each connection.
 */
class NodeUnifiedTcpTransport(
    private val port: Int = ConnectionConstants.CONTROL_PORT,
    private val discoveryUdpPort: Int = ConnectionConstants.WIFI_DISCOVERY_UDP_PORT,
    private val deviceName: String = Build.MODEL ?: "SlamzyNode",
    private val enableUdpDiscoveryResponder: Boolean = true,
    private val interfaceNameResolver: (InetAddress) -> String? = ::defaultInterfaceNameForAddress,
    private val onStatus: (String) -> Unit = {}
) : NodeTransportServer {

    override val name: String = "Unified TCP (USB-Eth + Wi-Fi :$port)"

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var discoveryResponder: WifiDiscoveryResponder? = null

    @Volatile
    var boundPort: Int = port
        private set

    override fun start(onClientConnected: (TransportChannel) -> Unit, onError: (Throwable) -> Unit) {
        if (!running.compareAndSet(false, true)) return

        val thread = Thread({
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 8)
                }
                serverSocket = ss
                boundPort = ss.localPort
                onStatus("TCP: Listening on 0.0.0.0:${ss.localPort} (USB Ethernet + Wi-Fi)")

                if (enableUdpDiscoveryResponder) {
                    val responder = WifiDiscoveryResponder(
                        udpPort = discoveryUdpPort,
                        tcpPort = ss.localPort,
                        deviceName = deviceName,
                        onStatus = onStatus
                    )
                    discoveryResponder = responder
                    responder.start()
                }

                while (running.get()) {
                    val socket = ss.accept()
                    socket.tcpNoDelay = true
                    runCatching {
                        socket.sendBufferSize = 256 * 1024
                        socket.receiveBufferSize = 256 * 1024
                        socket.trafficClass = 0x10 // IPTOS_LOWDELAY
                    }
                    val resolvedMode = resolveTransportMode(socket.localAddress, interfaceNameResolver)
                    val channel = StreamTransportChannel(
                        mode = resolvedMode,
                        input = BufferedInputStream(socket.getInputStream(), 65536),
                        output = BufferedOutputStream(socket.getOutputStream(), 65536),
                        closeResources = { runCatching { socket.close() } }
                    )
                    onClientConnected(channel)
                }
            } catch (_: InterruptedException) {
                // clean stop
            } catch (t: Throwable) {
                if (running.get()) {
                    onError(t)
                }
            }
        }, "slamzy-node-unified-tcp")
        acceptThread = thread
        thread.start()
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { discoveryResponder?.stop() }
        discoveryResponder = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    companion object {
        private val USB_IFACE_PREFIXES = listOf("rndis", "usb", "ncm", "eth")

        fun defaultInterfaceNameForAddress(address: InetAddress): String? {
            return runCatching {
                NetworkInterface.getByInetAddress(address)?.name
            }.getOrNull()
        }

        fun resolveTransportMode(
            localAddress: InetAddress,
            interfaceNameResolver: (InetAddress) -> String? = ::defaultInterfaceNameForAddress
        ): TransportMode {
            val ifaceName = interfaceNameResolver(localAddress)?.lowercase() ?: return TransportMode.WIFI_NSD
            return if (USB_IFACE_PREFIXES.any { ifaceName.startsWith(it) }) {
                TransportMode.USB_ETHERNET
            } else {
                TransportMode.WIFI_NSD
            }
        }
    }
}
