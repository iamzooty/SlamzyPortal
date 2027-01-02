package com.slamzy.portal.host.display

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import com.slamzy.portal.core.display.CodecCapabilityRange
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.VideoCodec
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class DisplayProfiler(private val context: Context) {

    fun profile(): DisplayProfile {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val display = resolveDisplay(windowManager)
        val (rawWidth, rawHeight) = resolveScreenBounds(windowManager, display)

        // Landscape-canonical bounds for DisplayProfile reporting
        val widthPx = max(rawWidth, rawHeight).coerceAtLeast(640)
        val heightPx = min(rawWidth, rawHeight).coerceAtLeast(360)

        val densityDpi = context.resources.displayMetrics.densityDpi.coerceIn(120, 640)
        val maxRefreshRateHz = resolveMaxRefreshRateHz(display)
        val decoderCapsMap = scanHardwareDecoders()
        val supportedCodecs = decoderCapsMap.keys.ifEmpty { setOf(VideoCodec.H264) }

        val bestWidth = decoderCapsMap.values.maxOfOrNull { it.maxWidth } ?: 1920
        val bestHeight = decoderCapsMap.values.maxOfOrNull { it.maxHeight } ?: 1080
        val bestFps = decoderCapsMap.values.maxOfOrNull { it.maxFpsAtDefault } ?: maxRefreshRateHz

        return DisplayProfile(
            widthPx = widthPx,
            heightPx = heightPx,
            densityDpi = densityDpi,
            maxRefreshRateHz = maxRefreshRateHz,
            supportedCodecs = supportedCodecs,
            decoderCapabilities = decoderCapsMap,
            maxDecodeWidth = bestWidth.coerceAtLeast(1280),
            maxDecodeHeight = bestHeight.coerceAtLeast(720),
            maxDecodeFps = bestFps.coerceAtLeast(30)
        )
    }

    private fun resolveDisplay(windowManager: WindowManager): Display? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        }
    }

    private fun resolveScreenBounds(windowManager: WindowManager, display: Display?): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            val w = bounds.width()
            val h = bounds.height()
            if (w > 0 && h > 0) {
                return w to h
            }
        }
        val metrics = DisplayMetrics()
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                return metrics.widthPixels to metrics.heightPixels
            }
        }
        val fallback = context.resources.displayMetrics
        return fallback.widthPixels to fallback.heightPixels
    }

    private fun resolveMaxRefreshRateHz(display: Display?): Int {
        if (display == null) return 60
        val modes = display.supportedModes?.map { it.refreshRate }.orEmpty()
        return computeMaxRefreshRateHz(modes, display.refreshRate)
    }

    private fun scanHardwareDecoders(): Map<VideoCodec, CodecCapabilityRange> {
        val codecInfos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Throwable) {
            emptyArray<MediaCodecInfo>()
        }

        val result = LinkedHashMap<VideoCodec, CodecCapabilityRange>()
        for (codec in VideoCodec.values()) {
            val matching = codecInfos.filter { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.equals(codec.mimeType, ignoreCase = true) }
            }
            if (matching.isEmpty()) continue

            val hardwareInfos = matching.filter { isHardwareDecoder(it) }
            val candidates = hardwareInfos.ifEmpty { matching }

            var bestRange: CodecCapabilityRange? = null
            for (info in candidates) {
                val range = extractCapabilityRange(info, codec.mimeType) ?: continue
                bestRange = mergeCodecCapabilityRanges(bestRange, range)
            }
            if (bestRange != null) {
                result[codec] = bestRange
            }
        }

        if (result.isEmpty()) {
            result[VideoCodec.H264] = CodecCapabilityRange(
                maxWidth = 1920,
                maxHeight = 1080,
                widthAlignment = 16,
                heightAlignment = 16,
                maxFpsAtDefault = 60,
                fpsLimitsByHeight = mapOf(720 to 60, 1080 to 60)
            )
        }
        return result
    }

    private fun extractCapabilityRange(
        info: MediaCodecInfo,
        mimeType: String
    ): CodecCapabilityRange? {
        val caps = try {
            info.getCapabilitiesForType(mimeType)
        } catch (_: Throwable) {
            return null
        } ?: return null
        val videoCaps = caps.videoCapabilities ?: return null

        val maxWidth = videoCaps.supportedWidths.upper.coerceAtLeast(640)
        val maxHeight = videoCaps.supportedHeights.upper.coerceAtLeast(360)
        val widthAlignment = videoCaps.widthAlignment.coerceAtLeast(2)
        val heightAlignment = videoCaps.heightAlignment.coerceAtLeast(2)
        val globalMaxFps = videoCaps.supportedFrameRates.upper.coerceAtLeast(30)

        val fpsByHeight = LinkedHashMap<Int, Int>()
        for ((probeW, probeH) in PROBE_RESOLUTIONS) {
            val w = alignUpOrClamp(probeW, widthAlignment, maxWidth)
            val h = alignUpOrClamp(probeH, heightAlignment, maxHeight)
            val supported = runCatching { videoCaps.isSizeSupported(w, h) }.getOrDefault(false)
            if (supported) {
                val fps = runCatching {
                    videoCaps.getSupportedFrameRatesFor(w, h).upper.roundToInt()
                }.getOrElse { globalMaxFps }.coerceAtLeast(30)
                fpsByHeight[probeH] = max(fpsByHeight[probeH] ?: 0, fps)
            }
        }

        val defaultFps = fpsByHeight[1080]
            ?: fpsByHeight[720]
            ?: fpsByHeight.values.maxOrNull()
            ?: globalMaxFps

        return CodecCapabilityRange(
            maxWidth = maxWidth,
            maxHeight = maxHeight,
            widthAlignment = widthAlignment,
            heightAlignment = heightAlignment,
            maxFpsAtDefault = defaultFps.coerceAtLeast(30),
            fpsLimitsByHeight = fpsByHeight
        )
    }

    companion object {
        private val PROBE_RESOLUTIONS = listOf(
            854 to 480,
            1280 to 720,
            1920 to 1080,
            2560 to 1440,
            3840 to 2160
        )

        /**
         * Probed maximum refresh rate across supported Display.Mode values.
         * Never clamps to 60 Hz or 120 Hz so 144 Hz, 165 Hz, 240 Hz+ panels are preserved.
         */
        fun computeMaxRefreshRateHz(supportedModeRates: List<Float>, fallbackRate: Float = 60f): Int {
            val maxRate = (supportedModeRates + fallbackRate)
                .filter { it.isFinite() && it > 1f }
                .maxOrNull() ?: 60f
            return maxRate.roundToInt().coerceAtLeast(30)
        }

        fun isHardwareDecoder(info: MediaCodecInfo): Boolean {
            val name = info.name.lowercase()
            if (name.startsWith("c2.android.") || name.startsWith("omx.google.")) {
                return false
            }
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                name.startsWith("c2.") || name.startsWith("omx.")
            }
        }

        fun mergeCodecCapabilityRanges(
            existing: CodecCapabilityRange?,
            incoming: CodecCapabilityRange
        ): CodecCapabilityRange {
            if (existing == null) return incoming
            val mergedFpsMap = LinkedHashMap<Int, Int>(existing.fpsLimitsByHeight)
            for ((height, fps) in incoming.fpsLimitsByHeight) {
                mergedFpsMap[height] = max(mergedFpsMap[height] ?: 0, fps)
            }
            return CodecCapabilityRange(
                maxWidth = max(existing.maxWidth, incoming.maxWidth),
                maxHeight = max(existing.maxHeight, incoming.maxHeight),
                widthAlignment = min(existing.widthAlignment, incoming.widthAlignment).coerceAtLeast(2),
                heightAlignment = min(existing.heightAlignment, incoming.heightAlignment).coerceAtLeast(2),
                maxFpsAtDefault = max(existing.maxFpsAtDefault, incoming.maxFpsAtDefault),
                fpsLimitsByHeight = mergedFpsMap
            )
        }

        private fun alignUpOrClamp(value: Int, alignment: Int, maxBound: Int): Int {
            val step = alignment.coerceAtLeast(2)
            val aligned = ((value + step - 1) / step) * step
            return aligned.coerceAtMost((maxBound / step) * step).coerceAtLeast(step)
        }
    }
}
