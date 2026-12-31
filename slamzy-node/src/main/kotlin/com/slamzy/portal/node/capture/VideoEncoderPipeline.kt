package com.slamzy.portal.node.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.protocol.FrameFragmenter
import com.slamzy.portal.core.protocol.PortalChannel
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VideoEncoderPipeline(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrateBps: Int,
    private val codec: VideoCodec,
    private val onEncodedFrame: (PortalFrame) -> Unit,
    private val onStreamStable: () -> Unit = {},
    private val onError: (Throwable) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private val stableSignaled = AtomicBoolean(false)
    private val sequenceCounter = AtomicInteger(0)
    private val frameIdCounter = AtomicInteger(0)
    private val fragmenter = FrameFragmenter(PortalProtocol.DEFAULT_MAX_FRAGMENT_PAYLOAD)

    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null

    @Volatile
    var encodedFramesCount: Long = 0L
        private set

    @Volatile
    var encodedBytesCount: Long = 0L
        private set

    @Volatile
    var activeWidth: Int = width
        private set

    @Volatile
    var activeHeight: Int = height
        private set

    @Volatile
    var activeCodec: VideoCodec = codec
        private set

    private data class EncoderAttempt(
        val targetCodec: VideoCodec,
        val w: Int,
        val h: Int,
        val targetFps: Int,
        val targetBitrate: Int,
        val useCbrAndLowLatency: Boolean
    )

    fun start(): Surface {
        val alignedW = (width and 15.inv()).coerceAtLeast(320)
        val alignedH = (height and 15.inv()).coerceAtLeast(240)
        val safeW = minOf(alignedW, 1280)
        val safeH = minOf(alignedH, 720)

        val attempts = listOf(
            EncoderAttempt(codec, alignedW, alignedH, fps, bitrateBps, useCbrAndLowLatency = true),
            EncoderAttempt(codec, alignedW, alignedH, fps.coerceAtMost(60), bitrateBps, useCbrAndLowLatency = false),
            EncoderAttempt(VideoCodec.H264, safeW, safeH, 60, minOf(bitrateBps, 8_000_000), useCbrAndLowLatency = false)
        )

        var lastError: Throwable? = null
        var configuredEncoder: MediaCodec? = null
        var createdSurface: Surface? = null

        for (attempt in attempts) {
            var candidate: MediaCodec? = null
            try {
                val format = MediaFormat.createVideoFormat(attempt.targetCodec.mimeType, attempt.w, attempt.h).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, attempt.targetBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, attempt.targetFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    if (attempt.useCbrAndLowLatency) {
                        setInteger(
                            MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                    }
                }
                candidate = MediaCodec.createEncoderByType(attempt.targetCodec.mimeType)
                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = candidate.createInputSurface()
                candidate.start()
                configuredEncoder = candidate
                createdSurface = surface
                activeWidth = attempt.w
                activeHeight = attempt.h
                activeCodec = attempt.targetCodec
                break
            } catch (t: Throwable) {
                lastError = t
                runCatching { candidate?.release() }
            }
        }

        val encoder = configuredEncoder ?: throw IllegalStateException(
            "All video encoder configurations failed: ${lastError?.message}",
            lastError
        )
        val surface = createdSurface!!

        mediaCodec = encoder
        inputSurface = surface
        running.set(true)
        stableSignaled.set(false)

        val thread = Thread(::drainLoop, "slamzy-video-encoder")
        drainThread = thread
        thread.start()
        return surface
    }

    fun requestKeyFrame() {
        val encoder = mediaCodec ?: return
        if (!running.get()) return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            encoder.setParameters(params)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            releaseCodecResources()
            return
        }
        runCatching { mediaCodec?.signalEndOfInputStream() }
        runCatching { drainThread?.join(1_000L) }
        drainThread = null
        releaseCodecResources()
    }

    private fun releaseCodecResources() {
        runCatching { mediaCodec?.stop() }
        runCatching { mediaCodec?.release() }
        mediaCodec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
    }

    private fun drainLoop() {
        val bufferInfo = MediaCodec.BufferInfo()
        val encoder = mediaCodec ?: return
        var videoFramesAfterConfig = 0

        try {
            while (running.get()) {
                val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex >= 0 -> {
                        val outBuf = encoder.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val payload = ByteArray(bufferInfo.size)
                            outBuf.get(payload)

                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            var flags: Byte = 0
                            if (isConfig) {
                                flags = (flags.toInt() or PortalProtocol.FLAG_CODEC_CONFIG.toInt()).toByte()
                            }
                            if (isKeyFrame) {
                                flags = (flags.toInt() or PortalProtocol.FLAG_KEYFRAME.toInt()).toByte()
                            }

                            val frameId = frameIdCounter.incrementAndGet()
                            val baseSeq = sequenceCounter.get()
                            val fragments = fragmenter.fragment(
                                opcode = PortalOpcode.VIDEO_NAL_UNIT,
                                channel = PortalChannel.VIDEO,
                                flags = flags,
                                baseSequence = baseSeq,
                                frameId = frameId,
                                timestampUs = bufferInfo.presentationTimeUs,
                                payload = payload
                            )
                            sequenceCounter.addAndGet(fragments.size)

                            for (frag in fragments) {
                                onEncodedFrame(frag)
                            }

                            encodedFramesCount++
                            encodedBytesCount += payload.size
                            if (!isConfig) {
                                videoFramesAfterConfig++
                                if (videoFramesAfterConfig >= 5 && stableSignaled.compareAndSet(false, true)) {
                                    onStreamStable()
                                }
                            }
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                onError(t)
            }
        }
    }
}
