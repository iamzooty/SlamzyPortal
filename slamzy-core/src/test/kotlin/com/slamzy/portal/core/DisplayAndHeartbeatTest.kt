package com.slamzy.portal.core

import com.slamzy.portal.core.display.CaptureMode
import com.slamzy.portal.core.display.CodecCapabilityRange
import com.slamzy.portal.core.display.CodecPreference
import com.slamzy.portal.core.display.DisplayNegotiator
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.DisplayScalerMath
import com.slamzy.portal.core.display.NodeDisplayCapabilities
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.session.ConnectionState
import com.slamzy.portal.core.session.HeartbeatConfig
import com.slamzy.portal.core.session.HeartbeatReconnectStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DisplayAndHeartbeatTest {

    @Test
    fun dynamicFpsNegotiates144HzAnd165HzWithoutHardcodedCapsAndDecouplesNodePanelRefresh() {
        val nodeCaps = NodeDisplayCapabilities(
            nativeWidthPx = 720,
            nativeHeightPx = 1612,
            densityDpi = 320,
            physicalRefreshRateHz = 90,
            supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
            encoderCapabilities = mapOf(
                VideoCodec.H265 to CodecCapabilityRange(
                    maxWidth = 1920,
                    maxHeight = 1080,
                    widthAlignment = 16,
                    heightAlignment = 16,
                    maxFpsAtDefault = 165,
                    fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144)
                )
            )
        )

        val host144 = DisplayProfile(
            widthPx = 2400,
            heightPx = 1080,
            densityDpi = 420,
            maxRefreshRateHz = 144,
            supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
            decoderCapabilities = mapOf(
                VideoCodec.H265 to CodecCapabilityRange(
                    maxWidth = 1920,
                    maxHeight = 1080,
                    maxFpsAtDefault = 144,
                    fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144)
                )
            )
        )

        val auto144 = DisplayNegotiator.negotiate(
            hostProfile = host144,
            nodeCaps = nodeCaps,
            settings = StreamSettings(fpsLimit = 0, codecPreference = CodecPreference.AUTO)
        )
        assertEquals(144, auto144.targetFps)
        assertEquals(144, auto144.hostMaxRefreshRateHz)
        assertEquals(165, auto144.hostDecoderMaxFps)
        assertEquals(165, auto144.nodeEncoderMaxFps)
        assertEquals(90, auto144.nodePhysicalRefreshRateHz)
        assertEquals(VideoCodec.H265, auto144.codec)

        val host165 = host144.copy(
            maxRefreshRateHz = 165,
            decoderCapabilities = mapOf(
                VideoCodec.H265 to CodecCapabilityRange(
                    maxWidth = 1920,
                    maxHeight = 1080,
                    maxFpsAtDefault = 165,
                    fpsLimitsByHeight = mapOf(720 to 165, 1080 to 165)
                )
            )
        )
        val auto165 = DisplayNegotiator.negotiate(
            hostProfile = host165,
            nodeCaps = nodeCaps,
            settings = StreamSettings(fpsLimit = 0)
        )
        assertEquals(165, auto165.targetFps)

        val capped120 = DisplayNegotiator.negotiate(
            hostProfile = host165,
            nodeCaps = nodeCaps,
            settings = StreamSettings(fpsLimit = 120)
        )
        assertEquals(120, capped120.targetFps)

        val overRequested240 = DisplayNegotiator.negotiate(
            hostProfile = host165,
            nodeCaps = nodeCaps,
            settings = StreamSettings(fpsLimit = 240)
        )
        assertEquals(165, overRequested240.targetFps)
    }

    @Test
    fun portrait720x1612IsNotCrushedAgainstLandscape1920x1080CodecBounds() {
        val tecnoKj5Node = NodeDisplayCapabilities(
            nativeWidthPx = 720,
            nativeHeightPx = 1612,
            densityDpi = 320,
            physicalRefreshRateHz = 90,
            supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
            encoderCapabilities = mapOf(
                VideoCodec.H264 to CodecCapabilityRange(maxWidth = 1920, maxHeight = 1080, maxFpsAtDefault = 60),
                VideoCodec.H265 to CodecCapabilityRange(maxWidth = 1920, maxHeight = 1080, maxFpsAtDefault = 60)
            )
        )
        val hostLandscapeProfile = DisplayProfile(
            widthPx = 2400,
            heightPx = 1080,
            densityDpi = 420,
            maxRefreshRateHz = 120,
            supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
            maxDecodeWidth = 1920,
            maxDecodeHeight = 1080,
            maxDecodeFps = 120
        )

        val result = DisplayNegotiator.negotiate(
            hostProfile = hostLandscapeProfile,
            nodeCaps = tecnoKj5Node,
            settings = StreamSettings(resolutionScale = 1.0f)
        )

        assertEquals(720, result.streamWidth)
        assertEquals(1616, result.streamHeight)
        assertEquals(0, result.streamWidth % 16)
        assertEquals(0, result.streamHeight % 16)
        assertTrue(tecnoKj5Node.encoderCapabilitiesFor(result.codec).isSizeSupported(result.streamWidth, result.streamHeight))

        val tallPortrait1080x2400 = tecnoKj5Node.copy(nativeWidthPx = 1080, nativeHeightPx = 2400)
        val scaledTall = DisplayNegotiator.negotiate(
            hostProfile = hostLandscapeProfile,
            nodeCaps = tallPortrait1080x2400,
            settings = StreamSettings(resolutionScale = 1.0f)
        )
        assertEquals(864, scaledTall.streamWidth)
        assertEquals(1920, scaledTall.streamHeight)
        val nativeRatio = 1080f / 2400f
        val streamRatio = scaledTall.streamWidth.toFloat() / scaledTall.streamHeight.toFloat()
        assertTrue(abs(nativeRatio - streamRatio) < 0.01f)
    }

    @Test
    fun lowScaleUniformClampingPreservesAspectRatioBefore16PxAlignment() {
        val nodeCaps = NodeDisplayCapabilities(
            nativeWidthPx = 720,
            nativeHeightPx = 1612,
            densityDpi = 320,
            physicalRefreshRateHz = 90,
            supportedCodecs = setOf(VideoCodec.H264),
            encoderCapabilities = mapOf(
                VideoCodec.H264 to CodecCapabilityRange(maxWidth = 1920, maxHeight = 1080, maxFpsAtDefault = 60)
            )
        )
        val hostProfile = DisplayProfile(
            widthPx = 1920,
            heightPx = 1080,
            densityDpi = 400,
            maxRefreshRateHz = 60,
            supportedCodecs = setOf(VideoCodec.H264),
            maxDecodeWidth = 1920,
            maxDecodeHeight = 1080,
            maxDecodeFps = 60
        )

        val lowScale = DisplayNegotiator.negotiate(
            hostProfile = hostProfile,
            nodeCaps = nodeCaps,
            settings = StreamSettings(resolutionScale = 0.25f)
        )

        assertEquals(320, lowScale.streamWidth)
        assertEquals(720, lowScale.streamHeight)
        assertEquals(0, lowScale.streamWidth % 16)
        assertEquals(0, lowScale.streamHeight % 16)
        val nativeAspect = 720f / 1612f
        val streamAspect = lowScale.streamWidth.toFloat() / lowScale.streamHeight.toFloat()
        assertTrue(abs(nativeAspect - streamAspect) < 0.02f)
    }

    @Test
    fun codecSelectionBitrateAndSettingsPropagateToNegotiationResult() {
        val nodeCaps = NodeDisplayCapabilities(
            nativeWidthPx = 1920,
            nativeHeightPx = 1080,
            densityDpi = 420,
            physicalRefreshRateHz = 60,
            supportedCodecs = setOf(VideoCodec.H264),
            encoderCapabilities = mapOf(
                VideoCodec.H264 to CodecCapabilityRange(maxWidth = 1920, maxHeight = 1080, maxFpsAtDefault = 60)
            ),
            audioCaptureAvailable = false
        )
        val hostProfile = DisplayProfile(
            widthPx = 2400,
            heightPx = 1080,
            densityDpi = 420,
            maxRefreshRateHz = 120,
            supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
            maxDecodeWidth = 1920,
            maxDecodeHeight = 1080,
            maxDecodeFps = 120
        )

        val result = DisplayNegotiator.negotiate(
            hostProfile = hostProfile,
            nodeCaps = nodeCaps,
            settings = StreamSettings(
                codecPreference = CodecPreference.H265,
                audioEnabled = true,
                blankNodeScreen = true,
                disableNodeCharging = true,
                captureMode = CaptureMode.VIRTUAL_DISPLAY,
                bitrateBps = 25_000_000
            )
        )

        assertEquals(VideoCodec.H264, result.codec)
        // Virtual display adopts Host 2400x1080 aspect ratio scaled uniformly to 1920x1080 codec cap -> 1920x864
        assertEquals(1920, result.streamWidth)
        assertEquals(864, result.streamHeight)
        assertEquals(25_000_000, result.bitrateBps)
        assertFalse(result.audioEnabled)
        assertTrue(result.blankNodeScreen)
        assertTrue(result.disableNodeCharging)
        assertEquals(CaptureMode.VIRTUAL_DISPLAY, result.captureMode)

        // Verify Virtual Display on a 720x1612 Node adopts a 1080x2400 Host full resolution
        val lowResNode = NodeDisplayCapabilities(
            nativeWidthPx = 720,
            nativeHeightPx = 1612,
            densityDpi = 320,
            physicalRefreshRateHz = 90,
            supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
            encoderCapabilities = mapOf(
                VideoCodec.H265 to CodecCapabilityRange(maxWidth = 2560, maxHeight = 1440, maxFpsAtDefault = 64)
            )
        )
        val fhdHost = DisplayProfile(
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 440,
            maxRefreshRateHz = 120,
            supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
            decoderCapabilities = mapOf(
                VideoCodec.H265 to CodecCapabilityRange(maxWidth = 2560, maxHeight = 1440, maxFpsAtDefault = 120)
            )
        )
        val adopted = DisplayNegotiator.negotiate(
            hostProfile = fhdHost,
            nodeCaps = lowResNode,
            settings = StreamSettings(captureMode = CaptureMode.VIRTUAL_DISPLAY),
            isWifiTransport = true
        )
        assertEquals(1088, adopted.streamWidth)
        assertEquals(2400, adopted.streamHeight)
        assertTrue("Wi-Fi auto bitrate must stay <= 8 Mbps", adopted.bitrateBps <= 8_000_000)
    }

    @Test
    fun displayScalerMathComputesLetterboxAndNormalizesCoordinates() {
        val viewport = DisplayScalerMath.computeAspectFitViewport(2400f, 1080f, 1920, 1080)
        assertEquals(240f, viewport.leftPx, 0.01f)
        assertEquals(0f, viewport.topPx, 0.01f)
        assertEquals(1920f, viewport.widthPx, 0.01f)
        assertEquals(1080f, viewport.heightPx, 0.01f)

        val center = DisplayScalerMath.normalizeViewCoordinate(1200f, 540f, viewport)
        assertNotNull(center)
        assertEquals(0.5f, center!!.first, 0.001f)
        assertEquals(0.5f, center.second, 0.001f)

        val clampedEdge = DisplayScalerMath.normalizeViewCoordinate(50f, 1200f, viewport)
        assertEquals(0f, clampedEdge!!.first, 0.001f)
        assertEquals(1f, clampedEdge.second, 0.001f)

        val degenerate = DisplayScalerMath.computeAspectFitViewport(0f, 1080f, 1920, 1080)
        assertNull(DisplayScalerMath.normalizeViewCoordinate(10f, 10f, degenerate))
    }

    @Test
    fun heartbeatStateMachineMeasuresRttAndTransitionsThroughReconnectToDisconnect() {
        val sm = HeartbeatReconnectStateMachine(
            HeartbeatConfig(intervalMs = 1000L, timeoutMs = 3500L, maxReconnectAttempts = 3)
        )
        sm.transitionTo(ConnectionState.STREAMING)

        val pingTick = sm.onTick(nowMs = 1000L, lastInboundActivityMs = 900L)
        assertEquals(ConnectionState.STREAMING, pingTick.newState)
        assertTrue(pingTick.shouldSendPing)
        assertFalse(pingTick.releaseInputs)

        sm.onPingSent(seq = 1, nowNs = 10_000_000L)
        val rtt = sm.onPongReceived(seq = 1, nowNs = 18_000_000L)
        assertEquals(8, rtt)
        assertEquals(8, sm.estimatedRttMs)

        val timeoutTick = sm.onTick(nowMs = 5000L, lastInboundActivityMs = 1000L)
        assertEquals(ConnectionState.RECONNECTING, timeoutTick.newState)
        assertTrue(timeoutTick.shouldAttemptReconnect)
        assertTrue(timeoutTick.releaseInputs)
        assertTrue(timeoutTick.restoreDeviceState)
        assertEquals(1, sm.reconnectAttempt)

        val attempt2 = sm.onTick(nowMs = 6000L, lastInboundActivityMs = 1000L)
        assertEquals(ConnectionState.RECONNECTING, attempt2.newState)
        assertEquals(2, sm.reconnectAttempt)

        val attempt3 = sm.onTick(nowMs = 7000L, lastInboundActivityMs = 1000L)
        assertEquals(ConnectionState.RECONNECTING, attempt3.newState)
        assertEquals(3, sm.reconnectAttempt)

        val exhausted = sm.onTick(nowMs = 8000L, lastInboundActivityMs = 1000L)
        assertEquals(ConnectionState.DISCONNECTED, exhausted.newState)
        assertFalse(exhausted.shouldAttemptReconnect)
        assertTrue(exhausted.releaseInputs)
        assertTrue(exhausted.restoreDeviceState)

        sm.transitionTo(ConnectionState.RECONNECTING)
        sm.onReconnectSucceeded()
        assertEquals(ConnectionState.STREAMING, sm.state)
        assertEquals(0, sm.reconnectAttempt)
    }
}
