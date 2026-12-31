package com.slamzy.portal.core

import com.slamzy.portal.core.display.DisplayNegotiator
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.DisplayScalerMath
import com.slamzy.portal.core.display.StreamQualityPreset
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

class DisplayAndHeartbeatTest {

    @Test
    fun displayNegotiatorClampsResolutionFpsAndCodecs() {
        val host720p60 = DisplayProfile(
            widthPx = 1280,
            heightPx = 720,
            densityDpi = 320,
            refreshRateHz = 60,
            supportedCodecs = setOf(VideoCodec.H264),
            maxDecodeWidth = 1920,
            maxDecodeHeight = 1080,
            maxDecodeFps = 60
        )

        val result = DisplayNegotiator.negotiate(
            hostProfile = host720p60,
            requestedPreset = StreamQualityPreset.FHD_120,
            preferH265 = true,
            allowNodeDisplayScaling = true
        )

        assertEquals(1280, result.streamWidth)
        assertEquals(720, result.streamHeight)
        assertEquals(60, result.targetFps)
        assertEquals(VideoCodec.H264, result.codec)
        assertTrue(result.applyNodeScaling)
        assertEquals(1280, result.nodeTargetWidth)
        assertEquals(720, result.nodeTargetHeight)
        assertEquals(320, result.nodeTargetDensityDpi)

        val host1080p120 = DisplayProfile(
            widthPx = 2400,
            heightPx = 1080,
            densityDpi = 420,
            refreshRateHz = 120,
            supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
            maxDecodeWidth = 1920,
            maxDecodeHeight = 1080,
            maxDecodeFps = 90
        )

        val h265Result = DisplayNegotiator.negotiate(
            hostProfile = host1080p120,
            requestedPreset = StreamQualityPreset.FHD_120,
            preferH265 = true,
            allowNodeDisplayScaling = false
        )

        assertEquals(1920, h265Result.streamWidth)
        assertEquals(1080, h265Result.streamHeight)
        assertEquals(90, h265Result.targetFps)
        assertEquals(VideoCodec.H265, h265Result.codec)
        assertFalse(h265Result.applyNodeScaling)
        assertNull(h265Result.nodeTargetWidth)
    }

    @Test
    fun displayScalerMathComputesLetterboxAndNormalizesCoordinates() {
        // 2400x1080 view displaying 1920x1080 stream -> height=1080, width=1920, left=(2400-1920)/2=240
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

        // Timeout triggers RECONNECTING + input release + device state restore
        val timeoutTick = sm.onTick(nowMs = 5000L, lastInboundActivityMs = 1000L)
        assertEquals(ConnectionState.RECONNECTING, timeoutTick.newState)
        assertTrue(timeoutTick.shouldAttemptReconnect)
        assertTrue(timeoutTick.releaseInputs)
        assertTrue(timeoutTick.restoreDeviceState)
        assertEquals(1, sm.reconnectAttempt)

        // Subsequent attempts up to maxReconnectAttempts=3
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

        // Recovery path resets reconnect attempt
        sm.transitionTo(ConnectionState.RECONNECTING)
        sm.onReconnectSucceeded()
        assertEquals(ConnectionState.STREAMING, sm.state)
        assertEquals(0, sm.reconnectAttempt)
    }
}
