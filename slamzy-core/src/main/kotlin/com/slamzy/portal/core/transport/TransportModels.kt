package com.slamzy.portal.core.transport

import com.slamzy.portal.core.protocol.PortalFrame
import java.util.concurrent.atomic.AtomicInteger

enum class TransportMode(
    val wireId: Byte,
    val priorityOrder: Int,
    val isUsb: Boolean,
    val displayLabel: String
) {
    USB_AOA(0x01, 1, true, "USB-C AOA 2.0 (Primary)"),
    USB_ETHERNET(0x02, 2, true, "USB-C Ethernet (ECM/RNDIS)"),
    USB_ADB(0x03, 3, true, "USB-C ADB Tunnel"),
    WIFI_NSD(0x04, 4, false, "Local Wi-Fi (Fallback)");

    companion object {
        fun fromWireId(id: Byte): TransportMode? = values().firstOrNull { it.wireId == id }
    }
}

object ConnectionConstants {
    const val MDNS_SERVICE_TYPE = "_slamzyportal._tcp."
    const val MDNS_NSD_TYPE = "_slamzyportal._tcp"
    const val MDNS_SERVICE_NAME_PREFIX = "SlamzyPortal-"
    const val CONTROL_PORT = 38400
    const val MEDIA_UDP_PORT = 38401
    const val ADB_FORWARD_PORT = 38402
    const val WIFI_DISCOVERY_UDP_PORT = 38404
    const val AOA_MANUFACTURER = "SlamzyPortal"
    const val AOA_MODEL = "SlamzyPortalDisplay"
    const val AOA_DESCRIPTION = "SLAMZY PORTAL USB-C Primary Display & Input"
    const val AOA_VERSION = "0.1"
    const val AOA_URI = "https://github.com/iamzooty/SlamzyPortal"
    const val AOA_SERIAL = "SLAMZY-0001"
    const val PROTOCOL_VERSION: Byte = 0x01
    const val HEARTBEAT_INTERVAL_MS = 1000L
    const val HEARTBEAT_TIMEOUT_MS = 3500L
    const val AUDIO_SAMPLE_RATE = 48000
    const val AUDIO_CHANNELS = 2
    const val AUDIO_BITS_PER_SAMPLE = 16
    const val AUDIO_FRAME_SAMPLES = 960
}

object TransportPriority {
    private val ORDERED: List<TransportMode> = listOf(
        TransportMode.USB_AOA,
        TransportMode.USB_ETHERNET,
        TransportMode.USB_ADB,
        TransportMode.WIFI_NSD
    )

    fun orderedModes(): List<TransportMode> = ORDERED

    fun selectPreferred(available: Collection<TransportMode>): TransportMode? {
        return ORDERED.firstOrNull { it in available }
    }

    fun shouldPreempt(current: TransportMode, newlyAvailable: TransportMode): Boolean {
        if (!current.isUsb && newlyAvailable.isUsb) return true
        if (current.isUsb && newlyAvailable.isUsb) {
            return newlyAvailable.priorityOrder < current.priorityOrder
        }
        return false
    }
}

object WiFiGamingNotice {
    const val TITLE = "Wi-Fi Not Advised for Competitive Gaming"
    const val MESSAGE =
        "Local Wi-Fi (_slamzyportal._tcp) is a secondary fallback. Your Compute Node needs its Wi-Fi radio for online multiplayer game traffic, and wireless contention adds latency and jitter. Connect via USB-C for competitive gaming."
    const val ACTION_SWITCH_USB = "Use USB-C Instead"
    const val ACTION_PROCEED_WIFI = "Proceed on Wi-Fi Anyway"
}

enum class WiFiNoticeTriggerReason {
    USER_SELECTED_WIFI,
    FALLBACK_ACTIVATED,
    CONNECTION_STARTED
}

object WifiGamingWarningPolicy {
    const val ALLOW_SUPPRESSION = false

    fun requiresWarning(mode: TransportMode): Boolean = mode == TransportMode.WIFI_NSD
}

data class WifiGamingWarning(
    val triggerCount: Int,
    val reason: WiFiNoticeTriggerReason,
    val title: String,
    val message: String,
    val timestampMs: Long,
    val suppressible: Boolean = WifiGamingWarningPolicy.ALLOW_SUPPRESSION
) {
    init {
        require(!suppressible) {
            "Wi-Fi competitive-gaming warning must never be suppressed"
        }
    }
}

typealias WiFiNoticeEvent = WifiGamingWarning

class WiFiGamingNoticeTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val triggers = AtomicInteger(0)

    fun onTransportSelectedOrUsed(
        mode: TransportMode,
        reason: WiFiNoticeTriggerReason
    ): WifiGamingWarning? {
        if (!WifiGamingWarningPolicy.requiresWarning(mode)) {
            return null
        }
        val count = triggers.incrementAndGet()
        return WifiGamingWarning(
            triggerCount = count,
            reason = reason,
            title = WiFiGamingNotice.TITLE,
            message = WiFiGamingNotice.MESSAGE,
            timestampMs = clockMs(),
            suppressible = false
        )
    }

    fun totalTriggers(): Int = triggers.get()
}

interface TransportChannel {
    val mode: TransportMode
    val isConnected: Boolean
    suspend fun sendFrame(frame: PortalFrame): Boolean
    suspend fun receiveFrame(): PortalFrame?
    suspend fun close()
}
