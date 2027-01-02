package com.slamzy.portal.host

import android.view.KeyEvent
import com.slamzy.portal.core.display.CaptureMode
import com.slamzy.portal.core.display.CodecCapabilityRange
import com.slamzy.portal.core.display.CodecPreference
import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.DisplayNegotiator
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.NodeDisplayCapabilities
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.input.GamepadButtonBits
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.protocol.AuthResultPayload
import com.slamzy.portal.core.protocol.ControlPayloadCodec
import com.slamzy.portal.core.protocol.DisplayConfigAckPayload
import com.slamzy.portal.core.protocol.FrameFragmenter
import com.slamzy.portal.core.protocol.HeartbeatPayload
import com.slamzy.portal.core.protocol.NodeActionPayload
import com.slamzy.portal.core.protocol.NodeActionType
import com.slamzy.portal.core.protocol.NodeCapabilitiesPayload
import com.slamzy.portal.core.protocol.PortalChannel
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.session.ConnectionState
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.WiFiGamingNotice
import com.slamzy.portal.core.transport.WiFiNoticeEvent
import com.slamzy.portal.host.input.HostInputMapper
import com.slamzy.portal.host.input.RawTouchPointer
import com.slamzy.portal.host.transport.ActiveSessionConfig
import com.slamzy.portal.host.transport.AdbUsbLink
import com.slamzy.portal.host.transport.AdbUsbProtocol
import com.slamzy.portal.host.transport.DirectUsbAdbChannel
import com.slamzy.portal.host.transport.HostTransportClient
import com.slamzy.portal.host.transport.HostTransportOrchestrator
import com.slamzy.portal.host.transport.TransportSelectionOutcome
import com.slamzy.portal.host.transport.WifiNsdHostTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyPairGenerator
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class HostOrchestratorAndInputTest {

    private class FakeTransportChannel(
        override val mode: TransportMode,
        private val nodeAuth: SessionAuth = SessionAuth(SessionAuth.DEFAULT_USB_PAIRING_TOKEN),
        private val nodeCaps: NodeDisplayCapabilities = defaultNodeCaps()
    ) : TransportChannel {

        override var isConnected: Boolean = true
        val sentFrames = mutableListOf<PortalFrame>()
        private val inboundQueue = ArrayDeque<PortalFrame>()
        private var currentChallenge = nodeAuth.createChallenge("node-test-01", mode)

        init {
            inboundQueue.add(
                PortalFrame(
                    opcode = PortalOpcode.AUTH_CHALLENGE,
                    channel = PortalChannel.CONTROL,
                    flags = PortalProtocol.FLAG_RELIABLE,
                    sequence = 1,
                    frameId = 0,
                    fragIndex = 0,
                    fragCount = 1,
                    timestampUs = 1000L,
                    payload = ControlPayloadCodec.encodeAuthChallenge(currentChallenge)
                )
            )
        }

        override suspend fun sendFrame(frame: PortalFrame): Boolean {
            if (!isConnected) return false
            sentFrames.add(frame)
            when (frame.opcode) {
                PortalOpcode.AUTH_RESPONSE -> {
                    val resp = ControlPayloadCodec.decodeAuthResponse(frame.payload)
                    val ok = nodeAuth.verifyResponse(currentChallenge, resp)
                    inboundQueue.add(
                        PortalFrame(
                            opcode = PortalOpcode.AUTH_RESULT,
                            channel = PortalChannel.CONTROL,
                            flags = PortalProtocol.FLAG_RELIABLE,
                            sequence = 2,
                            frameId = 0,
                            fragIndex = 0,
                            fragCount = 1,
                            timestampUs = 2000L,
                            payload = ControlPayloadCodec.encodeAuthResult(
                                AuthResultPayload(ok, if (ok) "sess-01" else "", if (ok) "OK" else "Denied")
                            )
                        )
                    )
                    if (ok) {
                        inboundQueue.add(
                            PortalFrame(
                                opcode = PortalOpcode.NODE_CAPABILITIES,
                                channel = PortalChannel.CONTROL,
                                flags = PortalProtocol.FLAG_RELIABLE,
                                sequence = 3,
                                frameId = 0,
                                fragIndex = 0,
                                fragCount = 1,
                                timestampUs = 2500L,
                                payload = ControlPayloadCodec.encodeNodeCapabilities(
                                    NodeCapabilitiesPayload(nodeCaps)
                                )
                            )
                        )
                    }
                }
                PortalOpcode.DISPLAY_PROFILE -> {
                    val req = ControlPayloadCodec.decodeDisplayProfile(frame.payload)
                    val result = DisplayNegotiator.negotiate(
                        hostProfile = req.profile,
                        nodeCaps = nodeCaps,
                        settings = req.settings
                    )
                    inboundQueue.add(
                        PortalFrame(
                            opcode = PortalOpcode.DISPLAY_CONFIG_ACK,
                            channel = PortalChannel.CONTROL,
                            flags = PortalProtocol.FLAG_RELIABLE,
                            sequence = 4,
                            frameId = 0,
                            fragIndex = 0,
                            fragCount = 1,
                            timestampUs = 3000L,
                            payload = ControlPayloadCodec.encodeDisplayConfigAck(
                                DisplayConfigAckPayload(result)
                            )
                        )
                    )
                }
                else -> Unit
            }
            return true
        }

        override suspend fun receiveFrame(): PortalFrame? {
            return if (inboundQueue.isEmpty()) null else inboundQueue.removeFirst()
        }

        override suspend fun close() {
            isConnected = false
        }

        companion object {
            fun defaultNodeCaps() = NodeDisplayCapabilities(
                nativeWidthPx = 720,
                nativeHeightPx = 1612,
                densityDpi = 320,
                physicalRefreshRateHz = 90,
                supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
                encoderCapabilities = mapOf(
                    VideoCodec.H264 to CodecCapabilityRange(
                        maxWidth = 1920,
                        maxHeight = 1080,
                        maxFpsAtDefault = 144,
                        fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144)
                    ),
                    VideoCodec.H265 to CodecCapabilityRange(
                        maxWidth = 1920,
                        maxHeight = 1080,
                        maxFpsAtDefault = 144,
                        fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144)
                    )
                ),
                audioCaptureAvailable = true,
                uinputAvailable = true
            )
        }
    }

    private class FakeTransportClient(
        override val mode: TransportMode,
        private val available: Boolean,
        private val shouldFailConnect: Boolean = false,
        private val channelFactory: () -> FakeTransportChannel = { FakeTransportChannel(mode) }
    ) : HostTransportClient {
        var connectCalls = 0
            private set

        override suspend fun isAvailable(): Boolean = available

        override suspend fun connect(): TransportChannel {
            connectCalls++
            if (shouldFailConnect) {
                throw IOException("Simulated connect failure on $mode")
            }
            return channelFactory()
        }
    }

    private fun sample144HzDisplayProfile() = DisplayProfile(
        widthPx = 2400,
        heightPx = 1080,
        densityDpi = 420,
        maxRefreshRateHz = 144,
        supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
        decoderCapabilities = mapOf(
            VideoCodec.H265 to CodecCapabilityRange(
                maxWidth = 3840,
                maxHeight = 2160,
                maxFpsAtDefault = 144,
                fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144, 2160 to 60)
            ),
            VideoCodec.H264 to CodecCapabilityRange(
                maxWidth = 3840,
                maxHeight = 2160,
                maxFpsAtDefault = 144,
                fpsLimitsByHeight = mapOf(720 to 165, 1080 to 144, 2160 to 60)
            )
        ),
        maxDecodeWidth = 3840,
        maxDecodeHeight = 2160,
        maxDecodeFps = 144
    )

    @Test
    fun usbCPrimaryPriorityAndPreemptionOverWifi() = runTest {
        val clients = mapOf(
            TransportMode.WIFI_NSD to FakeTransportClient(TransportMode.WIFI_NSD, available = true),
            TransportMode.USB_ADB to FakeTransportClient(TransportMode.USB_ADB, available = true),
            TransportMode.USB_ETHERNET to FakeTransportClient(TransportMode.USB_ETHERNET, available = true),
            TransportMode.USB_AOA to FakeTransportClient(TransportMode.USB_AOA, available = true)
        )
        val orchestrator = HostTransportOrchestrator(clients)
        val notices = mutableListOf<WiFiNoticeEvent>()

        val outcome = orchestrator.selectAndConnect(
            explicitMode = null,
            allowWifiFallback = true,
            onWifiNoticeRequired = { event ->
                notices.add(event)
                true
            }
        )

        assertTrue(outcome is TransportSelectionOutcome.Connected)
        val connected = outcome as TransportSelectionOutcome.Connected
        assertEquals(TransportMode.USB_AOA, connected.mode)
        assertNull(connected.wifiNoticeEvent)
        assertEquals(0, notices.size)
        assertEquals(0, orchestrator.wifiNoticeTracker.totalTriggers())

        val ethClients = mapOf(
            TransportMode.WIFI_NSD to FakeTransportClient(TransportMode.WIFI_NSD, available = true),
            TransportMode.USB_ADB to FakeTransportClient(TransportMode.USB_ADB, available = true),
            TransportMode.USB_ETHERNET to FakeTransportClient(TransportMode.USB_ETHERNET, available = true),
            TransportMode.USB_AOA to FakeTransportClient(TransportMode.USB_AOA, available = false)
        )
        val ethOrchestrator = HostTransportOrchestrator(ethClients)
        val ethOutcome = ethOrchestrator.selectAndConnect(null, true) { true } as TransportSelectionOutcome.Connected
        assertEquals(TransportMode.USB_ETHERNET, ethOutcome.mode)

        val wifiOnly = mapOf(
            TransportMode.WIFI_NSD to FakeTransportClient(TransportMode.WIFI_NSD, available = true),
            TransportMode.USB_AOA to FakeTransportClient(TransportMode.USB_AOA, available = false)
        )
        val wifiOrchestrator = HostTransportOrchestrator(wifiOnly)
        wifiOrchestrator.selectAndConnect(null, true) { true }
        assertEquals(TransportMode.WIFI_NSD, wifiOrchestrator.activeMode)
        assertEquals(
            TransportMode.USB_AOA,
            wifiOrchestrator.shouldPreemptCurrentWith(listOf(TransportMode.WIFI_NSD, TransportMode.USB_AOA))
        )
        assertEquals(
            TransportMode.USB_ADB,
            wifiOrchestrator.shouldPreemptCurrentWith(listOf(TransportMode.WIFI_NSD, TransportMode.USB_ADB))
        )
    }

    @Test
    fun orchestratorFallsThroughUsbAoaFailureToUsbEthernetAndUsbAdb() = runTest {
        val aoaFailing = FakeTransportClient(TransportMode.USB_AOA, available = true, shouldFailConnect = true)
        val ethFailing = FakeTransportClient(TransportMode.USB_ETHERNET, available = true, shouldFailConnect = true)
        val adbSuccess = FakeTransportClient(TransportMode.USB_ADB, available = true, shouldFailConnect = false)
        val wifiBackup = FakeTransportClient(TransportMode.WIFI_NSD, available = true, shouldFailConnect = false)

        val orchestrator = HostTransportOrchestrator(
            clients = mapOf(
                TransportMode.USB_AOA to aoaFailing,
                TransportMode.USB_ETHERNET to ethFailing,
                TransportMode.USB_ADB to adbSuccess,
                TransportMode.WIFI_NSD to wifiBackup
            )
        )

        val outcome = orchestrator.selectAndConnect(
            explicitMode = null,
            allowWifiFallback = true,
            onWifiNoticeRequired = { true }
        ) as TransportSelectionOutcome.Connected

        assertEquals(1, aoaFailing.connectCalls)
        assertEquals(1, ethFailing.connectCalls)
        assertEquals(1, adbSuccess.connectCalls)
        assertEquals(0, wifiBackup.connectCalls)
        assertEquals(TransportMode.USB_ADB, outcome.mode)
    }

    @Test
    fun wifiFallbackAlwaysTriggersMandatoryUnsuppressibleNoticeEveryTime() = runTest {
        val wifiClient = FakeTransportClient(TransportMode.WIFI_NSD, available = true)
        val orchestrator = HostTransportOrchestrator(
            clients = mapOf(
                TransportMode.USB_AOA to FakeTransportClient(TransportMode.USB_AOA, available = false),
                TransportMode.WIFI_NSD to wifiClient
            )
        )
        val shownNotices = mutableListOf<WiFiNoticeEvent>()

        val userSelectEvent = orchestrator.notifyWifiSelectedByUser()
        assertNotNull(userSelectEvent)
        assertEquals(WiFiGamingNotice.TITLE, userSelectEvent!!.title)
        assertFalse(userSelectEvent.suppressible)

        val cancelled = orchestrator.selectAndConnect(
            explicitMode = TransportMode.WIFI_NSD,
            allowWifiFallback = true,
            onWifiNoticeRequired = { event ->
                shownNotices.add(event)
                false
            }
        )
        assertTrue(cancelled is TransportSelectionOutcome.CancelledByWifiNotice)
        assertEquals(0, wifiClient.connectCalls)

        val accepted = orchestrator.selectAndConnect(
            explicitMode = TransportMode.WIFI_NSD,
            allowWifiFallback = true,
            onWifiNoticeRequired = { event ->
                shownNotices.add(event)
                true
            }
        )
        assertTrue(accepted is TransportSelectionOutcome.Connected)
        assertEquals(1, wifiClient.connectCalls)

        val acceptedAgain = orchestrator.selectAndConnect(
            explicitMode = TransportMode.WIFI_NSD,
            allowWifiFallback = true,
            onWifiNoticeRequired = { event ->
                shownNotices.add(event)
                true
            }
        )
        assertTrue(acceptedAgain is TransportSelectionOutcome.Connected)
        assertEquals(3, shownNotices.size)
        assertTrue(shownNotices.all { !it.suppressible })
        assertEquals(4, orchestrator.wifiNoticeTracker.totalTriggers())
    }

    @Test
    fun fullM1HandshakeNegotiates144HzAndPropagatesStreamSettings() = runTest {
        val adbChannel = FakeTransportChannel(TransportMode.USB_ADB)
        val adbClient = FakeTransportClient(
            mode = TransportMode.USB_ADB,
            available = true,
            channelFactory = { adbChannel }
        )
        val orchestrator = HostTransportOrchestrator(
            clients = mapOf(TransportMode.USB_ADB to adbClient)
        )

        val connected = orchestrator.selectAndConnect(
            explicitMode = TransportMode.USB_ADB,
            allowWifiFallback = false,
            onWifiNoticeRequired = { false }
        ) as TransportSelectionOutcome.Connected

        val requestedSettings = StreamSettings(
            resolutionScale = 1.0f,
            maxShortEdgePx = 0,
            fpsLimit = 0,
            codecPreference = CodecPreference.H265,
            bitrateBps = 22_000_000,
            audioEnabled = true,
            blankNodeScreen = true,
            disableNodeCharging = true,
            captureMode = CaptureMode.VIRTUAL_DISPLAY
        )

        val negotiation = orchestrator.performHandshake(
            connected.channel,
            ActiveSessionConfig(
                displayProfile = sample144HzDisplayProfile(),
                hostDeviceName = "Host 144Hz",
                streamSettings = requestedSettings
            )
        )

        assertEquals(ConnectionState.STREAMING, orchestrator.stateMachine.state)
        assertNotNull(orchestrator.nodeCapabilities)
        assertEquals(90, orchestrator.nodeCapabilities!!.physicalRefreshRateHz)
        // Virtual display adopts Host's 2400x1080 aspect ratio scaled to Node's 1920x1080 cap -> 1920x864
        assertEquals(1920, negotiation.streamWidth)
        assertEquals(864, negotiation.streamHeight)
        assertEquals(144, negotiation.targetFps)
        assertEquals(VideoCodec.H265, negotiation.codec)
        assertEquals(22_000_000, negotiation.bitrateBps)
        assertTrue(negotiation.blankNodeScreen)
        assertTrue(negotiation.disableNodeCharging)
        assertEquals(CaptureMode.VIRTUAL_DISPLAY, negotiation.captureMode)

        val profileFrame = adbChannel.sentFrames.first { it.opcode == PortalOpcode.DISPLAY_PROFILE }
        val decodedProfile = ControlPayloadCodec.decodeDisplayProfile(profileFrame.payload)
        assertEquals(requestedSettings, decodedProfile.settings)

        val startFrame = adbChannel.sentFrames.first { it.opcode == PortalOpcode.STREAM_START }
        val decodedStart = ControlPayloadCodec.decodeStreamStart(startFrame.payload)
        assertEquals(requestedSettings, decodedStart.settings)
    }

    @Test
    fun midSessionDisplayConfigAckAndLiveConfigUpdateAndNodeActionsWork() = runTest {
        val channel = FakeTransportChannel(TransportMode.USB_AOA)
        val orchestrator = HostTransportOrchestrator(
            clients = mapOf(TransportMode.USB_AOA to FakeTransportClient(TransportMode.USB_AOA, true) { channel })
        )
        val connected = orchestrator.selectAndConnect(TransportMode.USB_AOA, false) { false }
            as TransportSelectionOutcome.Connected
        orchestrator.performHandshake(
            connected.channel,
            ActiveSessionConfig(sample144HzDisplayProfile(), "Host")
        )

        val liveSettings = StreamSettings(
            resolutionScale = 0.75f,
            fpsLimit = 120,
            codecPreference = CodecPreference.H264,
            blankNodeScreen = true
        )
        assertTrue(orchestrator.sendStreamConfigUpdate(liveSettings))
        val updateFrame = channel.sentFrames.last { it.opcode == PortalOpcode.STREAM_CONFIG_UPDATE }
        assertEquals(liveSettings, ControlPayloadCodec.decodeStreamConfigUpdate(updateFrame.payload).settings)

        assertTrue(orchestrator.requestKeyframe())
        assertTrue(orchestrator.sendNodeAction(NodeActionPayload(NodeActionType.SET_SCREEN_BLANK, enabled = true)))
        val actionFrames = channel.sentFrames.filter { it.opcode == PortalOpcode.NODE_ACTION }
        assertEquals(2, actionFrames.size)
        assertEquals(NodeActionType.REQUEST_KEYFRAME, ControlPayloadCodec.decodeNodeAction(actionFrames[0].payload).action)
        assertEquals(NodeActionType.SET_SCREEN_BLANK, ControlPayloadCodec.decodeNodeAction(actionFrames[1].payload).action)

        // Mid-session rotation/reconfiguration DISPLAY_CONFIG_ACK triggers onDisplayConfigUpdated
        val rotatedResult = DisplayNegotiationResult(
            streamWidth = 1616,
            streamHeight = 720,
            targetFps = 144,
            bitrateBps = 16_000_000,
            codec = VideoCodec.H264
        )
        val ackFrame = PortalFrame(
            opcode = PortalOpcode.DISPLAY_CONFIG_ACK,
            channel = PortalChannel.CONTROL,
            flags = PortalProtocol.FLAG_RELIABLE,
            sequence = 99,
            frameId = 0,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = 50_000L,
            payload = ControlPayloadCodec.encodeDisplayConfigAck(DisplayConfigAckPayload(rotatedResult))
        )
        var receivedUpdate: DisplayNegotiationResult? = null
        orchestrator.handleInboundFrame(
            frame = ackFrame,
            onVideoFrame = {},
            onAudioFrame = {},
            onTelemetry = {},
            onStreamStopped = {},
            onErrorNotice = { _, _ -> },
            onDisplayConfigUpdated = { receivedUpdate = it }
        )
        assertEquals(rotatedResult, receivedUpdate)
        assertEquals(rotatedResult, orchestrator.negotiationResult)
    }

    @Test
    fun directUsbAdbChannelDoesNotDeadlockOnInboundVideoBurstDuringSend() = runTest {
        val inboundToHost = LinkedBlockingQueue<AdbUsbProtocol.Packet>()
        val outboundFromHost = LinkedBlockingQueue<AdbUsbProtocol.Packet>()

        val fakeLink = object : AdbUsbLink {
            override fun writePacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
                outboundFromHost.put(AdbUsbProtocol.Packet(command, arg0, arg1, payload))
            }

            override fun readPacket(timeoutMs: Int): AdbUsbProtocol.Packet? {
                return inboundToHost.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            }

            override fun close() = Unit
        }

        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val keyPair = kpg.generateKeyPair()
        val channel = DirectUsbAdbChannel(
            link = fakeLink,
            keyPair = keyPair,
            targetPort = ConnectionConstants.ADB_FORWARD_PORT,
            maxBufferedBytes = 256 * 1024
        )

        // Simulate adbd responding to A_CNXN and A_OPEN("tcp:38402")
        val adbdHandshakeJob = async(kotlinx.coroutines.Dispatchers.IO) {
            val cnxn = outboundFromHost.take()
            assertEquals(AdbUsbProtocol.A_CNXN, cnxn.command)
            inboundToHost.put(
                AdbUsbProtocol.Packet(
                    AdbUsbProtocol.A_CNXN,
                    AdbUsbProtocol.ADB_VERSION,
                    65536,
                    "device::test\u0000".toByteArray()
                )
            )
            val open = outboundFromHost.take()
            assertEquals(AdbUsbProtocol.A_OPEN, open.command)
            inboundToHost.put(
                AdbUsbProtocol.Packet(AdbUsbProtocol.A_OKAY, 42, open.arg0, ByteArray(0))
            )
        }

        channel.openTunnel()
        adbdHandshakeJob.await()
        assertTrue(channel.isConnected)

        // Flood > 512 KB of inbound A_WRTE video bytes WITHOUT calling receiveFrame()
        // (exceeding the old 128 KB PipedInputStream buffer that caused deadlocks!)
        val burstPayload = ByteArray(16000) { 0x5A }
        repeat(40) {
            inboundToHost.put(AdbUsbProtocol.Packet(AdbUsbProtocol.A_WRTE, 42, 1, burstPayload))
        }

        // Send two outbound frames requiring A_OKAY flow-control while inbound burst is unread
        val testFrame = PortalFrame(
            opcode = PortalOpcode.HEARTBEAT_PING,
            channel = PortalChannel.CONTROL,
            flags = 0,
            sequence = 1,
            frameId = 0,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = 1234L,
            payload = byteArrayOf(1, 2, 3, 4)
        )
        // Consume initial semaphore permit with frame #1
        assertTrue(channel.sendFrame(testFrame))

        // Frame #2 MUST wait for an A_OKAY processed by usbReadLoop AFTER the 640 KB A_WRTE burst!
        inboundToHost.put(AdbUsbProtocol.Packet(AdbUsbProtocol.A_OKAY, 42, 1, ByteArray(0)))
        assertTrue(channel.sendFrame(testFrame.copy(sequence = 2)))

        channel.close()
    }

    @Test
    fun wifiDiscoveryReplyParserExtractsHostAndOptionalPort() {
        assertEquals(
            "192.168.43.15" to ConnectionConstants.CONTROL_PORT,
            WifiNsdHostTransport.parseDiscoveryReply("SLAMZY_NODE_V1", "192.168.43.15")
        )
        assertEquals(
            "192.168.1.44" to 38400,
            WifiNsdHostTransport.parseDiscoveryReply("SLAMZY_PORTAL;port=38400;name=KJ5", "192.168.1.44")
        )
        assertNull(WifiNsdHostTransport.parseDiscoveryReply("OTHER_SERVICE", "192.168.1.44"))
        assertNull(WifiNsdHostTransport.parseDiscoveryReply("SLAMZY_NODE_V1", null))
    }

    @Test
    fun inboundMalformedControlIgnoredAndFragmentedAudioReassembled() {
        val orchestrator = HostTransportOrchestrator(emptyMap())
        val errors = mutableListOf<String>()
        val reassembledAudio = mutableListOf<ByteArray>()

        val malformedPong = PortalFrame(
            opcode = PortalOpcode.HEARTBEAT_PONG,
            channel = PortalChannel.CONTROL,
            flags = 0,
            sequence = 1,
            frameId = 0,
            fragIndex = 0,
            fragCount = 1,
            timestampUs = 100L,
            payload = byteArrayOf(1, 2)
        )
        orchestrator.handleInboundFrame(
            frame = malformedPong,
            onVideoFrame = {},
            onAudioFrame = {},
            onTelemetry = {},
            onStreamStopped = {},
            onErrorNotice = { code, _ -> errors.add(code) }
        )
        assertEquals(listOf("MALFORMED_PONG"), errors)

        val pcmPayload = ByteArray(3840) { (it % 127).toByte() }
        val fragments = FrameFragmenter(maxPayloadPerFragment = 1024).fragment(
            opcode = PortalOpcode.AUDIO_PCM_FRAME,
            channel = PortalChannel.AUDIO,
            flags = 0,
            baseSequence = 10,
            frameId = 55,
            timestampUs = 9000L,
            payload = pcmPayload
        )
        assertTrue(fragments.size > 1)
        for (frag in fragments) {
            orchestrator.handleInboundFrame(
                frame = frag,
                onVideoFrame = {},
                onAudioFrame = { f -> reassembledAudio.add(f.payload) },
                onTelemetry = {},
                onStreamStopped = {},
                onErrorNotice = { _, _ -> }
            )
        }
        assertEquals(1, reassembledAudio.size)
        assertTrue(pcmPayload.contentEquals(reassembledAudio[0]))
    }

    @Test
    fun inputMapperMultiTouchGamepadBitsAndAnalogZeroReleaseOnDisconnect() {
        val mapper = HostInputMapper()
        mapper.updateViewport(viewWidth = 2400f, viewHeight = 1080f, streamWidth = 1920, streamHeight = 1080)
        val vp = mapper.currentViewport()
        assertEquals(240f, vp.leftPx, 0.5f)
        assertEquals(1920f, vp.widthPx, 0.5f)

        val down = mapper.mapTouch(
            action = TouchAction.DOWN,
            actionIndex = 0,
            pointers = listOf(RawTouchPointer(pointerId = 1, viewX = 1200f, viewY = 540f, pressure = 0.8f)),
            eventTimeMs = 100L
        )
        assertNotNull(down)
        assertEquals(0.5f, down!!.pointers[0].normalizedX, 0.001f)
        assertEquals(0.5f, down.pointers[0].normalizedY, 0.001f)

        val ptrDown = mapper.mapTouch(
            action = TouchAction.POINTER_DOWN,
            actionIndex = 1,
            pointers = listOf(
                RawTouchPointer(pointerId = 1, viewX = 1200f, viewY = 540f, pressure = 0.8f),
                RawTouchPointer(pointerId = 2, viewX = 2160f, viewY = 1080f, pressure = 1.0f)
            ),
            eventTimeMs = 110L
        )
        assertNotNull(ptrDown)
        assertEquals(2, mapper.activePointerCount())
        assertEquals(1.0f, ptrDown!!.pointers[1].normalizedX, 0.001f)
        assertEquals(1.0f, ptrDown.pointers[1].normalizedY, 0.001f)

        val keyDown = mapper.mapKeyEvent(
            keyCode = KeyEvent.KEYCODE_SPACE,
            scanCode = 57,
            isDown = true,
            metaState = 0,
            eventTimeMs = 120L
        )
        assertTrue(keyDown.isDown)
        assertEquals(1, mapper.activeKeyCount())

        val analogOnly = mapper.mapGamepadMotion(
            deviceId = 9,
            leftX = 0.85f,
            leftY = -0.5f,
            rightX = 0f,
            rightY = 0f,
            leftTrigger = 0.6f,
            rightTrigger = 0f,
            hatX = 0f,
            hatY = 0f,
            eventTimeMs = 125L
        )
        assertEquals(0.85f, analogOnly.leftX, 0.001f)
        assertEquals(0, analogOnly.buttonsMask)

        val padMotion = mapper.mapGamepadMotion(
            deviceId = 7,
            leftX = -0.75f,
            leftY = 0.02f,
            rightX = 0.5f,
            rightY = -0.5f,
            leftTrigger = 0.9f,
            rightTrigger = 0.25f,
            hatX = -1f,
            hatY = 0f,
            eventTimeMs = 130L
        )
        assertEquals(-0.75f, padMotion.leftX, 0.001f)
        assertEquals(0f, padMotion.leftY, 0.001f)
        assertEquals(0.9f, padMotion.leftTrigger, 0.001f)
        assertEquals(-1f, padMotion.hatX, 0.001f)

        val padButtonA = mapper.mapGamepadButton(
            deviceId = 7,
            keyCode = KeyEvent.KEYCODE_BUTTON_A,
            isDown = true,
            eventTimeMs = 140L
        )
        val padButtonR1 = mapper.mapGamepadButton(
            deviceId = 7,
            keyCode = KeyEvent.KEYCODE_BUTTON_R1,
            isDown = true,
            eventTimeMs = 141L
        )
        assertNotNull(padButtonA)
        assertNotNull(padButtonR1)
        assertEquals(GamepadButtonBits.A or GamepadButtonBits.R1, padButtonR1!!.buttonsMask)

        val releases = mapper.drainAllReleases(eventTimeMs = 200L)
        assertTrue(releases.touchReleases.isNotEmpty())
        assertEquals(1, releases.keyReleases.size)
        assertFalse(releases.keyReleases[0].isDown)
        assertEquals(KeyEvent.KEYCODE_SPACE, releases.keyReleases[0].keyCode)
        assertEquals(2, releases.gamepadReleases.size)
        assertTrue(releases.gamepadReleases.all { it.buttonsMask == 0 && it.leftX == 0f && it.leftTrigger == 0f })
        assertEquals(0, mapper.activePointerCount())
        assertEquals(0, mapper.activeKeyCount())
    }

    @Test
    fun adbUsbProtocolEncodesHeaderChecksumAndAndroid524ByteRsaPublicKey() {
        val payload = "tcp:38402\u0000".toByteArray()
        val header = AdbUsbProtocol.encodeHeader(AdbUsbProtocol.A_OPEN, 1, 0, payload)
        assertEquals(AdbUsbProtocol.HEADER_BYTES, header.size)
        val decoded = AdbUsbProtocol.decodeHeader(header)
        assertEquals(AdbUsbProtocol.A_OPEN, decoded.command)
        assertEquals(1, decoded.arg0)
        assertEquals(0, decoded.arg1)
        assertEquals(payload.size, decoded.dataLength)
        assertEquals(AdbUsbProtocol.payloadChecksum(payload), decoded.dataChecksum)

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val pubStruct = AdbUsbProtocol.encodeAndroidAdbPublicKeyStruct(
            kp.public as java.security.interfaces.RSAPublicKey
        )
        assertEquals(524, pubStruct.size)
        val buf = java.nio.ByteBuffer.wrap(pubStruct).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, buf.int)
        val sig = AdbUsbProtocol.signToken(kp, ByteArray(20) { it.toByte() })
        assertEquals(256, sig.size)
    }

    @Test
    fun lossTrackerTracksOnlyVideoChannelAndResetsOnDisplayConfigAck() {
        val orchestrator = HostTransportOrchestrator(emptyMap())
        val pongPayload = ControlPayloadCodec.encodeHeartbeat(HeartbeatPayload(1, 1000L))

        val inboundFrames = listOf(
            PortalFrame(PortalOpcode.HEARTBEAT_PONG, PortalChannel.CONTROL, 0, 1, 0, 0, 1, 1L, pongPayload),
            PortalFrame(PortalOpcode.AUDIO_PCM_FRAME, PortalChannel.AUDIO, 0, 10, 1, 0, 1, 2L, byteArrayOf(1, 2)),
            PortalFrame(PortalOpcode.VIDEO_NAL_UNIT, PortalChannel.VIDEO, 0, 100, 10, 0, 1, 3L, byteArrayOf(0, 0, 1, 0x65)),
            PortalFrame(PortalOpcode.HEARTBEAT_PONG, PortalChannel.CONTROL, 0, 2, 0, 0, 1, 4L, pongPayload),
            PortalFrame(PortalOpcode.AUDIO_PCM_FRAME, PortalChannel.AUDIO, 0, 11, 2, 0, 1, 5L, byteArrayOf(3, 4)),
            PortalFrame(PortalOpcode.VIDEO_NAL_UNIT, PortalChannel.VIDEO, 0, 101, 11, 0, 1, 6L, byteArrayOf(0, 0, 1, 0x41)),
            PortalFrame(PortalOpcode.HEARTBEAT_PONG, PortalChannel.CONTROL, 0, 3, 0, 0, 1, 7L, pongPayload),
            PortalFrame(PortalOpcode.VIDEO_NAL_UNIT, PortalChannel.VIDEO, 0, 102, 12, 0, 1, 8L, byteArrayOf(0, 0, 1, 0x41)),
            PortalFrame(PortalOpcode.AUDIO_PCM_FRAME, PortalChannel.AUDIO, 0, 15, 3, 0, 1, 9L, byteArrayOf(5, 6)),
            PortalFrame(PortalOpcode.HEARTBEAT_PONG, PortalChannel.CONTROL, 0, 5, 0, 0, 1, 10L, pongPayload),
            PortalFrame(PortalOpcode.VIDEO_NAL_UNIT, PortalChannel.VIDEO, 0, 103, 13, 0, 1, 11L, byteArrayOf(0, 0, 1, 0x41))
        )

        for (frame in inboundFrames) {
            orchestrator.handleInboundFrame(
                frame = frame,
                onVideoFrame = {},
                onAudioFrame = {},
                onTelemetry = {},
                onStreamStopped = {},
                onErrorNotice = { _, _ -> }
            )
        }

        val stats = orchestrator.lossTracker.snapshot()
        assertEquals(4L, stats.receivedPackets)
        assertEquals(0L, stats.lostPackets)
        assertEquals(0L, stats.outOfOrderPackets)

        // Simulate real video loss before DISPLAY_CONFIG_ACK, then verify reset on DISPLAY_CONFIG_ACK
        orchestrator.handleInboundFrame(
            frame = PortalFrame(
                PortalOpcode.VIDEO_NAL_UNIT,
                PortalChannel.VIDEO,
                0,
                106,
                14,
                0,
                1,
                12L,
                byteArrayOf(0, 0, 1, 0x41)
            ),
            onVideoFrame = {},
            onAudioFrame = {},
            onTelemetry = {},
            onStreamStopped = {},
            onErrorNotice = { _, _ -> }
        )
        assertEquals(2L, orchestrator.lossTracker.snapshot().lostPackets)

        val ackPayload = ControlPayloadCodec.encodeDisplayConfigAck(
            DisplayConfigAckPayload(
                DisplayNegotiationResult(
                    streamWidth = 1280,
                    streamHeight = 720,
                    targetFps = 144,
                    bitrateBps = 12_000_000,
                    codec = VideoCodec.H265
                )
            )
        )
        orchestrator.handleInboundFrame(
            frame = PortalFrame(
                PortalOpcode.DISPLAY_CONFIG_ACK,
                PortalChannel.CONTROL,
                PortalProtocol.FLAG_RELIABLE,
                99,
                0,
                0,
                1,
                13L,
                ackPayload
            ),
            onVideoFrame = {},
            onAudioFrame = {},
            onTelemetry = {},
            onStreamStopped = {},
            onErrorNotice = { _, _ -> }
        )
        assertEquals(0L, orchestrator.lossTracker.snapshot().receivedPackets)
        assertEquals(0L, orchestrator.lossTracker.snapshot().lostPackets)
    }

    @Test
    fun handshakeSkipsLateRetransmittedAuthChallengeBeforeNodeCapabilities() = runTest {
        val nodeAuth = SessionAuth(SessionAuth.DEFAULT_USB_PAIRING_TOKEN)
        val nodeCaps = FakeTransportChannel.defaultNodeCaps()
        val challenge = nodeAuth.createChallenge("node-aoa-01", TransportMode.USB_AOA)
        val challengePayload = ControlPayloadCodec.encodeAuthChallenge(challenge)

        val channelWithLateChallenge = object : TransportChannel {
            override val mode: TransportMode = TransportMode.USB_AOA
            override var isConnected: Boolean = true
            private val inbound = ArrayDeque<PortalFrame>().apply {
                add(
                    PortalFrame(
                        PortalOpcode.AUTH_CHALLENGE,
                        PortalChannel.CONTROL,
                        PortalProtocol.FLAG_RELIABLE,
                        1,
                        0,
                        0,
                        1,
                        100L,
                        challengePayload
                    )
                )
            }

            override suspend fun sendFrame(frame: PortalFrame): Boolean {
                when (frame.opcode) {
                    PortalOpcode.AUTH_RESPONSE -> {
                        val ok = nodeAuth.verifyResponse(
                            challenge,
                            ControlPayloadCodec.decodeAuthResponse(frame.payload)
                        )
                        inbound.add(
                            PortalFrame(
                                PortalOpcode.AUTH_RESULT,
                                PortalChannel.CONTROL,
                                PortalProtocol.FLAG_RELIABLE,
                                2,
                                0,
                                0,
                                1,
                                200L,
                                ControlPayloadCodec.encodeAuthResult(AuthResultPayload(ok, "sess-late", "OK"))
                            )
                        )
                        // Simulate a late retransmitted AUTH_CHALLENGE right before NODE_CAPABILITIES
                        inbound.add(
                            PortalFrame(
                                PortalOpcode.AUTH_CHALLENGE,
                                PortalChannel.CONTROL,
                                PortalProtocol.FLAG_RELIABLE,
                                3,
                                0,
                                0,
                                1,
                                210L,
                                challengePayload
                            )
                        )
                        inbound.add(
                            PortalFrame(
                                PortalOpcode.NODE_CAPABILITIES,
                                PortalChannel.CONTROL,
                                PortalProtocol.FLAG_RELIABLE,
                                4,
                                0,
                                0,
                                1,
                                220L,
                                ControlPayloadCodec.encodeNodeCapabilities(NodeCapabilitiesPayload(nodeCaps))
                            )
                        )
                    }
                    PortalOpcode.DISPLAY_PROFILE -> {
                        val req = ControlPayloadCodec.decodeDisplayProfile(frame.payload)
                        val res = DisplayNegotiator.negotiate(req.profile, nodeCaps, req.settings)
                        inbound.add(
                            PortalFrame(
                                PortalOpcode.DISPLAY_CONFIG_ACK,
                                PortalChannel.CONTROL,
                                PortalProtocol.FLAG_RELIABLE,
                                5,
                                0,
                                0,
                                1,
                                300L,
                                ControlPayloadCodec.encodeDisplayConfigAck(DisplayConfigAckPayload(res))
                            )
                        )
                    }
                    else -> Unit
                }
                return true
            }

            override suspend fun receiveFrame(): PortalFrame? =
                if (inbound.isEmpty()) null else inbound.removeFirst()

            override suspend fun close() {
                isConnected = false
            }
        }

        val orchestrator = HostTransportOrchestrator(
            clients = mapOf(
                TransportMode.USB_AOA to object : HostTransportClient {
                    override val mode: TransportMode = TransportMode.USB_AOA
                    override suspend fun isAvailable(): Boolean = true
                    override suspend fun connect(): TransportChannel = channelWithLateChallenge
                }
            )
        )
        val outcome = orchestrator.selectAndConnect(TransportMode.USB_AOA, false) { false }
            as TransportSelectionOutcome.Connected
        val result = orchestrator.performHandshake(
            outcome.channel,
            ActiveSessionConfig(sample144HzDisplayProfile(), "Host")
        )
        assertEquals(ConnectionState.STREAMING, orchestrator.stateMachine.state)
        assertEquals(144, result.targetFps)
        assertNotNull(orchestrator.nodeCapabilities)
    }
}
