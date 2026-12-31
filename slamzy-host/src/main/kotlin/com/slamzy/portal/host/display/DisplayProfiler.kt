package com.slamzy.portal.host.display

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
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

        // Ensure landscape-canonical max dimension ordering for external display negotiation
        val widthPx = max(rawWidth, rawHeight).coerceAtLeast(640)
        val heightPx = min(rawWidth, rawHeight).coerceAtLeast(360)

        val densityDpi = context.resources.displayMetrics.densityDpi.coerceIn(120, 640)
        val refreshRateHz = resolveMaxRefreshRateHz(display)
        val decoderCaps = scanHardwareDecoders()

        return DisplayProfile(
            widthPx = widthPx,
            heightPx = heightPx,
            densityDpi = densityDpi,
            refreshRateHz = refreshRateHz,
            supportedCodecs = decoderCaps.supportedCodecs,
            maxDecodeWidth = decoderCaps.maxWidth,
            maxDecodeHeight = decoderCaps.maxHeight,
            maxDecodeFps = decoderCaps.maxFps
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
        val modes = display.supportedModes
        val maxRate = modes?.maxOfOrNull { it.refreshRate } ?: display.refreshRate
        return maxRate.roundToInt().coerceIn(30, 240)
    }

    private data class DecoderCapabilities(
        val supportedCodecs: Set<VideoCodec>,
        val maxWidth: Int,
        val maxHeight: Int,
        val maxFps: Int
    )

    private fun scanHardwareDecoders(): DecoderCapabilities {
        val supported = linkedSetOf<VideoCodec>()
        var bestWidth = 1920
        var bestHeight = 1080
        var bestFps = 60
        var foundHardware = false

        val codecInfos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Throwable) {
            emptyArray<MediaCodecInfo>()
        }

        for (codec in VideoCodec.values()) {
            var codecSupported = false
            for (info in codecInfos) {
                if (info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(codec.mimeType, ignoreCase = true) }) continue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !info.isHardwareAccelerated && foundHardware) {
                    continue
                }

                val caps = try {
                    info.getCapabilitiesForType(codec.mimeType)
                } catch (_: Throwable) {
                    null
                } ?: continue

                val videoCaps = caps.videoCapabilities ?: continue
                codecSupported = true
                val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isHardwareAccelerated else true
                if (isHw) {
                    foundHardware = true
                }

                val wUpper = videoCaps.supportedWidths.upper
                val hUpper = videoCaps.supportedHeights.upper
                val fpsUpper = try {
                    videoCaps.getSupportedFrameRatesFor(
                        min(1920, wUpper),
                        min(1080, hUpper)
                    ).upper.roundToInt()
                } catch (_: Throwable) {
                    videoCaps.supportedFrameRates.upper.roundToInt()
                }

                if (wUpper >= bestWidth && hUpper >= bestHeight) {
                    bestWidth = wUpper
                    bestHeight = hUpper
                }
                if (fpsUpper > bestFps) {
                    bestFps = fpsUpper
                }
            }
            if (codecSupported) {
                supported.add(codec)
            }
        }

        if (supported.isEmpty()) {
            supported.add(VideoCodec.H264)
        }

        return DecoderCapabilities(
            supportedCodecs = supported,
            maxWidth = bestWidth.coerceAtLeast(1280),
            maxHeight = bestHeight.coerceAtLeast(720),
            maxFps = bestFps.coerceIn(60, 240)
        )
    }
}
