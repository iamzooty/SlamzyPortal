package com.slamzy.portal.node.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import com.slamzy.portal.core.display.CodecCapabilityRange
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
    private var cachedCsd: ByteArray? = null

    @Volatile
    private var cachedCsdTimestampUs: Long = 0L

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
    var activeFps: Int = fps
        private set

    @Volatile
    var activeCodec: VideoCodec = codec
        private set

    @Volatile
    var activeEncoderName: String = "unknown"
        private set

    @Volatile
    var activeLowLatency: Boolean = false
        private set

    private data class EncoderAttempt(
        val targetCodec: VideoCodec,
        val w: Int,
        val h: Int,
        val targetFps: Int,
        val targetBitrate: Int,
        val bitrateMode: Int?,
        val lowLatency: Boolean,
        val operatingRate: Boolean
    )

    fun start(): Surface {
        val alignedW = (width and 15.inv()).coerceAtLeast(320)
        val alignedH = (height and 15.inv()).coerceAtLeast(320)
        val safeW = minOf(alignedW, 1280)
        val safeH = minOf(alignedH, 1280)

        val attempts = listOf(
            // 1. Ideal: CBR + low-latency + operating rate
            EncoderAttempt(
                codec, alignedW, alignedH, fps, bitrateBps,
                bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                lowLatency = true,
                operatingRate = true
            ),
            // 2. MediaTek-friendly: omit BITRATE_MODE (vendor XML often omits CBR) while keeping KEY_LOW_LATENCY=1
            EncoderAttempt(
                codec, alignedW, alignedH, fps, bitrateBps,
                bitrateMode = null,
                lowLatency = true,
                operatingRate = true
            ),
            // 3. VBR + operating rate
            EncoderAttempt(
                codec, alignedW, alignedH, fps, bitrateBps,
                bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                lowLatency = false,
                operatingRate = true
            ),
            // 4. Safe 60fps default
            EncoderAttempt(
                codec, alignedW, alignedH, fps.coerceAtMost(60), bitrateBps,
                bitrateMode = null,
                lowLatency = false,
                operatingRate = false
            ),
            // 5. Ultimate H.264 60fps fallback
            EncoderAttempt(
                VideoCodec.H264, safeW, safeH, fps.coerceAtMost(60), minOf(bitrateBps, 8_000_000),
                bitrateMode = null,
                lowLatency = false,
                operatingRate = false
            )
        )

        var lastError: Throwable? = null
        var configuredEncoder: MediaCodec? = null
        var createdSurface: Surface? = null

        for (attempt in attempts) {
            var candidate: MediaCodec? = null
            try {
                val selectedName = selectPreferredEncoderName(attempt.targetCodec.mimeType)
                candidate = if (selectedName != null) {
                    MediaCodec.createByCodecName(selectedName)
                } else {
                    MediaCodec.createEncoderByType(attempt.targetCodec.mimeType)
                }

                val format = MediaFormat.createVideoFormat(attempt.targetCodec.mimeType, attempt.w, attempt.h).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, attempt.targetBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, attempt.targetFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                    if (attempt.operatingRate) {
                        setInteger(MediaFormat.KEY_OPERATING_RATE, attempt.targetFps)
                    }
                    if (attempt.bitrateMode != null) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, attempt.bitrateMode)
                    }
                    if (attempt.lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                }

                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = candidate.createInputSurface()
                candidate.start()

                configuredEncoder = candidate
                createdSurface = surface
                activeWidth = attempt.w
                activeHeight = attempt.h
                activeFps = attempt.targetFps
                activeCodec = attempt.targetCodec
                activeEncoderName = selectedName ?: candidate.name
                activeLowLatency = attempt.lowLatency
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

        cachedCsd = null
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
        val csd = cachedCsd
        if (csd != null && csd.isNotEmpty()) {
            emitVideoPayload(
                payload = csd,
                flags = PortalProtocol.FLAG_CODEC_CONFIG,
                timestampUs = cachedCsdTimestampUs
            )
        }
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

                            if (isConfig) {
                                cachedCsd = payload.copyOf()
                                cachedCsdTimestampUs = bufferInfo.presentationTimeUs
                            }

                            var flags: Byte = 0
                            if (isConfig) {
                                flags = (flags.toInt() or PortalProtocol.FLAG_CODEC_CONFIG.toInt()).toByte()
                            }
                            if (isKeyFrame) {
                                flags = (flags.toInt() or PortalProtocol.FLAG_KEYFRAME.toInt()).toByte()
                            }

                            emitVideoPayload(payload, flags, bufferInfo.presentationTimeUs)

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

    private fun emitVideoPayload(payload: ByteArray, flags: Byte, timestampUs: Long) {
        val frameId = frameIdCounter.incrementAndGet()
        if (payload.size <= PortalProtocol.MAX_ASSEMBLED_FRAME_BYTES) {
            // Emit each encoded NAL unit as a single atomic PortalFrame (transport channels handle
            // 16 KB USB bulk chunking underneath), preventing mid-frame fragment drops and syscall churn.
            val seq = sequenceCounter.incrementAndGet()
            val singleFlags = (
                flags.toInt() or
                    PortalProtocol.FLAG_FRAG_START.toInt() or
                    PortalProtocol.FLAG_FRAG_END.toInt()
                ).toByte()
            onEncodedFrame(
                PortalFrame(
                    opcode = PortalOpcode.VIDEO_NAL_UNIT,
                    channel = PortalChannel.VIDEO,
                    flags = singleFlags,
                    sequence = seq,
                    frameId = frameId,
                    fragIndex = 0,
                    fragCount = 1,
                    timestampUs = timestampUs,
                    payload = payload
                )
            )
            return
        }
        val baseSeq = sequenceCounter.get()
        val fragments = fragmenter.fragment(
            opcode = PortalOpcode.VIDEO_NAL_UNIT,
            channel = PortalChannel.VIDEO,
            flags = flags,
            baseSequence = baseSeq,
            frameId = frameId,
            timestampUs = timestampUs,
            payload = payload
        )
        sequenceCounter.addAndGet(fragments.size)
        for (frag in fragments) {
            onEncodedFrame(frag)
        }
    }

    companion object {
        private fun isSoftwareEncoderName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.startsWith("c2.android.") ||
                lower.startsWith("omx.google.") ||
                lower.contains(".sw.") ||
                lower.endsWith(".sw")
        }

        private fun encoderPriority(info: MediaCodecInfo): Int {
            val lower = info.name.lowercase()
            return when {
                lower.startsWith("c2.mtk.") -> 0
                lower.startsWith("omx.mtk.") -> 1
                !isSoftwareEncoderName(lower) -> 2
                else -> 3
            }
        }

        fun selectPreferredEncoderName(mimeType: String): String? {
            return runCatching {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                list.codecInfos
                    .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mimeType, ignoreCase = true) } }
                    .minByOrNull { encoderPriority(it) }
                    ?.name
            }.getOrNull()
        }

        fun probeEncoderCapabilities(): Map<VideoCodec, CodecCapabilityRange> {
            val result = LinkedHashMap<VideoCodec, CodecCapabilityRange>()
            val codecInfos = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            }.getOrNull() ?: return mapOf(
                VideoCodec.H264 to CodecCapabilityRange(1920, 1080, 16, 16, 60)
            )

            for (codec in listOf(VideoCodec.H265, VideoCodec.H264)) {
                val chosen = codecInfos
                    .filter {
                        it.isEncoder && it.supportedTypes.any { t -> t.equals(codec.mimeType, ignoreCase = true) }
                    }
                    .minByOrNull { encoderPriority(it) }
                    ?: continue

                val videoCaps = runCatching {
                    chosen.getCapabilitiesForType(codec.mimeType).videoCapabilities
                }.getOrNull() ?: continue

                val maxW = videoCaps.supportedWidths.upper.coerceAtLeast(320)
                val maxH = videoCaps.supportedHeights.upper.coerceAtLeast(320)
                val alignW = videoCaps.widthAlignment.coerceAtLeast(2)
                val alignH = videoCaps.heightAlignment.coerceAtLeast(2)

                val stepW = maxOf(16, alignW)
                val stepH = maxOf(16, alignH)
                val capLong = maxOf(maxW, maxH)
                val capShort = minOf(maxW, maxH)
                val fpsLimits = LinkedHashMap<Int, Int>()
                val standardResolutions = listOf(
                    854 to 480,
                    1280 to 720,
                    1920 to 1080,
                    2560 to 1440,
                    3840 to 2160
                )
                for ((probeW, probeH) in standardResolutions) {
                    val alignedW = ((probeW / stepW) * stepW).coerceAtLeast(stepW).coerceAtMost(capLong)
                    val alignedH = ((probeH / stepH) * stepH).coerceAtLeast(stepH).coerceAtMost(capShort)
                    if (alignedW < probeW - stepW || alignedH < probeH - stepH) {
                        continue
                    }
                    val fps = runCatching {
                        if (alignedW <= maxW && alignedH <= maxH && videoCaps.isSizeSupported(alignedW, alignedH)) {
                            videoCaps.getSupportedFrameRatesFor(alignedW, alignedH).upper.toInt()
                        } else if (alignedH <= maxW && alignedW <= maxH && videoCaps.isSizeSupported(alignedH, alignedW)) {
                            videoCaps.getSupportedFrameRatesFor(alignedH, alignedW).upper.toInt()
                        } else {
                            null
                        }
                    }.getOrNull()
                    if (fps != null && fps > 0) {
                        fpsLimits[probeH] = fps
                    }
                }

                val defaultFps = fpsLimits[1080]
                    ?: fpsLimits[720]
                    ?: runCatching { videoCaps.supportedFrameRates.upper.toInt() }.getOrNull()
                    ?: 60

                result[codec] = CodecCapabilityRange(
                    maxWidth = maxW,
                    maxHeight = maxH,
                    widthAlignment = alignW,
                    heightAlignment = alignH,
                    maxFpsAtDefault = defaultFps.coerceAtLeast(15),
                    fpsLimitsByHeight = fpsLimits
                )
            }

            if (result.isEmpty()) {
                result[VideoCodec.H264] = CodecCapabilityRange(1920, 1080, 16, 16, 60)
            }
            return result
        }

        fun describeAvailableEncoders(): String {
            val codecInfos = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            }.getOrNull() ?: return "MediaCodecList unavailable"

            val caps = probeEncoderCapabilities()
            val lines = mutableListOf<String>()
            for (codec in listOf(VideoCodec.H265, VideoCodec.H264)) {
                val chosen = codecInfos
                    .filter {
                        it.isEncoder && it.supportedTypes.any { t -> t.equals(codec.mimeType, ignoreCase = true) }
                    }
                    .minByOrNull { encoderPriority(it) }
                val range = caps[codec]
                if (chosen != null && range != null) {
                    lines += "${codec.name}: ${chosen.name} (${range.maxWidth}x${range.maxHeight}, maxFps=${range.maxFpsAtDefault})"
                }
            }
            return if (lines.isEmpty()) "No HW video encoders found" else lines.joinToString("\n")
        }
    }
}
