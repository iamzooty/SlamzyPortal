package com.slamzy.portal.node.transport

import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.DisplayNegotiator
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.StreamQualityPreset
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.input.GamepadInputPacket
import com.slamzy.portal.core.input.InputProtocol
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.TouchInputPacket
import com.slamzy.portal.core.protocol.AuthChallengePayload
import com.slamzy.portal.core.protocol.AuthResultPayload
import com.slamzy.portal.core.protocol.ControlPayloadCodec
import com.slamzy.portal.core.protocol.DisplayConfigAckPayload
import com.slamzy.portal.core.protocol.ErrorNoticePayload
import com.slamzy.portal.core.protocol.HeartbeatPayload
import com.slamzy.portal.core.protocol.PortalChannel
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.protocol.TelemetryPayload
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.session.ConnectionState
import com.slamzy.portal.core.session.HeartbeatConfig
import com.slamzy.portal.core.session.HeartbeatReconnectStateMachine
import com.slamzy.portal.core.session.TelemetrySnapshot
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

interface NodeTransportServer {
    val mode: TransportMode
    fun start(onClientConnected: (TransportChannel) -> Unit, onError: (Throwable) -> Unit)
    fun stop()
}

class StreamTransportChannel(
    override val mode: TransportMode,
    private val input: InputStream,
    private val output: OutputStream,
    private val closeResources: () -> Unit
) : TransportChannel {

    private val closed = AtomicBoolean(false)
    private val writeLock = Any()

    override val isConnected: Boolean
        get() = !closed.get()

    override suspend fun sendFrame(frame: PortalFrame): Boolean {
        if (closed.get()) return false
        return try {
            val encoded = frame.encode()
            synchronized(writeLock) {
                if (closed.get()) return false
                if (mode == TransportMode.USB_AOA && encoded.size > MAX_AOA_WRITE_BYTES) {
                    var offset = 0
                    while (offset < encoded.size) {
                        val chunkLen = minOf(MAX_AOA_WRITE_BYTES, encoded.size - offset)
                        output.write(encoded, offset, chunkLen)
                        offset += chunkLen
                    }
                } else {
                    output.write(encoded)
                }
                output.flush()
            }
            true
        } catch (_: Exception) {
            close()
            false
        }
    }

    companion object {
        // Android Linux f_accessory BULK_BUFFER_SIZE is 16384 bytes per write()
        private const val MAX_AOA_WRITE_BYTES = 16000
    }

    override suspend fun receiveFrame(): PortalFrame? {
        if (closed.get()) return null
        return try {
            PortalFrame.readFromStream(input)
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { closeResources() }
        }
    }
}

data class EncoderStatsSample(
    val framesCount: Long,
    val bytesCount: Long
)

class NodeSessionCoordinator(
    private val server: NodeTransportServer,
    private val sessionAuth: SessionAuth,
    private val deviceId: String,
    private val allowNodeScaling: Boolean,
    private val onNegotiatedStreamStart: (DisplayNegotiationResult, Boolean) -> Unit,
    private val onNegotiatedStreamStop: (String) -> Unit,
    private val onTouchInput: (TouchInputPacket) -> Unit,
    private val onKeyInput: (KeyInputPacket) -> Unit,
    private val onGamepadInput: (GamepadInputPacket) -> Unit,
    private val onReleaseAllInputs: () -> Unit,
    private val onDisconnectOrTimeout: (String) -> Unit,
    private val onReconnecting: (String) -> Unit = {},
    private val onStatusMessage: (String) -> Unit = {},
    private val onTelemetryUpdate: (TelemetrySnapshot) -> Unit = {},
    private val encoderStatsProvider: () -> EncoderStatsSample = { EncoderStatsSample(0L, 0L) },
    private val heartbeatConfig: HeartbeatConfig = HeartbeatConfig()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val seqCounter = AtomicInteger(0)
    private val pingSeqCounter = AtomicInteger(0)
    private val running = AtomicBoolean(false)
    private val currentSessionGen = AtomicLong(0L)
    private val queuedMediaFrames = AtomicLong(0L)
    private val droppedMediaFrames = AtomicLong(0L)

    private val mediaOutbox = Channel<PortalFrame>(
        capacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = {
            if (running.get() && activeSessionAuthenticated) {
                droppedMediaFrames.incrementAndGet()
            }
        }
    )

    @Volatile
    private var activeChannel: TransportChannel? = null

    @Volatile
    private var activeSessionAuthenticated = false

    @Volatile
    private var activeAudioEnabled = false

    @Volatile
    private var currentNegotiation: DisplayNegotiationResult? = null

    @Volatile
    private var lastHostProfile: DisplayProfile? = null

    @Volatile
    private var currentSessionJob: Job? = null

    @Volatile
    private var reconnectGraceJob: Job? = null

    @Volatile
    private var mediaWriterJob: Job? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        mediaWriterJob = scope.launch {
            for (frame in mediaOutbox) {
                val ch = activeChannel
                if (ch != null && activeSessionAuthenticated && ch.isConnected) {
                    ch.sendFrame(frame)
                }
            }
        }
        server.start(
            onClientConnected = { channel ->
                handleNewClient(channel)
            },
            onError = { err ->
                if (running.get()) {
                    onStatusMessage("Transport error (${server.mode.displayLabel}): ${err.message}")
                }
            }
        )
    }

    fun sendMediaFrame(frame: PortalFrame) {
        val channel = activeChannel ?: return
        if (!activeSessionAuthenticated || !channel.isConnected) return
        queuedMediaFrames.incrementAndGet()
        mediaOutbox.trySend(frame)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        activeSessionAuthenticated = false
        reconnectGraceJob?.cancel()
        reconnectGraceJob = null
        currentSessionJob?.cancel()
        currentSessionJob = null
        mediaWriterJob?.cancel()
        mediaWriterJob = null
        mediaOutbox.close()
        val ch = activeChannel
        activeChannel = null
        if (ch != null) {
            scope.launch { runCatching { ch.close() } }
        }
        runCatching { server.stop() }
        scope.cancel()
    }

    private fun handleNewClient(channel: TransportChannel) {
        val myGen = currentSessionGen.incrementAndGet()
        reconnectGraceJob?.cancel()
        reconnectGraceJob = null
        currentSessionJob?.cancel()

        val prev = activeChannel
        if (prev != null && prev !== channel) {
            scope.launch { runCatching { prev.close() } }
        }

        // Discard stale buffered media frames from any prior session
        while (mediaOutbox.tryReceive().isSuccess) {
            // drain
        }

        activeChannel = channel
        activeSessionAuthenticated = false
        activeAudioEnabled = false
        currentNegotiation = null
        queuedMediaFrames.set(0L)
        droppedMediaFrames.set(0L)

        currentSessionJob = scope.launch {
            val stateMachine = HeartbeatReconnectStateMachine(heartbeatConfig)
            stateMachine.transitionTo(ConnectionState.AUTHENTICATING)
            var explicitStreamStop = false
            var wasStreaming = false
            var watchdog: Job? = null
            var telemetryJob: Job? = null
            var challengeResendJob: Job? = null

            try {
                val challenge: AuthChallengePayload = sessionAuth.createChallenge(deviceId, server.mode)
                val challengePayload = ControlPayloadCodec.encodeAuthChallenge(challenge)
                onStatusMessage("Sending AUTH_CHALLENGE on ${server.mode.displayLabel}...")
                val challengeFrame = nextControlFrame(
                    PortalOpcode.AUTH_CHALLENGE,
                    challengePayload
                )
                if (!channel.sendFrame(challengeFrame)) {
                    onStatusMessage("Failed to write initial AUTH_CHALLENGE on ${server.mode.displayLabel}")
                    return@launch
                }

                // On USB AOA, Host may still be approving the USB permission dialog when Node opens
                // the accessory fd; periodically re-emit the same AUTH_CHALLENGE until authenticated.
                if (server.mode == TransportMode.USB_AOA) {
                    challengeResendJob = launch {
                        var attempts = 1
                        while (isActive && channel.isConnected && !activeSessionAuthenticated && attempts < 15) {
                            delay(1200L)
                            if (activeSessionAuthenticated || !channel.isConnected) break
                            attempts++
                            val ok = channel.sendFrame(
                                nextControlFrame(PortalOpcode.AUTH_CHALLENGE, challengePayload)
                            )
                            if (!ok) break
                        }
                    }
                }

                var lastInboundMs = System.currentTimeMillis()
                watchdog = launch {
                    while (isActive && channel.isConnected) {
                        delay(500L)
                        val effect = stateMachine.onTick(System.currentTimeMillis(), lastInboundMs)
                        if (effect.shouldSendPing && activeSessionAuthenticated && channel.isConnected) {
                            val pingSeq = pingSeqCounter.incrementAndGet()
                            val nowNs = System.nanoTime()
                            stateMachine.onPingSent(pingSeq, nowNs)
                            channel.sendFrame(
                                nextControlFrame(
                                    PortalOpcode.HEARTBEAT_PING,
                                    ControlPayloadCodec.encodeHeartbeat(
                                        HeartbeatPayload(pingSeq = pingSeq, sentAtNs = nowNs)
                                    )
                                )
                            )
                        }
                        if (effect.releaseInputs) {
                            onReleaseAllInputs()
                        }
                        if (effect.newState == ConnectionState.RECONNECTING ||
                            effect.newState == ConnectionState.DISCONNECTED
                        ) {
                            runCatching { channel.close() }
                            break
                        }
                    }
                }

                telemetryJob = launch {
                    var prevSample = encoderStatsProvider()
                    var prevTimeMs = System.currentTimeMillis()
                    var prevQueued = queuedMediaFrames.get()
                    var prevDropped = droppedMediaFrames.get()

                    while (isActive && channel.isConnected) {
                        delay(1000L)
                        if (!activeSessionAuthenticated || stateMachine.state != ConnectionState.STREAMING) {
                            prevSample = encoderStatsProvider()
                            prevTimeMs = System.currentTimeMillis()
                            prevQueued = queuedMediaFrames.get()
                            prevDropped = droppedMediaFrames.get()
                            continue
                        }

                        val nowMs = System.currentTimeMillis()
                        val elapsedSec = ((nowMs - prevTimeMs).coerceAtLeast(1L)) / 1000f
                        val currSample = encoderStatsProvider()
                        val deltaFrames = (currSample.framesCount - prevSample.framesCount).coerceAtLeast(0L)
                        val deltaBytes = (currSample.bytesCount - prevSample.bytesCount).coerceAtLeast(0L)

                        val currQueued = queuedMediaFrames.get()
                        val currDropped = droppedMediaFrames.get()
                        val deltaQueued = (currQueued - prevQueued).coerceAtLeast(0L)
                        val deltaDropped = (currDropped - prevDropped).coerceAtLeast(0L)
                        val lossPct = if (deltaQueued > 0L) {
                            ((deltaDropped.toFloat() / deltaQueued.toFloat()) * 100f).coerceIn(0f, 100f)
                        } else {
                            0f
                        }

                        prevSample = currSample
                        prevTimeMs = nowMs
                        prevQueued = currQueued
                        prevDropped = currDropped

                        val neg = currentNegotiation
                        val snapshot = TelemetrySnapshot(
                            fps = deltaFrames / elapsedSec,
                            bitrateMbps = (deltaBytes * 8f) / (elapsedSec * 1_000_000f),
                            transportMode = server.mode,
                            estimatedLatencyMs = stateMachine.estimatedRttMs,
                            widthPx = neg?.streamWidth ?: 0,
                            heightPx = neg?.streamHeight ?: 0,
                            packetLossPercent = lossPct,
                            audioEnabled = activeAudioEnabled
                        )

                        onTelemetryUpdate(snapshot)
                        channel.sendFrame(
                            nextControlFrame(
                                PortalOpcode.TELEMETRY_UPDATE,
                                ControlPayloadCodec.encodeTelemetry(TelemetryPayload(snapshot))
                            )
                        )
                    }
                }

                while (isActive && channel.isConnected) {
                    val frame = channel.receiveFrame() ?: break
                    lastInboundMs = System.currentTimeMillis()

                    if (!activeSessionAuthenticated) {
                        if (frame.opcode != PortalOpcode.AUTH_RESPONSE) {
                            channel.sendFrame(
                                nextControlFrame(
                                    PortalOpcode.ERROR_NOTICE,
                                    ControlPayloadCodec.encodeErrorNotice(
                                        ErrorNoticePayload("UNAUTHENTICATED", "Authenticate before sending ${frame.opcode}")
                                    )
                                )
                            )
                            break
                        }

                        val response = runCatching {
                            ControlPayloadCodec.decodeAuthResponse(frame.payload)
                        }.getOrNull()
                        val valid = response != null && sessionAuth.verifyResponse(challenge, response)
                        val sessionId = if (valid) UUID.randomUUID().toString() else ""
                        val resultPayload = AuthResultPayload(
                            accepted = valid,
                            sessionId = sessionId,
                            reason = if (valid) "Authenticated (${server.mode.displayLabel})" else "Invalid HMAC response"
                        )
                        channel.sendFrame(
                            nextControlFrame(
                                PortalOpcode.AUTH_RESULT,
                                ControlPayloadCodec.encodeAuthResult(resultPayload)
                            )
                        )
                        if (!valid) {
                            onStatusMessage("Rejected unauthenticated client on ${server.mode.displayLabel}")
                            break
                        }
                        activeSessionAuthenticated = true
                        challengeResendJob?.cancel()
                        stateMachine.transitionTo(ConnectionState.NEGOTIATING)
                        onStatusMessage("Authenticated Host (${response?.deviceName ?: "Host"}) via ${server.mode.displayLabel}")
                        continue
                    }

                    when (frame.opcode) {
                        PortalOpcode.DISPLAY_PROFILE -> {
                            val profilePayload = ControlPayloadCodec.decodeDisplayProfile(frame.payload)
                            lastHostProfile = profilePayload.profile
                            val negotiation = DisplayNegotiator.negotiate(
                                hostProfile = profilePayload.profile,
                                requestedPreset = StreamQualityPreset.FHD_60,
                                preferH265 = profilePayload.profile.supportedCodecs.contains(VideoCodec.H265),
                                allowNodeDisplayScaling = allowNodeScaling
                            )
                            currentNegotiation = negotiation
                            channel.sendFrame(
                                nextControlFrame(
                                    PortalOpcode.DISPLAY_CONFIG_ACK,
                                    ControlPayloadCodec.encodeDisplayConfigAck(DisplayConfigAckPayload(negotiation))
                                )
                            )
                        }
                        PortalOpcode.STREAM_START -> {
                            val start = ControlPayloadCodec.decodeStreamStart(frame.payload)
                            val preset = deriveQualityPreset(start.maxWidth, start.maxHeight, start.targetFps)
                            val hostProfile = lastHostProfile ?: DisplayProfile(
                                widthPx = start.maxWidth.coerceAtLeast(320),
                                heightPx = start.maxHeight.coerceAtLeast(320),
                                densityDpi = 400,
                                refreshRateHz = start.targetFps.coerceAtLeast(30),
                                supportedCodecs = setOf(start.codec, VideoCodec.H264),
                                maxDecodeWidth = start.maxWidth.coerceAtLeast(320),
                                maxDecodeHeight = start.maxHeight.coerceAtLeast(320),
                                maxDecodeFps = start.targetFps.coerceAtLeast(30)
                            )
                            val effectiveAllowScaling = allowNodeScaling && start.allowNodeScaling
                            val base = DisplayNegotiator.negotiate(
                                hostProfile = hostProfile,
                                requestedPreset = preset,
                                preferH265 = start.codec == VideoCodec.H265,
                                allowNodeDisplayScaling = effectiveAllowScaling
                            )
                            val clampedW = minOf(base.streamWidth, alignEven(start.maxWidth.coerceAtLeast(320)))
                            val clampedH = minOf(base.streamHeight, alignEven(start.maxHeight.coerceAtLeast(320)))
                            val clampedFps = minOf(base.targetFps, start.targetFps.coerceAtLeast(30)).coerceAtLeast(30)
                            val activeNeg = base.copy(
                                streamWidth = clampedW,
                                streamHeight = clampedH,
                                targetFps = clampedFps,
                                bitrateBps = start.targetBitrateBps.coerceAtLeast(1_000_000),
                                codec = start.codec,
                                applyNodeScaling = effectiveAllowScaling,
                                nodeTargetWidth = if (effectiveAllowScaling) clampedW else null,
                                nodeTargetHeight = if (effectiveAllowScaling) clampedH else null
                            )
                            currentNegotiation = activeNeg
                            activeAudioEnabled = start.audioEnabled
                            wasStreaming = true
                            queuedMediaFrames.set(0L)
                            droppedMediaFrames.set(0L)
                            stateMachine.transitionTo(ConnectionState.STREAMING)
                            onNegotiatedStreamStart(activeNeg, start.audioEnabled)
                        }
                        PortalOpcode.STREAM_STOP -> {
                            val stopPayload = ControlPayloadCodec.decodeStreamStop(frame.payload)
                            explicitStreamStop = true
                            stateMachine.transitionTo(ConnectionState.DISCONNECTED)
                            onReleaseAllInputs()
                            onNegotiatedStreamStop(stopPayload.reason)
                            break
                        }
                        PortalOpcode.INPUT_TOUCH_EVENT -> {
                            onTouchInput(InputProtocol.decodeTouch(frame.payload))
                        }
                        PortalOpcode.INPUT_KEY_EVENT -> {
                            onKeyInput(InputProtocol.decodeKey(frame.payload))
                        }
                        PortalOpcode.INPUT_GAMEPAD_EVENT -> {
                            onGamepadInput(InputProtocol.decodeGamepad(frame.payload))
                        }
                        PortalOpcode.INPUT_RELEASE_ALL -> {
                            onReleaseAllInputs()
                        }
                        PortalOpcode.HEARTBEAT_PING -> {
                            val ping = ControlPayloadCodec.decodeHeartbeat(frame.payload)
                            channel.sendFrame(
                                nextControlFrame(
                                    PortalOpcode.HEARTBEAT_PONG,
                                    ControlPayloadCodec.encodeHeartbeat(
                                        HeartbeatPayload(ping.pingSeq, ping.sentAtNs, ping.estimatedBitrateBps)
                                    )
                                )
                            )
                        }
                        PortalOpcode.HEARTBEAT_PONG -> {
                            val pong = ControlPayloadCodec.decodeHeartbeat(frame.payload)
                            stateMachine.onPongReceived(pong.pingSeq, System.nanoTime())
                        }
                        PortalOpcode.TELEMETRY_UPDATE -> {
                            val telemetry = ControlPayloadCodec.decodeTelemetry(frame.payload)
                            onTelemetryUpdate(telemetry.snapshot)
                        }
                        else -> Unit
                    }
                }
            } catch (t: Throwable) {
                onStatusMessage("Session read loop error: ${t.message}")
            } finally {
                challengeResendJob?.cancel()
                watchdog?.cancel()
                telemetryJob?.cancel()
                runCatching { channel.close() }
                if (currentSessionGen.get() == myGen) {
                    activeSessionAuthenticated = false
                    if (activeChannel === channel) {
                        activeChannel = null
                    }
                    onReleaseAllInputs()
                    if (running.get() && !explicitStreamStop) {
                        if (wasStreaming || stateMachine.state == ConnectionState.RECONNECTING) {
                            onReconnecting("Host connection interrupted on ${server.mode.displayLabel}; waiting for reconnect...")
                            val graceMs = heartbeatConfig.timeoutMs * heartbeatConfig.maxReconnectAttempts.coerceAtLeast(1)
                            reconnectGraceJob = scope.launch {
                                delay(graceMs)
                                if (running.get() && currentSessionGen.get() == myGen && !activeSessionAuthenticated) {
                                    onDisconnectOrTimeout("Reconnect timed out on ${server.mode.displayLabel}")
                                }
                            }
                        } else {
                            onStatusMessage("Client disconnected before streaming on ${server.mode.displayLabel}")
                        }
                    }
                }
            }
        }
    }

    private fun deriveQualityPreset(maxWidth: Int, maxHeight: Int, targetFps: Int): StreamQualityPreset {
        return when {
            maxWidth <= 1280 && maxHeight <= 720 -> StreamQualityPreset.HD_60
            targetFps >= 120 -> StreamQualityPreset.FHD_120
            targetFps >= 90 -> StreamQualityPreset.FHD_90
            else -> StreamQualityPreset.FHD_60
        }
    }

    private fun alignEven(value: Int): Int {
        val even = value and 1.inv()
        return if (even >= 2) even else 2
    }

    private fun nextControlFrame(opcode: PortalOpcode, payload: ByteArray): PortalFrame {
        return PortalFrame(
            opcode = opcode,
            channel = PortalChannel.CONTROL,
            flags = PortalProtocol.FLAG_RELIABLE,
            sequence = seqCounter.incrementAndGet(),
            frameId = 0,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = System.nanoTime() / 1_000L,
            payload = payload
        )
    }
}
