package com.slamzy.portal.host.ui

import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.input.InputProtocol
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.session.ConnectionState
import com.slamzy.portal.core.session.TelemetrySnapshot
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.host.R
import com.slamzy.portal.host.display.AudioOutputPlayer
import com.slamzy.portal.host.display.VideoDecoderSurfaceController
import com.slamzy.portal.host.input.HostInputCaptureView
import com.slamzy.portal.host.transport.HostTransportOrchestrator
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
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class HostStreamActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var streamLoopJob: Job? = null
    private var heartbeatJob: Job? = null
    private var telemetryJob: Job? = null
    private var inputWriterJob: Job? = null

    private lateinit var streamSurfaceView: SurfaceView
    private lateinit var hostInputCaptureView: HostInputCaptureView
    private lateinit var tvInWindowTelemetry: TextView
    private lateinit var btnStreamDisconnect: Button

    private val videoDecoder = VideoDecoderSurfaceController()
    private val audioPlayer = AudioOutputPlayer()
    private var floatingHud: HostFloatingTelemetryHud? = null

    private var orchestrator: HostTransportOrchestrator? = null
    private val tearingDown = AtomicBoolean(false)
    private val lastInboundMs = AtomicLong(System.currentTimeMillis())
    private val inboundMediaBytes = AtomicLong(0L)
    private val streamWidthPx = AtomicInteger(1920)
    private val streamHeightPx = AtomicInteger(1080)

    // Ordered outbound input dispatch:
    // - Bounded capacity=64 DROP_OLDEST for continuous motion frames
    // - Unlimited/guaranteed critical queue drained in FIFO coordination by a single writer coroutine
    private data class QueuedInput(val frame: PortalFrame, val critical: Boolean)
    private val motionInputChannel = Channel<PortalFrame>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val criticalInputChannel = Channel<PortalFrame>(capacity = Channel.UNLIMITED)
    private val pendingOrderQueue = ArrayDeque<QueuedInput>()
    private val queueLock = Any()
    private val writerSignal = Channel<Unit>(capacity = Channel.CONFLATED)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_host_stream)
        enableImmersiveFullscreen()

        orchestrator = HostSessionBridge.orchestrator
        val activeChannel = orchestrator?.activeChannel
        if (orchestrator == null || activeChannel == null) {
            finish()
            return
        }

        streamSurfaceView = findViewById(R.id.streamSurfaceView)
        hostInputCaptureView = findViewById(R.id.hostInputCaptureView)
        tvInWindowTelemetry = findViewById(R.id.tvInWindowTelemetry)
        btnStreamDisconnect = findViewById(R.id.btnStreamDisconnect)

        val negotiated = HostSessionBridge.negotiationResult
        val streamW = negotiated?.streamWidth ?: 1920
        val streamH = negotiated?.streamHeight ?: 1080
        streamWidthPx.set(streamW)
        streamHeightPx.set(streamH)
        hostInputCaptureView.setStreamResolution(streamW, streamH)

        videoDecoder.onResolutionChanged = { w, h ->
            streamWidthPx.set(w)
            streamHeightPx.set(h)
            runOnUiThread {
                hostInputCaptureView.setStreamResolution(w, h)
            }
        }

        streamSurfaceView.holder.addCallback(this)

        val audioEnabled = HostSessionBridge.activeConfig?.audioEnabled ?: true
        runCatching {
            audioPlayer.start(audioEnabled)
        }.onFailure { err ->
            HostSessionBridge.emitLog("Audio playback disabled: ${err.message}")
        }

        if (HostSessionBridge.floatingHudEnabled) {
            runCatching {
                floatingHud = HostFloatingTelemetryHud(this) {
                    requestDisconnectAndFinish("Floating HUD disconnect")
                }.also { it.show() }
            }
        }

        videoDecoder.onDecoderError = { errMsg ->
            HostSessionBridge.emitLog("Decoder: $errMsg")
            runOnUiThread {
                tvInWindowTelemetry.text = "Decoder: $errMsg"
            }
        }

        startInputWriterLoop()
        wireInputCallbacks()
        btnStreamDisconnect.setOnClickListener {
            requestDisconnectAndFinish("User pressed Disconnect")
        }

        startStreamReceiveLoop()
        startHeartbeatLoop()
        startTelemetryLoop()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val negotiated = HostSessionBridge.negotiationResult
        val codec = negotiated?.codec ?: VideoCodec.H264
        val width = negotiated?.streamWidth ?: 1920
        val height = negotiated?.streamHeight ?: 1080
        videoDecoder.attachSurface(holder.surface, codec, width, height)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        val negotiated = HostSessionBridge.negotiationResult
        videoDecoder.updateStreamFormat(
            negotiated?.codec ?: VideoCodec.H264,
            negotiated?.streamWidth ?: 1920,
            negotiated?.streamHeight ?: 1080
        )
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        videoDecoder.detachSurface()
    }

    override fun onPause() {
        super.onPause()
        flushInputReleases()
    }

    override fun onDestroy() {
        super.onDestroy()
        teardownResourcesSync()
        activityScope.cancel()
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun wireInputCallbacks() {
        hostInputCaptureView.onTouchPacket = { packet ->
            val critical = packet.action != TouchAction.MOVE
            enqueueInputFrame(
                opcode = PortalOpcode.INPUT_TOUCH_EVENT,
                payload = InputProtocol.encodeTouch(packet),
                critical = critical
            )
        }
        hostInputCaptureView.onKeyPacket = { packet ->
            enqueueInputFrame(
                opcode = PortalOpcode.INPUT_KEY_EVENT,
                payload = InputProtocol.encodeKey(packet),
                critical = true
            )
        }
        hostInputCaptureView.onGamepadPacket = { packet ->
            enqueueInputFrame(
                opcode = PortalOpcode.INPUT_GAMEPAD_EVENT,
                payload = InputProtocol.encodeGamepad(packet),
                critical = packet.buttonsMask != 0
            )
        }
    }

    private fun enqueueInputFrame(opcode: PortalOpcode, payload: ByteArray, critical: Boolean) {
        val orch = orchestrator ?: return
        val flags = if (critical) PortalProtocol.FLAG_RELIABLE else 0.toByte()
        val frame = orch.buildInputFrame(opcode, payload, flags)

        if (critical) {
            criticalInputChannel.trySend(frame)
        } else {
            motionInputChannel.trySend(frame)
        }

        synchronized(queueLock) {
            if (!critical) {
                // Keep non-critical motion backlog bounded to 64 while preserving exact FIFO order
                var nonCriticalCount = pendingOrderQueue.count { !it.critical }
                while (nonCriticalCount >= 64) {
                    val idx = pendingOrderQueue.indexOfFirst { !it.critical }
                    if (idx >= 0) {
                        pendingOrderQueue.removeAt(idx)
                        nonCriticalCount--
                    } else {
                        break
                    }
                }
            }
            pendingOrderQueue.addLast(QueuedInput(frame, critical))
        }
        writerSignal.trySend(Unit)
    }

    private fun startInputWriterLoop() {
        inputWriterJob = activityScope.launch(Dispatchers.IO) {
            while (isActive && !tearingDown.get()) {
                writerSignal.receiveCatching()
                while (isActive && !tearingDown.get()) {
                    val next = synchronized(queueLock) {
                        if (pendingOrderQueue.isEmpty()) null else pendingOrderQueue.removeFirst()
                    } ?: break

                    // Drain auxiliary tracking channels in lockstep
                    if (next.critical) {
                        criticalInputChannel.tryReceive()
                    } else {
                        motionInputChannel.tryReceive()
                    }

                    orchestrator?.sendPreparedFrame(next.frame)
                }
            }
        }
    }

    private fun flushInputReleases() {
        val bundle = hostInputCaptureView.releaseAllActiveInputs()
        for (touch in bundle.touchReleases) {
            enqueueInputFrame(PortalOpcode.INPUT_TOUCH_EVENT, InputProtocol.encodeTouch(touch), critical = true)
        }
        for (key in bundle.keyReleases) {
            enqueueInputFrame(PortalOpcode.INPUT_KEY_EVENT, InputProtocol.encodeKey(key), critical = true)
        }
        for (gp in bundle.gamepadReleases) {
            enqueueInputFrame(PortalOpcode.INPUT_GAMEPAD_EVENT, InputProtocol.encodeGamepad(gp), critical = true)
        }
        enqueueInputFrame(PortalOpcode.INPUT_RELEASE_ALL, ByteArray(0), critical = true)
    }

    private fun startStreamReceiveLoop() {
        val orch = orchestrator ?: return
        streamLoopJob = activityScope.launch(Dispatchers.IO) {
            while (isActive && !tearingDown.get()) {
                val channel = orch.activeChannel
                if (channel == null || !channel.isConnected) {
                    if (orch.stateMachine.state == ConnectionState.RECONNECTING) {
                        delay(200L)
                        continue
                    }
                    break
                }

                val frame = channel.receiveFrame()
                if (frame == null) {
                    if (orch.stateMachine.state == ConnectionState.RECONNECTING) {
                        delay(200L)
                        continue
                    }
                    break
                }
                lastInboundMs.set(System.currentTimeMillis())

                orch.handleInboundFrame(
                    frame = frame,
                    onVideoFrame = { videoFrame ->
                        inboundMediaBytes.addAndGet(videoFrame.payload.size.toLong())
                        videoDecoder.submitNalUnit(
                            data = videoFrame.payload,
                            timestampUs = videoFrame.timestampUs,
                            flags = videoFrame.flags
                        )
                    },
                    onAudioFrame = { audioFrame ->
                        inboundMediaBytes.addAndGet(audioFrame.payload.size.toLong())
                        audioPlayer.writePcmFrame(
                            pcmBytes = audioFrame.payload,
                            audioTimestampUs = audioFrame.timestampUs,
                            referenceVideoTimestampUs = videoDecoder.latestVideoTimestampUs
                        )
                    },
                    onTelemetry = { snapshot ->
                        val enriched = snapshot.copy(
                            fps = if (videoDecoder.currentMeasuredFps > 0f) {
                                videoDecoder.currentMeasuredFps
                            } else {
                                snapshot.fps
                            },
                            estimatedLatencyMs = if (orch.stateMachine.estimatedRttMs > 0) {
                                orch.stateMachine.estimatedRttMs
                            } else {
                                snapshot.estimatedLatencyMs
                            }
                        )
                        activityScope.launch(Dispatchers.Main) {
                            updateTelemetryUi(enriched)
                        }
                    },
                    onStreamStopped = { reason ->
                        activityScope.launch(Dispatchers.Main) {
                            requestDisconnectAndFinish("Node stopped stream: $reason")
                        }
                    },
                    onErrorNotice = { code, message ->
                        activityScope.launch(Dispatchers.Main) {
                            tvInWindowTelemetry.text = "Error [$code]: $message"
                        }
                    }
                )
            }

            if (!tearingDown.get() && orch.stateMachine.state != ConnectionState.RECONNECTING) {
                withContext(Dispatchers.Main) {
                    requestDisconnectAndFinish("Transport closed")
                }
            }
        }
    }

    private fun startHeartbeatLoop() {
        val orch = orchestrator ?: return
        heartbeatJob = activityScope.launch(Dispatchers.IO) {
            while (isActive && !tearingDown.get()) {
                val now = System.currentTimeMillis()
                val effect = orch.stateMachine.onTick(now, lastInboundMs.get())
                if (effect.releaseInputs) {
                    withContext(Dispatchers.Main) {
                        flushInputReleases()
                    }
                }
                if (effect.newState == ConnectionState.DISCONNECTED || effect.newState == ConnectionState.ERROR) {
                    withContext(Dispatchers.Main) {
                        requestDisconnectAndFinish("Heartbeat timeout")
                    }
                    break
                }
                if (effect.shouldAttemptReconnect) {
                    withContext(Dispatchers.Main) {
                        tvInWindowTelemetry.text =
                            "Reconnecting (${orch.stateMachine.reconnectAttempt})…"
                    }
                    val cfg = HostSessionBridge.activeConfig
                    if (cfg != null) {
                        val reconnected = orch.attemptReconnect(cfg) { event ->
                            WifiNoticeDialogHelper.confirmWifiUsage(
                                activity = this@HostStreamActivity,
                                event = event,
                                onSwitchToUsb = {
                                    requestDisconnectAndFinish("Switched back to USB-C")
                                }
                            )
                        }
                        if (reconnected) {
                            lastInboundMs.set(System.currentTimeMillis())
                        }
                    }
                } else if (effect.shouldSendPing) {
                    orch.sendPing()
                }
                delay(ConnectionConstants.HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private fun startTelemetryLoop() {
        val orch = orchestrator ?: return
        telemetryJob = activityScope.launch(Dispatchers.IO) {
            var lastSampleMs = System.currentTimeMillis()
            while (isActive && !tearingDown.get()) {
                delay(1_000L)
                val now = System.currentTimeMillis()
                val elapsedSec = ((now - lastSampleMs).coerceAtLeast(200L)) / 1000f
                lastSampleMs = now
                val bytes = inboundMediaBytes.getAndSet(0L)
                val bitrateMbps = (bytes * 8f) / (elapsedSec * 1_000_000f)

                val snapshot = TelemetrySnapshot(
                    fps = videoDecoder.currentMeasuredFps,
                    bitrateMbps = bitrateMbps,
                    transportMode = orch.activeMode ?: TransportMode.WIFI_NSD,
                    estimatedLatencyMs = orch.stateMachine.estimatedRttMs,
                    widthPx = streamWidthPx.get(),
                    heightPx = streamHeightPx.get(),
                    packetLossPercent = orch.lossTracker.snapshot().lossRatio * 100f,
                    audioEnabled = audioPlayer.isEnabled
                )
                withContext(Dispatchers.Main) {
                    if (!tearingDown.get()) {
                        updateTelemetryUi(snapshot)
                    }
                }
            }
        }
    }

    private fun updateTelemetryUi(snapshot: TelemetrySnapshot) {
        tvInWindowTelemetry.text = HostFloatingTelemetryHud.formatTelemetryLine(snapshot)
        floatingHud?.update(snapshot)
    }

    private fun requestDisconnectAndFinish(reason: String) {
        if (!tearingDown.compareAndSet(false, true)) return
        val orch = orchestrator
        val bundle = hostInputCaptureView.releaseAllActiveInputs()
        teardownResourcesSync()

        activityScope.launch(Dispatchers.IO) {
            if (orch != null) {
                for (touch in bundle.touchReleases) {
                    orch.sendInputFrame(PortalOpcode.INPUT_TOUCH_EVENT, InputProtocol.encodeTouch(touch))
                }
                for (key in bundle.keyReleases) {
                    orch.sendInputFrame(PortalOpcode.INPUT_KEY_EVENT, InputProtocol.encodeKey(key))
                }
                for (gp in bundle.gamepadReleases) {
                    orch.sendInputFrame(PortalOpcode.INPUT_GAMEPAD_EVENT, InputProtocol.encodeGamepad(gp))
                }
                orch.disconnectGracefully(reason)
            }
            HostSessionBridge.clearSessionState()
            withContext(Dispatchers.Main) {
                if (!isFinishing && !isDestroyed) {
                    finish()
                }
            }
        }
    }

    private fun teardownResourcesSync() {
        inputWriterJob?.cancel()
        streamLoopJob?.cancel()
        heartbeatJob?.cancel()
        telemetryJob?.cancel()
        motionInputChannel.close()
        criticalInputChannel.close()
        writerSignal.close()
        audioPlayer.stop()
        videoDecoder.release()
        floatingHud?.hide()
        floatingHud = null
    }
}
