package com.slamzy.portal.host.transport

import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.StreamQualityPreset
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.protocol.ControlPayloadCodec
import com.slamzy.portal.core.protocol.DisplayProfilePayload
import com.slamzy.portal.core.protocol.FrameReassembler
import com.slamzy.portal.core.protocol.HeartbeatPayload
import com.slamzy.portal.core.protocol.PacketLossTracker
import com.slamzy.portal.core.protocol.PortalChannel
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.protocol.ReassemblyResult
import com.slamzy.portal.core.protocol.StreamStartPayload
import com.slamzy.portal.core.protocol.StreamStopPayload
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.session.ConnectionState
import com.slamzy.portal.core.session.HeartbeatConfig
import com.slamzy.portal.core.session.HeartbeatReconnectStateMachine
import com.slamzy.portal.core.session.TelemetrySnapshot
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.TransportPriority
import com.slamzy.portal.core.transport.WiFiGamingNoticeTracker
import com.slamzy.portal.core.transport.WiFiNoticeEvent
import com.slamzy.portal.core.transport.WiFiNoticeTriggerReason
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

sealed class TransportSelectionOutcome {
    data class Connected(
        val channel: TransportChannel,
        val mode: TransportMode,
        val wifiNoticeEvent: WiFiNoticeEvent?
    ) : TransportSelectionOutcome()

    data class CancelledByWifiNotice(
        val event: WiFiNoticeEvent
    ) : TransportSelectionOutcome()
}

data class ActiveSessionConfig(
    val displayProfile: DisplayProfile,
    val hostDeviceName: String,
    val audioEnabled: Boolean,
    val preferH265: Boolean,
    val targetBitrateBps: Int,
    val requestedPreset: StreamQualityPreset = StreamQualityPreset.FHD_60,
    val allowNodeScaling: Boolean = true
)

class HostTransportOrchestrator(
    private val clients: Map<TransportMode, HostTransportClient>,
    private val sessionAuth: SessionAuth = SessionAuth(SessionAuth.DEFAULT_USB_PAIRING_TOKEN),
    val wifiNoticeTracker: WiFiGamingNoticeTracker = WiFiGamingNoticeTracker()
) {

    private val sequenceGen = AtomicInteger(1)
    private val pingSeqGen = AtomicInteger(1)

    @Volatile
    var activeChannel: TransportChannel? = null
        private set

    @Volatile
    var activeMode: TransportMode? = null
        private set

    @Volatile
    var negotiationResult: DisplayNegotiationResult? = null
        private set

    val stateMachine = HeartbeatReconnectStateMachine(HeartbeatConfig())
    val reassembler = FrameReassembler()
    val audioReassembler = FrameReassembler()
    val lossTracker = PacketLossTracker()

    fun notifyWifiSelectedByUser(): WiFiNoticeEvent? {
        return wifiNoticeTracker.onTransportSelectedOrUsed(
            TransportMode.WIFI_NSD,
            WiFiNoticeTriggerReason.USER_SELECTED_WIFI
        )
    }

    suspend fun selectAndConnect(
        explicitMode: TransportMode?,
        allowWifiFallback: Boolean,
        onWifiNoticeRequired: suspend (WiFiNoticeEvent) -> Boolean
    ): TransportSelectionOutcome {
        stateMachine.transitionTo(ConnectionState.DISCOVERING)

        val candidates: List<TransportMode> = if (explicitMode != null) {
            listOf(explicitMode)
        } else {
            TransportPriority.orderedModes().filter { mode ->
                (mode != TransportMode.WIFI_NSD || allowWifiFallback) &&
                    (clients[mode]?.isAvailable() == true)
            }
        }

        if (candidates.isEmpty()) {
            stateMachine.transitionTo(ConnectionState.ERROR)
            throw IOException("No available SLAMZY PORTAL transport detected")
        }

        var lastError: Throwable? = null
        for (mode in candidates) {
            var noticeEvent: WiFiNoticeEvent? = null
            if (mode == TransportMode.WIFI_NSD) {
                val reason = if (explicitMode == TransportMode.WIFI_NSD) {
                    WiFiNoticeTriggerReason.CONNECTION_STARTED
                } else {
                    WiFiNoticeTriggerReason.FALLBACK_ACTIVATED
                }
                noticeEvent = wifiNoticeTracker.onTransportSelectedOrUsed(TransportMode.WIFI_NSD, reason)
                if (noticeEvent != null) {
                    val proceed = onWifiNoticeRequired(noticeEvent)
                    if (!proceed) {
                        stateMachine.transitionTo(ConnectionState.IDLE)
                        return TransportSelectionOutcome.CancelledByWifiNotice(noticeEvent)
                    }
                }
            }

            val client = clients[mode] ?: continue
            stateMachine.transitionTo(ConnectionState.CONNECTING)
            try {
                val channel = client.connect()
                activeChannel = channel
                activeMode = mode
                return TransportSelectionOutcome.Connected(channel, mode, noticeEvent)
            } catch (t: Throwable) {
                lastError = t
            }
        }

        stateMachine.transitionTo(ConnectionState.ERROR)
        throw IOException("Failed to connect on ${candidates.joinToString()}", lastError)
    }

    fun shouldPreemptCurrentWith(availableModes: Collection<TransportMode>): TransportMode? {
        val current = activeMode ?: return null
        val preferred = TransportPriority.selectPreferred(availableModes) ?: return null
        return if (TransportPriority.shouldPreempt(current, preferred)) preferred else null
    }

    suspend fun performHandshake(
        channel: TransportChannel,
        config: ActiveSessionConfig,
        handshakeTimeoutMs: Long = 15_000L,
        onProgress: (String) -> Unit = {}
    ): DisplayNegotiationResult {
        stateMachine.transitionTo(ConnectionState.AUTHENTICATING)

        // 1. Wait for Node AUTH_CHALLENGE (bounded timeout so Host never hangs silently)
        onProgress("Waiting for Compute Node AUTH_CHALLENGE (timeout ${handshakeTimeoutMs / 1000}s)...")
        val challengeFrame = withTimeoutOrNull(handshakeTimeoutMs) {
            channel.receiveFrame()
        } ?: run {
            runCatching { channel.close() }
            throw IOException(
                "Timed out waiting for Node AUTH_CHALLENGE on ${channel.mode.displayLabel}. " +
                    "Check Compute Node screen for USB Accessory permission prompt or status log."
            )
        }
        if (challengeFrame.opcode != PortalOpcode.AUTH_CHALLENGE) {
            throw IOException("Expected AUTH_CHALLENGE, received ${challengeFrame.opcode}")
        }
        val challenge = ControlPayloadCodec.decodeAuthChallenge(challengeFrame.payload)
        onProgress("Received AUTH_CHALLENGE from ${challenge.deviceId}; sending HMAC AUTH_RESPONSE...")

        // 2. Send HMAC AUTH_RESPONSE
        val authResponse = sessionAuth.respondToChallenge(challenge, config.hostDeviceName)
        val responseFrame = PortalFrame(
            opcode = PortalOpcode.AUTH_RESPONSE,
            channel = PortalChannel.CONTROL,
            flags = PortalProtocol.FLAG_RELIABLE,
            sequence = sequenceGen.getAndIncrement(),
            frameId = 0,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = System.nanoTime() / 1000L,
            payload = ControlPayloadCodec.encodeAuthResponse(authResponse)
        )
        if (!channel.sendFrame(responseFrame)) {
            throw IOException("Failed to send AUTH_RESPONSE")
        }

        // 3. Receive AUTH_RESULT (skip any stale retransmitted AUTH_CHALLENGE frames)
        onProgress("Waiting for Node AUTH_RESULT...")
        var authResultFrame: PortalFrame? = null
        val authResultDeadline = System.currentTimeMillis() + handshakeTimeoutMs
        while (System.currentTimeMillis() < authResultDeadline) {
            val remaining = (authResultDeadline - System.currentTimeMillis()).coerceAtLeast(100L)
            val candidate = withTimeoutOrNull(remaining) { channel.receiveFrame() } ?: break
            if (candidate.opcode == PortalOpcode.AUTH_CHALLENGE) {
                continue
            }
            authResultFrame = candidate
            break
        }
        val resolvedAuthResult = authResultFrame ?: run {
            runCatching { channel.close() }
            throw IOException("Timed out waiting for Node AUTH_RESULT")
        }
        if (resolvedAuthResult.opcode != PortalOpcode.AUTH_RESULT) {
            throw IOException("Expected AUTH_RESULT, received ${resolvedAuthResult.opcode}")
        }
        val authResult = ControlPayloadCodec.decodeAuthResult(resolvedAuthResult.payload)
        if (!authResult.accepted) {
            stateMachine.transitionTo(ConnectionState.ERROR)
            throw IOException("Authentication rejected by Compute node: ${authResult.reason}")
        }
        onProgress("HMAC authenticated (${authResult.reason}); negotiating display profile...")

        // 4. Negotiate DisplayProfile
        stateMachine.transitionTo(ConnectionState.NEGOTIATING)
        val profileFrame = PortalFrame(
            opcode = PortalOpcode.DISPLAY_PROFILE,
            channel = PortalChannel.CONTROL,
            flags = PortalProtocol.FLAG_RELIABLE,
            sequence = sequenceGen.getAndIncrement(),
            frameId = 0,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = System.nanoTime() / 1000L,
            payload = ControlPayloadCodec.encodeDisplayProfile(DisplayProfilePayload(config.displayProfile))
        )
        if (!channel.sendFrame(profileFrame)) {
            throw IOException("Failed to send DISPLAY_PROFILE")
        }

        val ackFrame = withTimeoutOrNull(handshakeTimeoutMs) {
            channel.receiveFrame()
        } ?: run {
            runCatching { channel.close() }
            throw IOException("Timed out waiting for DISPLAY_CONFIG_ACK")
        }
        if (ackFrame.opcode != PortalOpcode.DISPLAY_CONFIG_ACK) {
            throw IOException("Expected DISPLAY_CONFIG_ACK, received ${ackFrame.opcode}")
        }
        val ack = ControlPayloadCodec.decodeDisplayConfigAck(ackFrame.payload)
        val result = ack.result
        negotiationResult = result
        onProgress("Negotiated ${result.streamWidth}x${result.streamHeight}@${result.targetFps}fps (${result.codec.name}); sending STREAM_START...")

        // 5. Send STREAM_START propagating preset & scaling preferences
        val selectedCodec = if (config.preferH265 && VideoCodec.H265 in config.displayProfile.supportedCodecs) {
            VideoCodec.H265
        } else {
            result.codec
        }
        val startPayload = StreamStartPayload(
            audioEnabled = config.audioEnabled,
            targetBitrateBps = result.bitrateBps.coerceAtMost(config.targetBitrateBps.coerceAtLeast(2_000_000)),
            codec = selectedCodec,
            maxWidth = config.requestedPreset.maxWidth,
            maxHeight = config.requestedPreset.maxHeight,
            targetFps = config.requestedPreset.targetFps,
            allowNodeScaling = config.allowNodeScaling
        )
        val startFrame = PortalFrame(
            opcode = PortalOpcode.STREAM_START,
            channel = PortalChannel.CONTROL,
            flags = PortalProtocol.FLAG_RELIABLE,
            sequence = sequenceGen.getAndIncrement(),
            frameId = 0,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = System.nanoTime() / 1000L,
            payload = ControlPayloadCodec.encodeStreamStart(startPayload)
        )
        if (!channel.sendFrame(startFrame)) {
            throw IOException("Failed to send STREAM_START")
        }

        stateMachine.transitionTo(ConnectionState.STREAMING)
        return result
    }

    suspend fun attemptReconnect(
        config: ActiveSessionConfig,
        onWifiNoticeRequired: suspend (WiFiNoticeEvent) -> Boolean
    ): Boolean {
        val targetMode = activeMode
        try {
            activeChannel?.close()
        } catch (_: Throwable) {
        }
        activeChannel = null
        reassembler.clear()
        audioReassembler.clear()

        return try {
            val explicit = if (targetMode == TransportMode.WIFI_NSD) TransportMode.WIFI_NSD else null
            val outcome = selectAndConnect(
                explicitMode = explicit,
                allowWifiFallback = targetMode == TransportMode.WIFI_NSD,
                onWifiNoticeRequired = onWifiNoticeRequired
            )
            when (outcome) {
                is TransportSelectionOutcome.Connected -> {
                    performHandshake(outcome.channel, config)
                    stateMachine.onReconnectSucceeded()
                    true
                }
                is TransportSelectionOutcome.CancelledByWifiNotice -> false
            }
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun sendPing(): Boolean {
        val channel = activeChannel ?: return false
        val seq = pingSeqGen.getAndIncrement()
        val nowNs = System.nanoTime()
        stateMachine.onPingSent(seq, nowNs)
        val ping = HeartbeatPayload(pingSeq = seq, sentAtNs = nowNs)
        return channel.sendFrame(
            PortalFrame(
                opcode = PortalOpcode.HEARTBEAT_PING,
                channel = PortalChannel.CONTROL,
                flags = 0,
                sequence = sequenceGen.getAndIncrement(),
                frameId = 0,
                fragIndex = 0,
                fragCount = 1,
                timestampUs = nowNs / 1000L,
                payload = ControlPayloadCodec.encodeHeartbeat(ping)
            )
        )
    }

    fun buildInputFrame(opcode: PortalOpcode, payload: ByteArray, flags: Byte = 0): PortalFrame {
        return PortalFrame(
            opcode = opcode,
            channel = PortalChannel.INPUT,
            flags = flags,
            sequence = sequenceGen.getAndIncrement(),
            frameId = 0,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = System.nanoTime() / 1000L,
            payload = payload
        )
    }

    suspend fun sendPreparedFrame(frame: PortalFrame): Boolean {
        val channel = activeChannel ?: return false
        return channel.sendFrame(frame)
    }

    suspend fun sendInputFrame(opcode: PortalOpcode, payload: ByteArray): Boolean {
        return sendPreparedFrame(buildInputFrame(opcode, payload))
    }

    fun handleInboundFrame(
        frame: PortalFrame,
        onVideoFrame: (PortalFrame) -> Unit,
        onAudioFrame: (PortalFrame) -> Unit,
        onTelemetry: (TelemetrySnapshot) -> Unit,
        onStreamStopped: (String) -> Unit,
        onErrorNotice: (String, String) -> Unit
    ) {
        lossTracker.recordSequence(frame.sequence)
        when (frame.opcode) {
            PortalOpcode.VIDEO_NAL_UNIT -> {
                if (frame.fragCount <= 1) {
                    onVideoFrame(frame)
                } else {
                    when (val res = reassembler.accept(frame)) {
                        is ReassemblyResult.Complete -> onVideoFrame(res.frame)
                        is ReassemblyResult.Pending -> Unit
                        is ReassemblyResult.Dropped -> Unit
                    }
                }
            }
            PortalOpcode.AUDIO_PCM_FRAME -> {
                if (frame.fragCount <= 1) {
                    onAudioFrame(frame)
                } else {
                    when (val res = audioReassembler.accept(frame)) {
                        is ReassemblyResult.Complete -> onAudioFrame(res.frame)
                        is ReassemblyResult.Pending -> Unit
                        is ReassemblyResult.Dropped -> Unit
                    }
                }
            }
            PortalOpcode.HEARTBEAT_PONG -> {
                try {
                    val pong = ControlPayloadCodec.decodeHeartbeat(frame.payload)
                    stateMachine.onPongReceived(pong.pingSeq, System.nanoTime())
                } catch (_: IllegalArgumentException) {
                    onErrorNotice("MALFORMED_PONG", "Ignored malformed HEARTBEAT_PONG payload")
                }
            }
            PortalOpcode.TELEMETRY_UPDATE -> {
                try {
                    val tel = ControlPayloadCodec.decodeTelemetry(frame.payload)
                    onTelemetry(tel.snapshot)
                } catch (_: IllegalArgumentException) {
                    onErrorNotice("MALFORMED_TELEMETRY", "Ignored malformed TELEMETRY_UPDATE payload")
                }
            }
            PortalOpcode.STREAM_STOP -> {
                try {
                    val stop = ControlPayloadCodec.decodeStreamStop(frame.payload)
                    onStreamStopped(stop.reason)
                } catch (_: IllegalArgumentException) {
                    onStreamStopped("Stream stopped (malformed reason payload)")
                }
            }
            PortalOpcode.ERROR_NOTICE -> {
                try {
                    val err = ControlPayloadCodec.decodeErrorNotice(frame.payload)
                    onErrorNotice(err.code, err.message)
                } catch (_: IllegalArgumentException) {
                    onErrorNotice("MALFORMED_ERROR", "Malformed ERROR_NOTICE payload")
                }
            }
            else -> Unit
        }
    }

    suspend fun disconnectGracefully(reason: String = "Host requested disconnect") {
        val channel = activeChannel
        if (channel != null && channel.isConnected) {
            try {
                channel.sendFrame(
                    PortalFrame(
                        opcode = PortalOpcode.INPUT_RELEASE_ALL,
                        channel = PortalChannel.INPUT,
                        flags = PortalProtocol.FLAG_RELIABLE,
                        sequence = sequenceGen.getAndIncrement(),
                        frameId = 0,
                        fragIndex = 0,
                        fragCount = 1,
                        timestampUs = System.nanoTime() / 1000L,
                        payload = ByteArray(0)
                    )
                )
                channel.sendFrame(
                    PortalFrame(
                        opcode = PortalOpcode.STREAM_STOP,
                        channel = PortalChannel.CONTROL,
                        flags = PortalProtocol.FLAG_RELIABLE,
                        sequence = sequenceGen.getAndIncrement(),
                        frameId = 0,
                        fragIndex = 0,
                        fragCount = 1,
                        timestampUs = System.nanoTime() / 1000L,
                        payload = ControlPayloadCodec.encodeStreamStop(StreamStopPayload(reason))
                    )
                )
            } catch (_: Throwable) {
            }
            try {
                channel.close()
            } catch (_: Throwable) {
            }
        }
        activeChannel = null
        activeMode = null
        negotiationResult = null
        reassembler.clear()
        audioReassembler.clear()
        lossTracker.reset()
        stateMachine.onDisconnect(reason)
    }

    fun closeAllClients() {
        clients.values.forEach { client ->
            try {
                client.close()
            } catch (_: Throwable) {
            }
        }
    }
}
