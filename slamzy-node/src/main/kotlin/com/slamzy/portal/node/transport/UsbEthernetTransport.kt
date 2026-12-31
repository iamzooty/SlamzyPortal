package com.slamzy.portal.node.transport

import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Secondary USB-C transport over USB Ethernet (`CDC-ECM` / `RNDIS`).
 * Auto-detects USB network interfaces (`rndis*`, `usb*`, `eth*`, `ncm*`) and listens on port 38400.
 */
class UsbEthernetTransport(
    private val port: Int = ConnectionConstants.CONTROL_PORT
) : NodeTransportServer {

    override val mode: TransportMode = TransportMode.USB_ETHERNET

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    override fun start(onClientConnected: (TransportChannel) -> Unit, onError: (Throwable) -> Unit) {
        if (!running.compareAndSet(false, true)) return

        val thread = Thread({
            try {
                val bindAddress = detectUsbInterfaceAddress()
                    ?: throw IllegalStateException(
                        "No active USB Ethernet (CDC-ECM/RNDIS) network interface detected"
                    )
                val ss = ServerSocket(port, 4, bindAddress).apply {
                    reuseAddress = true
                }
                serverSocket = ss

                while (running.get()) {
                    val socket = ss.accept()
                    socket.tcpNoDelay = true
                    val channel = StreamTransportChannel(
                        mode = mode,
                        input = socket.getInputStream(),
                        output = socket.getOutputStream(),
                        closeResources = { runCatching { socket.close() } }
                    )
                    onClientConnected(channel)
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    onError(t)
                }
            } finally {
                running.set(false)
            }
        }, "slamzy-usb-eth-server")
        acceptThread = thread
        thread.start()
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    companion object {
        private val USB_IFACE_PREFIXES = listOf("rndis", "usb", "eth", "ncm")

        fun detectUsbInterfaceAddress(): Inet4Address? {
            return try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
                for (iface in interfaces.toList()) {
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name.lowercase()
                    if (USB_IFACE_PREFIXES.any { name.startsWith(it) }) {
                        val ipv4 = iface.inetAddresses.toList()
                            .filterIsInstance<Inet4Address>()
                            .firstOrNull { !it.isLoopbackAddress }
                        if (ipv4 != null) return ipv4
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }
    }
}
