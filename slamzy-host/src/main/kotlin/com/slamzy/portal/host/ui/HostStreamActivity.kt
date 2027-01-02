package com.slamzy.portal.host.ui

import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.input.InputProtocol
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.protocol.NodeActionPayload
import com.slamzy.portal.core.protocol.NodeActionType
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.session.ConnectionState
import com.slamzy.portal.core.session.TelemetrySnapshot
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.host.R
import com.slamzy.portal.host.databinding.ActivityHostStreamBinding
import com.slamzy.portal.host.display.AudioOutputPlayer
import com.slamzy.portal.host.display.VideoDecoderSurfaceController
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
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class HostStreamActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityHostStreamBinding
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var streamLoopJob: Job? = null
    private var heartbeatJob: Job? = null
    private var telemetryJob: Job? = null
    private var inputWriterJob: Job? = null

    private val videoDecoder = VideoDecoderSurfaceController()
    private val audioPlayer = AudioOutputPlayer()

    private var orchestrator: HostTransportOrchestrator? = null
    private val tearingDown = AtomicBoolean(false)
    private val lastInboundMs = AtomicLong(System.currentTimeMillis())
    private val inboundMediaBytes = AtomicLong(0L)
    private val streamWidthPx = AtomicInteger(1920)
    private val streamHeightPx = AtomicInteger(1080)
    private var hudCollapsed = true

    private data class QueuedInput(val frame: PortalFrame, val critical: Boolean)
    private val motionInputChannel = Channel<PortalFrame>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val criticalInputChannel = Channel<PortalFrame>(capacity = Channel.UNLIMITED)
    private val pendingOrderQueue = ArrayDeque<QueuedInput>()
    private val queueLock = Any()
    private val writerSignal = Channel<Unit>(capacity = Channel.CONFLATED)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHostStreamBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enableImmersiveFullscreen()

        orchestrator = HostSessionBridge.orchestrator
        val activeChannel = orchestrator?.activeChannel
        if (orchestrator == null || activeChannel == null) {
            finish()
            return
        }

        val negotiated = HostSessionBridge.negotiationResult
        val streamW = negotiated?.streamWidth ?: 1920
        val streamH = negotiated?.streamHeight ?: 1080
        applyStreamDimensions(streamW, streamH)

        videoDecoder.onResolutionChanged = { w, h ->
            runOnUiThread {
                applyStreamDimensions(w, h)
            }
        }
        videoDecoder.onRequestKeyframe = {
            activityScope.launch(Dispatchers.IO) {
                orchestrator?.requestKeyframe()
            }
        }
        videoDecoder.onDecoderError = { errMsg ->
            HostSessionBridge.emitLog("Decoder: $errMsg")
            runOnUiThread {
                binding.tvInWindowTelemetry.text = "Decoder: $errMsg"
            }
        }

        binding.streamSurfaceView.holder.addCallback(this)

        val audioEnabled = HostSessionBridge.currentSettings.audioEnabled &&
            (negotiated?.audioEnabled ?: true)
        runCatching {
            audioPlayer.start(audioEnabled)
        }.onFailure { err ->
            HostSessionBridge.emitLog("Audio playback disabled: ${err.message}")
        }

        setupHudInteractions()
        setupFullscreenGestureIsolation()
        updateWifiBadgeVisibility()
        startInputWriterLoop()
        wireInputCallbacks()

        startStreamReceiveLoop()
        startHeartbeatLoop()
        startTelemetryLoop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enableImmersiveFullscreen()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val negotiated = HostSessionBridge.negotiationResult
        val codec = negotiated?.codec ?: VideoCodec.H264
        val width = streamWidthPx.get()
        val height = streamHeightPx.get()
        videoDecoder.attachSurface(holder.surface, codec, width, height)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        val negotiated = HostSessionBridge.negotiationResult
        videoDecoder.updateStreamFormat(
            negotiated?.codec ?: VideoCodec.H264,
            streamWidthPx.get(),
            streamHeightPx.get()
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
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun applyStreamDimensions(widthPx: Int, heightPx: Int) {
        val safeW = widthPx.coerceAtLeast(1)
        val safeH = heightPx.coerceAtLeast(1)
        streamWidthPx.set(safeW)
        streamHeightPx.set(safeH)
        val targetOrientation = if (safeH > safeW) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (requestedOrientation != targetOrientation) {
            requestedOrientation = targetOrientation
        }
        binding.streamSurfaceView.updateStreamDimensions(safeW, safeH)
        binding.hostInputCaptureView.updateStreamDimensions(safeW, safeH)
    }

    private fun onNegotiatedConfigUpdated(result: DisplayNegotiationResult) {
        HostSessionBridge.negotiationResult = result
        HostSessionBridge.activeConfig = HostSessionBridge.activeConfig?.copy(
            streamSettings = HostSessionBridge.currentSettings
        )
        runOnUiThread {
            applyStreamDimensions(result.streamWidth, result.streamHeight)
            videoDecoder.updateStreamFormat(result.codec, result.streamWidth, result.streamHeight)
            audioPlayer.setEnabled(result.audioEnabled)
            updateWifiBadgeVisibility()
        }
    }

    private fun updateWifiBadgeVisibility() {
        val isWifi = orchestrator?.activeMode == TransportMode.WIFI_NSD
        binding.tvHudWifiBadge.visibility = if (isWifi) View.VISIBLE else View.GONE
    }

    private fun setupFullscreenGestureIsolation() {
        // Forward Host Back button/gesture to the Compute device instead of minimizing Host;
        // the user exits fullscreen explicitly via the red Exit button in the HUD menu.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                sendRemoteSystemKey(KeyEvent.KEYCODE_BACK)
            }
        })

        // Exclude left/right edge bands from Host system back gestures (API 29+, capped to 180dp per edge)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            binding.hostInputCaptureView.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                val w = view.width
                val h = view.height
                if (w > 0 && h > 0) {
                    val density = resources.displayMetrics.density
                    val edgeWidth = (36 * density).toInt().coerceAtMost(w / 4)
                    val bandHeight = (180 * density).toInt().coerceAtMost(h)
                    val top = ((h - bandHeight) / 2).coerceAtLeast(0)
                    val bottom = (top + bandHeight).coerceAtMost(h)
                    view.systemGestureExclusionRects = listOf(
                        Rect(0, top, edgeWidth, bottom),
                        Rect(w - edgeWidth, top, w, bottom)
                    )
                }
            }
        }
    }

    private fun setHudExpanded(expanded: Boolean) {
        hudCollapsed = !expanded
        binding.hudExpandedPanel.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.tvHudExpandArrow.text = getString(
            if (expanded) R.string.hud_menu_close else R.string.hud_menu_open
        )
    }

    private fun sendRemoteSystemKey(keyCode: Int) {
        val now = System.currentTimeMillis()
        enqueueInputFrame(
            opcode = PortalOpcode.INPUT_KEY_EVENT,
            payload = InputProtocol.encodeKey(
                KeyInputPacket(
                    keyCode = keyCode,
                    scanCode = 0,
                    isDown = true,
                    metaState = 0,
                    eventTimeMs = now
                )
            ),
            critical = true
        )
        enqueueInputFrame(
            opcode = PortalOpcode.INPUT_KEY_EVENT,
            payload = InputProtocol.encodeKey(
                KeyInputPacket(
                    keyCode = keyCode,
                    scanCode = 0,
                    isDown = false,
                    metaState = 0,
                    eventTimeMs = now + 20L
                )
            ),
            critical = true
        )
    }

    private fun setupHudInteractions() {
        setHudExpanded(false)

        binding.hudTopPillRow.setOnClickListener {
            setHudExpanded(hudCollapsed)
        }

        binding.btnHudCollapse.setOnClickListener {
            setHudExpanded(false)
        }

        binding.btnComputeBack.setOnClickListener {
            sendRemoteSystemKey(KeyEvent.KEYCODE_BACK)
        }

        binding.btnComputeHome.setOnClickListener {
            sendRemoteSystemKey(KeyEvent.KEYCODE_HOME)
        }

        binding.btnComputeRecents.setOnClickListener {
            sendRemoteSystemKey(KeyEvent.KEYCODE_APP_SWITCH)
        }

        binding.btnComputeShade.setOnClickListener {
            setHudExpanded(false)
            activityScope.launch(Dispatchers.IO) {
                orchestrator?.sendNodeAction(NodeActionPayload(NodeActionType.EXPAND_NOTIFICATIONS))
            }
        }

        binding.btnStreamDisconnect.setOnClickListener {
            requestDisconnectAndFinish("User pressed Exit")
        }

        binding.btnHudSettings.setOnClickListener {
            if (isFinishing || isDestroyed) return@setOnClickListener
            if (supportFragmentManager.findFragmentByTag("node_settings") != null) return@setOnClickListener
            setHudExpanded(false)
            val sheet = NodeSettingsBottomSheet().apply {
                onApplySettings = { updated ->
                    activityScope.launch(Dispatchers.IO) {
                        orchestrator?.sendStreamConfigUpdate(updated)
                        withContext(Dispatchers.Main) {
                            audioPlayer.setEnabled(updated.audioEnabled)
                        }
                    }
                }
                onNodeAction = { action ->
                    activityScope.launch(Dispatchers.IO) {
                        orchestrator?.sendNodeAction(action)
                    }
                }
            }
            runCatching { sheet.show(supportFragmentManager, "node_settings") }
        }
    }

    private fun wireInputCallbacks() {
        binding.hostInputCaptureView.onTouchPacket = { packet ->
            val critical = packet.action != TouchAction.MOVE
            enqueueInputFrame(
                opcode = PortalOpcode.INPUT_TOUCH_EVENT,
                payload = InputProtocol.encodeTouch(packet),
                critical = critical
            )
        }
        binding.hostInputCaptureView.onKeyPacket = { packet ->
            enqueueInputFrame(
                opcode = PortalOpcode.INPUT_KEY_EVENT,
                payload = InputProtocol.encodeKey(packet),
                critical = true
            )
        }
        binding.hostInputCaptureView.onGamepadPacket = { packet ->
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
        val bundle = binding.hostInputCaptureView.releaseAllActiveInputs()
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
                    onTelemetry = { _ ->
                        // Host's own 500ms telemetry loop is the single authoritative real-time HUD source
                        // (avoids alternating Node encoder vs Host decoder readings).
                    },
                    onStreamStopped = { reason ->
                        activityScope.launch(Dispatchers.Main) {
                            requestDisconnectAndFinish("Node stopped stream: $reason")
                        }
                    },
                    onErrorNotice = { code, message ->
                        activityScope.launch(Dispatchers.Main) {
                            binding.tvInWindowTelemetry.text = "Error [$code]: $message"
                        }
                    },
                    onDisplayConfigUpdated = { updatedResult ->
                        onNegotiatedConfigUpdated(updatedResult)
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
                        binding.tvInWindowTelemetry.text =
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
                delay(500L)
                val now = System.currentTimeMillis()
                val elapsedSec = ((now - lastSampleMs).coerceAtLeast(100L)) / 1000f
                lastSampleMs = now
                val bytes = inboundMediaBytes.getAndSet(0L)
                val bitrateMbps = (bytes * 8f) / (elapsedSec * 1_000_000f)

                val snapshot = TelemetrySnapshot(
                    fps = videoDecoder.liveFps(),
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
        updateWifiBadgeVisibility()
        val netMs = snapshot.estimatedLatencyMs.coerceAtLeast(0)
        val decMs = videoDecoder.measuredDecodeMs.coerceAtLeast(0)
        val totalPipelineMs = netMs + decMs
        binding.tvInWindowTelemetry.text = if (hudCollapsed) {
            String.format(
                Locale.US,
                "%.0f FPS · %dms (net %d+dec %d)",
                snapshot.fps,
                totalPipelineMs,
                netMs,
                decMs
            )
        } else {
            String.format(
                Locale.US,
                "%.0f FPS · %dms (net %d+dec %d) · %.1f Mbps · %s · %dx%d",
                snapshot.fps,
                totalPipelineMs,
                netMs,
                decMs,
                snapshot.bitrateMbps,
                snapshot.transportMode.name,
                snapshot.widthPx,
                snapshot.heightPx
            )
        }
    }

    private fun requestDisconnectAndFinish(reason: String) {
        if (!tearingDown.compareAndSet(false, true)) return
        val orch = orchestrator
        val bundle = binding.hostInputCaptureView.releaseAllActiveInputs()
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
    }
}
