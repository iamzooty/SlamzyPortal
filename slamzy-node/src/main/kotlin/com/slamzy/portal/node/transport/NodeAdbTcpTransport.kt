package com.slamzy.portal.node.transport

import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback TCP server on `127.0.0.1:38402` serving both PC-bridged `adb forward tcp:38402`
 * and direct phone-to-phone ADB-over-USB bulk tunneling.
 */
class NodeAdbTcpTransport(
    private val port: Int = ConnectionConstants.ADB_FORWARD_PORT,
    private val onStatus: (String) -> Unit = {}
) : NodeTransportServer {

    override val name: String = "USB-C ADB Tunnel (127.0.0.1:$port)"

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    var boundPort: Int = port
        private set

    override fun start(onClientConnected: (TransportChannel) -> Unit, onError: (Throwable) -> Unit) {
        if (!running.compareAndSet(false, true)) return

        val thread = Thread({
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 4)
                }
                serverSocket = ss
                boundPort = ss.localPort
                onStatus("ADB: Listening on 127.0.0.1:${ss.localPort}")

                while (running.get()) {
                    val socket = ss.accept()
                    socket.tcpNoDelay = true
                    runCatching {
                        socket.sendBufferSize = 256 * 1024
                        socket.receiveBufferSize = 256 * 1024
                        socket.trafficClass = 0x10 // IPTOS_LOWDELAY
                    }
                    val channel = StreamTransportChannel(
                        mode = TransportMode.USB_ADB,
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
        }, "slamzy-node-adb-server")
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
