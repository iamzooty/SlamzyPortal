package com.slamzy.portal.host.display

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.protocol.PortalProtocol
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Decoupled low-latency hardware video decoder.
 *
 * - Network receive thread calls [submitNalUnit] which enqueues into a bounded 4-frame queue
 *   (never blocking socket reads, and never dropping SPS/PPS config or keyframes).
 * - Dedicated high-priority input thread feeds `MediaCodec.queueInputBuffer`.
 * - Dedicated high-priority output drain thread drains `MediaCodec.dequeueOutputBuffer` and
 *   renders immediately via `releaseOutputBuffer(idx, System.nanoTime())` for zero reorder lag.
 * - Applies Qualcomm (`vendor.qti-ext-dec-low-latency.enable`) and Android 11+ (`KEY_LOW_LATENCY`,
 *   `KEY_OPERATING_RATE = Short.MAX_VALUE`) low-latency tuning.
 * - Measures real Host decode + queue latency ([measuredDecodeMs]) from arrival to surface render.
 */
class VideoDecoderSurfaceController {

    companion object {
        private const val TAG = "VideoDecoderCtrl"
        private const val INPUT_TIMEOUT_US = 8_000L
        private const val OUTPUT_TIMEOUT_US = 10_000L
        private const val MAX_CONSECUTIVE_ERRORS = 4
        private const val KEYFRAME_REQUEST_COOLDOWN_MS = 800L
        private const val MAX_PENDING_INPUT_FRAMES = 4
    }

    private data class QueuedNal(
        val data: ByteArray,
        val timestampUs: Long,
        val isConfig: Boolean,
        val isKeyframe: Boolean,
        val arrivalNs: Long
    )

    private val lock = Any()
    @Volatile
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var videoCodec: VideoCodec = VideoCodec.H264
    private var widthPx: Int = 1280
    private var heightPx: Int = 720
    private var lastConfigData: ByteArray? = null
    private var waitingForKeyframe = true
    private var consecutiveErrors = 0
    private var droppedInterFramesWhileWaiting = 0
    private var lastKeyframeRequestMs = 0L

    private val workersRunning = AtomicBoolean(false)
    private val inputQueue = LinkedBlockingQueue<QueuedNal>()
    private val arrivalNsByPtsUs = ConcurrentHashMap<Long, Long>()
    private var inputWorkerThread: Thread? = null
    private var outputWorkerThread: Thread? = null

    private val renderedFramesWindow = AtomicInteger(0)
    private val lastFpsSampleMs = AtomicLong(System.currentTimeMillis())
    private val lastRenderedFrameMs = AtomicLong(0L)

    @Volatile
    var currentMeasuredFps: Float = 0f
        private set

    @Volatile
    var measuredDecodeMs: Int = 0
        private set

    fun liveFps(): Float {
        val lastFrame = lastRenderedFrameMs.get()
        if (lastFrame == 0L || System.currentTimeMillis() - lastFrame > 1500L) {
            currentMeasuredFps = 0f
            return 0f
        }
        return currentMeasuredFps
    }

    @Volatile
    var latestVideoTimestampUs: Long = 0L
        private set

    @Volatile
    var activeDecoderName: String = ""
        private set

    var onResolutionChanged: ((width: Int, height: Int) -> Unit)? = null
    var onDecoderError: ((String) -> Unit)? = null
    var onRequestKeyframe: (() -> Unit)? = null

    fun attachSurface(targetSurface: Surface, targetCodec: VideoCodec, width: Int, height: Int) {
        var shouldRequestKeyframe = false
        var configError: String? = null
        synchronized(lock) {
            surface = targetSurface
            videoCodec = targetCodec
            widthPx = width.coerceAtLeast(320)
            heightPx = height.coerceAtLeast(240)
            val result = reconfigureLocked()
            shouldRequestKeyframe = result.first
            configError = result.second
        }
        configError?.let { onDecoderError?.invoke(it) }
        if (shouldRequestKeyframe) {
            triggerKeyframeRequest()
        }
    }

    fun updateStreamFormat(targetCodec: VideoCodec, width: Int, height: Int) {
        var shouldRequestKeyframe = false
        var configError: String? = null
        synchronized(lock) {
            val formatChanged = targetCodec != videoCodec || width != widthPx || height != heightPx
            videoCodec = targetCodec
            widthPx = width.coerceAtLeast(320)
            heightPx = height.coerceAtLeast(240)
            if (formatChanged && surface?.isValid == true) {
                lastConfigData = null
                val result = reconfigureLocked()
                shouldRequestKeyframe = result.first
                configError = result.second
            }
        }
        configError?.let { onDecoderError?.invoke(it) }
        if (shouldRequestKeyframe) {
            triggerKeyframeRequest()
        }
    }

    fun notifyPacketLoss() {
        var shouldRequest = false
        synchronized(lock) {
            waitingForKeyframe = true
            droppedInterFramesWhileWaiting = 0
            shouldRequest = true
        }
        if (shouldRequest) {
            triggerKeyframeRequest()
        }
    }

    fun detachSurface() {
        synchronized(lock) {
            releaseCodecLocked()
            surface = null
        }
    }

    fun submitNalUnit(data: ByteArray, timestampUs: Long, flags: Byte) {
        if (data.isEmpty()) return
        val isConfig = (flags.toInt() and PortalProtocol.FLAG_CODEC_CONFIG.toInt()) != 0
        val isKeyframe = (flags.toInt() and PortalProtocol.FLAG_KEYFRAME.toInt()) != 0
        val nowNs = System.nanoTime()

        if (isConfig) {
            synchronized(lock) {
                lastConfigData = data.copyOf()
            }
        }

        if (codec == null) {
            var shouldRequestKeyframe = false
            var errorMsg: String? = null
            synchronized(lock) {
                if (codec == null && surface?.isValid == true) {
                    val res = reconfigureLocked()
                    shouldRequestKeyframe = res.first
                    errorMsg = res.second
                }
            }
            errorMsg?.let { onDecoderError?.invoke(it) }
            if (shouldRequestKeyframe) {
                triggerKeyframeRequest()
            }
            if (codec == null) return
        }

        // Keep Host input queue razor-thin: never accumulate stale frames behind a slow decode
        if (isKeyframe && !isConfig) {
            val iter = inputQueue.iterator()
            while (iter.hasNext()) {
                if (!iter.next().isConfig) {
                    iter.remove()
                }
            }
        } else if (!isConfig && inputQueue.size >= MAX_PENDING_INPUT_FRAMES) {
            val iter = inputQueue.iterator()
            while (iter.hasNext() && inputQueue.size >= MAX_PENDING_INPUT_FRAMES) {
                val queued = iter.next()
                if (!queued.isConfig && !queued.isKeyframe) {
                    iter.remove()
                }
            }
        }

        inputQueue.offer(QueuedNal(data, timestampUs, isConfig, isKeyframe, nowNs))
    }

    private fun startWorkersLocked(activeCodec: MediaCodec) {
        stopWorkersLocked()
        workersRunning.set(true)

        val inThread = Thread({
            while (workersRunning.get() && codec === activeCodec) {
                val item = try {
                    inputQueue.poll(15L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                var shouldRequestKeyframe = false
                var errorMsg: String? = null

                synchronized(lock) {
                    if (codec !== activeCodec) return@synchronized
                    if (waitingForKeyframe && !item.isConfig && !item.isKeyframe) {
                        droppedInterFramesWhileWaiting++
                        if (droppedInterFramesWhileWaiting >= 15) {
                            droppedInterFramesWhileWaiting = 0
                            shouldRequestKeyframe = true
                        }
                        return@synchronized
                    }
                    if (item.isKeyframe) {
                        waitingForKeyframe = false
                        droppedInterFramesWhileWaiting = 0
                    }

                    try {
                        val inputIdx = activeCodec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                        if (inputIdx >= 0) {
                            val inputBuffer = activeCodec.getInputBuffer(inputIdx)
                            if (inputBuffer != null) {
                                inputBuffer.clear()
                                if (inputBuffer.capacity() < item.data.size) {
                                    Log.w(
                                        TAG,
                                        "Input buffer too small (${inputBuffer.capacity()} < ${item.data.size})"
                                    )
                                    activeCodec.queueInputBuffer(inputIdx, 0, 0, item.timestampUs, 0)
                                } else {
                                    inputBuffer.put(item.data)
                                    var codecFlags = 0
                                    if (item.isConfig) {
                                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                    }
                                    if (item.isKeyframe) {
                                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                                    }
                                    if (!item.isConfig) {
                                        if (arrivalNsByPtsUs.size > 64) {
                                            arrivalNsByPtsUs.clear()
                                        }
                                        arrivalNsByPtsUs[item.timestampUs] = item.arrivalNs
                                    }
                                    activeCodec.queueInputBuffer(
                                        inputIdx,
                                        0,
                                        item.data.size,
                                        item.timestampUs,
                                        codecFlags
                                    )
                                }
                            }
                        }
                        consecutiveErrors = 0
                    } catch (e: MediaCodec.CodecException) {
                        val recovery = handleCodecFailureLocked(
                            "CodecException: ${e.diagnosticInfo}",
                            e.isRecoverable
                        )
                        errorMsg = recovery.first
                        shouldRequestKeyframe = recovery.second
                    } catch (e: IllegalStateException) {
                        if (workersRunning.get() && codec === activeCodec) {
                            val recovery = handleCodecFailureLocked(
                                "IllegalStateException: ${e.message}",
                                true
                            )
                            errorMsg = recovery.first
                            shouldRequestKeyframe = recovery.second
                        }
                    }
                }

                errorMsg?.let { onDecoderError?.invoke(it) }
                if (shouldRequestKeyframe) {
                    triggerKeyframeRequest()
                }
            }
        }, "slamzy-video-dec-in").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }

        val outThread = Thread({
            val info = MediaCodec.BufferInfo()
            while (workersRunning.get() && codec === activeCodec) {
                var resolutionChange: Pair<Int, Int>? = null
                try {
                    val outputIdx = activeCodec.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
                    if (outputIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val fmt = activeCodec.outputFormat
                        val newW = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                            fmt.getInteger(MediaFormat.KEY_WIDTH)
                        } else {
                            widthPx
                        }
                        val newH = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                            fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        } else {
                            heightPx
                        }
                        synchronized(lock) {
                            if (newW > 0 && newH > 0 && (newW != widthPx || newH != heightPx)) {
                                widthPx = newW
                                heightPx = newH
                                resolutionChange = newW to newH
                            }
                        }
                    } else if (outputIdx >= 0) {
                        val render = info.size > 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        if (render) {
                            // Render immediately at current monotonic time (zero SurfaceFlinger pts queue lag)
                            activeCodec.releaseOutputBuffer(outputIdx, System.nanoTime())
                            latestVideoTimestampUs = info.presentationTimeUs
                            val arrivedNs = arrivalNsByPtsUs.remove(info.presentationTimeUs)
                            if (arrivedNs != null) {
                                val decMs = ((System.nanoTime() - arrivedNs) / 1_000_000L).toInt().coerceIn(0, 500)
                                measuredDecodeMs = if (measuredDecodeMs == 0) {
                                    decMs
                                } else {
                                    ((measuredDecodeMs * 3) + decMs) / 4
                                }
                            }
                            updateFpsCounter()
                        } else {
                            activeCodec.releaseOutputBuffer(outputIdx, false)
                        }
                    }
                } catch (_: IllegalStateException) {
                    if (!workersRunning.get() || codec !== activeCodec) break
                } catch (e: MediaCodec.CodecException) {
                    if (!workersRunning.get() || codec !== activeCodec) break
                    Log.w(TAG, "Output drain CodecException: ${e.diagnosticInfo}")
                    break
                }
                resolutionChange?.let { (w, h) -> onResolutionChanged?.invoke(w, h) }
            }
        }, "slamzy-video-dec-out").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }

        inputWorkerThread = inThread
        outputWorkerThread = outThread
        inThread.start()
        outThread.start()
    }

    private fun stopWorkersLocked() {
        workersRunning.set(false)
        val inT = inputWorkerThread
        val outT = outputWorkerThread
        inputWorkerThread = null
        outputWorkerThread = null
        inT?.interrupt()
        outT?.interrupt()
        inputQueue.clear()
        arrivalNsByPtsUs.clear()
    }

    private fun updateFpsCounter() {
        val now = System.currentTimeMillis()
        lastRenderedFrameMs.set(now)
        val count = renderedFramesWindow.incrementAndGet()
        val last = lastFpsSampleMs.get()
        val elapsed = now - last
        if (elapsed >= 500L && lastFpsSampleMs.compareAndSet(last, now)) {
            val frames = renderedFramesWindow.getAndSet(0)
            currentMeasuredFps = (frames * 1000f) / elapsed.coerceAtLeast(1L)
        } else if (count == 1 && currentMeasuredFps == 0f) {
            currentMeasuredFps = 1f
        }
    }

    private fun handleCodecFailureLocked(reason: String, recoverable: Boolean): Pair<String, Boolean> {
        consecutiveErrors++
        Log.w(TAG, "Decoder error (#$consecutiveErrors, recoverable=$recoverable): $reason")
        releaseCodecLocked()
        waitingForKeyframe = true
        droppedInterFramesWhileWaiting = 0
        var requestedKeyframe = true
        if (surface?.isValid == true && consecutiveErrors <= MAX_CONSECUTIVE_ERRORS) {
            val res = reconfigureLocked()
            requestedKeyframe = res.first || requestedKeyframe
        }
        return reason to requestedKeyframe
    }

    private fun reconfigureLocked(): Pair<Boolean, String?> {
        releaseCodecLocked()
        val targetSurface = surface ?: return false to null
        if (!targetSurface.isValid) return false to null

        val decoderCandidates = selectCandidateDecoderNames(videoCodec.mimeType)
        val lowLatencyAttempts = listOf(true, false)
        var lastError: Throwable? = null

        for (codecName in decoderCandidates) {
            for (lowLatency in lowLatencyAttempts) {
                var decoder: MediaCodec? = null
                try {
                    val format = MediaFormat.createVideoFormat(
                        videoCodec.mimeType,
                        widthPx,
                        heightPx
                    ).apply {
                        if (lowLatency) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                            }
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                            setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, widthPx * heightPx)
                            if (codecName?.lowercase()?.contains("qti") == true ||
                                codecName?.lowercase()?.contains("qcom") == true
                            ) {
                                setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                                setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
                            }
                            setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
                        }
                        lastConfigData?.let { csd ->
                            setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                        }
                    }
                    decoder = if (codecName != null) {
                        MediaCodec.createByCodecName(codecName)
                    } else {
                        MediaCodec.createDecoderByType(videoCodec.mimeType)
                    }
                    decoder.configure(format, targetSurface, null, 0)
                    decoder.start()
                    codec = decoder
                    activeDecoderName = codecName ?: runCatching { decoder.name }.getOrDefault("default")
                    waitingForKeyframe = true
                    droppedInterFramesWhileWaiting = 0
                    startWorkersLocked(decoder)
                    Log.i(
                        TAG,
                        "Decoder started: $activeDecoderName (${widthPx}x${heightPx}, lowLatency=$lowLatency)"
                    )
                    return true to null
                } catch (t: Throwable) {
                    lastError = t
                    runCatching { decoder?.release() }
                }
            }
        }

        Log.e(
            TAG,
            "Failed to configure MediaCodec for ${videoCodec.mimeType} ${widthPx}x${heightPx}",
            lastError
        )
        releaseCodecLocked()
        return false to (lastError?.message ?: "Decoder configuration failed")
    }

    private fun selectCandidateDecoderNames(mimeType: String): List<String?> {
        val infos = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        }.getOrDefault(emptyArray())

        val matching = infos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        }
        val hwDecoders = matching.filter { DisplayProfiler.isHardwareDecoder(it) }.map { it.name }
        val swDecoders = matching.filterNot { DisplayProfiler.isHardwareDecoder(it) }.map { it.name }
        val ordered = LinkedHashSet<String?>()
        ordered.addAll(hwDecoders)
        ordered.addAll(swDecoders)
        ordered.add(null) // MediaCodec.createDecoderByType fallback
        return ordered.toList()
    }

    private fun triggerKeyframeRequest() {
        val now = System.currentTimeMillis()
        val shouldInvoke = synchronized(lock) {
            if (now - lastKeyframeRequestMs >= KEYFRAME_REQUEST_COOLDOWN_MS) {
                lastKeyframeRequestMs = now
                true
            } else {
                false
            }
        }
        if (shouldInvoke) {
            onRequestKeyframe?.invoke()
        }
    }

    private fun releaseCodecLocked() {
        stopWorkersLocked()
        val current = codec ?: return
        codec = null
        try {
            current.stop()
        } catch (_: Throwable) {
        }
        try {
            current.release()
        } catch (_: Throwable) {
        }
    }

    fun release() {
        detachSurface()
    }
}
