package com.slamzy.portal.core.display

enum class VideoCodec(val mimeType: String, val wireId: Byte) {
    H264("video/avc", 1),
    H265("video/hevc", 2);

    companion object {
        fun fromWireId(id: Byte): VideoCodec? = values().firstOrNull { it.wireId == id }
    }
}

enum class StreamQualityPreset(
    val maxWidth: Int,
    val maxHeight: Int,
    val targetFps: Int,
    val targetBitrateBps: Int
) {
    HD_60(1280, 720, 60, 8_000_000),
    FHD_60(1920, 1080, 60, 14_000_000),
    FHD_90(1920, 1080, 90, 18_000_000),
    FHD_120(1920, 1080, 120, 22_000_000)
}

data class DisplayProfile(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val refreshRateHz: Int,
    val supportedCodecs: Set<VideoCodec>,
    val maxDecodeWidth: Int,
    val maxDecodeHeight: Int,
    val maxDecodeFps: Int
)

data class DisplayNegotiationResult(
    val streamWidth: Int,
    val streamHeight: Int,
    val targetFps: Int,
    val bitrateBps: Int,
    val codec: VideoCodec,
    val applyNodeScaling: Boolean,
    val nodeTargetWidth: Int?,
    val nodeTargetHeight: Int?,
    val nodeTargetDensityDpi: Int?
)

object DisplayNegotiator {
    private const val MIN_DIMENSION_PX = 320
    private const val MIN_FPS = 30

    fun negotiate(
        hostProfile: DisplayProfile,
        requestedPreset: StreamQualityPreset,
        preferH265: Boolean,
        allowNodeDisplayScaling: Boolean
    ): DisplayNegotiationResult {
        val codec = if (preferH265 && VideoCodec.H265 in hostProfile.supportedCodecs) {
            VideoCodec.H265
        } else {
            VideoCodec.H264
        }

        val effectiveHostWidth = maxOf(hostProfile.widthPx, hostProfile.heightPx)
        val effectiveHostHeight = minOf(hostProfile.widthPx, hostProfile.heightPx)
        val effectiveDecodeWidth = maxOf(hostProfile.maxDecodeWidth, hostProfile.maxDecodeHeight)
        val effectiveDecodeHeight = minOf(hostProfile.maxDecodeWidth, hostProfile.maxDecodeHeight)

        val rawWidth = minOf(requestedPreset.maxWidth, effectiveHostWidth, effectiveDecodeWidth)
        val rawHeight = minOf(requestedPreset.maxHeight, effectiveHostHeight, effectiveDecodeHeight)

        val streamWidth = alignEven(rawWidth.coerceAtLeast(MIN_DIMENSION_PX))
        val streamHeight = alignEven(rawHeight.coerceAtLeast(MIN_DIMENSION_PX))

        val targetFps = minOf(
            requestedPreset.targetFps,
            hostProfile.refreshRateHz.coerceAtLeast(MIN_FPS),
            hostProfile.maxDecodeFps.coerceAtLeast(MIN_FPS)
        ).coerceAtLeast(MIN_FPS)

        val requestedPixels = (requestedPreset.maxWidth.toDouble() * requestedPreset.maxHeight.toDouble())
            .coerceAtLeast(1.0)
        val negotiatedPixels = streamWidth.toDouble() * streamHeight.toDouble()
        val pixelScale = (negotiatedPixels / requestedPixels).coerceIn(0.25, 1.0)
        val fpsScale = (targetFps.toDouble() / requestedPreset.targetFps.toDouble()).coerceIn(0.25, 1.0)
        val bitrateBps = (requestedPreset.targetBitrateBps * pixelScale * fpsScale)
            .toInt()
            .coerceIn(2_000_000, requestedPreset.targetBitrateBps)

        val clampedDpi = hostProfile.densityDpi.coerceIn(120, 640)

        return DisplayNegotiationResult(
            streamWidth = streamWidth,
            streamHeight = streamHeight,
            targetFps = targetFps,
            bitrateBps = bitrateBps,
            codec = codec,
            applyNodeScaling = allowNodeDisplayScaling,
            nodeTargetWidth = if (allowNodeDisplayScaling) streamWidth else null,
            nodeTargetHeight = if (allowNodeDisplayScaling) streamHeight else null,
            nodeTargetDensityDpi = if (allowNodeDisplayScaling) clampedDpi else null
        )
    }

    private fun alignEven(value: Int): Int {
        val even = value and 1.inv()
        return if (even >= 2) even else 2
    }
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
