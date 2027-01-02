package com.slamzy.portal.node.daemon

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.slamzy.portal.core.display.CaptureMode
import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.NodeDisplayCapabilities
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.protocol.NodeActionPayload
import com.slamzy.portal.core.protocol.NodeActionType
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.session.SessionRestoreModel
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.node.capture.AudioCapturePipeline
import com.slamzy.portal.node.capture.HeadlessDisplayCapturer
import com.slamzy.portal.node.capture.HeadlessSessionGuard
import com.slamzy.portal.node.capture.VideoEncoderPipeline
import com.slamzy.portal.node.root.DeviceController
import com.slamzy.portal.node.root.InputInjector
import com.slamzy.portal.node.root.InputManagerGlobalFallback
import com.slamzy.portal.node.root.ProcessRootExecutor
import com.slamzy.portal.node.root.RootManager
import com.slamzy.portal.node.transport.EncoderStatsSample
import com.slamzy.portal.node.transport.NodeAdbTcpTransport
import com.slamzy.portal.node.transport.NodeAoaTransport
import com.slamzy.portal.node.transport.NodeSessionCoordinator
import com.slamzy.portal.node.transport.NodeUnifiedTcpTransport
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch

/**
 * Headless `uid=0` compute daemon launched via `app_process64` by [NodeDaemonService].
 *
 * Initializes Looper + system Context + in-process [HiddenApiBypass], probes MediaTek hardware
 * encoders and `/dev/uinput`, and serves [NodeAoaTransport], [NodeUnifiedTcpTransport], and
 * [NodeAdbTcpTransport] concurrently through [NodeSessionCoordinator].
 */
object SlamzyDaemonMain {

    @JvmStatic
    fun main(args: Array<String>) {
        var nativeLibDirArg: String? = null
        var dataDirArg: String? = null
        for (arg in args) {
            when {
                arg.startsWith("--native-lib-dir=") -> nativeLibDirArg = arg.removePrefix("--native-lib-dir=")
                arg.startsWith("--data-dir=") -> dataDirArg = arg.removePrefix("--data-dir=")
            }
        }

        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }

        val bypassOk = HiddenApiBypass.bypass()
        val systemContext = obtainSystemContextSafely()
        log("SlamzyDaemonMain started (uid=${android.os.Process.myUid()}, hiddenApiBypass=$bypassOk, sysCtx=${systemContext != null})")

        val nativeLibDir = nativeLibDirArg?.let(::File)
        val dataDir = dataDirArg?.let(::File)

        val rootManager = RootManager(ProcessRootExecutor(runningAsRoot = true))
        val restoreModel = SessionRestoreModel()
        val inputInjector = InputInjector(
            rootManager = rootManager,
            restoreModel = restoreModel,
            runningAsRoot = true,
            nativeLibDir = nativeLibDir,
            appFilesDir = dataDir,
            fallbackInjector = InputManagerGlobalFallback()
        )
        val deviceController = DeviceController(
            rootManager = rootManager,
            inputInjector = inputInjector,
            restoreModel = restoreModel
        )
        val sessionGuard = HeadlessSessionGuard(restoreModel)

        val mainHandler = Handler(Looper.getMainLooper())
        val pipelineLock = Any()
        var videoPipeline: VideoEncoderPipeline? = null
        var audioPipeline: AudioCapturePipeline? = null
        var activeNegotiation: DisplayNegotiationResult? = null
        var activeCaptureMode: CaptureMode = CaptureMode.MIRROR
        var coordinatorRef: NodeSessionCoordinator? = null

        val capturer = HeadlessDisplayCapturer(
            context = systemContext,
            mainHandler = mainHandler,
            onDisplayChanged = { metrics ->
                log("Node display changed: ${metrics.widthPx}x${metrics.heightPx} rot=${metrics.rotation}")
                coordinatorRef?.notifyNodeDisplayChanged()
            }
        )
        capturer.startDisplayListener()

        val cachedEncoderCaps = VideoEncoderPipeline.probeEncoderCapabilities()
        val uinputHelperPath = inputInjector.findHelperBinary()
        val uinputAvailable = (uinputHelperPath != null && File("/dev/uinput").exists()) ||
            InputManagerGlobalFallback().isAvailable()
        val audioProbeAvailable = AudioCapturePipeline.isRemoteSubmixAvailable(systemContext)

        log("uinput helper=${uinputHelperPath ?: "none"}, uinputReady=$uinputAvailable, audioSubmix=$audioProbeAvailable")
        log("Encoders: ${VideoEncoderPipeline.describeAvailableEncoders().replace('\n', ';')}")

        fun buildNodeCapabilities(): NodeDisplayCapabilities {
            val metrics = capturer.queryDisplayMetrics()
            return NodeDisplayCapabilities(
                nativeWidthPx = metrics.widthPx,
                nativeHeightPx = metrics.heightPx,
                densityDpi = metrics.densityDpi,
                physicalRefreshRateHz = metrics.physicalRefreshRateHz,
                supportedCodecs = cachedEncoderCaps.keys.ifEmpty {
                    setOf(VideoCodec.H264)
                },
                encoderCapabilities = cachedEncoderCaps,
                audioCaptureAvailable = audioProbeAvailable,
                uinputAvailable = uinputAvailable
            )
        }

        fun stopMediaPipelinesOnly() {
            synchronized(pipelineLock) {
                deviceController.markStreamStable(false)
                runCatching { audioPipeline?.stop() }
                audioPipeline = null
                runCatching { capturer.detachSurface() }
                runCatching { videoPipeline?.stop() }
                videoPipeline = null
                activeNegotiation = null
            }
        }

        fun startOrUpdateStream(
            negotiation: DisplayNegotiationResult,
            settings: StreamSettings,
            isUpdate: Boolean
        ): DisplayNegotiationResult {
            synchronized(pipelineLock) {
                if (!isUpdate) {
                    sessionGuard.resetForNextSession()
                    sessionGuard.beginSession {
                        capturer.stopCapture()
                    }
                }

                val metrics = capturer.queryDisplayMetrics()
                if (!isUpdate || !inputInjector.isActive()) {
                    runCatching { inputInjector.start(metrics.widthPx, metrics.heightPx) }
                        .onFailure { log("InputInjector start warning: ${it.message}") }
                } else {
                    inputInjector.updateDimensions(metrics.widthPx, metrics.heightPx)
                }

                val prevNeg = activeNegotiation
                val needEncoderRestart = !isUpdate ||
                    videoPipeline == null ||
                    prevNeg == null ||
                    prevNeg.streamWidth != negotiation.streamWidth ||
                    prevNeg.streamHeight != negotiation.streamHeight ||
                    prevNeg.targetFps != negotiation.targetFps ||
                    prevNeg.bitrateBps != negotiation.bitrateBps ||
                    prevNeg.codec != negotiation.codec ||
                    activeCaptureMode != negotiation.captureMode

                var actualW = negotiation.streamWidth
                var actualH = negotiation.streamHeight
                var actualFps = negotiation.targetFps
                var actualCodec = negotiation.codec

                if (needEncoderRestart) {
                    deviceController.markStreamStable(false)
                    runCatching { capturer.detachSurface() }
                    runCatching { videoPipeline?.stop() }
                    videoPipeline = null

                    val encoder = VideoEncoderPipeline(
                        width = negotiation.streamWidth,
                        height = negotiation.streamHeight,
                        fps = negotiation.targetFps,
                        bitrateBps = negotiation.bitrateBps,
                        codec = negotiation.codec,
                        onEncodedFrame = { frame ->
                            coordinatorRef?.sendMediaFrame(frame)
                        },
                        onStreamStable = {
                            deviceController.markStreamStable(true)
                            val latestNeg = activeNegotiation
                            if (latestNeg != null && latestNeg.blankNodeScreen) {
                                val blankRes = deviceController.setScreenBlanked(true)
                                if (blankRes.isSuccess) {
                                    log("Stream stable: Node screen blanked via SurfaceControl")
                                }
                            }
                        },
                        onError = { err ->
                            log("Video encoder error: ${err.message}")
                        }
                    )
                    val surface = encoder.start()
                    videoPipeline = encoder
                    actualW = encoder.activeWidth
                    actualH = encoder.activeHeight
                    actualFps = encoder.activeFps
                    actualCodec = encoder.activeCodec

                    val virtualDpi = if (negotiation.captureMode == CaptureMode.VIRTUAL_DISPLAY) {
                        ((minOf(actualW, actualH) * 440) / 1080).coerceIn(200, 560)
                    } else {
                        null
                    }
                    if (!isUpdate || activeCaptureMode != negotiation.captureMode) {
                        val capRes = capturer.startCapture(
                            mode = negotiation.captureMode,
                            surface = surface,
                            streamWidth = actualW,
                            streamHeight = actualH,
                            targetDensityDpi = virtualDpi
                        )
                        if (capRes.isFailure) {
                            val err = capRes.exceptionOrNull()
                            log("CRITICAL: Headless capture failed: ${err?.javaClass?.simpleName}: ${err?.message}")
                        }
                        activeCaptureMode = capRes.getOrDefault(negotiation.captureMode)
                    } else {
                        if (!capturer.updateSurfaceAndProjection(surface, actualW, actualH)) {
                            val capRes = capturer.startCapture(
                                mode = negotiation.captureMode,
                                surface = surface,
                                streamWidth = actualW,
                                streamHeight = actualH,
                                targetDensityDpi = virtualDpi
                            )
                            if (capRes.isFailure) {
                                val err = capRes.exceptionOrNull()
                                log("CRITICAL: Headless capture restart failed: ${err?.javaClass?.simpleName}: ${err?.message}")
                            }
                            activeCaptureMode = capRes.getOrDefault(negotiation.captureMode)
                        }
                    }

                    val dispId = capturer.activeDisplayId
                    inputInjector.setTargetDisplayId(dispId)
                    if (dispId > 0) {
                        inputInjector.updateDimensions(actualW, actualH)
                        val launchRes = rootManager.launchHomeOnDisplay(dispId)
                        log("Launched HOME on VirtualDisplay #$dispId -> ${launchRes.isSuccess}")
                    } else {
                        inputInjector.updateDimensions(metrics.widthPx, metrics.heightPx)
                    }

                    log(
                        "Streaming ${actualW}x${actualH}@${actualFps}fps " +
                            "(${actualCodec.name}, ${encoder.activeEncoderName}, lowLat=${encoder.activeLowLatency}, " +
                            "${negotiation.bitrateBps / 1_000_000}Mbps, mode=$activeCaptureMode, displayId=$dispId)"
                    )
                } else {
                    actualW = videoPipeline?.activeWidth ?: negotiation.streamWidth
                    actualH = videoPipeline?.activeHeight ?: negotiation.streamHeight
                    actualFps = videoPipeline?.activeFps ?: negotiation.targetFps
                    actualCodec = videoPipeline?.activeCodec ?: negotiation.codec
                    if (deviceController.streamStable) {
                        if (negotiation.blankNodeScreen) {
                            deviceController.setScreenBlanked(true)
                        } else {
                            deviceController.restoreBrightnessAndBlanking()
                        }
                    }
                }

                if (negotiation.disableNodeCharging) {
                    deviceController.setChargingEnabled(false)
                } else {
                    deviceController.restoreCharging()
                }

                var actualAudio = false
                if (negotiation.audioEnabled && settings.audioEnabled) {
                    val existingAudio = audioPipeline
                    if (existingAudio != null) {
                        actualAudio = true
                    } else {
                        val audio = AudioCapturePipeline(
                            context = systemContext,
                            onAudioFrame = { frame -> coordinatorRef?.sendMediaFrame(frame) },
                            onError = { err -> log("Audio capture warning: ${err.message}") }
                        )
                        if (audio.start()) {
                            audioPipeline = audio
                            actualAudio = true
                        } else {
                            log("Audio capture unavailable on this device; continuing video-only")
                        }
                    }
                } else {
                    runCatching { audioPipeline?.stop() }
                    audioPipeline = null
                    actualAudio = false
                }

                val actualResult = negotiation.copy(
                    streamWidth = actualW,
                    streamHeight = actualH,
                    targetFps = actualFps,
                    codec = actualCodec,
                    captureMode = activeCaptureMode,
                    audioEnabled = actualAudio
                )
                activeNegotiation = actualResult
                return actualResult
            }
        }

        fun handleNodeAction(payload: NodeActionPayload) {
            when (payload.action) {
                NodeActionType.REQUEST_KEYFRAME -> {
                    synchronized(pipelineLock) {
                        videoPipeline?.requestKeyFrame()
                    }
                }
                NodeActionType.SET_SCREEN_BLANK -> {
                    val res = deviceController.setScreenBlanked(payload.enabled)
                    if (res.isFailure) {
                        log("SET_SCREEN_BLANK(${payload.enabled}) failed: ${res.exceptionOrNull()?.message}")
                    }
                }
                NodeActionType.SET_CHARGING -> {
                    val res = deviceController.setChargingEnabled(payload.enabled)
                    if (res.isFailure) {
                        log("SET_CHARGING(${payload.enabled}) failed: ${res.exceptionOrNull()?.message}")
                    }
                }
                NodeActionType.WAKE_SCREEN -> {
                    deviceController.restoreBrightnessAndBlanking()
                }
                NodeActionType.SET_USB_FUNCTION -> {
                    val rawArg = payload.stringArg.trim().lowercase()
                    if (rawArg.isNotBlank()) {
                        // Android 13 `svc usb setFunctions` expects single function tokens ("rndis", "mtp", "ncm")
                        val normalized = when (rawArg) {
                            "rndis,adb", "rndis" -> "rndis"
                            "adb", "mtp" -> "mtp"
                            else -> rawArg
                        }
                        if (normalized == "rndis") {
                            val tetherOk = setUsbTetheringViaFramework(systemContext, enabled = true)
                            val svcRes = rootManager.setUsbFunction("rndis")
                            log("SET_USB_FUNCTION(rndis): tether=$tetherOk, svc=${svcRes.isSuccess}")
                        } else {
                            setUsbTetheringViaFramework(systemContext, enabled = false)
                            val svcRes = rootManager.setUsbFunction(normalized)
                            log("SET_USB_FUNCTION($normalized) -> ${svcRes.isSuccess}")
                        }
                    }
                }
                NodeActionType.EXPAND_NOTIFICATIONS -> {
                    val res = rootManager.expandNotifications()
                    log("EXPAND_NOTIFICATIONS -> ${res.isSuccess}")
                }
            }
        }

        fun cleanupAndRestoreSession(reason: String) {
            log("Restoring Node state ($reason)...")
            inputInjector.setTargetDisplayId(0)
            stopMediaPipelinesOnly()
            deviceController.executeIdempotentRestore {
                capturer.stopCapture()
                sessionGuard.releaseAll()
            }
        }

        val servers = listOf(
            NodeAoaTransport(context = systemContext, onStatus = ::log),
            NodeUnifiedTcpTransport(
                port = ConnectionConstants.CONTROL_PORT,
                discoveryUdpPort = ConnectionConstants.WIFI_DISCOVERY_UDP_PORT,
                deviceName = Build.MODEL ?: "SlamzyNode",
                onStatus = ::log
            ),
            NodeAdbTcpTransport(port = ConnectionConstants.ADB_FORWARD_PORT, onStatus = ::log)
        )

        val coordinator = NodeSessionCoordinator(
            servers = servers,
            sessionAuth = SessionAuth(SessionAuth.DEFAULT_USB_PAIRING_TOKEN),
            deviceId = Build.MODEL ?: "SlamzyNode",
            nodeCapabilitiesProvider = ::buildNodeCapabilities,
            onNegotiatedStreamStart = { neg, settings ->
                startOrUpdateStream(neg, settings, isUpdate = false)
            },
            onNegotiatedStreamUpdate = { neg, settings ->
                startOrUpdateStream(neg, settings, isUpdate = true)
            },
            onNegotiatedStreamStop = { reason ->
                cleanupAndRestoreSession("Stream stop: $reason")
            },
            onNodeAction = ::handleNodeAction,
            onTouchInput = { packet -> inputInjector.injectTouch(packet) },
            onKeyInput = { packet -> inputInjector.injectKey(packet) },
            onGamepadInput = { packet -> inputInjector.injectGamepad(packet) },
            onReleaseAllInputs = { inputInjector.releaseAllInputs() },
            onReconnecting = { reason ->
                log(reason)
                stopMediaPipelinesOnly()
                deviceController.restoreBrightnessAndBlanking()
                inputInjector.releaseAllInputs()
            },
            onDisconnectOrTimeout = { reason ->
                cleanupAndRestoreSession("Disconnect: $reason")
            },
            onStatusMessage = ::log,
            onTelemetryUpdate = { snap ->
                val audioTag = if (snap.audioEnabled) "ON" else "OFF"
                println(
                    String.format(
                        Locale.US,
                        "%sTelemetry: %.1f FPS | %.1f Mbps | %s | %d ms RTT | %dx%d | Loss %.1f%% | Audio %s",
                        NodeDaemonService.TELEMETRY_LINE_PREFIX,
                        snap.fps,
                        snap.bitrateMbps,
                        snap.transportMode.displayLabel,
                        snap.estimatedLatencyMs,
                        snap.widthPx,
                        snap.heightPx,
                        snap.packetLossPercent,
                        audioTag
                    )
                )
            },
            encoderStatsProvider = {
                val enc = videoPipeline
                if (enc != null) {
                    EncoderStatsSample(enc.encodedFramesCount, enc.encodedBytesCount)
                } else {
                    EncoderStatsSample(0L, 0L)
                }
            }
        )
        coordinatorRef = coordinator

        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching { coordinator.stop() }
            runCatching { capturer.stopDisplayListener() }
            cleanupAndRestoreSession("JVM shutdown")
        })

        coordinator.start()
        log("Listening concurrently on AOA, TCP :${ConnectionConstants.CONTROL_PORT} (+UDP :${ConnectionConstants.WIFI_DISCOVERY_UDP_PORT}), and ADB 127.0.0.1:${ConnectionConstants.ADB_FORWARD_PORT}")

        Looper.loop()
    }

    @SuppressLint("PrivateApi")
    private fun obtainSystemContextSafely(): Context? {
        return runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val current = runCatching { atClass.getMethod("currentActivityThread").invoke(null) }.getOrNull()
            val thread = current ?: run {
                val latch = CountDownLatch(1)
                var created: Any? = null
                val handler = Handler(Looper.getMainLooper())
                handler.post {
                    created = runCatching { atClass.getMethod("systemMain").invoke(null) }.getOrNull()
                    latch.countDown()
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    created = runCatching { atClass.getMethod("systemMain").invoke(null) }.getOrNull()
                } else {
                    latch.await()
                }
                created
            }
            thread?.javaClass?.getMethod("getSystemContext")?.invoke(thread) as? Context
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun setUsbTetheringViaFramework(context: Context?, enabled: Boolean): Boolean {
        if (context == null) return false
        // 1. Android 11+ TetheringManager (startTethering / stopTethering for TETHERING_USB = 1)
        val tmOk = runCatching {
            val tm = context.getSystemService("tethering") ?: return@runCatching false
            val tmClass = tm.javaClass
            if (enabled) {
                val reqBuilderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
                val builder = reqBuilderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(1) // TETHERING_USB = 1
                runCatching {
                    reqBuilderClass.getMethod("setShouldShowEntitlementUi", Boolean::class.javaPrimitiveType)
                        .invoke(builder, false)
                }
                val req = reqBuilderClass.getMethod("build").invoke(builder)
                val cbClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
                val cb = java.lang.reflect.Proxy.newProxyInstance(
                    cbClass.classLoader,
                    arrayOf(cbClass)
                ) { _, _, _ -> null }
                tmClass.getMethod(
                    "startTethering",
                    req.javaClass,
                    java.util.concurrent.Executor::class.java,
                    cbClass
                ).invoke(tm, req, java.util.concurrent.Executor { it.run() }, cb)
            } else {
                tmClass.getMethod("stopTethering", Int::class.javaPrimitiveType).invoke(tm, 1)
            }
            true
        }.getOrDefault(false)
        if (tmOk) return true

        // 2. Fallback: ConnectivityManager.setUsbTethering(boolean)
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) ?: return@runCatching false
            val res = cm.javaClass.getMethod("setUsbTethering", Boolean::class.javaPrimitiveType)
                .invoke(cm, enabled) as? Int
            res == 0
        }.getOrDefault(false)
    }

    private fun log(msg: String) {
        runCatching { android.util.Log.i("SlamzyDaemon", msg) }
        println(msg)
        System.out.flush()
    }
}
