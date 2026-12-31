package com.slamzy.portal.host.transport

import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

class UsbAdbHostTransport(
    private val host: String = "127.0.0.1",
    private val port: Int = ConnectionConstants.ADB_FORWARD_PORT
) : HostTransportClient {

    override val mode: TransportMode = TransportMode.USB_ADB

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            Socket().use { probe ->
                probe.connect(InetSocketAddress(host, port), 350)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    override suspend fun connect(): TransportChannel = withContext(Dispatchers.IO) {
        try {
            SocketTransportChannel.connectTcp(
                mode = TransportMode.USB_ADB,
                host = host,
                port = port,
                timeoutMs = 2000
            )
        } catch (t: Throwable) {
            throw IOException(
                "ADB-over-USB tunnel not reachable at $host:$port (run 'adb forward tcp:$port tcp:$port')",
                t
            )
        }
    }
}
