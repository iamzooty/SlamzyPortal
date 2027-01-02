package com.slamzy.portal.node.transport

import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.DisplayNegotiator
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.NodeDisplayCapabilities
import com.slamzy.portal.core.display.StreamSettings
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
import com.slamzy.portal.core.protocol.NodeActionPayload
import com.slamzy.portal.core.protocol.NodeCapabilitiesPayload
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
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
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
    val name: String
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
        const val MAX_AOA_WRITE_BYTES = 16000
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
    private val servers: List<NodeTransportServer>,
    private val sessionAuth: SessionAuth,
    private val deviceId: String,
    private val nodeCapabilitiesProvider: () -> NodeDisplayCapabilities,
    private val onNegotiatedStreamStart: (DisplayNegotiationResult, StreamSettings) -> DisplayNegotiationResult,
    private val onNegotiatedStreamUpdate: (DisplayNegotiationResult, StreamSettings) -> DisplayNegotiationResult,
    private val onNegotiatedStreamStop: (String) -> Unit,
    private val onNodeAction: (NodeActionPayload) -> Unit = {},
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
    private val promotionLock = Any()

    private val mediaQueueLock = Any()
    private val pendingMediaFrames = ArrayDeque<PortalFrame>()
    private val mediaSignal = Channel<Unit>(capacity = Channel.CONFLATED)

    @Volatile
    private var activeChannel: TransportChannel? = null

    @Volatile
    private var activeSessionAuthenticated = false

    @Volatile
    private var activeStreaming = false

    @Volatile
    private var activeAudioEnabled = false

    @Volatile
    private var currentNegotiation: DisplayNegotiationResult? = null

    @Volatile
    private var lastHostProfile: DisplayProfile? = null

    @Volatile
    private var lastStreamSettings: StreamSettings = StreamSettings()

    @Volatile
    private var currentSessionJob: Job? = null

    @Volatile
    private var reconnectGraceJob: Job? = null

    @Volatile
    private var mediaWriterJob: Job? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        mediaWriterJob = scope.launch {
            while (isActive && running.get()) {
                val next = synchronized(mediaQueueLock) {
                    if (pendingMediaFrames.isEmpty()) null else pendingMediaFrames.removeFirst()
                }
                if (next == null) {
                    mediaSignal.receiveCatching().getOrNull() ?: break
                    continue
                }
                val ch = activeChannel
                if (ch != null && activeSessionAuthenticated && ch.isConnected) {
                    ch.sendFrame(next)
                }
            }
        }
        for (server in servers) {
            server.start(
                onClientConnected = { channel ->
                    handleNewClient(channel)
                },
                onError = { err ->
                    if (running.get()) {
                        onStatusMessage("Transport error (${server.name}): ${err.message}")
                    }
                }
            )
        }
    }

    fun sendMediaFrame(frame: PortalFrame) {
        val channel = activeChannel ?: return
        if (!activeSessionAuthenticated || !channel.isConnected) return
        queuedMediaFrames.incrementAndGet()
        val isVideo = frame.opcode == PortalOpcode.VIDEO_NAL_UNIT
        val isConfig = (frame.flags.toInt() and PortalProtocol.FLAG_CODEC_CONFIG.toInt()) != 0
        val isKeyframe = (frame.flags.toInt() and PortalProtocol.FLAG_KEYFRAME.toInt()) != 0
        val maxVideoQueue = if (channel.mode == TransportMode.WIFI_NSD) 4 else 6

        synchronized(mediaQueueLock) {
            if (isVideo) {
                if (isKeyframe && !isConfig) {
                    // Fresh keyframe supersedes any queued stale non-config video frames immediately
                    val iter = pendingMediaFrames.iterator()
                    while (iter.hasNext()) {
                        val queued = iter.next()
                        val queuedConfig =
                            (queued.flags.toInt() and PortalProtocol.FLAG_CODEC_CONFIG.toInt()) != 0
                        if (queued.opcode == PortalOpcode.VIDEO_NAL_UNIT && !queuedConfig) {
                            iter.remove()
                            droppedMediaFrames.incrementAndGet()
                        }
                    }
                } else if (!isConfig) {
                    // Bound queued video frames tightly to prevent latency pileup on Wi-Fi/USB
                    var videoCount = pendingMediaFrames.count { it.opcode == PortalOpcode.VIDEO_NAL_UNIT }
                    if (videoCount >= maxVideoQueue) {
                        val iter = pendingMediaFrames.iterator()
                        while (iter.hasNext() && videoCount >= maxVideoQueue) {
                            val queued = iter.next()
                            val queuedProtected =
                                (queued.flags.toInt() and (PortalProtocol.FLAG_CODEC_CONFIG.toInt() or PortalProtocol.FLAG_KEYFRAME.toInt())) != 0
                            if (queued.opcode == PortalOpcode.VIDEO_NAL_UNIT && !queuedProtected) {
                                iter.remove()
                                videoCount--
                                droppedMediaFrames.incrementAndGet()
                            }
                        }
                        if (videoCount >= maxVideoQueue) {
                            // Queue still full with protected frames; drop incoming P-frame cleanly
                            droppedMediaFrames.incrementAndGet()
                            return
                        }
                    }
                }
            } else if (pendingMediaFrames.size > 32) {
                // Keep audio bounded too
                val iter = pendingMediaFrames.iterator()
                while (iter.hasNext() && pendingMediaFrames.size > 24) {
                    if (iter.next().opcode == PortalOpcode.AUDIO_PCM_FRAME) {
                        iter.remove()
                        droppedMediaFrames.incrementAndGet()
                    }
                }
            }
            pendingMediaFrames.addLast(frame)
        }
        mediaSignal.trySend(Unit)
    }

    fun notifyNodeDisplayChanged() {
        val channel = activeChannel ?: return
        if (!running.get() || !activeSessionAuthenticated || !activeStreaming || !channel.isConnected) {
            return
        }
        scope.launch {
            val hostProfile = lastHostProfile ?: return@launch
            val settings = lastStreamSettings
            val nodeCaps = nodeCapabilitiesProvider()
            val targetNeg = DisplayNegotiator.negotiate(
                hostProfile = hostProfile,
                nodeCaps = nodeCaps,
                settings = settings,
                isWifiTransport = (channel.mode == TransportMode.WIFI_NSD)
            )
            val actualNeg = onNegotiatedStreamUpdate(targetNeg, settings)
            currentNegotiation = actualNeg
            activeAudioEnabled = actualNeg.audioEnabled
            channel.sendFrame(
                nextControlFrame(
                    PortalOpcode.DISPLAY_CONFIG_ACK,
                    ControlPayloadCodec.encodeDisplayConfigAck(DisplayConfigAckPayload(actualNeg))
                )
            )
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        activeSessionAuthenticated = false
        activeStreaming = false
        reconnectGraceJob?.cancel()
        reconnectGraceJob = null
        currentSessionJob?.cancel()
        currentSessionJob = null
        mediaWriterJob?.cancel()
        mediaWriterJob = null
        synchronized(mediaQueueLock) { pendingMediaFrames.clear() }
        mediaSignal.close()
        val ch = activeChannel
        activeChannel = null
        if (ch != null) {
            scope.launch { runCatching { ch.close() } }
        }
        for (server in servers) {
            runCatching { server.stop() }
        }
        scope.cancel()
    }

    private fun handleNewClient(channel: TransportChannel) {
        if (!running.get()) {
            scope.launch { runCatching { channel.close() } }
            return
        }

        val channelMode = channel.mode
        scope.launch {
            val stateMachine = HeartbeatReconnectStateMachine(heartbeatConfig)
            stateMachine.transitionTo(ConnectionState.AUTHENTICATING)
            var explicitStreamStop = false
            var wasStreaming = false
            var watchdog: Job? = null
            var telemetryJob: Job? = null
            var challengeResendJob: Job? = null
            var myGen = -1L

            try {
                // Authenticate this channel BEFORE preempting any active authenticated stream,
                // so stray TCP discovery probes or failed HMACs never disturb a live session.
                val challenge: AuthChallengePayload = sessionAuth.createChallenge(deviceId, channelMode)
                val challengePayload = ControlPayloadCodec.encodeAuthChallenge(challenge)
                onStatusMessage("Sending AUTH_CHALLENGE on ${channelMode.displayLabel}...")
                if (!channel.sendFrame(nextControlFrame(PortalOpcode.AUTH_CHALLENGE, challengePayload))) {
                    onStatusMessage("Failed to write initial AUTH_CHALLENGE on ${channelMode.displayLabel}")
                    return@launch
                }

                var authenticatedThisChannel = false
                if (channelMode == TransportMode.USB_AOA) {
                    challengeResendJob = launch {
                        var attempts = 1
                        while (isActive && channel.isConnected && !authenticatedThisChannel && attempts < 15) {
                            delay(1200L)
                            if (authenticatedThisChannel || !channel.isConnected) break
                            attempts++
                            val ok = channel.sendFrame(
                                nextControlFrame(PortalOpcode.AUTH_CHALLENGE, challengePayload)
                            )
                            if (!ok) break
                        }
                    }
                }

                var authResponseDeviceName = "Host"
                while (isActive && channel.isConnected && !authenticatedThisChannel) {
                    val frame = channel.receiveFrame() ?: return@launch
                    if (frame.opcode != PortalOpcode.AUTH_RESPONSE) {
                        channel.sendFrame(
                            nextControlFrame(
                                PortalOpcode.ERROR_NOTICE,
                                ControlPayloadCodec.encodeErrorNotice(
                                    ErrorNoticePayload("UNAUTHENTICATED", "Authenticate before sending ${frame.opcode}")
                                )
                            )
                        )
                        return@launch
                    }

                    val response = runCatching {
                        ControlPayloadCodec.decodeAuthResponse(frame.payload)
                    }.getOrNull()
                    val valid = response != null && sessionAuth.verifyResponse(challenge, response)
                    if (!valid) {
                        channel.sendFrame(
                            nextControlFrame(
                                PortalOpcode.AUTH_RESULT,
                                ControlPayloadCodec.encodeAuthResult(
                                    AuthResultPayload(
                                        accepted = false,
                                        sessionId = "",
                                        reason = "Invalid HMAC response"
                                    )
                                )
                            )
                        )
                        onStatusMessage("Rejected unauthenticated client on ${channelMode.displayLabel}")
                        return@launch
                    }
                    authResponseDeviceName = response?.deviceName ?: "Host"
                    authenticatedThisChannel = true
                }

                if (!authenticatedThisChannel || !running.get()) {
                    return@launch
                }
                challengeResendJob?.cancelAndJoin()
                challengeResendJob = null

                // Promote this authenticated channel as the single active session, preempting any prior session cleanly.
                val currentJob = coroutineContext[Job]
                synchronized(promotionLock) {
                    reconnectGraceJob?.cancel()
                    reconnectGraceJob = null

                    val prevJob = currentSessionJob
                    val prevChannel = activeChannel
                    val wasPrevStreaming = activeStreaming

                    if (prevJob != null && prevJob !== currentJob) {
                        prevJob.cancel()
                    }
                    if (prevChannel != null && prevChannel !== channel) {
                        scope.launch { runCatching { prevChannel.close() } }
                    }
                    if (wasPrevStreaming) {
                        activeStreaming = false
                        onReleaseAllInputs()
                        onNegotiatedStreamStop("Preempted by new session on ${channelMode.displayLabel}")
                    }

                    synchronized(mediaQueueLock) {
                        pendingMediaFrames.clear()
                    }

                    myGen = currentSessionGen.incrementAndGet()
                    currentSessionJob = currentJob
                    activeChannel = channel
                    activeSessionAuthenticated = true
                    activeAudioEnabled = false
                    currentNegotiation = null
                    queuedMediaFrames.set(0L)
                    droppedMediaFrames.set(0L)
                }

                val sessionId = UUID.randomUUID().toString()
                channel.sendFrame(
                    nextControlFrame(
                        PortalOpcode.AUTH_RESULT,
                        ControlPayloadCodec.encodeAuthResult(
                            AuthResultPayload(
                                accepted = true,
                                sessionId = sessionId,
                                reason = "Authenticated (${channelMode.displayLabel})"
                            )
                        )
                    )
                )
                stateMachine.transitionTo(ConnectionState.NEGOTIATING)
                onStatusMessage("Authenticated Host ($authResponseDeviceName) via ${channelMode.displayLabel}")

                // Immediately emit NODE_CAPABILITIES after AUTH_RESULT(accepted=true)
                val initialCaps = nodeCapabilitiesProvider()
                channel.sendFrame(
                    nextControlFrame(
                        PortalOpcode.NODE_CAPABILITIES,
                        ControlPayloadCodec.encodeNodeCapabilities(NodeCapabilitiesPayload(initialCaps))
                    )
                )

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
                            transportMode = channelMode,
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

                while (isActive && channel.isConnected && currentSessionGen.get() == myGen) {
                    val frame = channel.receiveFrame() ?: break
                    lastInboundMs = System.currentTimeMillis()

                    when (frame.opcode) {
                        PortalOpcode.DISPLAY_PROFILE -> {
                            val profilePayload = ControlPayloadCodec.decodeDisplayProfile(frame.payload)
                            lastHostProfile = profilePayload.profile
                            lastStreamSettings = profilePayload.settings
                            val nodeCaps = nodeCapabilitiesProvider()
                            val negotiation = DisplayNegotiator.negotiate(
                                hostProfile = profilePayload.profile,
                                nodeCaps = nodeCaps,
                                settings = profilePayload.settings,
                                isWifiTransport = (channelMode == TransportMode.WIFI_NSD)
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
                            lastStreamSettings = start.settings
                            val nodeCaps = nodeCapabilitiesProvider()
                            val hostProfile = lastHostProfile ?: DisplayProfile(
                                widthPx = nodeCaps.nativeWidthPx,
                                heightPx = nodeCaps.nativeHeightPx,
                                densityDpi = nodeCaps.densityDpi,
                                maxRefreshRateHz = if (start.settings.fpsLimit > 0) start.settings.fpsLimit else 60,
                                supportedCodecs = nodeCaps.supportedCodecs.ifEmpty { setOf(VideoCodec.H264) },
                                maxDecodeWidth = 1920,
                                maxDecodeHeight = 1080,
                                maxDecodeFps = if (start.settings.fpsLimit > 0) start.settings.fpsLimit else 60
                            )
                            val targetNeg = DisplayNegotiator.negotiate(
                                hostProfile = hostProfile,
                                nodeCaps = nodeCaps,
                                settings = start.settings,
                                isWifiTransport = (channelMode == TransportMode.WIFI_NSD)
                            )
                            queuedMediaFrames.set(0L)
                            droppedMediaFrames.set(0L)
                            val actualNeg = onNegotiatedStreamStart(targetNeg, start.settings)
                            currentNegotiation = actualNeg
                            activeAudioEnabled = actualNeg.audioEnabled
                            activeStreaming = true
                            wasStreaming = true
                            stateMachine.transitionTo(ConnectionState.STREAMING)
                            if (actualNeg != targetNeg) {
                                channel.sendFrame(
                                    nextControlFrame(
                                        PortalOpcode.DISPLAY_CONFIG_ACK,
                                        ControlPayloadCodec.encodeDisplayConfigAck(DisplayConfigAckPayload(actualNeg))
                                    )
                                )
                            }
                        }
                        PortalOpcode.STREAM_CONFIG_UPDATE -> {
                            val update = ControlPayloadCodec.decodeStreamConfigUpdate(frame.payload)
                            lastStreamSettings = update.settings
                            val nodeCaps = nodeCapabilitiesProvider()
                            val hostProfile = lastHostProfile ?: DisplayProfile(
                                widthPx = nodeCaps.nativeWidthPx,
                                heightPx = nodeCaps.nativeHeightPx,
                                densityDpi = nodeCaps.densityDpi,
                                maxRefreshRateHz = if (update.settings.fpsLimit > 0) update.settings.fpsLimit else 60,
                                supportedCodecs = nodeCaps.supportedCodecs.ifEmpty { setOf(VideoCodec.H264) },
                                maxDecodeWidth = 1920,
                                maxDecodeHeight = 1080,
                                maxDecodeFps = if (update.settings.fpsLimit > 0) update.settings.fpsLimit else 60
                            )
                            val targetNeg = DisplayNegotiator.negotiate(
                                hostProfile = hostProfile,
                                nodeCaps = nodeCaps,
                                settings = update.settings,
                                isWifiTransport = (channelMode == TransportMode.WIFI_NSD)
                            )
                            val actualNeg = onNegotiatedStreamUpdate(targetNeg, update.settings)
                            currentNegotiation = actualNeg
                            activeAudioEnabled = actualNeg.audioEnabled
                            channel.sendFrame(
                                nextControlFrame(
                                    PortalOpcode.DISPLAY_CONFIG_ACK,
                                    ControlPayloadCodec.encodeDisplayConfigAck(DisplayConfigAckPayload(actualNeg))
                                )
                            )
                        }
                        PortalOpcode.STREAM_STOP -> {
                            val stopPayload = ControlPayloadCodec.decodeStreamStop(frame.payload)
                            explicitStreamStop = true
                            activeStreaming = false
                            stateMachine.transitionTo(ConnectionState.DISCONNECTED)
                            onReleaseAllInputs()
                            onNegotiatedStreamStop(stopPayload.reason)
                            break
                        }
                        PortalOpcode.NODE_ACTION -> {
                            val actionPayload = ControlPayloadCodec.decodeNodeAction(frame.payload)
                            onNodeAction(actionPayload)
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
                onStatusMessage("Session read loop error (${channelMode.displayLabel}): ${t.message}")
            } finally {
                challengeResendJob?.cancel()
                watchdog?.cancel()
                telemetryJob?.cancel()
                runCatching { channel.close() }
                if (myGen >= 0L && currentSessionGen.get() == myGen) {
                    activeSessionAuthenticated = false
                    activeStreaming = false
                    if (activeChannel === channel) {
                        activeChannel = null
                    }
                    onReleaseAllInputs()
                    if (running.get() && !explicitStreamStop) {
                        if (wasStreaming || stateMachine.state == ConnectionState.RECONNECTING) {
                            onReconnecting("Host connection interrupted on ${channelMode.displayLabel}; waiting for reconnect...")
                            val graceMs = heartbeatConfig.timeoutMs * heartbeatConfig.maxReconnectAttempts.coerceAtLeast(1)
                            reconnectGraceJob = scope.launch {
                                delay(graceMs)
                                if (running.get() && currentSessionGen.get() == myGen && !activeSessionAuthenticated) {
                                    onDisconnectOrTimeout("Reconnect timed out on ${channelMode.displayLabel}")
                                }
                            }
                        } else {
                            onStatusMessage("Client disconnected before streaming on ${channelMode.displayLabel}")
                        }
                    }
                }
            }
        }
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
