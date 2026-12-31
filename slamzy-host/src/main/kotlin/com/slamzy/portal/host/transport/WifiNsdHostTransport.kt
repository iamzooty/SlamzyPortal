package com.slamzy.portal.host.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.Executors

class WifiNsdHostTransport(
    private val context: Context,
    private val onLog: (String) -> Unit = {}
) : HostTransportClient {

    override val mode: TransportMode = TransportMode.WIFI_NSD

    private val nsdManager: NsdManager? =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        nsdManager != null
    }

    override suspend fun connect(): TransportChannel = withContext(Dispatchers.IO) {
        val manager = nsdManager ?: throw IOException("NsdManager unavailable")
        onLog("Wi-Fi NSD: Discovering ${ConnectionConstants.MDNS_NSD_TYPE}...")
        val resolved = discoverFirstService(manager, timeoutMs = 8_000L)
            ?: throw IOException("No Compute node advertising ${ConnectionConstants.MDNS_NSD_TYPE} found on Wi-Fi")

        onLog("Wi-Fi NSD: Connecting TCP to ${resolved.first}:${resolved.second}...")
        SocketTransportChannel.connectTcp(
            mode = TransportMode.WIFI_NSD,
            host = resolved.first,
            port = resolved.second,
            timeoutMs = 3000
        )
    }

    private suspend fun discoverFirstService(
        manager: NsdManager,
        timeoutMs: Long
    ): Pair<String, Int>? {
        val result = CompletableDeferred<Pair<String, Int>?>()
        val executor = Executors.newSingleThreadExecutor()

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
                resolveEndpoint(manager, serviceInfo, executor) { host, port ->
                    if (!result.isCompleted) {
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
            try {
                manager.stopServiceDiscovery(discoveryListener)
            } catch (_: Throwable) {
            }
            executor.shutdown()
        }
    }

    private fun resolveEndpoint(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
        executor: java.util.concurrent.ExecutorService,
        onResolved: (String, Int) -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                    val preferredAddr = updatedInfo.hostAddresses.firstOrNull { it is Inet4Address }
                        ?: updatedInfo.hostAddresses.firstOrNull()
                        ?: return
                    val host = preferredAddr.hostAddress ?: return
                    val port = if (updatedInfo.port > 0) updatedInfo.port else ConnectionConstants.CONTROL_PORT
                    onResolved(host, port)
                    try {
                        manager.unregisterServiceInfoCallback(this)
                    } catch (_: Throwable) {
                    }
                }

                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            try {
                manager.registerServiceInfoCallback(serviceInfo, executor, callback)
            } catch (_: Throwable) {
            }
        } else {
            @Suppress("DEPRECATION")
            manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {}
                override fun onServiceResolved(info: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = info.host?.hostAddress ?: return
                    val port = if (info.port > 0) info.port else ConnectionConstants.CONTROL_PORT
                    onResolved(host, port)
                }
            })
        }
    }
}
