package com.slamzy.portal.core.protocol

import com.slamzy.portal.core.transport.ConnectionConstants
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class PortalChannel(val id: Byte) {
    CONTROL(0x00),
    VIDEO(0x01),
    AUDIO(0x02),
    INPUT(0x03),
    TELEMETRY(0x04);

    companion object {
        fun fromId(id: Byte): PortalChannel? = values().firstOrNull { it.id == id }
    }
}

enum class PortalOpcode(val code: Byte) {
    AUTH_CHALLENGE(0x01),
    AUTH_RESPONSE(0x02),
    AUTH_RESULT(0x03),
    DISPLAY_PROFILE(0x10),
    DISPLAY_CONFIG_ACK(0x11),
    STREAM_START(0x12),
    STREAM_STOP(0x13),
    NODE_CAPABILITIES(0x14),
    STREAM_CONFIG_UPDATE(0x15),
    NODE_ACTION(0x16),
    VIDEO_NAL_UNIT(0x20),
    AUDIO_PCM_FRAME(0x21),
    INPUT_TOUCH_EVENT(0x30),
    INPUT_KEY_EVENT(0x31),
    INPUT_GAMEPAD_EVENT(0x32),
    INPUT_RELEASE_ALL(0x33),
    HEARTBEAT_PING(0x40),
    HEARTBEAT_PONG(0x41),
    TELEMETRY_UPDATE(0x42),
    ERROR_NOTICE(0x50);

    companion object {
        fun fromCode(code: Byte): PortalOpcode? = values().firstOrNull { it.code == code }
    }
}

object PortalProtocol {
    const val MAGIC: Short = 0x534C
    const val HEADER_SIZE_BYTES = 30
    const val DEFAULT_MAX_FRAGMENT_PAYLOAD = 16000
    const val MAX_ASSEMBLED_FRAME_BYTES = 8 * 1024 * 1024
    const val FLAG_KEYFRAME: Byte = 0x01
    const val FLAG_FRAG_START: Byte = 0x02
    const val FLAG_FRAG_END: Byte = 0x04
    const val FLAG_RELIABLE: Byte = 0x08
    const val FLAG_CODEC_CONFIG: Byte = 0x10
}

data class PortalFrame(
    val opcode: PortalOpcode,
    val channel: PortalChannel,
    val flags: Byte,
    val sequence: Int,
    val frameId: Int,
    val fragIndex: Short,
    val fragCount: Short,
    val timestampUs: Long,
    val payload: ByteArray
) {
    fun encode(): ByteArray {
        require(payload.size <= PortalProtocol.MAX_ASSEMBLED_FRAME_BYTES) {
            "Payload size ${payload.size} exceeds MAX_ASSEMBLED_FRAME_BYTES"
        }
        val out = ByteArray(PortalProtocol.HEADER_SIZE_BYTES + payload.size)
        encodeHeaderInto(out, 0)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, PortalProtocol.HEADER_SIZE_BYTES, payload.size)
        }
        return out
    }

    fun encodeHeaderInto(out: ByteArray, offset: Int = 0) {
        require(offset >= 0 && out.size - offset >= PortalProtocol.HEADER_SIZE_BYTES) {
            "Output buffer too small for ${PortalProtocol.HEADER_SIZE_BYTES}-byte header at offset $offset"
        }
        val buffer = ByteBuffer.wrap(out, offset, PortalProtocol.HEADER_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
        buffer.putShort(PortalProtocol.MAGIC)
        buffer.put(ConnectionConstants.PROTOCOL_VERSION)
        buffer.put(channel.id)
        buffer.put(opcode.code)
        buffer.put(flags)
        buffer.putInt(sequence)
        buffer.putInt(frameId)
        buffer.putShort(fragIndex)
        buffer.putShort(fragCount)
        buffer.putLong(timestampUs)
        buffer.putInt(payload.size)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PortalFrame) return false
        return opcode == other.opcode &&
            channel == other.channel &&
            flags == other.flags &&
            sequence == other.sequence &&
            frameId == other.frameId &&
            fragIndex == other.fragIndex &&
            fragCount == other.fragCount &&
            timestampUs == other.timestampUs &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = opcode.hashCode()
        result = 31 * result + channel.hashCode()
        result = 31 * result + flags.toInt()
        result = 31 * result + sequence
        result = 31 * result + frameId
        result = 31 * result + fragIndex.toInt()
        result = 31 * result + fragCount.toInt()
        result = 31 * result + timestampUs.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        private data class DecodedHeader(
            val opcode: PortalOpcode,
            val channel: PortalChannel,
            val flags: Byte,
            val sequence: Int,
            val frameId: Int,
            val fragIndex: Short,
            val fragCount: Short,
            val timestampUs: Long,
            val payloadLength: Int
        )

        private fun decodeHeader(bytes: ByteArray, offset: Int = 0): DecodedHeader {
            require(bytes.size - offset >= PortalProtocol.HEADER_SIZE_BYTES) {
                "Truncated header: expected ${PortalProtocol.HEADER_SIZE_BYTES} bytes, got ${bytes.size - offset}"
            }
            val buffer = ByteBuffer.wrap(bytes, offset, PortalProtocol.HEADER_SIZE_BYTES)
                .order(ByteOrder.BIG_ENDIAN)
            val magic = buffer.getShort()
            require(magic == PortalProtocol.MAGIC) {
                "Invalid magic: 0x${magic.toInt().and(0xFFFF).toString(16)}"
            }
            val version = buffer.get()
            require(version == ConnectionConstants.PROTOCOL_VERSION) {
                "Unsupported protocol version: $version"
            }
            val channelId = buffer.get()
            val channel = PortalChannel.fromId(channelId)
                ?: throw IllegalArgumentException("Unknown channel id: $channelId")
            val opcodeCode = buffer.get()
            val opcode = PortalOpcode.fromCode(opcodeCode)
                ?: throw IllegalArgumentException("Unknown opcode: $opcodeCode")
            val flags = buffer.get()
            val sequence = buffer.getInt()
            val frameId = buffer.getInt()
            val fragIndex = buffer.getShort()
            val fragCount = buffer.getShort()
            val timestampUs = buffer.getLong()
            val payloadLength = buffer.getInt()

            require(payloadLength in 0..PortalProtocol.MAX_ASSEMBLED_FRAME_BYTES) {
                "Invalid payloadLength: $payloadLength"
            }
            require(fragIndex >= 0 && fragCount >= 0) {
                "Invalid fragment indices: $fragIndex / $fragCount"
            }

            return DecodedHeader(
                opcode = opcode,
                channel = channel,
                flags = flags,
                sequence = sequence,
                frameId = frameId,
                fragIndex = fragIndex,
                fragCount = fragCount,
                timestampUs = timestampUs,
                payloadLength = payloadLength
            )
        }

        fun decode(bytes: ByteArray): PortalFrame {
            val header = decodeHeader(bytes, 0)
            val expectedTotal = PortalProtocol.HEADER_SIZE_BYTES + header.payloadLength
            require(bytes.size == expectedTotal) {
                "Frame size mismatch: expected $expectedTotal bytes, got ${bytes.size}"
            }
            val payload = ByteArray(header.payloadLength)
            if (header.payloadLength > 0) {
                System.arraycopy(
                    bytes,
                    PortalProtocol.HEADER_SIZE_BYTES,
                    payload,
                    0,
                    header.payloadLength
                )
            }
            return PortalFrame(
                opcode = header.opcode,
                channel = header.channel,
                flags = header.flags,
                sequence = header.sequence,
                frameId = header.frameId,
                fragIndex = header.fragIndex,
                fragCount = header.fragCount,
                timestampUs = header.timestampUs,
                payload = payload
            )
        }

        fun readFromStream(input: InputStream): PortalFrame? {
            val headerBytes = ByteArray(PortalProtocol.HEADER_SIZE_BYTES)
            val firstByte = input.read()
            if (firstByte == -1) {
                return null
            }
            headerBytes[0] = firstByte.toByte()
            readExact(input, headerBytes, 1, PortalProtocol.HEADER_SIZE_BYTES - 1)

            val header = decodeHeader(headerBytes, 0)
            val payload = ByteArray(header.payloadLength)
            if (header.payloadLength > 0) {
                readExact(input, payload, 0, header.payloadLength)
            }
            return PortalFrame(
                opcode = header.opcode,
                channel = header.channel,
                flags = header.flags,
                sequence = header.sequence,
                frameId = header.frameId,
                fragIndex = header.fragIndex,
                fragCount = header.fragCount,
                timestampUs = header.timestampUs,
                payload = payload
            )
        }

        private fun readExact(input: InputStream, dest: ByteArray, offset: Int, length: Int) {
            var totalRead = 0
            while (totalRead < length) {
                val read = input.read(dest, offset + totalRead, length - totalRead)
                if (read == -1) {
                    throw EOFException(
                        "Unexpected EOF while reading frame: read $totalRead of $length bytes"
                    )
                }
                totalRead += read
            }
        }
    }
}

class FrameFragmenter(
    private val maxPayloadPerFragment: Int = PortalProtocol.DEFAULT_MAX_FRAGMENT_PAYLOAD
) {
    init {
        require(maxPayloadPerFragment > 0) {
            "maxPayloadPerFragment must be positive, was $maxPayloadPerFragment"
        }
    }

    fun fragment(
        opcode: PortalOpcode,
        channel: PortalChannel,
        flags: Byte,
        baseSequence: Int,
        frameId: Int,
        timestampUs: Long,
        payload: ByteArray
    ): List<PortalFrame> {
        require(payload.size <= PortalProtocol.MAX_ASSEMBLED_FRAME_BYTES) {
            "Payload size ${payload.size} exceeds MAX_ASSEMBLED_FRAME_BYTES"
        }
        if (payload.size <= maxPayloadPerFragment) {
            val singleFlags = (
                flags.toInt() or
                    PortalProtocol.FLAG_FRAG_START.toInt() or
                    PortalProtocol.FLAG_FRAG_END.toInt()
                ).toByte()
            return listOf(
                PortalFrame(
                    opcode = opcode,
                    channel = channel,
                    flags = singleFlags,
                    sequence = baseSequence,
                    frameId = frameId,
                    fragIndex = 0,
                    fragCount = 1,
                    timestampUs = timestampUs,
                    payload = payload.copyOf()
                )
            )
        }

        val count = (payload.size + maxPayloadPerFragment - 1) / maxPayloadPerFragment
        require(count <= Short.MAX_VALUE) {
            "Fragment count $count exceeds Short.MAX_VALUE"
        }
        val fragCountShort = count.toShort()
        val result = ArrayList<PortalFrame>(count)
        var offset = 0
        for (i in 0 until count) {
            val chunkSize = minOf(maxPayloadPerFragment, payload.size - offset)
            val chunk = payload.copyOfRange(offset, offset + chunkSize)
            var fragFlags = flags.toInt()
            if (i == 0) fragFlags = fragFlags or PortalProtocol.FLAG_FRAG_START.toInt()
            if (i == count - 1) fragFlags = fragFlags or PortalProtocol.FLAG_FRAG_END.toInt()
            result.add(
                PortalFrame(
                    opcode = opcode,
                    channel = channel,
                    flags = fragFlags.toByte(),
                    sequence = baseSequence + i,
                    frameId = frameId,
                    fragIndex = i.toShort(),
                    fragCount = fragCountShort,
                    timestampUs = timestampUs,
                    payload = chunk
                )
            )
            offset += chunkSize
        }
        return result
    }
}

sealed class ReassemblyResult {
    data class Complete(val frame: PortalFrame) : ReassemblyResult()
    object Pending : ReassemblyResult()
    data class Dropped(val frameId: Int, val reason: String) : ReassemblyResult()
}

class FrameReassembler(
    private val maxInFlightFrames: Int = 32,
    private val maxTotalBytes: Int = PortalProtocol.MAX_ASSEMBLED_FRAME_BYTES
) {
    private class InFlightFrame(
        val opcode: PortalOpcode,
        val channel: PortalChannel,
        val fragCount: Int,
        val timestampUs: Long,
        var minSequence: Int,
        var nonFragFlagsMask: Int
    ) {
        val parts: Array<ByteArray?> = arrayOfNulls(fragCount)
        var receivedCount: Int = 0
        var accumulatedBytes: Int = 0
    }

    private val inFlight = LinkedHashMap<Int, InFlightFrame>()

    fun accept(fragment: PortalFrame): ReassemblyResult {
        val fragCount = fragment.fragCount.toInt()
        val fragIndex = fragment.fragIndex.toInt()

        if (fragCount < 1) {
            return ReassemblyResult.Dropped(fragment.frameId, "Invalid fragCount: $fragCount")
        }
        if (fragIndex < 0) {
            return ReassemblyResult.Dropped(fragment.frameId, "Negative fragment index: $fragIndex")
        }

        if (fragCount == 1) {
            if (fragIndex != 0) {
                return ReassemblyResult.Dropped(fragment.frameId, "Fragment index out of bounds")
            }
            if (fragment.payload.size > maxTotalBytes) {
                return ReassemblyResult.Dropped(
                    fragment.frameId,
                    "Frame exceeds maxTotalBytes ($maxTotalBytes)"
                )
            }
            val cleanedFlags = (
                fragment.flags.toInt() and
                    (PortalProtocol.FLAG_FRAG_START.toInt() or PortalProtocol.FLAG_FRAG_END.toInt()).inv()
                ).toByte()
            return ReassemblyResult.Complete(
                fragment.copy(
                    flags = cleanedFlags,
                    fragIndex = 0,
                    fragCount = 1
                )
            )
        }

        if (fragIndex >= fragCount) {
            return ReassemblyResult.Dropped(
                fragment.frameId,
                "Fragment index $fragIndex >= fragCount $fragCount"
            )
        }

        if (fragCount > maxTotalBytes) {
            inFlight.remove(fragment.frameId)
            return ReassemblyResult.Dropped(fragment.frameId, "Fragment count exceeds maxTotalBytes")
        }

        if (fragment.payload.size > maxTotalBytes) {
            inFlight.remove(fragment.frameId)
            return ReassemblyResult.Dropped(
                fragment.frameId,
                "Fragment payload exceeds maxTotalBytes"
            )
        }

        var entry = inFlight[fragment.frameId]
        if (entry == null) {
            if (inFlight.size >= maxInFlightFrames) {
                val oldestKey = inFlight.keys.firstOrNull()
                if (oldestKey != null) {
                    inFlight.remove(oldestKey)
                }
            }
            entry = InFlightFrame(
                opcode = fragment.opcode,
                channel = fragment.channel,
                fragCount = fragCount,
                timestampUs = fragment.timestampUs,
                minSequence = fragment.sequence,
                nonFragFlagsMask = nonFragFlags(fragment.flags)
            )
            inFlight[fragment.frameId] = entry
        } else {
            if (entry.fragCount != fragCount ||
                entry.opcode != fragment.opcode ||
                entry.channel != fragment.channel
            ) {
                inFlight.remove(fragment.frameId)
                return ReassemblyResult.Dropped(
                    fragment.frameId,
                    "Conflicting fragment metadata for frameId ${fragment.frameId}"
                )
            }
            entry.nonFragFlagsMask = entry.nonFragFlagsMask or nonFragFlags(fragment.flags)
            if (fragment.sequence < entry.minSequence) {
                entry.minSequence = fragment.sequence
            }
        }

        if (entry.parts[fragIndex] == null) {
            val projectedTotal = entry.accumulatedBytes.toLong() + fragment.payload.size.toLong()
            if (projectedTotal > maxTotalBytes.toLong()) {
                inFlight.remove(fragment.frameId)
                return ReassemblyResult.Dropped(
                    fragment.frameId,
                    "Assembled frame exceeds maxTotalBytes ($maxTotalBytes)"
                )
            }
            entry.parts[fragIndex] = fragment.payload
            entry.accumulatedBytes = projectedTotal.toInt()
            entry.receivedCount++
        }

        if (entry.receivedCount < entry.fragCount) {
            return ReassemblyResult.Pending
        }

        inFlight.remove(fragment.frameId)
        val assembled = ByteArray(entry.accumulatedBytes)
        var offset = 0
        for (i in 0 until entry.fragCount) {
            val part = entry.parts[i]
                ?: return ReassemblyResult.Dropped(fragment.frameId, "Missing fragment $i")
            System.arraycopy(part, 0, assembled, offset, part.size)
            offset += part.size
        }

        return ReassemblyResult.Complete(
            PortalFrame(
                opcode = entry.opcode,
                channel = entry.channel,
                flags = entry.nonFragFlagsMask.toByte(),
                sequence = entry.minSequence,
                frameId = fragment.frameId,
                fragIndex = 0,
                fragCount = 1,
                timestampUs = entry.timestampUs,
                payload = assembled
            )
        )
    }

    fun clear() {
        inFlight.clear()
    }

    private fun nonFragFlags(flags: Byte): Int {
        val fragMask = PortalProtocol.FLAG_FRAG_START.toInt() or PortalProtocol.FLAG_FRAG_END.toInt()
        return flags.toInt() and fragMask.inv()
    }
}

data class PacketLossStats(
    val receivedPackets: Long,
    val lostPackets: Long,
    val outOfOrderPackets: Long,
    val duplicatePackets: Long,
    val lossRatio: Float
)

class PacketLossTracker {
    private var initialized = false
    private var highestSeq = 0
    private var receivedPackets = 0L
    private var lostPackets = 0L
    private var outOfOrderPackets = 0L
    private var duplicatePackets = 0L
    private val seenWindow = LinkedHashSet<Int>()

    fun recordSequence(sequence: Int) {
        receivedPackets++
        if (!initialized) {
            initialized = true
            highestSeq = sequence
            addToWindow(sequence)
            return
        }

        val delta = sequence - highestSeq
        when {
            delta == 1 -> {
                highestSeq = sequence
                addToWindow(sequence)
            }
            delta > 1 -> {
                lostPackets += (delta - 1).toLong()
                highestSeq = sequence
                addToWindow(sequence)
            }
            delta == 0 -> {
                duplicatePackets++
            }
            else -> {
                if (sequence in seenWindow) {
                    duplicatePackets++
                } else {
                    outOfOrderPackets++
                    addToWindow(sequence)
                    if (lostPackets > 0L && -delta <= MAX_WINDOW_SIZE) {
                        lostPackets--
                    }
                }
            }
        }
    }

    fun snapshot(): PacketLossStats {
        val uniqueReceived = (receivedPackets - duplicatePackets).coerceAtLeast(0L)
        val totalExpected = uniqueReceived + lostPackets
        val ratio = if (totalExpected <= 0L) {
            0f
        } else {
            (lostPackets.toFloat() / totalExpected.toFloat()).coerceIn(0f, 1f)
        }
        return PacketLossStats(
            receivedPackets = receivedPackets,
            lostPackets = lostPackets,
            outOfOrderPackets = outOfOrderPackets,
            duplicatePackets = duplicatePackets,
            lossRatio = ratio
        )
    }

    fun reset() {
        initialized = false
        highestSeq = 0
        receivedPackets = 0L
        lostPackets = 0L
        outOfOrderPackets = 0L
        duplicatePackets = 0L
        seenWindow.clear()
    }

    private fun addToWindow(sequence: Int) {
        if (seenWindow.size >= MAX_WINDOW_SIZE) {
            val iterator = seenWindow.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        seenWindow.add(sequence)
    }

    companion object {
        private const val MAX_WINDOW_SIZE = 1024
    }
}
