package com.slamzy.portal.host.display

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.protocol.PortalProtocol
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class VideoDecoderSurfaceController {

    companion object {
        private const val TAG = "VideoDecoderCtrl"
        private const val DEQUEUE_TIMEOUT_US = 2_000L
        private const val MAX_CONSECUTIVE_ERRORS = 4
        private const val KEYFRAME_REQUEST_COOLDOWN_MS = 800L
    }

    private val lock = Any()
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

    private val renderedFramesWindow = AtomicInteger(0)
    private val lastFpsSampleMs = AtomicLong(System.currentTimeMillis())
    private val lastRenderedFrameMs = AtomicLong(0L)

    @Volatile
    var currentMeasuredFps: Float = 0f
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

        var resolutionChange: Pair<Int, Int>? = null
        var errorMsg: String? = null
        var shouldRequestKeyframe = false

        synchronized(lock) {
            if (isConfig) {
                lastConfigData = data.copyOf()
            }

            if (codec == null) {
                if (surface?.isValid == true) {
                    val res = reconfigureLocked()
                    shouldRequestKeyframe = res.first
                    errorMsg = res.second
                } else {
                    return
                }
            }

            if (waitingForKeyframe && !isConfig && !isKeyframe) {
                droppedInterFramesWhileWaiting++
                if (droppedInterFramesWhileWaiting >= 15) {
                    droppedInterFramesWhileWaiting = 0
                    shouldRequestKeyframe = true
                }
                if (shouldRequestKeyframe) {
                    // Invoke outside synchronized lock below
                } else {
                    return
                }
            } else {
                if (isKeyframe) {
                    waitingForKeyframe = false
                    droppedInterFramesWhileWaiting = 0
                }
                val activeCodec = codec
                if (activeCodec != null) {
                    try {
                        val inputIdx = activeCodec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                        if (inputIdx >= 0) {
                            val inputBuffer = activeCodec.getInputBuffer(inputIdx)
                            if (inputBuffer != null) {
                                inputBuffer.clear()
                                if (inputBuffer.capacity() < data.size) {
                                    Log.w(
                                        TAG,
                                        "Input buffer too small (${inputBuffer.capacity()} < ${data.size})"
                                    )
                                    activeCodec.queueInputBuffer(inputIdx, 0, 0, timestampUs, 0)
                                } else {
                                    inputBuffer.put(data)
                                    var codecFlags = 0
                                    if (isConfig) {
                                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                    }
                                    if (isKeyframe) {
                                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                                    }
                                    activeCodec.queueInputBuffer(
                                        inputIdx,
                                        0,
                                        data.size,
                                        timestampUs,
                                        codecFlags
                                    )
                                }
                            }
                        }
                        resolutionChange = drainOutputLocked(activeCodec)
                        consecutiveErrors = 0
                    } catch (e: MediaCodec.CodecException) {
                        val recovery = handleCodecFailureLocked(
                            "CodecException: ${e.diagnosticInfo}",
                            e.isRecoverable
                        )
                        errorMsg = recovery.first
                        shouldRequestKeyframe = recovery.second
                    } catch (e: IllegalStateException) {
                        val recovery = handleCodecFailureLocked(
                            "IllegalStateException: ${e.message}",
                            true
                        )
                        errorMsg = recovery.first
                        shouldRequestKeyframe = recovery.second
                    }
                }
            }
        }

        resolutionChange?.let { (w, h) -> onResolutionChanged?.invoke(w, h) }
        errorMsg?.let { onDecoderError?.invoke(it) }
        if (shouldRequestKeyframe) {
            triggerKeyframeRequest()
        }
    }

    private fun drainOutputLocked(activeCodec: MediaCodec): Pair<Int, Int>? {
        var changedDimensions: Pair<Int, Int>? = null
        val info = MediaCodec.BufferInfo()
        var outputIdx = activeCodec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
        while (outputIdx >= 0 || outputIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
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
                if (newW > 0 && newH > 0 && (newW != widthPx || newH != heightPx)) {
                    widthPx = newW
                    heightPx = newH
                    changedDimensions = newW to newH
                }
            } else if (outputIdx >= 0) {
                val render = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                activeCodec.releaseOutputBuffer(outputIdx, render)
                if (render) {
                    latestVideoTimestampUs = info.presentationTimeUs
                    updateFpsCounter()
                }
            }
            outputIdx = activeCodec.dequeueOutputBuffer(info, 0L)
        }
        return changedDimensions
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
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, widthPx * heightPx)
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
