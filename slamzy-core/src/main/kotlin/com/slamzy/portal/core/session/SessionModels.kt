package com.slamzy.portal.core.session

import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportMode

enum class SessionRole {
    HOST,
    NODE
}

enum class ConnectionState {
    IDLE,
    DISCOVERING,
    CONNECTING,
    AUTHENTICATING,
    NEGOTIATING,
    STREAMING,
    RECONNECTING,
    DISCONNECTED,
    ERROR
}

data class TelemetrySnapshot(
    val fps: Float,
    val bitrateMbps: Float,
    val transportMode: TransportMode,
    val estimatedLatencyMs: Int,
    val widthPx: Int,
    val heightPx: Int,
    val packetLossPercent: Float,
    val audioEnabled: Boolean
)

data class StateTickEffect(
    val newState: ConnectionState,
    val shouldSendPing: Boolean,
    val shouldAttemptReconnect: Boolean,
    val releaseInputs: Boolean,
    val restoreDeviceState: Boolean
)

data class HeartbeatConfig(
    val intervalMs: Long = ConnectionConstants.HEARTBEAT_INTERVAL_MS,
    val timeoutMs: Long = ConnectionConstants.HEARTBEAT_TIMEOUT_MS,
    val maxReconnectAttempts: Int = 5
)

class HeartbeatReconnectStateMachine(
    private val config: HeartbeatConfig = HeartbeatConfig()
) {
    @Volatile
    var state: ConnectionState = ConnectionState.IDLE
        private set
    @Volatile
    var estimatedRttMs: Int = 0
        private set
    @Volatile
    var reconnectAttempt: Int = 0
        private set

    private val pendingPingsLock = Any()
    private val pendingPings = LinkedHashMap<Int, Long>()
    private var lastPingSentMs: Long = -1L

    fun transitionTo(next: ConnectionState) {
        synchronized(pendingPingsLock) {
            state = next
            if (next == ConnectionState.STREAMING) {
                reconnectAttempt = 0
                lastPingSentMs = -1L
            } else if (next == ConnectionState.IDLE || next == ConnectionState.DISCONNECTED) {
                pendingPings.clear()
            }
        }
    }

    fun onPingSent(seq: Int, nowNs: Long) {
        synchronized(pendingPingsLock) {
            if (pendingPings.size >= 64) {
                val oldestKey = pendingPings.keys.firstOrNull()
                if (oldestKey != null) {
                    pendingPings.remove(oldestKey)
                }
            }
            pendingPings[seq] = nowNs
        }
    }

    fun onPongReceived(seq: Int, nowNs: Long): Int {
        synchronized(pendingPingsLock) {
            val sentNs = pendingPings.remove(seq) ?: return estimatedRttMs
            if (nowNs >= sentNs) {
                estimatedRttMs = ((nowNs - sentNs) / 1_000_000L).toInt().coerceAtLeast(0)
            }
            return estimatedRttMs
        }
    }

    fun onTick(nowMs: Long, lastInboundActivityMs: Long): StateTickEffect {
        synchronized(pendingPingsLock) {
            return when (state) {
                ConnectionState.STREAMING -> {
                    val elapsedSinceInbound = nowMs - lastInboundActivityMs
                    if (elapsedSinceInbound > config.timeoutMs) {
                        state = ConnectionState.RECONNECTING
                        reconnectAttempt = 1
                        pendingPings.clear()
                        StateTickEffect(
                            newState = ConnectionState.RECONNECTING,
                            shouldSendPing = false,
                            shouldAttemptReconnect = true,
                            releaseInputs = true,
                            restoreDeviceState = true
                        )
                    } else {
                        val sendPing = lastPingSentMs < 0L || (nowMs - lastPingSentMs >= config.intervalMs)
                        if (sendPing) {
                            lastPingSentMs = nowMs
                        }
                        StateTickEffect(
                            newState = ConnectionState.STREAMING,
                            shouldSendPing = sendPing,
                            shouldAttemptReconnect = false,
                            releaseInputs = false,
                            restoreDeviceState = false
                        )
                    }
                }
                ConnectionState.RECONNECTING -> {
                    if (reconnectAttempt >= config.maxReconnectAttempts) {
                        state = ConnectionState.DISCONNECTED
                        pendingPings.clear()
                        StateTickEffect(
                            newState = ConnectionState.DISCONNECTED,
                            shouldSendPing = false,
                            shouldAttemptReconnect = false,
                            releaseInputs = true,
                            restoreDeviceState = true
                        )
                    } else {
                        reconnectAttempt++
                        StateTickEffect(
                            newState = ConnectionState.RECONNECTING,
                            shouldSendPing = false,
                            shouldAttemptReconnect = true,
                            releaseInputs = false,
                            restoreDeviceState = false
                        )
                    }
                }
                else -> StateTickEffect(
                    newState = state,
                    shouldSendPing = false,
                    shouldAttemptReconnect = false,
                    releaseInputs = false,
                    restoreDeviceState = false
                )
            }
        }
    }

    fun onReconnectSucceeded() {
        synchronized(pendingPingsLock) {
            reconnectAttempt = 0
            lastPingSentMs = -1L
            pendingPings.clear()
            state = ConnectionState.STREAMING
        }
    }

    fun onDisconnect(@Suppress("UNUSED_PARAMETER") reason: String) {
        synchronized(pendingPingsLock) {
            state = ConnectionState.DISCONNECTED
            reconnectAttempt = 0
            pendingPings.clear()
        }
    }
}

data class SavedNodeDeviceState(
    val originalBrightness: Int? = null,
    val originalScreenBlanked: Boolean = false,
    val chargingModified: Boolean = false,
    val originalChargingEnabled: Boolean? = null,
    val uinputDevicesActive: Boolean = false,
    val capturerActive: Boolean = false
)

enum class RestoreStep {
    RELEASE_INPUTS,
    DESTROY_UINPUT,
    RESTORE_SCREEN_BLANK_AND_BRIGHTNESS,
    RESTORE_CHARGING,
    RELEASE_CAPTURER
}

class SessionRestoreModel {
    private var baseline: SavedNodeDeviceState? = null

    var uinputActive: Boolean = false
        private set
    var powerModeBlanked: Boolean = false
        private set
    var brightnessModified: Boolean = false
        private set
    var chargingModified: Boolean = false
        private set
    var capturerActive: Boolean = false
        private set

    fun captureBaseline(state: SavedNodeDeviceState) {
        baseline = state
        powerModeBlanked = state.originalScreenBlanked
        chargingModified = state.chargingModified
        uinputActive = state.uinputDevicesActive
        capturerActive = state.capturerActive
    }

    fun baselineState(): SavedNodeDeviceState? = baseline

    fun markDevicePowerModified(
        blanked: Boolean,
        brightnessModified: Boolean,
        chargingModified: Boolean
    ) {
        if (blanked) this.powerModeBlanked = true
        if (brightnessModified) this.brightnessModified = true
        if (chargingModified) this.chargingModified = true
    }

    fun markPowerModeBlanked(blanked: Boolean) {
        powerModeBlanked = blanked
    }

    fun markBrightnessModified(modified: Boolean) {
        brightnessModified = modified
    }

    fun markChargingModified(modified: Boolean) {
        chargingModified = modified
    }

    fun markUinputActive(active: Boolean) {
        uinputActive = active
    }

    fun markCapturerActive(active: Boolean) {
        capturerActive = active
    }

    fun planRestoreSteps(): List<RestoreStep> {
        if (!isRestorePending()) {
            return emptyList()
        }
        val steps = ArrayList<RestoreStep>(5)
        if (uinputActive) {
            steps.add(RestoreStep.RELEASE_INPUTS)
            steps.add(RestoreStep.DESTROY_UINPUT)
        }
        if (powerModeBlanked || brightnessModified) {
            steps.add(RestoreStep.RESTORE_SCREEN_BLANK_AND_BRIGHTNESS)
        }
        if (chargingModified) {
            steps.add(RestoreStep.RESTORE_CHARGING)
        }
        if (capturerActive) {
            steps.add(RestoreStep.RELEASE_CAPTURER)
        }
        return steps
    }

    fun markRestoreCompleted() {
        powerModeBlanked = false
        brightnessModified = false
        chargingModified = false
        uinputActive = false
        capturerActive = false
    }

    fun isRestorePending(): Boolean {
        return uinputActive ||
            powerModeBlanked ||
            brightnessModified ||
            chargingModified ||
            capturerActive
    }
}
