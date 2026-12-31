package com.slamzy.portal.host

import android.view.KeyEvent
import com.slamzy.portal.core.display.DisplayNegotiator
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.StreamQualityPreset
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.input.GamepadButtonBits
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.protocol.AuthResultPayload
import com.slamzy.portal.core.protocol.ControlPayloadCodec
import com.slamzy.portal.core.protocol.DisplayConfigAckPayload
import com.slamzy.portal.core.protocol.FrameFragmenter
import com.slamzy.portal.core.protocol.PortalChannel
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.session.ConnectionState
import com.slamzy.portal.core.transport.TransportChannel
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.WiFiGamingNotice
import com.slamzy.portal.core.transport.WiFiNoticeEvent
import com.slamzy.portal.host.input.HostInputMapper
import com.slamzy.portal.host.input.RawTouchPointer
import com.slamzy.portal.host.transport.ActiveSessionConfig
import com.slamzy.portal.host.transport.AdbUsbProtocol
import com.slamzy.portal.host.transport.HostTransportClient
import com.slamzy.portal.host.transport.HostTransportOrchestrator
import com.slamzy.portal.host.transport.TransportSelectionOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.ArrayDeque

class HostOrchestratorAndInputTest {

    private class FakeTransportChannel(
        override val mode: TransportMode,
        private val nodeAuth: SessionAuth = SessionAuth(SessionAuth.DEFAULT_USB_PAIRING_TOKEN)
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
                }
                PortalOpcode.DISPLAY_PROFILE -> {
                    val req = ControlPayloadCodec.decodeDisplayProfile(frame.payload)
                    val result = DisplayNegotiator.negotiate(
                        hostProfile = req.profile,
                        requestedPreset = StreamQualityPreset.FHD_60,
                        preferH265 = false,
                        allowNodeDisplayScaling = true
                    )
                    inboundQueue.add(
                        PortalFrame(
                            opcode = PortalOpcode.DISPLAY_CONFIG_ACK,
                            channel = PortalChannel.CONTROL,
                            flags = PortalProtocol.FLAG_RELIABLE,
                            sequence = 3,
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

    private fun sampleDisplayProfile() = DisplayProfile(
        widthPx = 2400,
        heightPx = 1080,
        densityDpi = 420,
        refreshRateHz = 120,
        supportedCodecs = setOf(VideoCodec.H264, VideoCodec.H265),
        maxDecodeWidth = 3840,
        maxDecodeHeight = 2160,
        maxDecodeFps = 120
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

        // Verify fallback priority USB_ETHERNET > USB_ADB > WIFI_NSD when AOA unavailable
        val ethClients = mapOf(
            TransportMode.WIFI_NSD to FakeTransportClient(TransportMode.WIFI_NSD, available = true),
            TransportMode.USB_ADB to FakeTransportClient(TransportMode.USB_ADB, available = true),
            TransportMode.USB_ETHERNET to FakeTransportClient(TransportMode.USB_ETHERNET, available = true),
            TransportMode.USB_AOA to FakeTransportClient(TransportMode.USB_AOA, available = false)
        )
        val ethOrchestrator = HostTransportOrchestrator(ethClients)
        val ethOutcome = ethOrchestrator.selectAndConnect(null, true) { true } as TransportSelectionOutcome.Connected
        assertEquals(TransportMode.USB_ETHERNET, ethOutcome.mode)

        // Verify preemption when currently on Wi-Fi and any USB transport appears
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
    fun wifiFallbackAlwaysTriggersMandatoryNoticeOnEverySelectionAndUse() = runTest {
        val wifiClient = FakeTransportClient(TransportMode.WIFI_NSD, available = true)
        val orchestrator = HostTransportOrchestrator(
            clients = mapOf(
                TransportMode.USB_AOA to FakeTransportClient(TransportMode.USB_AOA, available = false),
                TransportMode.WIFI_NSD to wifiClient
            )
        )
        val shownNotices = mutableListOf<WiFiNoticeEvent>()

        // 1st attempt: user selects Wi-Fi -> notice fires; user cancels on dialog -> Wi-Fi NOT connected
        val userSelectEvent = orchestrator.notifyWifiSelectedByUser()
        assertNotNull(userSelectEvent)
        assertEquals(WiFiGamingNotice.TITLE, userSelectEvent!!.title)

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

        // 2nd attempt: user proceeds -> notice fires again (never suppressed)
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
        assertEquals(2, shownNotices.size)
        assertEquals(3, orchestrator.wifiNoticeTracker.totalTriggers())
    }

    @Test
    fun adbUsbExecutesFullHmacAuthAndPropagatesPresetAndScalingInStreamStart() = runTest {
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

        val preset = StreamQualityPreset.FHD_120
        val negotiation = orchestrator.performHandshake(
            connected.channel,
            ActiveSessionConfig(
                displayProfile = sampleDisplayProfile(),
                hostDeviceName = "Pixel Host",
                audioEnabled = true,
                preferH265 = true,
                targetBitrateBps = preset.targetBitrateBps,
                requestedPreset = preset,
                allowNodeScaling = false
            )
        )

        assertEquals(ConnectionState.STREAMING, orchestrator.stateMachine.state)
        assertEquals(1920, negotiation.streamWidth)
        assertEquals(1080, negotiation.streamHeight)
        assertTrue(adbChannel.sentFrames.any { it.opcode == PortalOpcode.AUTH_RESPONSE })
        assertTrue(adbChannel.sentFrames.any { it.opcode == PortalOpcode.DISPLAY_PROFILE })

        val streamStartFrame = adbChannel.sentFrames.firstOrNull { it.opcode == PortalOpcode.STREAM_START }
        assertNotNull(streamStartFrame)
        val startPayload = ControlPayloadCodec.decodeStreamStart(streamStartFrame!!.payload)
        assertEquals(preset.maxWidth, startPayload.maxWidth)
        assertEquals(preset.maxHeight, startPayload.maxHeight)
        assertEquals(preset.targetFps, startPayload.targetFps)
        assertEquals(VideoCodec.H265, startPayload.codec)
        assertFalse(startPayload.allowNodeScaling)
    }

    @Test
    fun inboundMalformedControlIgnoredAndFragmentedAudioReassembled() {
        val orchestrator = HostTransportOrchestrator(emptyMap())
        val errors = mutableListOf<String>()
        val reassembledAudio = mutableListOf<ByteArray>()

        // Malformed HEARTBEAT_PONG must not throw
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

        // Fragmented AUDIO_PCM_FRAME reassembly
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
        // Host view is 2400x1080 displaying a 1920x1080 stream -> pillarboxed 240px on each side
        mapper.updateViewport(viewWidth = 2400f, viewHeight = 1080f, streamWidth = 1920, streamHeight = 1080)
        val vp = mapper.currentViewport()
        assertEquals(240f, vp.leftPx, 0.5f)
        assertEquals(1920f, vp.widthPx, 0.5f)

        // Touch down at center of view (1200, 540) -> normalized (0.5, 0.5)
        val down = mapper.mapTouch(
            action = TouchAction.DOWN,
            actionIndex = 0,
            pointers = listOf(RawTouchPointer(pointerId = 1, viewX = 1200f, viewY = 540f, pressure = 0.8f)),
            eventTimeMs = 100L
        )
        assertNotNull(down)
        assertEquals(0.5f, down!!.pointers[0].normalizedX, 0.001f)
        assertEquals(0.5f, down.pointers[0].normalizedY, 0.001f)

        // Second finger down at right edge of stream (2160, 1080) -> normalized (1.0, 1.0)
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

        // Keyboard press
        val keyDown = mapper.mapKeyEvent(
            keyCode = KeyEvent.KEYCODE_SPACE,
            scanCode = 57,
            isDown = true,
            metaState = 0,
            eventTimeMs = 120L
        )
        assertTrue(keyDown.isDown)
        assertEquals(1, mapper.activeKeyCount())

        // Analog-only gamepad motion (device 9, no buttons pressed) must also be zeroed on drainAllReleases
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

        // Gamepad analog sticks, triggers, hat, and shared GamepadButtonBits press (device 7)
        val padMotion = mapper.mapGamepadMotion(
            deviceId = 7,
            leftX = -0.75f,
            leftY = 0.02f, // Inside 0.04 deadzone -> clamped to 0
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

        // Unexpected disconnect: drainAllReleases must release all touches, keys, and BOTH gamepads (analog-only + buttons)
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

        val kpg = java.security.KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val pubStruct = AdbUsbProtocol.encodeAndroidAdbPublicKeyStruct(
            kp.public as java.security.interfaces.RSAPublicKey
        )
        assertEquals(524, pubStruct.size)
        val buf = java.nio.ByteBuffer.wrap(pubStruct).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, buf.int) // len = 64 words (2048 bits)
        val sig = AdbUsbProtocol.signToken(kp, ByteArray(20) { it.toByte() })
        assertEquals(256, sig.size)
    }
}
