package com.slamzy.portal.host

import com.slamzy.portal.core.display.CodecCapabilityRange
import com.slamzy.portal.core.display.CodecPreference
import com.slamzy.portal.core.display.DisplayNegotiator
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.NodeDisplayCapabilities
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.host.display.AspectRatioSurfaceView
import com.slamzy.portal.host.display.DisplayProfiler
import com.slamzy.portal.host.input.HostInputMapper
import com.slamzy.portal.host.input.RawTouchPointer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import kotlin.math.abs

class DisplayProfilerAndAspectTest {

    @Test
    fun displayProfilerSupports144Hz165HzAnd240HzWithoutHardcodedCaps() {
        assertEquals(144, DisplayProfiler.computeMaxRefreshRateHz(listOf(60f, 90f, 120f, 144f), 60f))
        assertEquals(165, DisplayProfiler.computeMaxRefreshRateHz(listOf(60f, 144f, 165.0f), 120f))
        assertEquals(240, DisplayProfiler.computeMaxRefreshRateHz(listOf(60f, 120f, 240f), 60f))

        val merged = DisplayProfiler.mergeCodecCapabilityRanges(
            existing = CodecCapabilityRange(
                maxWidth = 1920,
                maxHeight = 1080,
                maxFpsAtDefault = 120,
                fpsLimitsByHeight = mapOf(720 to 165, 1080 to 120)
            ),
            incoming = CodecCapabilityRange(
                maxWidth = 3840,
                maxHeight = 2160,
                maxFpsAtDefault = 144,
                fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144, 2160 to 60)
            )
        )
        assertEquals(3840, merged.maxWidth)
        assertEquals(2160, merged.maxHeight)
        assertEquals(144, merged.maxFpsAtDefault)
        assertEquals(165, merged.maxFpsFor(1280, 720))

        // Verify DisplayNegotiator integrates with probed 165 Hz Host profile and 90 Hz Node panel
        val hostProfile165 = DisplayProfile(
            widthPx = 2400,
            heightPx = 1080,
            densityDpi = 420,
            maxRefreshRateHz = DisplayProfiler.computeMaxRefreshRateHz(listOf(60f, 120f, 165f)),
            supportedCodecs = setOf(VideoCodec.H265, VideoCodec.H264),
            decoderCapabilities = mapOf(VideoCodec.H265 to merged)
        )
        val nodeCaps = NodeDisplayCapabilities(
            nativeWidthPx = 720,
            nativeHeightPx = 1612,
            densityDpi = 320,
            physicalRefreshRateHz = 90,
            supportedCodecs = setOf(VideoCodec.H265),
            encoderCapabilities = mapOf(
                VideoCodec.H265 to CodecCapabilityRange(
                    maxWidth = 1920,
                    maxHeight = 1080,
                    maxFpsAtDefault = 165,
                    fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144)
                )
            )
        )
        val negotiated = DisplayNegotiator.negotiate(
            hostProfile = hostProfile165,
            nodeCaps = nodeCaps,
            settings = StreamSettings(fpsLimit = 0, codecPreference = CodecPreference.AUTO)
        )
        assertEquals(165, negotiated.targetFps)
        assertEquals(90, negotiated.nodePhysicalRefreshRateHz)
        assertEquals(720, negotiated.streamWidth)
        assertEquals(1616, negotiated.streamHeight)
    }

    @Test
    fun aspectRatioSurfaceViewAndInputCaptureViewShareExactViewportRect() {
        val containerW = 2400
        val containerH = 1080

        // Portrait 720x1616 stream inside landscape 2400x1080 container
        val portraitViewport = AspectRatioSurfaceView.computeViewport(containerW, containerH, 720, 1616)
        val (measuredW, measuredH) = AspectRatioSurfaceView.computeMeasuredDimensions(containerW, containerH, 720, 1616)

        val mapper = HostInputMapper()
        mapper.updateViewport(containerW.toFloat(), containerH.toFloat(), 720, 1616)
        val inputViewport = mapper.currentViewport()

        assertEquals(portraitViewport.leftPx, inputViewport.leftPx, 0.001f)
        assertEquals(portraitViewport.topPx, inputViewport.topPx, 0.001f)
        assertEquals(portraitViewport.widthPx, inputViewport.widthPx, 0.001f)
        assertEquals(portraitViewport.heightPx, inputViewport.heightPx, 0.001f)
        assertEquals(measuredW.toFloat(), inputViewport.widthPx, 1.0f)
        assertEquals(measuredH.toFloat(), inputViewport.heightPx, 1.0f)
        assertEquals(containerH, measuredH)

        // Aspect ratio preserved without double-shrinking
        val expectedAspect = 720f / 1616f
        val actualAspect = measuredW.toFloat() / measuredH.toFloat()
        assertEquals(expectedAspect, actualAspect, 0.01f)

        // Touch at left edge of centered SurfaceView maps to normalizedX = 0.0; right edge -> 1.0
        val leftTouch = mapper.mapTouch(
            action = TouchAction.DOWN,
            actionIndex = 0,
            pointers = listOf(RawTouchPointer(1, inputViewport.leftPx, containerH / 2f, 1.0f)),
            eventTimeMs = 100L
        )
        assertNotNull(leftTouch)
        assertEquals(0.0f, leftTouch!!.pointers[0].normalizedX, 0.001f)
        assertEquals(0.5f, leftTouch.pointers[0].normalizedY, 0.001f)

        val rightTouch = mapper.mapTouch(
            action = TouchAction.MOVE,
            actionIndex = 0,
            pointers = listOf(RawTouchPointer(1, inputViewport.leftPx + inputViewport.widthPx, containerH.toFloat(), 1.0f)),
            eventTimeMs = 110L
        )
        assertNotNull(rightTouch)
        assertEquals(1.0f, rightTouch!!.pointers[0].normalizedX, 0.001f)
        assertEquals(1.0f, rightTouch.pointers[0].normalizedY, 0.001f)

        // Landscape 1920x1080 stream inside 2400x1080 container fills full height (no double-shrinking)
        val (landW, landH) = AspectRatioSurfaceView.computeMeasuredDimensions(2400, 1080, 1920, 1080)
        assertEquals(1920, landW)
        assertEquals(1080, landH)
        assertEquals(16f / 9f, landW.toFloat() / landH.toFloat(), 0.001f)
        assertEquals(abs(240f - AspectRatioSurfaceView.computeViewport(2400, 1080, 1920, 1080).leftPx) < 0.01f, true)
    }
}
