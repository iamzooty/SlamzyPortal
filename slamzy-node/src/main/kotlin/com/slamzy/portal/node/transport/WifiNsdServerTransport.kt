package com.slamzy.portal.node.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.WiFiGamingNoticeTracker
import com.slamzy.portal.core.transport.WiFiNoticeEvent
import com.slamzy.portal.core.transport.WiFiNoticeTriggerReason
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Strictly optional secondary fallback transport over local Wi-Fi (`_slamzyportal._tcp`).
 *
 * Triggers [WiFiGamingNoticeTracker] whenever Wi-Fi transport is started/used so the user is
 * always reminded that USB-C is recommended for competitive multiplayer gaming.
 */
class WifiNsdServerTransport(
    private val context: Context,
    private val port: Int = ConnectionConstants.CONTROL_PORT,
    private val noticeTracker: WiFiGamingNoticeTracker = WiFiGamingNoticeTracker(),
    private val onWifiNoticeTriggered: (WiFiNoticeEvent) -> Unit = {}
) : NodeTransportServer {

    override val mode: TransportMode = TransportMode.WIFI_NSD

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    override fun start(onClientConnected: (TransportChannel) -> Unit, onError: (Throwable) -> Unit) {
        if (!running.compareAndSet(false, true)) return

        noticeTracker.onTransportSelectedOrUsed(
            TransportMode.WIFI_NSD,
            WiFiNoticeTriggerReason.CONNECTION_STARTED
        )?.let(onWifiNoticeTriggered)

        val thread = Thread({
            try {
                val ss = ServerSocket(port).apply {
                    reuseAddress = true
                }
                serverSocket = ss
                registerMdnsService(ss.localPort)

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
        }, "slamzy-wifi-nsd-server")
        acceptThread = thread
        thread.start()
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        unregisterMdnsService()
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun registerMdnsService(actualPort: Int) {
        val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsdManager = manager
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "${ConnectionConstants.MDNS_SERVICE_NAME_PREFIX}${Build.MODEL ?: "Node"}"
            serviceType = ConnectionConstants.MDNS_NSD_TYPE
            port = actualPort
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(arg0: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun unregisterMdnsService() {
        val manager = nsdManager
        val listener = registrationListener
        nsdManager = null
        registrationListener = null
        if (manager != null && listener != null) {
            runCatching { manager.unregisterService(listener) }
        }
    }
}
