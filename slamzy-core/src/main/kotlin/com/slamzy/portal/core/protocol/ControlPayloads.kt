package com.slamzy.portal.core.protocol

import com.slamzy.portal.core.display.CaptureMode
import com.slamzy.portal.core.display.CodecCapabilityRange
import com.slamzy.portal.core.display.CodecPreference
import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.NodeDisplayCapabilities
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.session.TelemetrySnapshot
import com.slamzy.portal.core.transport.TransportMode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

data class AuthChallengePayload(
    val nonce: ByteArray,
    val deviceId: String,
    val protocolVersion: Byte,
    val transportMode: TransportMode
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuthChallengePayload) return false
        return nonce.contentEquals(other.nonce) &&
            deviceId == other.deviceId &&
            protocolVersion == other.protocolVersion &&
            transportMode == other.transportMode
    }

    override fun hashCode(): Int {
        var result = nonce.contentHashCode()
        result = 31 * result + deviceId.hashCode()
        result = 31 * result + protocolVersion.toInt()
        result = 31 * result + transportMode.hashCode()
        return result
    }
}

data class AuthResponsePayload(
    val hmac: ByteArray,
    val clientNonce: ByteArray,
    val deviceName: String
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AuthResponsePayload) return false
        return hmac.contentEquals(other.hmac) &&
            clientNonce.contentEquals(other.clientNonce) &&
            deviceName == other.deviceName
    }

    override fun hashCode(): Int {
        var result = hmac.contentHashCode()
        result = 31 * result + clientNonce.contentHashCode()
        result = 31 * result + deviceName.hashCode()
        return result
    }
}

data class AuthResultPayload(
    val accepted: Boolean,
    val sessionId: String,
    val reason: String
)

data class NodeCapabilitiesPayload(
    val capabilities: NodeDisplayCapabilities
)

data class DisplayProfilePayload(
    val profile: DisplayProfile,
    val settings: StreamSettings = StreamSettings()
)

data class DisplayConfigAckPayload(
    val result: DisplayNegotiationResult
)

data class StreamStartPayload(
    val settings: StreamSettings = StreamSettings()
)

data class StreamConfigUpdatePayload(
    val settings: StreamSettings
)

data class StreamStopPayload(
    val reason: String
)

enum class NodeActionType(val wireId: Byte) {
    REQUEST_KEYFRAME(0x01),
    SET_SCREEN_BLANK(0x02),
    SET_CHARGING(0x03),
    WAKE_SCREEN(0x04),
    SET_USB_FUNCTION(0x05),
    EXPAND_NOTIFICATIONS(0x06);

    companion object {
        fun fromWireId(id: Byte): NodeActionType? = values().firstOrNull { it.wireId == id }
    }
}

data class NodeActionPayload(
    val action: NodeActionType,
    val enabled: Boolean = false,
    val stringArg: String = ""
)

data class HeartbeatPayload(
    val pingSeq: Int,
    val sentAtNs: Long,
    val estimatedBitrateBps: Int = 0
)

data class TelemetryPayload(
    val snapshot: TelemetrySnapshot
)

data class ErrorNoticePayload(
    val code: String,
    val message: String
)

object ControlPayloadCodec {
    private const val MAX_STRING_BYTES = 4096
    private const val MAX_ARRAY_BYTES = 4096
    private const val MAX_CODEC_COUNT = 16
    private const val MAX_FPS_MAP_ENTRIES = 64

    fun encodeAuthChallenge(p: AuthChallengePayload): ByteArray = encodeWith { out ->
        writeBytes(out, p.nonce)
        writeString(out, p.deviceId)
        out.writeByte(p.protocolVersion.toInt())
        out.writeByte(p.transportMode.wireId.toInt())
    }

    fun decodeAuthChallenge(bytes: ByteArray): AuthChallengePayload {
        val buf = wrap(bytes)
        val nonce = readBytes(buf, MAX_ARRAY_BYTES)
        val deviceId = readString(buf)
        val protocolVersion = readByte(buf)
        val modeWireId = readByte(buf)
        val mode = TransportMode.fromWireId(modeWireId)
            ?: throw IllegalArgumentException("Unknown TransportMode wireId: $modeWireId")
        ensureConsumed(buf)
        return AuthChallengePayload(nonce, deviceId, protocolVersion, mode)
    }

    fun encodeAuthResponse(p: AuthResponsePayload): ByteArray = encodeWith { out ->
        writeBytes(out, p.hmac)
        writeBytes(out, p.clientNonce)
        writeString(out, p.deviceName)
    }

    fun decodeAuthResponse(bytes: ByteArray): AuthResponsePayload {
        val buf = wrap(bytes)
        val hmac = readBytes(buf, MAX_ARRAY_BYTES)
        val clientNonce = readBytes(buf, MAX_ARRAY_BYTES)
        val deviceName = readString(buf)
        ensureConsumed(buf)
        return AuthResponsePayload(hmac, clientNonce, deviceName)
    }

    fun encodeAuthResult(p: AuthResultPayload): ByteArray = encodeWith { out ->
        out.writeBoolean(p.accepted)
        writeString(out, p.sessionId)
        writeString(out, p.reason)
    }

    fun decodeAuthResult(bytes: ByteArray): AuthResultPayload {
        val buf = wrap(bytes)
        val accepted = readBoolean(buf)
        val sessionId = readString(buf)
        val reason = readString(buf)
        ensureConsumed(buf)
        return AuthResultPayload(accepted, sessionId, reason)
    }

    fun encodeNodeCapabilities(p: NodeCapabilitiesPayload): ByteArray = encodeWith { out ->
        val c = p.capabilities
        out.writeInt(c.nativeWidthPx)
        out.writeInt(c.nativeHeightPx)
        out.writeInt(c.densityDpi)
        out.writeInt(c.physicalRefreshRateHz)
        writeCodecSet(out, c.supportedCodecs)
        writeCodecCapMap(out, c.encoderCapabilities)
        out.writeBoolean(c.audioCaptureAvailable)
        out.writeBoolean(c.uinputAvailable)
    }

    fun decodeNodeCapabilities(bytes: ByteArray): NodeCapabilitiesPayload {
        val buf = wrap(bytes)
        val nativeWidthPx = readInt(buf)
        val nativeHeightPx = readInt(buf)
        val densityDpi = readInt(buf)
        val physicalRefreshRateHz = readInt(buf)
        val supportedCodecs = readCodecSet(buf)
        val encoderCapabilities = readCodecCapMap(buf)
        val audioCaptureAvailable = readBoolean(buf)
        val uinputAvailable = readBoolean(buf)
        ensureConsumed(buf)
        return NodeCapabilitiesPayload(
            NodeDisplayCapabilities(
                nativeWidthPx = nativeWidthPx,
                nativeHeightPx = nativeHeightPx,
                densityDpi = densityDpi,
                physicalRefreshRateHz = physicalRefreshRateHz,
                supportedCodecs = supportedCodecs,
                encoderCapabilities = encoderCapabilities,
                audioCaptureAvailable = audioCaptureAvailable,
                uinputAvailable = uinputAvailable
            )
        )
    }

    fun encodeDisplayProfile(p: DisplayProfilePayload): ByteArray = encodeWith { out ->
        val profile = p.profile
        out.writeInt(profile.widthPx)
        out.writeInt(profile.heightPx)
        out.writeInt(profile.densityDpi)
        out.writeInt(profile.maxRefreshRateHz)
        writeCodecSet(out, profile.supportedCodecs)
        writeCodecCapMap(out, profile.decoderCapabilities)
        out.writeInt(profile.maxDecodeWidth)
        out.writeInt(profile.maxDecodeHeight)
        out.writeInt(profile.maxDecodeFps)
        writeStreamSettings(out, p.settings)
    }

    fun decodeDisplayProfile(bytes: ByteArray): DisplayProfilePayload {
        val buf = wrap(bytes)
        val widthPx = readInt(buf)
        val heightPx = readInt(buf)
        val densityDpi = readInt(buf)
        val maxRefreshRateHz = readInt(buf)
        val codecs = readCodecSet(buf)
        val decoderCapabilities = readCodecCapMap(buf)
        val maxDecodeWidth = readInt(buf)
        val maxDecodeHeight = readInt(buf)
        val maxDecodeFps = readInt(buf)
        val settings = readStreamSettings(buf)
        ensureConsumed(buf)
        return DisplayProfilePayload(
            profile = DisplayProfile(
                widthPx = widthPx,
                heightPx = heightPx,
                densityDpi = densityDpi,
                maxRefreshRateHz = maxRefreshRateHz,
                supportedCodecs = codecs,
                decoderCapabilities = decoderCapabilities,
                maxDecodeWidth = maxDecodeWidth,
                maxDecodeHeight = maxDecodeHeight,
                maxDecodeFps = maxDecodeFps
            ),
            settings = settings
        )
    }

    fun encodeDisplayConfigAck(p: DisplayConfigAckPayload): ByteArray = encodeWith { out ->
        val r = p.result
        out.writeInt(r.streamWidth)
        out.writeInt(r.streamHeight)
        out.writeInt(r.targetFps)
        out.writeInt(r.bitrateBps)
        out.writeByte(r.codec.wireId.toInt())
        out.writeByte(r.captureMode.wireId.toInt())
        out.writeBoolean(r.audioEnabled)
        out.writeBoolean(r.blankNodeScreen)
        out.writeBoolean(r.disableNodeCharging)
        out.writeInt(r.hostMaxRefreshRateHz)
        out.writeInt(r.hostDecoderMaxFps)
        out.writeInt(r.nodeEncoderMaxFps)
        out.writeInt(r.nodePhysicalRefreshRateHz)
        out.writeInt(r.nodeNativeWidthPx)
        out.writeInt(r.nodeNativeHeightPx)
    }

    fun decodeDisplayConfigAck(bytes: ByteArray): DisplayConfigAckPayload {
        val buf = wrap(bytes)
        val streamWidth = readInt(buf)
        val streamHeight = readInt(buf)
        val targetFps = readInt(buf)
        val bitrateBps = readInt(buf)
        val codecId = readByte(buf)
        val codec = VideoCodec.fromWireId(codecId)
            ?: throw IllegalArgumentException("Unknown VideoCodec wireId: $codecId")
        val captureModeId = readByte(buf)
        val captureMode = CaptureMode.fromWireId(captureModeId)
            ?: throw IllegalArgumentException("Unknown CaptureMode wireId: $captureModeId")
        val audioEnabled = readBoolean(buf)
        val blankNodeScreen = readBoolean(buf)
        val disableNodeCharging = readBoolean(buf)
        val hostMaxRefreshRateHz = readInt(buf)
        val hostDecoderMaxFps = readInt(buf)
        val nodeEncoderMaxFps = readInt(buf)
        val nodePhysicalRefreshRateHz = readInt(buf)
        val nodeNativeWidthPx = readInt(buf)
        val nodeNativeHeightPx = readInt(buf)
        ensureConsumed(buf)
        return DisplayConfigAckPayload(
            DisplayNegotiationResult(
                streamWidth = streamWidth,
                streamHeight = streamHeight,
                targetFps = targetFps,
                bitrateBps = bitrateBps,
                codec = codec,
                captureMode = captureMode,
                audioEnabled = audioEnabled,
                blankNodeScreen = blankNodeScreen,
                disableNodeCharging = disableNodeCharging,
                hostMaxRefreshRateHz = hostMaxRefreshRateHz,
                hostDecoderMaxFps = hostDecoderMaxFps,
                nodeEncoderMaxFps = nodeEncoderMaxFps,
                nodePhysicalRefreshRateHz = nodePhysicalRefreshRateHz,
                nodeNativeWidthPx = nodeNativeWidthPx,
                nodeNativeHeightPx = nodeNativeHeightPx
            )
        )
    }

    fun encodeStreamStart(p: StreamStartPayload): ByteArray = encodeWith { out ->
        writeStreamSettings(out, p.settings)
    }

    fun decodeStreamStart(bytes: ByteArray): StreamStartPayload {
        val buf = wrap(bytes)
        val settings = readStreamSettings(buf)
        ensureConsumed(buf)
        return StreamStartPayload(settings = settings)
    }

    fun encodeStreamConfigUpdate(p: StreamConfigUpdatePayload): ByteArray = encodeWith { out ->
        writeStreamSettings(out, p.settings)
    }

    fun decodeStreamConfigUpdate(bytes: ByteArray): StreamConfigUpdatePayload {
        val buf = wrap(bytes)
        val settings = readStreamSettings(buf)
        ensureConsumed(buf)
        return StreamConfigUpdatePayload(settings = settings)
    }

    fun encodeStreamStop(p: StreamStopPayload): ByteArray = encodeWith { out ->
        writeString(out, p.reason)
    }

    fun decodeStreamStop(bytes: ByteArray): StreamStopPayload {
        val buf = wrap(bytes)
        val reason = readString(buf)
        ensureConsumed(buf)
        return StreamStopPayload(reason)
    }

    fun encodeNodeAction(p: NodeActionPayload): ByteArray = encodeWith { out ->
        out.writeByte(p.action.wireId.toInt())
        out.writeBoolean(p.enabled)
        writeString(out, p.stringArg)
    }

    fun decodeNodeAction(bytes: ByteArray): NodeActionPayload {
        val buf = wrap(bytes)
        val actionId = readByte(buf)
        val action = NodeActionType.fromWireId(actionId)
            ?: throw IllegalArgumentException("Unknown NodeActionType wireId: $actionId")
        val enabled = readBoolean(buf)
        val stringArg = readString(buf)
        ensureConsumed(buf)
        return NodeActionPayload(action = action, enabled = enabled, stringArg = stringArg)
    }

    fun encodeHeartbeat(p: HeartbeatPayload): ByteArray = encodeWith { out ->
        out.writeInt(p.pingSeq)
        out.writeLong(p.sentAtNs)
        out.writeInt(p.estimatedBitrateBps)
    }

    fun decodeHeartbeat(bytes: ByteArray): HeartbeatPayload {
        val buf = wrap(bytes)
        val pingSeq = readInt(buf)
        val sentAtNs = readLong(buf)
        val estimatedBitrateBps = readInt(buf)
        ensureConsumed(buf)
        return HeartbeatPayload(pingSeq, sentAtNs, estimatedBitrateBps)
    }

    fun encodeTelemetry(p: TelemetryPayload): ByteArray = encodeWith { out ->
        val s = p.snapshot
        out.writeFloat(s.fps)
        out.writeFloat(s.bitrateMbps)
        out.writeByte(s.transportMode.wireId.toInt())
        out.writeInt(s.estimatedLatencyMs)
        out.writeInt(s.widthPx)
        out.writeInt(s.heightPx)
        out.writeFloat(s.packetLossPercent)
        out.writeBoolean(s.audioEnabled)
    }

    fun decodeTelemetry(bytes: ByteArray): TelemetryPayload {
        val buf = wrap(bytes)
        val fps = readFloat(buf)
        val bitrateMbps = readFloat(buf)
        val modeWireId = readByte(buf)
        val mode = TransportMode.fromWireId(modeWireId)
            ?: throw IllegalArgumentException("Unknown TransportMode wireId: $modeWireId")
        val estimatedLatencyMs = readInt(buf)
        val widthPx = readInt(buf)
        val heightPx = readInt(buf)
        val packetLossPercent = readFloat(buf)
        val audioEnabled = readBoolean(buf)
        ensureConsumed(buf)
        return TelemetryPayload(
            TelemetrySnapshot(
                fps = fps,
                bitrateMbps = bitrateMbps,
                transportMode = mode,
                estimatedLatencyMs = estimatedLatencyMs,
                widthPx = widthPx,
                heightPx = heightPx,
                packetLossPercent = packetLossPercent,
                audioEnabled = audioEnabled
            )
        )
    }

    fun encodeErrorNotice(p: ErrorNoticePayload): ByteArray = encodeWith { out ->
        writeString(out, p.code)
        writeString(out, p.message)
    }

    fun decodeErrorNotice(bytes: ByteArray): ErrorNoticePayload {
        val buf = wrap(bytes)
        val code = readString(buf)
        val message = readString(buf)
        ensureConsumed(buf)
        return ErrorNoticePayload(code, message)
    }

    private fun writeCodecSet(out: DataOutputStream, codecs: Set<VideoCodec>) {
        require(codecs.size <= MAX_CODEC_COUNT) { "Too many codecs: ${codecs.size}" }
        out.writeInt(codecs.size)
        for (codec in codecs) {
            out.writeByte(codec.wireId.toInt())
        }
    }

    private fun readCodecSet(buf: ByteBuffer): Set<VideoCodec> {
        val codecCount = readInt(buf)
        require(codecCount in 0..MAX_CODEC_COUNT) { "Invalid codecCount: $codecCount" }
        val codecs = LinkedHashSet<VideoCodec>(codecCount)
        for (i in 0 until codecCount) {
            val wireId = readByte(buf)
            val codec = VideoCodec.fromWireId(wireId)
                ?: throw IllegalArgumentException("Unknown VideoCodec wireId: $wireId")
            codecs.add(codec)
        }
        return codecs
    }

    private fun writeCodecCapMap(
        out: DataOutputStream,
        caps: Map<VideoCodec, CodecCapabilityRange>
    ) {
        require(caps.size <= MAX_CODEC_COUNT) { "Too many codec capability entries: ${caps.size}" }
        out.writeInt(caps.size)
        for ((codec, range) in caps) {
            out.writeByte(codec.wireId.toInt())
            out.writeInt(range.maxWidth)
            out.writeInt(range.maxHeight)
            out.writeInt(range.widthAlignment)
            out.writeInt(range.heightAlignment)
            out.writeInt(range.maxFpsAtDefault)
            require(range.fpsLimitsByHeight.size <= MAX_FPS_MAP_ENTRIES) {
                "Too many fpsLimitsByHeight entries: ${range.fpsLimitsByHeight.size}"
            }
            out.writeInt(range.fpsLimitsByHeight.size)
            for ((height, fps) in range.fpsLimitsByHeight) {
                out.writeInt(height)
                out.writeInt(fps)
            }
        }
    }

    private fun readCodecCapMap(buf: ByteBuffer): Map<VideoCodec, CodecCapabilityRange> {
        val count = readInt(buf)
        require(count in 0..MAX_CODEC_COUNT) { "Invalid capability map count: $count" }
        val map = LinkedHashMap<VideoCodec, CodecCapabilityRange>(count)
        for (i in 0 until count) {
            val wireId = readByte(buf)
            val codec = VideoCodec.fromWireId(wireId)
                ?: throw IllegalArgumentException("Unknown VideoCodec wireId: $wireId")
            val maxWidth = readInt(buf)
            val maxHeight = readInt(buf)
            val widthAlignment = readInt(buf)
            val heightAlignment = readInt(buf)
            val maxFpsAtDefault = readInt(buf)
            val fpsCount = readInt(buf)
            require(fpsCount in 0..MAX_FPS_MAP_ENTRIES) { "Invalid fpsLimitsByHeight count: $fpsCount" }
            val fpsMap = LinkedHashMap<Int, Int>(fpsCount)
            for (j in 0 until fpsCount) {
                val h = readInt(buf)
                val fps = readInt(buf)
                fpsMap[h] = fps
            }
            map[codec] = CodecCapabilityRange(
                maxWidth = maxWidth,
                maxHeight = maxHeight,
                widthAlignment = widthAlignment,
                heightAlignment = heightAlignment,
                maxFpsAtDefault = maxFpsAtDefault,
                fpsLimitsByHeight = fpsMap
            )
        }
        return map
    }

    private fun writeStreamSettings(out: DataOutputStream, settings: StreamSettings) {
        out.writeFloat(settings.resolutionScale)
        out.writeInt(settings.maxShortEdgePx)
        out.writeInt(settings.fpsLimit)
        out.writeByte(settings.codecPreference.wireId.toInt())
        out.writeInt(settings.bitrateBps)
        out.writeBoolean(settings.audioEnabled)
        out.writeBoolean(settings.blankNodeScreen)
        out.writeBoolean(settings.disableNodeCharging)
        out.writeByte(settings.captureMode.wireId.toInt())
    }

    private fun readStreamSettings(buf: ByteBuffer): StreamSettings {
        val resolutionScale = readFloat(buf)
        val maxShortEdgePx = readInt(buf)
        val fpsLimit = readInt(buf)
        val codecPrefId = readByte(buf)
        val codecPreference = CodecPreference.fromWireId(codecPrefId)
            ?: throw IllegalArgumentException("Unknown CodecPreference wireId: $codecPrefId")
        val bitrateBps = readInt(buf)
        val audioEnabled = readBoolean(buf)
        val blankNodeScreen = readBoolean(buf)
        val disableNodeCharging = readBoolean(buf)
        val captureModeId = readByte(buf)
        val captureMode = CaptureMode.fromWireId(captureModeId)
            ?: throw IllegalArgumentException("Unknown CaptureMode wireId: $captureModeId")
        return StreamSettings(
            resolutionScale = resolutionScale,
            maxShortEdgePx = maxShortEdgePx,
            fpsLimit = fpsLimit,
            codecPreference = codecPreference,
            bitrateBps = bitrateBps,
            audioEnabled = audioEnabled,
            blankNodeScreen = blankNodeScreen,
            disableNodeCharging = disableNodeCharging,
            captureMode = captureMode
        )
    }

    private inline fun encodeWith(block: (DataOutputStream) -> Unit): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use(block)
        return baos.toByteArray()
    }

    private fun wrap(bytes: ByteArray): ByteBuffer =
        ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)

    private fun writeBytes(out: DataOutputStream, data: ByteArray) {
        require(data.size <= MAX_ARRAY_BYTES) { "Byte array exceeds $MAX_ARRAY_BYTES bytes" }
        out.writeInt(data.size)
        out.write(data)
    }

    private fun writeString(out: DataOutputStream, value: String) {
        val utf8 = value.toByteArray(StandardCharsets.UTF_8)
        require(utf8.size <= MAX_STRING_BYTES) { "String exceeds $MAX_STRING_BYTES bytes" }
        out.writeInt(utf8.size)
        out.write(utf8)
    }

    private fun readByte(buf: ByteBuffer): Byte {
        require(buf.remaining() >= 1) { "Truncated byte in control payload" }
        return buf.get()
    }

    private fun readBoolean(buf: ByteBuffer): Boolean {
        val b = readByte(buf)
        require(b == 0.toByte() || b == 1.toByte()) { "Invalid boolean byte: $b" }
        return b == 1.toByte()
    }

    private fun readInt(buf: ByteBuffer): Int {
        require(buf.remaining() >= 4) { "Truncated int in control payload" }
        return buf.getInt()
    }

    private fun readLong(buf: ByteBuffer): Long {
        require(buf.remaining() >= 8) { "Truncated long in control payload" }
        return buf.getLong()
    }

    private fun readFloat(buf: ByteBuffer): Float {
        require(buf.remaining() >= 4) { "Truncated float in control payload" }
        return buf.getFloat()
    }

    private fun readBytes(buf: ByteBuffer, maxLen: Int): ByteArray {
        val len = readInt(buf)
        require(len in 0..maxLen && buf.remaining() >= len) {
            "Invalid byte array length $len (remaining=${buf.remaining()})"
        }
        val arr = ByteArray(len)
        buf.get(arr)
        return arr
    }

    private fun readString(buf: ByteBuffer): String {
        val utf8 = readBytes(buf, MAX_STRING_BYTES)
        return String(utf8, StandardCharsets.UTF_8)
    }

    private fun ensureConsumed(buf: ByteBuffer) {
        require(!buf.hasRemaining()) {
            "Unexpected trailing bytes (${buf.remaining()}) in control payload"
        }
    }
}
