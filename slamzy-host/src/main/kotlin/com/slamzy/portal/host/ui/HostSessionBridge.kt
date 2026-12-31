package com.slamzy.portal.host.ui

import android.content.Context
import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.WiFiGamingNoticeTracker
import com.slamzy.portal.host.transport.ActiveSessionConfig
import com.slamzy.portal.host.transport.HostTransportOrchestrator
import com.slamzy.portal.host.transport.UsbAdbHostTransport
import com.slamzy.portal.host.transport.UsbAoaHostTransport
import com.slamzy.portal.host.transport.UsbEthernetHostTransport
import com.slamzy.portal.host.transport.WifiNsdHostTransport

object HostSessionBridge {

    @Volatile
    var orchestrator: HostTransportOrchestrator? = null
        private set

    @Volatile
    var activeConfig: ActiveSessionConfig? = null

    @Volatile
    var negotiationResult: DisplayNegotiationResult? = null

    @Volatile
    var floatingHudEnabled: Boolean = false

    @Volatile
    var pairingSecret: String = SessionAuth.DEFAULT_USB_PAIRING_TOKEN

    @Volatile
    var logListener: ((String) -> Unit)? = null

    private val sharedWifiNoticeTracker = WiFiGamingNoticeTracker()

    fun emitLog(message: String) {
        logListener?.invoke(message)
    }

    fun getOrCreateOrchestrator(
        context: Context,
        secret: String = pairingSecret
    ): HostTransportOrchestrator {
        val normalizedSecret = secret.trim().ifEmpty { SessionAuth.DEFAULT_USB_PAIRING_TOKEN }
        val existing = orchestrator
        if (existing != null && normalizedSecret == pairingSecret) {
            return existing
        }
        pairingSecret = normalizedSecret
        val appContext = context.applicationContext
        val clients = mapOf(
            TransportMode.USB_AOA to UsbAoaHostTransport(appContext) { msg -> emitLog(msg) },
            TransportMode.USB_ETHERNET to UsbEthernetHostTransport(appContext),
            TransportMode.USB_ADB to UsbAdbHostTransport(appContext) { msg -> emitLog(msg) },
            TransportMode.WIFI_NSD to WifiNsdHostTransport(appContext) { msg -> emitLog(msg) }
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
