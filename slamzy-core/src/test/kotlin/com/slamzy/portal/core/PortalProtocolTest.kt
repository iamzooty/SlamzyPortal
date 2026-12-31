package com.slamzy.portal.core

import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.DisplayProfile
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
import com.slamzy.portal.core.protocol.PacketLossTracker
import com.slamzy.portal.core.protocol.PortalChannel
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.protocol.ReassemblyResult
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
        // Duplicate fragment should remain pending without corrupting state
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
    fun reassemblerDropsOversizedFrame() {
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
    }

    @Test
    fun reassemblerDropsZeroFragCount() {
        val reassembler = FrameReassembler()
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
        tracker.recordSequence(4) // 3 missing -> 1 lost
        tracker.recordSequence(3) // 3 arrives out of order -> lost=0, outOfOrder=1
        tracker.recordSequence(4) // duplicate
        tracker.recordSequence(7) // 5, 6 missing -> 2 lost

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
    fun controlPayloadCodecRoundTripsAllPayloads() {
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

        val profile = DisplayProfilePayload(
            DisplayProfile(1920, 1080, 420, 120, setOf(VideoCodec.H264, VideoCodec.H265), 1920, 1080, 120)
        )
        assertEquals(
            profile,
            ControlPayloadCodec.decodeDisplayProfile(ControlPayloadCodec.encodeDisplayProfile(profile))
        )

        val ack = DisplayConfigAckPayload(
            DisplayNegotiationResult(1920, 1080, 90, 18_000_000, VideoCodec.H265, true, 1920, 1080, 420)
        )
        assertEquals(
            ack,
            ControlPayloadCodec.decodeDisplayConfigAck(ControlPayloadCodec.encodeDisplayConfigAck(ack))
        )

        val start = StreamStartPayload(
            audioEnabled = true,
            targetBitrateBps = 14_000_000,
            codec = VideoCodec.H264,
            maxWidth = 1280,
            maxHeight = 720,
            targetFps = 90,
            allowNodeScaling = true
        )
        assertEquals(
            start,
            ControlPayloadCodec.decodeStreamStart(ControlPayloadCodec.encodeStreamStart(start))
        )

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
            TelemetrySnapshot(60.0f, 13.5f, TransportMode.USB_ETHERNET, 6, 1920, 1080, 0.0f, true)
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
