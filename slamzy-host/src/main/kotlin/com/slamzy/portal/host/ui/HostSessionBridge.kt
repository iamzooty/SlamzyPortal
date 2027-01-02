package com.slamzy.portal.host.ui

import android.content.Context
import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.WiFiGamingNoticeTracker
import com.slamzy.portal.host.transport.ActiveSessionConfig
import com.slamzy.portal.host.transport.HostTransportOrchestrator
import com.slamzy.portal.host.transport.UsbAdbHostTransport
import com.slamzy.portal.host.transport.UsbAoaHostTransport
import com.slamzy.portal.host.transport.UsbEthernetHostTransport
import com.slamzy.portal.host.transport.WifiNsdHostTransport
import java.util.ArrayDeque

object HostSessionBridge {

    @Volatile
    var orchestrator: HostTransportOrchestrator? = null
        private set

    @Volatile
    var activeConfig: ActiveSessionConfig? = null

    @Volatile
    var negotiationResult: DisplayNegotiationResult? = null

    @Volatile
    var currentSettings: StreamSettings = StreamSettings()

    @Volatile
    var manualWifiIp: String = ""
        set(value) {
            field = value.trim()
            wifiTransport?.manualHostOverride = field.ifEmpty { null }
        }

    @Volatile
    var pairingSecret: String = SessionAuth.DEFAULT_USB_PAIRING_TOKEN

    @Volatile
    var logListener: ((String) -> Unit)? = null

    @Volatile
    private var wifiTransport: WifiNsdHostTransport? = null

    private val sharedWifiNoticeTracker = WiFiGamingNoticeTracker()
    private val logHistoryLock = Any()
    private val logHistory = ArrayDeque<String>(64)

    fun emitLog(message: String) {
        runCatching { android.util.Log.i("SlamzyHost", message) }
        synchronized(logHistoryLock) {
            if (logHistory.size >= 60) {
                logHistory.removeFirst()
            }
            logHistory.addLast(message)
        }
        logListener?.invoke(message)
    }

    fun recentLogs(): List<String> = synchronized(logHistoryLock) {
        logHistory.toList()
    }

    fun getOrCreateOrchestrator(
        context: Context,
        secret: String = pairingSecret
    ): HostTransportOrchestrator {
        val normalizedSecret = secret.trim().ifEmpty { SessionAuth.DEFAULT_USB_PAIRING_TOKEN }
        val existing = orchestrator
        if (existing != null && normalizedSecret == pairingSecret) {
            wifiTransport?.manualHostOverride = manualWifiIp.ifEmpty { null }
            return existing
        }
        pairingSecret = normalizedSecret
        val appContext = context.applicationContext
        val wifi = WifiNsdHostTransport(appContext) { msg -> emitLog(msg) }.apply {
            manualHostOverride = manualWifiIp.ifEmpty { null }
        }
        wifiTransport = wifi
        val clients = mapOf(
            TransportMode.USB_AOA to UsbAoaHostTransport(appContext) { msg -> emitLog(msg) },
            TransportMode.USB_ETHERNET to UsbEthernetHostTransport(appContext),
            TransportMode.USB_ADB to UsbAdbHostTransport(appContext) { msg -> emitLog(msg) },
            TransportMode.WIFI_NSD to wifi
        )
        return HostTransportOrchestrator(
            clients = clients,
            sessionAuth = SessionAuth(normalizedSecret),
            wifiNoticeTracker = sharedWifiNoticeTracker
        ).also {
            orchestrator = it
        }
    }

    fun clearSessionState() {
        negotiationResult = null
        activeConfig = null
    }
}
