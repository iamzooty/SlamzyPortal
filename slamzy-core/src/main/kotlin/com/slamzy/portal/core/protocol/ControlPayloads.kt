package com.slamzy.portal.core.protocol

import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.DisplayProfile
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

data class DisplayProfilePayload(
    val profile: DisplayProfile
)

data class DisplayConfigAckPayload(
    val result: DisplayNegotiationResult
)

data class StreamStartPayload(
    val audioEnabled: Boolean,
    val targetBitrateBps: Int,
    val codec: VideoCodec,
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    val targetFps: Int = 60,
    val allowNodeScaling: Boolean = false
)

data class StreamStopPayload(
    val reason: String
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

    fun encodeDisplayProfile(p: DisplayProfilePayload): ByteArray = encodeWith { out ->
        val profile = p.profile
        out.writeInt(profile.widthPx)
        out.writeInt(profile.heightPx)
        out.writeInt(profile.densityDpi)
        out.writeInt(profile.refreshRateHz)
        out.writeInt(profile.supportedCodecs.size)
        for (codec in profile.supportedCodecs) {
            out.writeByte(codec.wireId.toInt())
        }
        out.writeInt(profile.maxDecodeWidth)
        out.writeInt(profile.maxDecodeHeight)
        out.writeInt(profile.maxDecodeFps)
    }

    fun decodeDisplayProfile(bytes: ByteArray): DisplayProfilePayload {
        val buf = wrap(bytes)
        val widthPx = readInt(buf)
        val heightPx = readInt(buf)
        val densityDpi = readInt(buf)
        val refreshRateHz = readInt(buf)
        val codecCount = readInt(buf)
        require(codecCount in 0..16) { "Invalid codecCount: $codecCount" }
        val codecs = LinkedHashSet<VideoCodec>(codecCount)
        for (i in 0 until codecCount) {
            val wireId = readByte(buf)
            val codec = VideoCodec.fromWireId(wireId)
                ?: throw IllegalArgumentException("Unknown VideoCodec wireId: $wireId")
            codecs.add(codec)
        }
        val maxDecodeWidth = readInt(buf)
        val maxDecodeHeight = readInt(buf)
        val maxDecodeFps = readInt(buf)
        ensureConsumed(buf)
        return DisplayProfilePayload(
            DisplayProfile(
                widthPx = widthPx,
                heightPx = heightPx,
                densityDpi = densityDpi,
                refreshRateHz = refreshRateHz,
                supportedCodecs = codecs,
                maxDecodeWidth = maxDecodeWidth,
                maxDecodeHeight = maxDecodeHeight,
                maxDecodeFps = maxDecodeFps
            )
        )
    }

    fun encodeDisplayConfigAck(p: DisplayConfigAckPayload): ByteArray = encodeWith { out ->
        val r = p.result
        out.writeInt(r.streamWidth)
        out.writeInt(r.streamHeight)
        out.writeInt(r.targetFps)
        out.writeInt(r.bitrateBps)
        out.writeByte(r.codec.wireId.toInt())
        out.writeBoolean(r.applyNodeScaling)
        writeNullableInt(out, r.nodeTargetWidth)
        writeNullableInt(out, r.nodeTargetHeight)
        writeNullableInt(out, r.nodeTargetDensityDpi)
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
        val applyNodeScaling = readBoolean(buf)
        val nodeTargetWidth = readNullableInt(buf)
        val nodeTargetHeight = readNullableInt(buf)
        val nodeTargetDensityDpi = readNullableInt(buf)
        ensureConsumed(buf)
        return DisplayConfigAckPayload(
            DisplayNegotiationResult(
                streamWidth = streamWidth,
                streamHeight = streamHeight,
                targetFps = targetFps,
                bitrateBps = bitrateBps,
                codec = codec,
                applyNodeScaling = applyNodeScaling,
                nodeTargetWidth = nodeTargetWidth,
                nodeTargetHeight = nodeTargetHeight,
                nodeTargetDensityDpi = nodeTargetDensityDpi
            )
        )
    }

    fun encodeStreamStart(p: StreamStartPayload): ByteArray = encodeWith { out ->
        out.writeBoolean(p.audioEnabled)
        out.writeInt(p.targetBitrateBps)
        out.writeByte(p.codec.wireId.toInt())
        out.writeInt(p.maxWidth)
        out.writeInt(p.maxHeight)
        out.writeInt(p.targetFps)
        out.writeBoolean(p.allowNodeScaling)
    }

    fun decodeStreamStart(bytes: ByteArray): StreamStartPayload {
        val buf = wrap(bytes)
        val audioEnabled = readBoolean(buf)
        val targetBitrateBps = readInt(buf)
        val codecId = readByte(buf)
        val codec = VideoCodec.fromWireId(codecId)
            ?: throw IllegalArgumentException("Unknown VideoCodec wireId: $codecId")
        val maxWidth = readInt(buf)
        val maxHeight = readInt(buf)
        val targetFps = readInt(buf)
        val allowNodeScaling = readBoolean(buf)
        ensureConsumed(buf)
        return StreamStartPayload(
            audioEnabled = audioEnabled,
            targetBitrateBps = targetBitrateBps,
            codec = codec,
            maxWidth = maxWidth,
            maxHeight = maxHeight,
            targetFps = targetFps,
            allowNodeScaling = allowNodeScaling
        )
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

    private fun writeNullableInt(out: DataOutputStream, value: Int?) {
        if (value == null) {
            out.writeBoolean(false)
        } else {
            out.writeBoolean(true)
            out.writeInt(value)
        }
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

    private fun readNullableInt(buf: ByteBuffer): Int? {
        return if (readBoolean(buf)) readInt(buf) else null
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
