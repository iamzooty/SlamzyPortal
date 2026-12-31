package com.slamzy.portal.node.transport

import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Selectable USB-C fallback transport via ADB-over-USB port forwarding (`127.0.0.1:38402`).
 * All connections still undergo full app-level [com.slamzy.portal.core.security.SessionAuth]
 * HMAC challenge-response before any control, display, or input frame is accepted.
 */
class UsbAdbServerTransport(
    private val port: Int = ConnectionConstants.ADB_FORWARD_PORT
) : NodeTransportServer {

    override val mode: TransportMode = TransportMode.USB_ADB

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    override fun start(onClientConnected: (TransportChannel) -> Unit, onError: (Throwable) -> Unit) {
        if (!running.compareAndSet(false, true)) return

        val thread = Thread({
            try {
                val ss = ServerSocket(port, 4, InetAddress.getByName("127.0.0.1")).apply {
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
            }
        }, "slamzy-usb-adb-server")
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
}
