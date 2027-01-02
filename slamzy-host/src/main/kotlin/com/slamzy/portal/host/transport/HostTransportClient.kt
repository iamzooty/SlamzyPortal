package com.slamzy.portal.host.transport

import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

interface HostTransportClient {
    val mode: TransportMode
    suspend fun isAvailable(): Boolean
    suspend fun connect(): TransportChannel
    fun close() {}
}

class SocketTransportChannel(
    override val mode: TransportMode,
    private val socket: Socket
) : TransportChannel {

    private val sendMutex = Mutex()
    private val recvMutex = Mutex()
    private val input: InputStream = BufferedInputStream(socket.getInputStream(), 65536)
    private val output = BufferedOutputStream(socket.getOutputStream(), 65536)

    @Volatile
    private var closed = false

    override val isConnected: Boolean
        get() = !closed && socket.isConnected && !socket.isClosed

    override suspend fun sendFrame(frame: PortalFrame): Boolean = withContext(Dispatchers.IO) {
        if (!isConnected) return@withContext false
        sendMutex.withLock {
            try {
                val encoded = frame.encode()
                output.write(encoded)
                output.flush()
                true
            } catch (_: Throwable) {
                closeInternal()
                false
            }
        }
    }

    override suspend fun receiveFrame(): PortalFrame? = withContext(Dispatchers.IO) {
        if (!isConnected) return@withContext null
        recvMutex.withLock {
            try {
                PortalFrame.readFromStream(input)
            } catch (_: Throwable) {
                closeInternal()
                null
            }
        }
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) {
            closeInternal()
        }
    }

    private fun closeInternal() {
        closed = true
        try {
            socket.close()
        } catch (_: Throwable) {
        }
    }

    companion object {
        fun connectTcp(
            mode: TransportMode,
            host: String,
            port: Int,
            timeoutMs: Int = 2500
        ): SocketTransportChannel {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.soTimeout = 0
            runCatching {
                socket.sendBufferSize = 256 * 1024
                socket.receiveBufferSize = 256 * 1024
                socket.trafficClass = 0x10 // IPTOS_LOWDELAY
            }
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            return SocketTransportChannel(mode, socket)
        }
    }
}
