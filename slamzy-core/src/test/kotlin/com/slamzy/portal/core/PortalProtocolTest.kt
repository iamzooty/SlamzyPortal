package com.slamzy.portal.core

import com.slamzy.portal.core.display.CaptureMode
import com.slamzy.portal.core.display.CodecCapabilityRange
import com.slamzy.portal.core.display.CodecPreference
import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.NodeDisplayCapabilities
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.protocol.AuthChallengePayload
import com.slamzy.portal.core.protocol.AuthResponsePayload
import com.slamzy.portal.core.protocol.AuthResultPayload
import com.slamzy.portal.core.protocol.ControlPayloadCodec
import com.slamzy.portal.core.protocol.DisplayConfigAckPayload
import com.slamzy.portal.core.protocol.DisplayProfilePayload
import com.slamzy.portal.core.protocol.ErrorNoticePayload
import com.slamzy.portal.core.protocol.FrameFragmenter
import com.slamzy.portal.core.protocol.FrameReassembler
import com.slamzy.portal.core.protocol.HeartbeatPayload
import com.slamzy.portal.core.protocol.NodeActionPayload
import com.slamzy.portal.core.protocol.NodeActionType
import com.slamzy.portal.core.protocol.NodeCapabilitiesPayload
import com.slamzy.portal.core.protocol.PacketLossTracker
import com.slamzy.portal.core.protocol.PortalChannel
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.protocol.ReassemblyResult
import com.slamzy.portal.core.protocol.StreamConfigUpdatePayload
import com.slamzy.portal.core.protocol.StreamStartPayload
import com.slamzy.portal.core.protocol.StreamStopPayload
import com.slamzy.portal.core.protocol.TelemetryPayload
import com.slamzy.portal.core.session.TelemetrySnapshot
import com.slamzy.portal.core.transport.TransportMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PortalProtocolTest {

    @Test
    fun protocolConstantsFitAoaBulkBufferAndMaxAssembledFrame() {
        assertEquals(30, PortalProtocol.HEADER_SIZE_BYTES)
        assertEquals(16000, PortalProtocol.DEFAULT_MAX_FRAGMENT_PAYLOAD)
        assertTrue(PortalProtocol.HEADER_SIZE_BYTES + PortalProtocol.DEFAULT_MAX_FRAGMENT_PAYLOAD <= 16384)
        assertEquals(8 * 1024 * 1024, PortalProtocol.MAX_ASSEMBLED_FRAME_BYTES)

        assertEquals(0x14.toByte(), PortalOpcode.NODE_CAPABILITIES.code)
        assertEquals(0x15.toByte(), PortalOpcode.STREAM_CONFIG_UPDATE.code)
        assertEquals(0x16.toByte(), PortalOpcode.NODE_ACTION.code)
        assertEquals(PortalOpcode.NODE_CAPABILITIES, PortalOpcode.fromCode(0x14))
        assertEquals(PortalOpcode.STREAM_CONFIG_UPDATE, PortalOpcode.fromCode(0x15))
        assertEquals(PortalOpcode.NODE_ACTION, PortalOpcode.fromCode(0x16))
    }

    @Test
    fun frameEncodeDecodeRoundTripAndStreamRead() {
        val payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte())
        val frame = PortalFrame(
            opcode = PortalOpcode.VIDEO_NAL_UNIT,
            channel = PortalChannel.VIDEO,
            flags = (PortalProtocol.FLAG_KEYFRAME.toInt() or PortalProtocol.FLAG_RELIABLE.toInt()).toByte(),
            sequence = 42,
            frameId = 1001,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = 9876543210L,
            payload = payload
        )

        val encoded = frame.encode()
        assertEquals(PortalProtocol.HEADER_SIZE_BYTES + payload.size, encoded.size)

        val decoded = PortalFrame.decode(encoded)
        assertEquals(frame, decoded)

        val baos = ByteArrayOutputStream()
        baos.write(encoded)
        baos.write(frame.copy(sequence = 43, payload = byteArrayOf(1, 2, 3)).encode())
        val input = ByteArrayInputStream(baos.toByteArray())

        val first = PortalFrame.readFromStream(input)
        val second = PortalFrame.readFromStream(input)
        val eof = PortalFrame.readFromStream(input)

        assertEquals(frame, first)
        assertEquals(43, second?.sequence)
        assertArrayEquals(byteArrayOf(1, 2, 3), second?.payload)
        assertNull(eof)
    }

    @Test
    fun rejectsBadMagicVersionOverflowAndTruncation() {
        val frame = PortalFrame(
            opcode = PortalOpcode.HEARTBEAT_PING,
            channel = PortalChannel.CONTROL,
            flags = 0,
            sequence = 1,
            frameId = 1,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = 100L,
            payload = byteArrayOf(1, 2, 3, 4)
        )
        val valid = frame.encode()

        val badMagic = valid.copyOf()
        badMagic[0] = 0x00
        assertThrowsIllegalArg { PortalFrame.decode(badMagic) }

        val badVersion = valid.copyOf()
        badVersion[2] = 0x7F
        assertThrowsIllegalArg { PortalFrame.decode(badVersion) }

        val badPayloadLen = valid.copyOf()
        ByteBuffer.wrap(badPayloadLen).order(ByteOrder.BIG_ENDIAN).apply {
            position(26)
            putInt(PortalProtocol.MAX_ASSEMBLED_FRAME_BYTES + 1)
        }
        assertThrowsIllegalArg { PortalFrame.decode(badPayloadLen) }

        val negativePayloadLen = valid.copyOf()
        ByteBuffer.wrap(negativePayloadLen).order(ByteOrder.BIG_ENDIAN).apply {
            position(26)
            putInt(-5)
        }
        assertThrowsIllegalArg { PortalFrame.decode(negativePayloadLen) }

        assertThrowsIllegalArg { PortalFrame.decode(valid.copyOf(valid.size - 1)) }

        try {
            PortalFrame.readFromStream(ByteArrayInputStream(valid.copyOf(10)))
            fail("Expected EOFException on truncated header stream")
        } catch (_: EOFException) {
            // expected
        }
    }

    @Test
    fun fragmentationAndOutOfOrderReassembly() {
        val original = ByteArray(2500) { idx -> (idx * 7 and 0xFF).toByte() }
        val fragmenter = FrameFragmenter(maxPayloadPerFragment = 1000)
        val fragments = fragmenter.fragment(
            opcode = PortalOpcode.VIDEO_NAL_UNIT,
            channel = PortalChannel.VIDEO,
            flags = PortalProtocol.FLAG_KEYFRAME,
            baseSequence = 10,
            frameId = 77,
            timestampUs = 555_000L,
            payload = original
        )

        assertEquals(3, fragments.size)
        assertTrue((fragments[0].flags.toInt() and PortalProtocol.FLAG_FRAG_START.toInt()) != 0)
        assertTrue((fragments[2].flags.toInt() and PortalProtocol.FLAG_FRAG_END.toInt()) != 0)

        val reassembler = FrameReassembler()
        assertEquals(ReassemblyResult.Pending, reassembler.accept(fragments[2]))
        assertEquals(ReassemblyResult.Pending, reassembler.accept(fragments[0]))
        assertEquals(ReassemblyResult.Pending, reassembler.accept(fragments[2]))

        val finalResult = reassembler.accept(fragments[1])
        assertTrue(finalResult is ReassemblyResult.Complete)
        val assembled = (finalResult as ReassemblyResult.Complete).frame
        assertArrayEquals(original, assembled.payload)
        assertEquals(77, assembled.frameId)
        assertEquals(10, assembled.sequence)
        assertTrue((assembled.flags.toInt() and PortalProtocol.FLAG_KEYFRAME.toInt()) != 0)
    }

    @Test
    fun reassemblerDropsOversizedFrameAndZeroFragCount() {
        val reassembler = FrameReassembler(maxInFlightFrames = 4, maxTotalBytes = 1024)
        val frag0 = PortalFrame(
            opcode = PortalOpcode.VIDEO_NAL_UNIT,
            channel = PortalChannel.VIDEO,
            flags = PortalProtocol.FLAG_FRAG_START,
            sequence = 1,
            frameId = 50,
            fragIndex = 0,
            fragCount = 2,
            timestampUs = 1000L,
            payload = ByteArray(600)
        )
        val frag1 = frag0.copy(
            flags = PortalProtocol.FLAG_FRAG_END,
            sequence = 2,
            fragIndex = 1,
            payload = ByteArray(600)
        )

        assertEquals(ReassemblyResult.Pending, reassembler.accept(frag0))
        val second = reassembler.accept(frag1)
        assertTrue(second is ReassemblyResult.Dropped)

        val zeroFrag = PortalFrame(
            opcode = PortalOpcode.VIDEO_NAL_UNIT,
            channel = PortalChannel.VIDEO,
            flags = 0,
            sequence = 1,
            frameId = 88,
            fragIndex = 0,
            fragCount = 0,
            timestampUs = 1000L,
            payload = byteArrayOf(1, 2, 3)
        )
        val res = reassembler.accept(zeroFrag)
        assertTrue(res is ReassemblyResult.Dropped)
        assertEquals(88, (res as ReassemblyResult.Dropped).frameId)
    }

    @Test
    fun packetLossTrackerCountsLossOutOfOrderAndDuplicates() {
        val tracker = PacketLossTracker()
        tracker.recordSequence(1)
        tracker.recordSequence(2)
        tracker.recordSequence(4)
        tracker.recordSequence(3)
        tracker.recordSequence(4)
        tracker.recordSequence(7)

        val stats = tracker.snapshot()
        assertEquals(6L, stats.receivedPackets)
        assertEquals(2L, stats.lostPackets)
        assertEquals(1L, stats.outOfOrderPackets)
        assertEquals(1L, stats.duplicatePackets)
        assertTrue(stats.lossRatio > 0f && stats.lossRatio < 1f)

        tracker.reset()
        val resetStats = tracker.snapshot()
        assertEquals(0L, resetStats.receivedPackets)
        assertEquals(0L, resetStats.lostPackets)
        assertEquals(0f, resetStats.lossRatio, 0.0001f)
    }

    @Test
    fun controlPayloadCodecRoundTripsAllPayloadsIncludingNewOpcodes() {
        val challenge = AuthChallengePayload(
            nonce = byteArrayOf(1, 2, 3, 4),
            deviceId = "node-01",
            protocolVersion = 1,
            transportMode = TransportMode.USB_AOA
        )
        assertEquals(
            challenge,
            ControlPayloadCodec.decodeAuthChallenge(ControlPayloadCodec.encodeAuthChallenge(challenge))
        )

        val response = AuthResponsePayload(
            hmac = byteArrayOf(9, 8, 7),
            clientNonce = byteArrayOf(5, 6, 7),
            deviceName = "PixelHost"
        )
        assertEquals(
            response,
            ControlPayloadCodec.decodeAuthResponse(ControlPayloadCodec.encodeAuthResponse(response))
        )

        val authResult = AuthResultPayload(true, "sess-123", "OK")
        assertEquals(
            authResult,
            ControlPayloadCodec.decodeAuthResult(ControlPayloadCodec.encodeAuthResult(authResult))
        )

        val nodeCaps = NodeCapabilitiesPayload(
            NodeDisplayCapabilities(
                nativeWidthPx = 720,
                nativeHeightPx = 1612,
                densityDpi = 320,
                physicalRefreshRateHz = 90,
                supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
                encoderCapabilities = mapOf(
                    VideoCodec.H264 to CodecCapabilityRange(
                        maxWidth = 1920,
                        maxHeight = 1080,
                        widthAlignment = 16,
                        heightAlignment = 16,
                        maxFpsAtDefault = 144,
                        fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144)
                    ),
                    VideoCodec.H265 to CodecCapabilityRange(
                        maxWidth = 1920,
                        maxHeight = 1080,
                        widthAlignment = 16,
                        heightAlignment = 16,
                        maxFpsAtDefault = 120,
                        fpsLimitsByHeight = mapOf(720 to 144, 1080 to 120)
                    )
                ),
                audioCaptureAvailable = true,
                uinputAvailable = true
            )
        )
        assertEquals(
            nodeCaps,
            ControlPayloadCodec.decodeNodeCapabilities(ControlPayloadCodec.encodeNodeCapabilities(nodeCaps))
        )

        val settings = StreamSettings(
            resolutionScale = 0.75f,
            maxShortEdgePx = 720,
            fpsLimit = 144,
            codecPreference = CodecPreference.H265,
            bitrateBps = 20_000_000,
            audioEnabled = true,
            blankNodeScreen = true,
            disableNodeCharging = true,
            captureMode = CaptureMode.VIRTUAL_DISPLAY
        )

        val profile = DisplayProfilePayload(
            profile = DisplayProfile(
                widthPx = 2400,
                heightPx = 1080,
                densityDpi = 420,
                maxRefreshRateHz = 144,
                supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
                decoderCapabilities = mapOf(
                    VideoCodec.H265 to CodecCapabilityRange(
                        maxWidth = 3840,
                        maxHeight = 2160,
                        widthAlignment = 16,
                        heightAlignment = 16,
                        maxFpsAtDefault = 144,
                        fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144, 2160 to 60)
                    )
                ),
                maxDecodeWidth = 3840,
                maxDecodeHeight = 2160,
                maxDecodeFps = 144
            ),
            settings = settings
        )
        assertEquals(
            profile,
            ControlPayloadCodec.decodeDisplayProfile(ControlPayloadCodec.encodeDisplayProfile(profile))
        )

        val ack = DisplayConfigAckPayload(
            DisplayNegotiationResult(
                streamWidth = 720,
                streamHeight = 1616,
                targetFps = 144,
                bitrateBps = 18_000_000,
                codec = VideoCodec.H265,
                captureMode = CaptureMode.VIRTUAL_DISPLAY,
                audioEnabled = true,
                blankNodeScreen = true,
                disableNodeCharging = true,
                hostMaxRefreshRateHz = 144,
                hostDecoderMaxFps = 144,
                nodeEncoderMaxFps = 144,
                nodePhysicalRefreshRateHz = 90,
                nodeNativeWidthPx = 720,
                nodeNativeHeightPx = 1612
            )
        )
        assertEquals(
            ack,
            ControlPayloadCodec.decodeDisplayConfigAck(ControlPayloadCodec.encodeDisplayConfigAck(ack))
        )

        val start = StreamStartPayload(settings = settings)
        assertEquals(
            start,
            ControlPayloadCodec.decodeStreamStart(ControlPayloadCodec.encodeStreamStart(start))
        )

        val configUpdate = StreamConfigUpdatePayload(settings = settings.copy(fpsLimit = 0, blankNodeScreen = false))
        assertEquals(
            configUpdate,
            ControlPayloadCodec.decodeStreamConfigUpdate(ControlPayloadCodec.encodeStreamConfigUpdate(configUpdate))
        )

        for (actionType in NodeActionType.values()) {
            val action = NodeActionPayload(
                action = actionType,
                enabled = actionType == NodeActionType.SET_SCREEN_BLANK,
                stringArg = if (actionType == NodeActionType.SET_USB_FUNCTION) "rndis,adb" else ""
            )
            assertEquals(
                action,
                ControlPayloadCodec.decodeNodeAction(ControlPayloadCodec.encodeNodeAction(action))
            )
        }

        val stop = StreamStopPayload("user_disconnect")
        assertEquals(
            stop,
            ControlPayloadCodec.decodeStreamStop(ControlPayloadCodec.encodeStreamStop(stop))
        )

        val hb = HeartbeatPayload(11, 123456789L, 12_500_000)
        assertEquals(
            hb,
            ControlPayloadCodec.decodeHeartbeat(ControlPayloadCodec.encodeHeartbeat(hb))
        )

        val telemetry = TelemetryPayload(
            TelemetrySnapshot(144.0f, 18.5f, TransportMode.USB_ETHERNET, 4, 720, 1616, 0.0f, true)
        )
        assertEquals(
            telemetry,
            ControlPayloadCodec.decodeTelemetry(ControlPayloadCodec.encodeTelemetry(telemetry))
        )

        val error = ErrorNoticePayload("E_AUTH", "Challenge failed")
        assertEquals(
            error,
            ControlPayloadCodec.decodeErrorNotice(ControlPayloadCodec.encodeErrorNotice(error))
        )
    }

    private fun assertThrowsIllegalArg(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
