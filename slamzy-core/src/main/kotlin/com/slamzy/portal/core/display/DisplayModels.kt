package com.slamzy.portal.core.display

import kotlin.math.roundToInt

enum class VideoCodec(val mimeType: String, val wireId: Byte) {
    H264("video/avc", 1),
    H265("video/hevc", 2);

    companion object {
        fun fromWireId(id: Byte): VideoCodec? = values().firstOrNull { it.wireId == id }
    }
}

enum class CaptureMode(val wireId: Byte) {
    MIRROR(1),
    VIRTUAL_DISPLAY(2);

    companion object {
        fun fromWireId(id: Byte): CaptureMode? = values().firstOrNull { it.wireId == id }
    }
}

enum class CodecPreference(val wireId: Byte) {
    AUTO(0),
    H265(1),
    H264(2);

    companion object {
        fun fromWireId(id: Byte): CodecPreference? = values().firstOrNull { it.wireId == id }
    }
}

data class CodecCapabilityRange(
    val maxWidth: Int,
    val maxHeight: Int,
    val widthAlignment: Int = 16,
    val heightAlignment: Int = 16,
    val maxFpsAtDefault: Int = 60,
    val fpsLimitsByHeight: Map<Int, Int> = emptyMap()
) {
    fun maxFpsFor(width: Int, height: Int): Int {
        if (width <= 0 || height <= 0) {
            return maxFpsAtDefault.coerceAtLeast(1)
        }
        if (fpsLimitsByHeight.isEmpty()) {
            return maxFpsAtDefault.coerceAtLeast(1)
        }
        fpsLimitsByHeight[height]?.let { return it.coerceAtLeast(1) }
        val shortEdge = minOf(width, height)
        fpsLimitsByHeight[shortEdge]?.let { return it.coerceAtLeast(1) }

        val sortedKeys = fpsLimitsByHeight.keys.sorted()
        val ceilingKey = sortedKeys.firstOrNull { it >= shortEdge } ?: sortedKeys.lastOrNull()
        val matched = if (ceilingKey != null) fpsLimitsByHeight[ceilingKey] else null
        return (matched ?: maxFpsAtDefault).coerceAtLeast(1)
    }

    fun isSizeSupported(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val capLong = maxOf(maxWidth, maxHeight)
        val capShort = minOf(maxWidth, maxHeight)
        val wLong = maxOf(width, height)
        val wShort = minOf(width, height)
        return wLong <= capLong && wShort <= capShort
    }
}

data class StreamSettings(
    val resolutionScale: Float = 1.0f,
    val maxShortEdgePx: Int = 0,
    val fpsLimit: Int = 0,
    val codecPreference: CodecPreference = CodecPreference.AUTO,
    val bitrateBps: Int = 0,
    val audioEnabled: Boolean = true,
    val blankNodeScreen: Boolean = false,
    val disableNodeCharging: Boolean = false,
    val captureMode: CaptureMode = CaptureMode.MIRROR
)

data class DisplayProfile(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val maxRefreshRateHz: Int,
    val supportedCodecs: Set<VideoCodec>,
    val decoderCapabilities: Map<VideoCodec, CodecCapabilityRange> = emptyMap(),
    val maxDecodeWidth: Int = 1920,
    val maxDecodeHeight: Int = 1080,
    val maxDecodeFps: Int = maxRefreshRateHz
) {
    fun decoderCapabilitiesFor(codec: VideoCodec): CodecCapabilityRange {
        return decoderCapabilities[codec]
            ?: CodecCapabilityRange(
                maxWidth = maxDecodeWidth,
                maxHeight = maxDecodeHeight,
                widthAlignment = 16,
                heightAlignment = 16,
                maxFpsAtDefault = maxDecodeFps
            )
    }
}

data class NodeDisplayCapabilities(
    val nativeWidthPx: Int,
    val nativeHeightPx: Int,
    val densityDpi: Int,
    val physicalRefreshRateHz: Int,
    val supportedCodecs: Set<VideoCodec>,
    val encoderCapabilities: Map<VideoCodec, CodecCapabilityRange>,
    val audioCaptureAvailable: Boolean = true,
    val uinputAvailable: Boolean = true
) {
    fun encoderCapabilitiesFor(codec: VideoCodec): CodecCapabilityRange {
        return encoderCapabilities[codec]
            ?: encoderCapabilities.values.firstOrNull()
            ?: CodecCapabilityRange(maxWidth = 1920, maxHeight = 1080)
    }
}

data class DisplayNegotiationResult(
    val streamWidth: Int,
    val streamHeight: Int,
    val targetFps: Int,
    val bitrateBps: Int,
    val codec: VideoCodec,
    val captureMode: CaptureMode = CaptureMode.MIRROR,
    val audioEnabled: Boolean = true,
    val blankNodeScreen: Boolean = false,
    val disableNodeCharging: Boolean = false,
    val hostMaxRefreshRateHz: Int = targetFps,
    val hostDecoderMaxFps: Int = targetFps,
    val nodeEncoderMaxFps: Int = targetFps,
    val nodePhysicalRefreshRateHz: Int = 60,
    val nodeNativeWidthPx: Int = streamWidth,
    val nodeNativeHeightPx: Int = streamHeight
)

object DisplayNegotiator {
    private const val MIN_SHORT_EDGE_PX = 320
    private const val MIN_FPS = 15
    private const val MACROBLOCK_ALIGNMENT = 16

    fun negotiate(
        hostProfile: DisplayProfile,
        nodeCaps: NodeDisplayCapabilities,
        settings: StreamSettings = StreamSettings(),
        isWifiTransport: Boolean = false
    ): DisplayNegotiationResult {
        val commonCodecs = hostProfile.supportedCodecs.intersect(nodeCaps.supportedCodecs)
        val codec = when (settings.codecPreference) {
            CodecPreference.H265 -> when {
                VideoCodec.H265 in commonCodecs -> VideoCodec.H265
                VideoCodec.H264 in commonCodecs -> VideoCodec.H264
                else -> nodeCaps.supportedCodecs.firstOrNull()
                    ?: hostProfile.supportedCodecs.firstOrNull()
                    ?: VideoCodec.H264
            }
            CodecPreference.H264 -> when {
                VideoCodec.H264 in commonCodecs -> VideoCodec.H264
                VideoCodec.H265 in commonCodecs -> VideoCodec.H265
                else -> nodeCaps.supportedCodecs.firstOrNull()
                    ?: hostProfile.supportedCodecs.firstOrNull()
                    ?: VideoCodec.H264
            }
            CodecPreference.AUTO -> when {
                VideoCodec.H265 in commonCodecs -> VideoCodec.H265
                VideoCodec.H264 in commonCodecs -> VideoCodec.H264
                else -> commonCodecs.firstOrNull()
                    ?: nodeCaps.supportedCodecs.firstOrNull()
                    ?: hostProfile.supportedCodecs.firstOrNull()
                    ?: VideoCodec.H264
            }
        }

        // In VIRTUAL_DISPLAY mode, adopt the Host's exact resolution and aspect ratio so the
        // headless Compute Node renders natively for the Host screen (e.g. 1080x2400 or 1920x1080).
        // In MIRROR mode, preserve the Compute Node's native display aspect ratio.
        val sourceW = if (settings.captureMode == CaptureMode.VIRTUAL_DISPLAY) {
            hostProfile.widthPx.coerceAtLeast(MIN_SHORT_EDGE_PX)
        } else {
            nodeCaps.nativeWidthPx.coerceAtLeast(MIN_SHORT_EDGE_PX)
        }
        val sourceH = if (settings.captureMode == CaptureMode.VIRTUAL_DISPLAY) {
            hostProfile.heightPx.coerceAtLeast(MIN_SHORT_EDGE_PX)
        } else {
            nodeCaps.nativeHeightPx.coerceAtLeast(MIN_SHORT_EDGE_PX)
        }

        val scale = (if (settings.resolutionScale.isFinite()) settings.resolutionScale else 1.0f)
            .coerceIn(0.25f, 1.0f)
        var w = sourceW.toFloat() * scale
        var h = sourceH.toFloat() * scale

        if (settings.maxShortEdgePx > 0) {
            val currentShort = minOf(w, h)
            if (currentShort > settings.maxShortEdgePx.toFloat()) {
                val capRatio = settings.maxShortEdgePx.toFloat() / currentShort
                w *= capRatio
                h *= capRatio
            }
        }

        val nodeEncCaps = nodeCaps.encoderCapabilitiesFor(codec)
        val hostDecCaps = hostProfile.decoderCapabilitiesFor(codec)

        val capLong = minOf(
            maxOf(nodeEncCaps.maxWidth, nodeEncCaps.maxHeight),
            maxOf(hostDecCaps.maxWidth, hostDecCaps.maxHeight)
        ).coerceAtLeast(MIN_SHORT_EDGE_PX)
        val capShort = minOf(
            minOf(nodeEncCaps.maxWidth, nodeEncCaps.maxHeight),
            minOf(hostDecCaps.maxWidth, hostDecCaps.maxHeight)
        ).coerceAtLeast(MIN_SHORT_EDGE_PX)

        val (boundW, boundH) = if (sourceW >= sourceH) capLong to capShort else capShort to capLong
        if (w > boundW.toFloat() || h > boundH.toFloat()) {
            val clampScale = minOf(boundW.toFloat() / w, boundH.toFloat() / h)
            w *= clampScale
            h *= clampScale
        }

        val minEdge = minOf(w, h)
        if (minEdge < MIN_SHORT_EDGE_PX.toFloat() && minEdge > 0f) {
            val minScale = MIN_SHORT_EDGE_PX.toFloat() / minEdge
            w *= minScale
            h *= minScale
        }

        val alignW = lcm(
            MACROBLOCK_ALIGNMENT,
            maxOf(nodeEncCaps.widthAlignment, hostDecCaps.widthAlignment, 2)
        )
        val alignH = lcm(
            MACROBLOCK_ALIGNMENT,
            maxOf(nodeEncCaps.heightAlignment, hostDecCaps.heightAlignment, 2)
        )

        val effectiveMaxW = maxOf(boundW, MIN_SHORT_EDGE_PX)
        val effectiveMaxH = maxOf(boundH, MIN_SHORT_EDGE_PX)
        val streamWidth = alignDimension(w, alignW, MIN_SHORT_EDGE_PX, effectiveMaxW)
        val streamHeight = alignDimension(h, alignH, MIN_SHORT_EDGE_PX, effectiveMaxH)

        val hostRefreshHz = hostProfile.maxRefreshRateHz.coerceAtLeast(MIN_FPS)
        val hostDecoderMaxFps = hostDecCaps.maxFpsFor(streamWidth, streamHeight).coerceAtLeast(MIN_FPS)
        val hostMaxFps = minOf(hostRefreshHz, hostDecoderMaxFps)
        val nodeEncoderMaxFps = nodeEncCaps.maxFpsFor(streamWidth, streamHeight).coerceAtLeast(MIN_FPS)
        val maxNegotiableFps = minOf(hostMaxFps, nodeEncoderMaxFps).coerceAtLeast(MIN_FPS)

        val targetFps = if (settings.fpsLimit <= 0) {
            maxNegotiableFps
        } else {
            minOf(settings.fpsLimit, maxNegotiableFps).coerceAtLeast(MIN_FPS)
        }

        val bitrateBps = if (settings.bitrateBps > 0) {
            settings.bitrateBps.coerceIn(1_000_000, 60_000_000)
        } else {
            val bppFactor = if (codec == VideoCodec.H265) 0.08 else 0.12
            val autoMax = if (isWifiTransport) 8_000_000.0 else 35_000_000.0
            (streamWidth.toDouble() * streamHeight.toDouble() * targetFps.toDouble() * bppFactor)
                .coerceIn(2_000_000.0, autoMax)
                .toInt()
        }

        return DisplayNegotiationResult(
            streamWidth = streamWidth,
            streamHeight = streamHeight,
            targetFps = targetFps,
            bitrateBps = bitrateBps,
            codec = codec,
            captureMode = settings.captureMode,
            audioEnabled = settings.audioEnabled && nodeCaps.audioCaptureAvailable,
            blankNodeScreen = settings.blankNodeScreen,
            disableNodeCharging = settings.disableNodeCharging,
            hostMaxRefreshRateHz = hostRefreshHz,
            hostDecoderMaxFps = hostDecoderMaxFps,
            nodeEncoderMaxFps = nodeEncoderMaxFps,
            nodePhysicalRefreshRateHz = nodeCaps.physicalRefreshRateHz,
            nodeNativeWidthPx = nodeCaps.nativeWidthPx,
            nodeNativeHeightPx = nodeCaps.nativeHeightPx
        )
    }

    private fun alignDimension(value: Float, alignment: Int, minPx: Int, maxPx: Int): Int {
        val step = alignment.coerceAtLeast(2)
        val rounded = (value / step).roundToInt() * step
        val clampedMax = (maxPx / step) * step
        val clampedMin = ((minPx + step - 1) / step) * step
        val effectiveMax = maxOf(clampedMax, clampedMin)
        return rounded.coerceIn(clampedMin, effectiveMax)
    }

    private fun lcm(a: Int, b: Int): Int {
        val safeA = a.coerceAtLeast(1)
        val safeB = b.coerceAtLeast(1)
        return (safeA / gcd(safeA, safeB)) * safeB
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}

data class ViewportRect(
    val leftPx: Float,
    val topPx: Float,
    val widthPx: Float,
    val heightPx: Float
)

object DisplayScalerMath {
    fun computeAspectFitViewport(
        viewWidth: Float,
        viewHeight: Float,
        streamWidth: Int,
        streamHeight: Int
    ): ViewportRect {
        if (!viewWidth.isFinite() || !viewHeight.isFinite() ||
            viewWidth <= 0f || viewHeight <= 0f ||
            streamWidth <= 0 || streamHeight <= 0
        ) {
            return ViewportRect(0f, 0f, 0f, 0f)
        }
        val scale = minOf(viewWidth / streamWidth.toFloat(), viewHeight / streamHeight.toFloat())
        val fittedWidth = streamWidth.toFloat() * scale
        val fittedHeight = streamHeight.toFloat() * scale
        val left = (viewWidth - fittedWidth) / 2f
        val top = (viewHeight - fittedHeight) / 2f
        return ViewportRect(
            leftPx = left,
            topPx = top,
            widthPx = fittedWidth,
            heightPx = fittedHeight
        )
    }

    fun normalizeViewCoordinate(
        viewX: Float,
        viewY: Float,
        viewport: ViewportRect
    ): Pair<Float, Float>? {
        if (!viewX.isFinite() || !viewY.isFinite() ||
            !viewport.leftPx.isFinite() || !viewport.topPx.isFinite() ||
            !viewport.widthPx.isFinite() || !viewport.heightPx.isFinite() ||
            viewport.widthPx <= 0f || viewport.heightPx <= 0f
        ) {
            return null
        }
        val normalizedX = ((viewX - viewport.leftPx) / viewport.widthPx).coerceIn(0f, 1f)
        val normalizedY = ((viewY - viewport.topPx) / viewport.heightPx).coerceIn(0f, 1f)
        return normalizedX to normalizedY
    }
}
