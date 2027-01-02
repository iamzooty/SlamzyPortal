package com.slamzy.portal.node

import com.slamzy.portal.core.display.CaptureMode
import com.slamzy.portal.core.display.CodecCapabilityRange
import com.slamzy.portal.core.display.CodecPreference
import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.NodeDisplayCapabilities
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.protocol.ControlPayloadCodec
import com.slamzy.portal.core.protocol.DisplayProfilePayload
import com.slamzy.portal.core.protocol.NodeActionPayload
import com.slamzy.portal.core.protocol.NodeActionType
import com.slamzy.portal.core.protocol.PortalChannel
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.protocol.StreamConfigUpdatePayload
import com.slamzy.portal.core.protocol.StreamStartPayload
import com.slamzy.portal.core.protocol.StreamStopPayload
import com.slamzy.portal.core.security.RootCommandAllowlist
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.session.SessionRestoreModel
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.node.capture.HeadlessCaptureState
import com.slamzy.portal.node.capture.HeadlessSessionGuard
import com.slamzy.portal.node.transport.NodeSessionCoordinator
import com.slamzy.portal.node.transport.NodeTransportServer
import com.slamzy.portal.node.transport.NodeUnifiedTcpTransport
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HeadlessNodeAndCoordinatorTest {

    private class InMemoryTransportChannel(
        override val mode: TransportMode
    ) : TransportChannel {
        val inboundToNode = Channel<PortalFrame>(Channel.UNLIMITED)
        val outboundFromNode = Channel<PortalFrame>(Channel.UNLIMITED)
        @Volatile
        private var closed = false

        override val isConnected: Boolean get() = !closed

        override suspend fun sendFrame(frame: PortalFrame): Boolean {
            if (closed) return false
            return outboundFromNode.trySend(frame).isSuccess
        }

        override suspend fun receiveFrame(): PortalFrame? {
            return inboundToNode.receiveCatching().getOrNull()
        }

        override suspend fun close() {
            closed = true
            inboundToNode.close()
        }
    }

    private class FakeNodeTransportServer(override val name: String) : NodeTransportServer {
        var onConnected: ((TransportChannel) -> Unit)? = null
        var started = false
        var stopped = false

        override fun start(onClientConnected: (TransportChannel) -> Unit, onError: (Throwable) -> Unit) {
            started = true
            onConnected = onClientConnected
        }

        override fun stop() {
            stopped = true
        }
    }

    @Test
    fun headlessSessionGuardEnforcesSingleActiveSessionAndIdempotentRelease() {
        val restoreModel = SessionRestoreModel()
        val guard = HeadlessSessionGuard(restoreModel)
        assertEquals(HeadlessCaptureState.IDLE, guard.state)

        var released = 0
        assertTrue(guard.beginSession { released++ }.isSuccess)
        assertEquals(HeadlessCaptureState.ACTIVE, guard.state)
        assertTrue(restoreModel.capturerActive)

        // Cannot start second concurrent session while ACTIVE
        assertTrue(guard.beginSession { released++ }.isFailure)

        // Release is idempotent
        guard.releaseAll()
        guard.releaseAll()
        assertEquals(HeadlessCaptureState.RELEASED, guard.state)
        assertEquals(1, released)
        assertFalse(restoreModel.capturerActive)

        // Reset allows new session without any consent tokens
        guard.resetForNextSession()
        assertEquals(HeadlessCaptureState.IDLE, guard.state)
        assertTrue(guard.beginSession { released++ }.isSuccess)
    }

    @Test
    fun unifiedTcpTransportResolvesUsbEthernetVsWifiNsdPerSocketInterface() {
        val dummyAddr = InetAddress.getByName("127.0.0.1")

        for (usbIface in listOf("rndis0", "usb0", "ncm0", "eth0", "RNDIS1")) {
            assertEquals(
                "Interface $usbIface must map to USB_ETHERNET",
                TransportMode.USB_ETHERNET,
                NodeUnifiedTcpTransport.resolveTransportMode(dummyAddr) { usbIface }
            )
        }

        for (wifiIface in listOf("wlan0", "ap0", "swlan0", null)) {
            assertEquals(
                "Interface $wifiIface must map to WIFI_NSD",
                TransportMode.WIFI_NSD,
                NodeUnifiedTcpTransport.resolveTransportMode(dummyAddr) { wifiIface }
            )
        }
    }

    @Test
    fun coordinatorUsesChannelModeForAuthAndCompletesM1HandshakeConfigUpdateActionsAndRotation() {
        val unifiedServer = FakeNodeTransportServer("UnifiedTCP")
        val aoaServer = FakeNodeTransportServer("AOA")
        val secret = SessionAuth.DEFAULT_USB_PAIRING_TOKEN
        val nodeAuth = SessionAuth(secret)
        val hostAuth = SessionAuth(secret)

        val nodeWidth = AtomicInteger(720)
        val nodeHeight = AtomicInteger(1612)

        val startedNegotiations = mutableListOf<DisplayNegotiationResult>()
        val updatedNegotiations = mutableListOf<DisplayNegotiationResult>()
        val receivedActions = mutableListOf<NodeActionPayload>()
        val stopReasons = mutableListOf<String>()
        val stopLatch = CountDownLatch(1)

        val coordinator = NodeSessionCoordinator(
            servers = listOf(unifiedServer, aoaServer),
            sessionAuth = nodeAuth,
            deviceId = "TECNO-KJ5",
            nodeCapabilitiesProvider = {
                NodeDisplayCapabilities(
                    nativeWidthPx = nodeWidth.get(),
                    nativeHeightPx = nodeHeight.get(),
                    densityDpi = 320,
                    physicalRefreshRateHz = 90,
                    supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
                    encoderCapabilities = mapOf(
                        VideoCodec.H265 to CodecCapabilityRange(
                            maxWidth = 1920,
                            maxHeight = 1080,
                            widthAlignment = 16,
                            heightAlignment = 16,
                            maxFpsAtDefault = 144,
                            fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144)
                        ),
                        VideoCodec.H264 to CodecCapabilityRange(1920, 1080, 16, 16, 120)
                    ),
                    audioCaptureAvailable = true,
                    uinputAvailable = true
                )
            },
            onNegotiatedStreamStart = { neg, _ ->
                startedNegotiations.add(neg)
                neg
            },
            onNegotiatedStreamUpdate = { neg, _ ->
                updatedNegotiations.add(neg)
                neg
            },
            onNegotiatedStreamStop = { reason ->
                stopReasons.add(reason)
                stopLatch.countDown()
            },
            onNodeAction = { action -> receivedActions.add(action) },
            onTouchInput = {},
            onKeyInput = {},
            onGamepadInput = {},
            onReleaseAllInputs = {},
            onDisconnectOrTimeout = {}
        )

        coordinator.start()
        assertTrue(unifiedServer.started)
        assertTrue(aoaServer.started)

        // Connect a USB_ETHERNET channel through the unified server
        val ethChannel = InMemoryTransportChannel(TransportMode.USB_ETHERNET)
        unifiedServer.onConnected!!.invoke(ethChannel)

        val seq = AtomicInteger(1)
        fun hostFrame(opcode: PortalOpcode, payload: ByteArray): PortalFrame = PortalFrame(
            opcode = opcode,
            channel = PortalChannel.CONTROL,
            flags = PortalProtocol.FLAG_RELIABLE,
            sequence = seq.getAndIncrement(),
            frameId = 0,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = 1000L,
            payload = payload
        )

        fun readNextFromNode(): PortalFrame =
            kotlinx.coroutines.runBlocking { ethChannel.outboundFromNode.receive() }

        // 1. AUTH_CHALLENGE must carry channel.mode = USB_ETHERNET
        val challengeFrame = readNextFromNode()
        assertEquals(PortalOpcode.AUTH_CHALLENGE, challengeFrame.opcode)
        val challenge = ControlPayloadCodec.decodeAuthChallenge(challengeFrame.payload)
        assertEquals(TransportMode.USB_ETHERNET, challenge.transportMode)

        // 2. Host sends AUTH_RESPONSE
        val authResp = hostAuth.respondToChallenge(challenge, "PixelHost")
        ethChannel.inboundToNode.trySend(
            hostFrame(PortalOpcode.AUTH_RESPONSE, ControlPayloadCodec.encodeAuthResponse(authResp))
        )

        val authResultFrame = readNextFromNode()
        assertEquals(PortalOpcode.AUTH_RESULT, authResultFrame.opcode)
        val authResult = ControlPayloadCodec.decodeAuthResult(authResultFrame.payload)
        assertTrue(authResult.accepted)
        assertTrue(authResult.reason.contains(TransportMode.USB_ETHERNET.displayLabel))

        // 3. Node immediately sends NODE_CAPABILITIES
        val capsFrame = readNextFromNode()
        assertEquals(PortalOpcode.NODE_CAPABILITIES, capsFrame.opcode)
        val nodeCaps = ControlPayloadCodec.decodeNodeCapabilities(capsFrame.payload).capabilities
        assertEquals(720, nodeCaps.nativeWidthPx)
        assertEquals(1612, nodeCaps.nativeHeightPx)

        // 4. Stray unauthenticated TCP probe must NOT disrupt this active authenticated session
        val strayProbe = InMemoryTransportChannel(TransportMode.WIFI_NSD)
        unifiedServer.onConnected!!.invoke(strayProbe)
        val strayChallenge = kotlinx.coroutines.runBlocking { strayProbe.outboundFromNode.receive() }
        assertEquals(
            "Stray probe on Wi-Fi must get WIFI_NSD challenge from channel.mode",
            TransportMode.WIFI_NSD,
            ControlPayloadCodec.decodeAuthChallenge(strayChallenge.payload).transportMode
        )
        kotlinx.coroutines.runBlocking { strayProbe.close() }
        assertTrue("Active authenticated channel must remain connected", ethChannel.isConnected)

        // 5. Host sends DISPLAY_PROFILE (144 Hz Host + StreamSettings) -> Node replies DISPLAY_CONFIG_ACK
        val hostProfile = DisplayProfile(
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
        val settings = StreamSettings(
            resolutionScale = 1.0f,
            fpsLimit = 0,
            codecPreference = CodecPreference.H265,
            audioEnabled = true,
            captureMode = CaptureMode.MIRROR
        )
        ethChannel.inboundToNode.trySend(
            hostFrame(
                PortalOpcode.DISPLAY_PROFILE,
                ControlPayloadCodec.encodeDisplayProfile(DisplayProfilePayload(hostProfile, settings))
            )
        )
        val ack1 = ControlPayloadCodec.decodeDisplayConfigAck(readNextFromNode().payload).result
        assertEquals(144, ack1.targetFps)
        assertEquals(720, ack1.streamWidth)
        assertEquals(1616, ack1.streamHeight)
        assertEquals(VideoCodec.H265, ack1.codec)

        // 6. STREAM_START
        ethChannel.inboundToNode.trySend(
            hostFrame(PortalOpcode.STREAM_START, ControlPayloadCodec.encodeStreamStart(StreamStartPayload(settings)))
        )

        // 7. STREAM_CONFIG_UPDATE mid-session -> Node replies fresh DISPLAY_CONFIG_ACK
        val updatedSettings = settings.copy(fpsLimit = 120, blankNodeScreen = true)
        ethChannel.inboundToNode.trySend(
            hostFrame(
                PortalOpcode.STREAM_CONFIG_UPDATE,
                ControlPayloadCodec.encodeStreamConfigUpdate(StreamConfigUpdatePayload(updatedSettings))
            )
        )
        val ack2 = ControlPayloadCodec.decodeDisplayConfigAck(readNextFromNode().payload).result
        assertEquals(120, ack2.targetFps)
        assertTrue(ack2.blankNodeScreen)
        assertEquals(1, startedNegotiations.size)
        assertEquals(1, updatedNegotiations.size)

        // 8. Mid-session Node rotation triggers notifyNodeDisplayChanged -> fresh DISPLAY_CONFIG_ACK
        nodeWidth.set(1612)
        nodeHeight.set(720)
        coordinator.notifyNodeDisplayChanged()
        val ack3 = ControlPayloadCodec.decodeDisplayConfigAck(readNextFromNode().payload).result
        assertTrue("Rotated stream width must exceed height", ack3.streamWidth > ack3.streamHeight)
        assertEquals(1612, ack3.nodeNativeWidthPx)
        assertEquals(720, ack3.nodeNativeHeightPx)

        // 9. NODE_ACTION
        val actionReq = NodeActionPayload(NodeActionType.REQUEST_KEYFRAME)
        ethChannel.inboundToNode.trySend(
            hostFrame(PortalOpcode.NODE_ACTION, ControlPayloadCodec.encodeNodeAction(actionReq))
        )

        // 10. STREAM_STOP
        ethChannel.inboundToNode.trySend(
            hostFrame(PortalOpcode.STREAM_STOP, ControlPayloadCodec.encodeStreamStop(StreamStopPayload("done")))
        )
        assertTrue(stopLatch.await(3, TimeUnit.SECONDS))
        assertEquals(listOf(actionReq), receivedActions)
        assertEquals(listOf("done"), stopReasons)

        coordinator.stop()
        assertTrue(unifiedServer.stopped)
        assertTrue(aoaServer.stopped)
    }

    @Test
    fun rootAllowlistNeverContainsWmSizeOrWmDensity() {
        assertTrue(
            RootCommandAllowlist.parseAndValidateNamedOperation(
                "set_display_size",
                mapOf("width" to "720", "height" to "1280"),
                authenticated = true
            ).isFailure
        )
        assertTrue(
            RootCommandAllowlist.parseAndValidateNamedOperation(
                "set_display_density",
                mapOf("dpi" to "320"),
                authenticated = true
            ).isFailure
        )
    }
}
