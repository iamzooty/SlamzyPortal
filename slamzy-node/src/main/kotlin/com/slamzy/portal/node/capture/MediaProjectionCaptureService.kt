package com.slamzy.portal.node.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.session.SessionRestoreModel
import com.slamzy.portal.core.session.TelemetrySnapshot
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.node.R
import com.slamzy.portal.node.root.DeviceController
import com.slamzy.portal.node.root.DisplayController
import com.slamzy.portal.node.root.InputInjector
import com.slamzy.portal.node.root.RootManager
import com.slamzy.portal.node.transport.EncoderStatsSample
import com.slamzy.portal.node.transport.NodeSessionCoordinator
import com.slamzy.portal.node.transport.NodeTransportServer
import com.slamzy.portal.node.transport.UsbAdbServerTransport
import com.slamzy.portal.node.transport.UsbAoaGadgetTransport
import com.slamzy.portal.node.transport.UsbEthernetTransport
import com.slamzy.portal.node.transport.WifiNsdServerTransport
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class MediaProjectionCaptureService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): MediaProjectionCaptureService = this@MediaProjectionCaptureService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val restoreModel = SessionRestoreModel()
    private val rootManager = RootManager()
    private val inputInjector by lazy {
        InputInjector(rootManager = rootManager, restoreModel = restoreModel, appFilesDir = filesDir)
    }
    private val displayController by lazy {
        DisplayController(rootManager = rootManager, restoreModel = restoreModel)
    }
    private val deviceController by lazy {
        DeviceController(
            rootManager = rootManager,
            displayController = displayController,
            inputInjector = inputInjector,
            restoreModel = restoreModel
        )
    }
    private val projectionGuard = ProjectionSessionGuard(restoreModel)

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoPipeline: VideoEncoderPipeline? = null
    private var audioPipeline: AudioCapturePipeline? = null
    private var transportServer: NodeTransportServer? = null
    private var sessionCoordinator: NodeSessionCoordinator? = null

    private var optionAudioEnabled: Boolean = true
    private var optionDisplayScaling: Boolean = true
    private var optionScreenBlank: Boolean = false
    private var optionChargingControl: Boolean = false

    private var telemetryListener: ((TelemetrySnapshot) -> Unit)? = null
    private var statusListener: ((String) -> Unit)? = null
    private var sessionStoppedListener: (() -> Unit)? = null
    private val statusHistoryLock = Any()
    private val statusHistory = ArrayDeque<String>()
    private val stopping = AtomicBoolean(false)

    private val stopBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_STOP_CAPTURE) {
                stopCaptureSession("Stopped from notification")
            }
        }
    }
    private var receiverRegistered = false

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = IntentFilter(ACTION_STOP_CAPTURE)
        ContextCompat.registerReceiver(
            this,
            stopBroadcastReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_STOP_CAPTURE) {
            stopCaptureSession("Stop action received")
            return START_NOT_STICKY
        }

        stopping.set(false)
        // Android 14+ requirement: call startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        // BEFORE calling MediaProjectionManager.getMediaProjection().
        startProjectionForeground()

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val consentTokenId = intent.getStringExtra(EXTRA_CONSENT_TOKEN_ID)
            ?: UUID.randomUUID().toString()
        val transportWireId = intent.getByteExtra(EXTRA_TRANSPORT_MODE, TransportMode.USB_AOA.wireId)
        val transportMode = TransportMode.fromWireId(transportWireId) ?: TransportMode.USB_AOA
        val pairingSecret = intent.getStringExtra(EXTRA_PAIRING_SECRET)
            ?.takeIf { it.isNotBlank() }
            ?: SessionAuth.DEFAULT_USB_PAIRING_TOKEN

        optionAudioEnabled = intent.getBooleanExtra(EXTRA_AUDIO_ENABLED, true)
        optionDisplayScaling = intent.getBooleanExtra(EXTRA_DISPLAY_SCALING, true)
        optionScreenBlank = intent.getBooleanExtra(EXTRA_SCREEN_BLANK, false)
        optionChargingControl = intent.getBooleanExtra(EXTRA_CHARGING_CONTROL, false)

        val consentData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
        }
        // Clear parcelable extra so the consent Intent cannot be cached or reused.
        intent.removeExtra(EXTRA_PROJECTION_DATA)

        if (resultCode != Activity.RESULT_OK || consentData == null) {
            emitStatus("MediaProjection consent missing or denied")
            stopCaptureSession("Missing projection consent")
            return START_NOT_STICKY
        }

        val beginResult = projectionGuard.beginSession(
            consentTokenId = consentTokenId,
            onRelease = { releaseProjectionResources() },
            onSystemStop = {
                emitStatus("MediaProjection stopped by system")
                stopCaptureSession("MediaProjection.Callback.onStop()")
            }
        )
        if (beginResult.isFailure) {
            emitStatus(beginResult.exceptionOrNull()?.message ?: "Projection session guard rejected start")
            stopSelf()
            return START_NOT_STICKY
        }

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            projectionManager.getMediaProjection(resultCode, consentData)
        } catch (t: Throwable) {
            emitStatus("getMediaProjection failed: ${t.message}")
            stopCaptureSession("getMediaProjection failed")
            return START_NOT_STICKY
        }

        if (projection == null) {
            emitStatus("getMediaProjection returned null")
            stopCaptureSession("Null MediaProjection")
            return START_NOT_STICKY
        }

        mediaProjection = projection
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                projectionGuard.onProjectionStoppedBySystem()
            }
        }
        projectionCallback = callback
        projection.registerCallback(callback, mainHandler)
        projectionGuard.markCallbackRegistered()

        startTransportAndCoordinator(transportMode, pairingSecret)
        return START_NOT_STICKY
    }

    fun setListeners(
        onStatus: (String) -> Unit,
        onTelemetry: (TelemetrySnapshot) -> Unit,
        onStopped: () -> Unit
    ) {
        statusListener = onStatus
        telemetryListener = onTelemetry
        sessionStoppedListener = onStopped
        val snapshot = synchronized(statusHistoryLock) { statusHistory.toList() }
        for (line in snapshot) {
            onStatus(line)
        }
    }

    private fun startProjectionForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        projectionGuard.markForegroundStarted()
    }

    private fun startTransportAndCoordinator(mode: TransportMode, pairingSecret: String) {
        val server: NodeTransportServer = when (mode) {
            TransportMode.USB_AOA -> UsbAoaGadgetTransport(this) { msg -> emitStatus(msg) }
            TransportMode.USB_ETHERNET -> UsbEthernetTransport()
            TransportMode.USB_ADB -> UsbAdbServerTransport()
            TransportMode.WIFI_NSD -> WifiNsdServerTransport(this)
        }
        transportServer = server

        val coordinator = NodeSessionCoordinator(
            server = server,
            sessionAuth = SessionAuth(pairingSecret),
            deviceId = Build.MODEL ?: "SlamzyNode",
            allowNodeScaling = optionDisplayScaling,
            onNegotiatedStreamStart = { negotiation, audioRequested ->
                beginMediaPipelines(negotiation, audioRequested && optionAudioEnabled)
            },
            onNegotiatedStreamStop = { reason ->
                emitStatus("Stream stopped by Host: $reason")
                stopCaptureSession("Stream stopped by Host: $reason")
            },
            onTouchInput = { packet -> inputInjector.injectTouch(packet) },
            onKeyInput = { packet -> inputInjector.injectKey(packet) },
            onGamepadInput = { packet -> inputInjector.injectGamepad(packet) },
            onReleaseAllInputs = { inputInjector.releaseAllInputs() },
            onReconnecting = { reason ->
                pauseMediaPipelinesForReconnect(reason)
            },
            onDisconnectOrTimeout = { reason ->
                emitStatus("Session ended: $reason")
                stopCaptureSession(reason)
            },
            onStatusMessage = { msg -> emitStatus(msg) },
            onTelemetryUpdate = { snapshot -> telemetryListener?.invoke(snapshot) },
            encoderStatsProvider = {
                val enc = videoPipeline
                if (enc != null) {
                    EncoderStatsSample(enc.encodedFramesCount, enc.encodedBytesCount)
                } else {
                    EncoderStatsSample(0L, 0L)
                }
            }
        )
        sessionCoordinator = coordinator
        coordinator.start()
        emitStatus("Waiting for Host on ${mode.displayLabel}...")
    }

    private fun pauseMediaPipelinesForReconnect(reason: String) {
        deviceController.markStreamStable(false)
        runCatching { inputInjector.releaseAllInputs() }
        runCatching { deviceController.restoreBrightnessAndBlanking() }
        runCatching { audioPipeline?.stop() }
        audioPipeline = null
        runCatching { virtualDisplay?.setSurface(null) }
        runCatching { videoPipeline?.stop() }
        videoPipeline = null
        emitStatus(reason)
    }

    private fun beginMediaPipelines(negotiation: DisplayNegotiationResult, enableAudio: Boolean) {
        val projection = mediaProjection ?: run {
            emitStatus("Cannot start stream: MediaProjection is null")
            return
        }
        stopEncoderAndAudioOnly()

        try {
            if (optionDisplayScaling && negotiation.applyNodeScaling) {
                runCatching {
                    displayController.applyNegotiatedScaling(negotiation)
                }.onFailure { err ->
                    emitStatus("Display scaling skipped: ${err.message}")
                }
            }

            val width = negotiation.streamWidth
            val height = negotiation.streamHeight
            runCatching {
                inputInjector.start(width, height)
            }.onFailure { err ->
                emitStatus("Input injector unavailable: ${err.message}")
            }

            if (optionChargingControl) {
                runCatching { deviceController.setChargingEnabled(false) }
            }

            val encoder = VideoEncoderPipeline(
                width = width,
                height = height,
                fps = negotiation.targetFps,
                bitrateBps = negotiation.bitrateBps,
                codec = negotiation.codec,
                onEncodedFrame = { frame: PortalFrame ->
                    sessionCoordinator?.sendMediaFrame(frame)
                },
                onStreamStable = {
                    deviceController.markStreamStable(true)
                    if (optionScreenBlank) {
                        val blankRes = deviceController.setScreenBlanked(true)
                        if (blankRes.isSuccess) {
                            emitStatus("Stream stable: Compute screen dimmed/blanked")
                        }
                    }
                },
                onError = { err ->
                    emitStatus("Video encoder error: ${err.message}")
                }
            )
            videoPipeline = encoder

            val surface = encoder.start()
            val actualWidth = encoder.activeWidth
            val actualHeight = encoder.activeHeight
            val densityDpi = resources.displayMetrics.densityDpi.coerceAtLeast(160)

            val existingDisplay = virtualDisplay
            if (existingDisplay != null) {
                existingDisplay.resize(actualWidth, actualHeight, densityDpi)
                existingDisplay.setSurface(surface)
            } else {
                val vdCheck = projectionGuard.markVirtualDisplayCreated()
                if (vdCheck.isFailure) {
                    encoder.stop()
                    emitStatus(vdCheck.exceptionOrNull()?.message ?: "VirtualDisplay guard failed")
                    return
                }
                virtualDisplay = projection.createVirtualDisplay(
                    "SlamzyPortalVirtualDisplay",
                    actualWidth,
                    actualHeight,
                    densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface,
                    null,
                    mainHandler
                )
            }

            if (enableAudio) {
                val audio = AudioCapturePipeline(
                    context = this,
                    mediaProjection = projection,
                    onAudioFrame = { frame -> sessionCoordinator?.sendMediaFrame(frame) },
                    onError = { err -> emitStatus("Audio capture warning: ${err.message}") }
                )
                if (audio.start()) {
                    audioPipeline = audio
                } else {
                    emitStatus("Audio capture unavailable (check RECORD_AUDIO permission)")
                }
            }

            emitStatus("Streaming ${actualWidth}x${actualHeight}@${negotiation.targetFps}fps (${encoder.activeCodec.name})")
        } catch (t: Throwable) {
            emitStatus("Stream pipeline failed: ${t.javaClass.simpleName}: ${t.message}")
            stopEncoderAndAudioOnly()
        }
    }

    private fun stopEncoderAndAudioOnly() {
        deviceController.markStreamStable(false)
        runCatching { audioPipeline?.stop() }
        audioPipeline = null
        runCatching { virtualDisplay?.setSurface(null) }
        runCatching { videoPipeline?.stop() }
        videoPipeline = null
    }

    private fun stopMediaPipelinesOnly() {
        stopEncoderAndAudioOnly()
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
    }

    private fun releaseProjectionResources() {
        stopMediaPipelinesOnly()
        val proj = mediaProjection
        val cb = projectionCallback
        mediaProjection = null
        projectionCallback = null
        if (proj != null) {
            if (cb != null) {
                runCatching { proj.unregisterCallback(cb) }
            }
            runCatching { proj.stop() }
        }
    }

    fun stopCaptureSession(reason: String = "User stopped session") {
        if (!stopping.compareAndSet(false, true)) return
        emitStatus("Restoring Compute device state ($reason)...")
        runCatching { sessionCoordinator?.stop() }
        sessionCoordinator = null
        runCatching { transportServer?.stop() }
        transportServer = null

        deviceController.executeIdempotentRestore {
            projectionGuard.releaseAll()
        }
        projectionGuard.resetForNextConsent()
        sessionStoppedListener?.invoke()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopMediaPipelinesOnly()
        runCatching { sessionCoordinator?.stop() }
        runCatching { transportServer?.stop() }
        deviceController.executeIdempotentRestore {
            projectionGuard.releaseAll()
        }
        if (receiverRegistered) {
            runCatching { unregisterReceiver(stopBroadcastReceiver) }
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun emitStatus(message: String) {
        synchronized(statusHistoryLock) {
            if (statusHistory.size >= 30) {
                statusHistory.removeFirst()
            }
            statusHistory.addLast(message)
        }
        statusListener?.invoke(message)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(ACTION_STOP_CAPTURE).apply {
            setPackage(packageName)
        }
        val stopPendingIntent = PendingIntent.getBroadcast(
            this,
            1001,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.notif_capture_title))
            .setContentText(getString(R.string.notif_capture_text))
            .setOngoing(true)
            .addAction(0, getString(R.string.btn_stop_session), stopPendingIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "slamzy_portal_node_capture"
        const val NOTIFICATION_ID = 38410
        const val ACTION_START_CAPTURE = "com.slamzy.portal.node.action.START_CAPTURE"
        const val ACTION_STOP_CAPTURE = "com.slamzy.portal.node.action.STOP_CAPTURE"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        const val EXTRA_CONSENT_TOKEN_ID = "extra_consent_token_id"
        const val EXTRA_TRANSPORT_MODE = "extra_transport_mode"
        const val EXTRA_PAIRING_SECRET = "extra_pairing_secret"
        const val EXTRA_AUDIO_ENABLED = "extra_audio_enabled"
        const val EXTRA_DISPLAY_SCALING = "extra_display_scaling"
        const val EXTRA_SCREEN_BLANK = "extra_screen_blank"
        const val EXTRA_CHARGING_CONTROL = "extra_charging_control"
    }
}
