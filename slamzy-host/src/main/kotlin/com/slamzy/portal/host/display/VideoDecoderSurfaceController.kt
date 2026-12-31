package com.slamzy.portal.host.display

import android.media.MediaCodec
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
        private const val MAX_CONSECUTIVE_ERRORS = 3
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

    private val renderedFramesWindow = AtomicInteger(0)
    private val lastFpsSampleMs = AtomicLong(System.currentTimeMillis())
    @Volatile
    var currentMeasuredFps: Float = 0f
        private set

    @Volatile
    var latestVideoTimestampUs: Long = 0L
        private set

    var onResolutionChanged: ((width: Int, height: Int) -> Unit)? = null
    var onDecoderError: ((String) -> Unit)? = null

    fun attachSurface(targetSurface: Surface, targetCodec: VideoCodec, width: Int, height: Int) {
        synchronized(lock) {
            surface = targetSurface
            videoCodec = targetCodec
            widthPx = width.coerceAtLeast(320)
            heightPx = height.coerceAtLeast(240)
            reconfigureLocked()
        }
    }

    fun updateStreamFormat(targetCodec: VideoCodec, width: Int, height: Int) {
        synchronized(lock) {
            val formatChanged = targetCodec != videoCodec || width != widthPx || height != heightPx
            videoCodec = targetCodec
            widthPx = width.coerceAtLeast(320)
            heightPx = height.coerceAtLeast(240)
            if (formatChanged && surface?.isValid == true) {
                lastConfigData = null
                reconfigureLocked()
            }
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

        synchronized(lock) {
            if (isConfig) {
                lastConfigData = data.copyOf()
            }

            if (codec == null) {
                if (surface?.isValid == true) {
                    reconfigureLocked()
                } else {
                    return
                }
            }

            if (waitingForKeyframe && !isConfig && !isKeyframe) {
                // Drop inter-frames until SPS/PPS or IDR arrives after startup/reset
                return
            }

            val activeCodec = codec ?: return
            try {
                val inputIdx = activeCodec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (inputIdx >= 0) {
                    val inputBuffer = activeCodec.getInputBuffer(inputIdx)
                    if (inputBuffer != null) {
                        inputBuffer.clear()
                        if (inputBuffer.capacity() < data.size) {
                            Log.w(TAG, "Input buffer too small (${inputBuffer.capacity()} < ${data.size})")
                            activeCodec.queueInputBuffer(inputIdx, 0, 0, timestampUs, 0)
                        } else {
                            inputBuffer.put(data)
                            var codecFlags = 0
                            if (isConfig) {
                                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                            }
                            if (isKeyframe) {
                                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                                waitingForKeyframe = false
                            }
                            activeCodec.queueInputBuffer(inputIdx, 0, data.size, timestampUs, codecFlags)
                        }
                    }
                }
                drainOutputLocked(activeCodec)
                consecutiveErrors = 0
            } catch (e: MediaCodec.CodecException) {
                handleCodecFailureLocked("CodecException: ${e.diagnosticInfo}", e.isRecoverable)
            } catch (e: IllegalStateException) {
                handleCodecFailureLocked("IllegalStateException: ${e.message}", true)
            }
        }
    }

    private fun drainOutputLocked(activeCodec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var outputIdx = activeCodec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
        while (outputIdx >= 0 || outputIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            if (outputIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = activeCodec.outputFormat
                val newW = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else widthPx
                val newH = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else heightPx
                if (newW > 0 && newH > 0 && (newW != widthPx || newH != heightPx)) {
                    widthPx = newW
                    heightPx = newH
                    onResolutionChanged?.invoke(newW, newH)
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
    }

    private fun updateFpsCounter() {
        val count = renderedFramesWindow.incrementAndGet()
        val now = System.currentTimeMillis()
        val last = lastFpsSampleMs.get()
        val elapsed = now - last
        if (elapsed >= 1000L && lastFpsSampleMs.compareAndSet(last, now)) {
            val frames = renderedFramesWindow.getAndSet(0)
            currentMeasuredFps = (frames * 1000f) / elapsed.coerceAtLeast(1L)
        } else if (count == 1 && currentMeasuredFps == 0f) {
            currentMeasuredFps = 1f
        }
    }

    private fun handleCodecFailureLocked(reason: String, recoverable: Boolean) {
        consecutiveErrors++
        Log.w(TAG, "Decoder error (#$consecutiveErrors, recoverable=$recoverable): $reason")
        onDecoderError?.invoke(reason)
        releaseCodecLocked()
        waitingForKeyframe = true
        if (surface?.isValid == true && consecutiveErrors <= MAX_CONSECUTIVE_ERRORS) {
            reconfigureLocked()
        }
    }

    private fun reconfigureLocked() {
        releaseCodecLocked()
        val targetSurface = surface ?: return
        if (!targetSurface.isValid) return

        val attempts = listOf(true, false)
        var lastError: Throwable? = null
        for (lowLatency in attempts) {
            var decoder: MediaCodec? = null
            try {
                val format = MediaFormat.createVideoFormat(videoCodec.mimeType, widthPx, heightPx).apply {
                    if (lowLatency) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, widthPx * heightPx)
                    }
                    lastConfigData?.let { csd ->
                        setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                    }
                }
                decoder = MediaCodec.createDecoderByType(videoCodec.mimeType)
                decoder.configure(format, targetSurface, null, 0)
                decoder.start()
                codec = decoder
                waitingForKeyframe = true
                return
            } catch (t: Throwable) {
                lastError = t
                runCatching { decoder?.release() }
            }
        }
        Log.e(TAG, "Failed to configure MediaCodec for ${videoCodec.mimeType} ${widthPx}x${heightPx}", lastError)
        onDecoderError?.invoke(lastError?.message ?: "Decoder configuration failed")
        releaseCodecLocked()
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
