package com.slamzy.portal.core.input

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

enum class TouchAction(val wireId: Byte) {
    DOWN(0),
    MOVE(1),
    UP(2),
    POINTER_DOWN(3),
    POINTER_UP(4),
    CANCEL(5);

    companion object {
        fun fromWireId(id: Byte): TouchAction? = values().firstOrNull { it.wireId == id }
    }
}

data class TouchPointerSample(
    val pointerId: Int,
    val normalizedX: Float,
    val normalizedY: Float,
    val pressure: Float
)

data class TouchInputPacket(
    val action: TouchAction,
    val actionIndex: Int,
    val pointers: List<TouchPointerSample>,
    val eventTimeMs: Long
)

data class KeyInputPacket(
    val keyCode: Int,
    val scanCode: Int,
    val isDown: Boolean,
    val metaState: Int,
    val eventTimeMs: Long
)

object GamepadButtonBits {
    const val A = 1 shl 0
    const val B = 1 shl 1
    const val X = 1 shl 2
    const val Y = 1 shl 3
    const val L1 = 1 shl 4
    const val R1 = 1 shl 5
    const val L2 = 1 shl 6
    const val R2 = 1 shl 7
    const val SELECT = 1 shl 8
    const val START = 1 shl 9
    const val THUMBL = 1 shl 10
    const val THUMBR = 1 shl 11
    const val MODE = 1 shl 12
    const val DPAD_UP = 1 shl 13
    const val DPAD_DOWN = 1 shl 14
    const val DPAD_LEFT = 1 shl 15
    const val DPAD_RIGHT = 1 shl 16
}

data class GamepadInputPacket(
    val deviceId: Int,
    val leftX: Float,
    val leftY: Float,
    val rightX: Float,
    val rightY: Float,
    val leftTrigger: Float,
    val rightTrigger: Float,
    val hatX: Float,
    val hatY: Float,
    val buttonsMask: Int,
    val eventTimeMs: Long
)

object InputProtocol {
    private const val MAX_POINTERS = 32

    fun encodeTouch(packet: TouchInputPacket): ByteArray {
        require(packet.pointers.size <= MAX_POINTERS) {
            "Pointer count ${packet.pointers.size} exceeds $MAX_POINTERS"
        }
        val baos = ByteArrayOutputStream(16 + packet.pointers.size * 16)
        DataOutputStream(baos).use { out ->
            out.writeByte(packet.action.wireId.toInt())
            out.writeInt(packet.actionIndex)
            out.writeLong(packet.eventTimeMs)
            out.writeInt(packet.pointers.size)
            for (p in packet.pointers) {
                out.writeInt(p.pointerId)
                out.writeFloat(p.normalizedX)
                out.writeFloat(p.normalizedY)
                out.writeFloat(p.pressure)
            }
        }
        return baos.toByteArray()
    }

    fun decodeTouch(bytes: ByteArray): TouchInputPacket {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        require(buf.remaining() >= 17) { "Truncated TouchInputPacket" }
        val actionId = buf.get()
        val action = TouchAction.fromWireId(actionId)
            ?: throw IllegalArgumentException("Unknown TouchAction wireId: $actionId")
        val actionIndex = buf.getInt()
        val eventTimeMs = buf.getLong()
        val count = buf.getInt()
        require(count in 0..MAX_POINTERS) { "Invalid pointer count: $count" }
        require(buf.remaining() == count * 16) {
            "TouchInputPacket pointer byte length mismatch: remaining=${buf.remaining()}, expected=${count * 16}"
        }
        val pointers = ArrayList<TouchPointerSample>(count)
        for (i in 0 until count) {
            pointers.add(
                TouchPointerSample(
                    pointerId = buf.getInt(),
                    normalizedX = buf.getFloat(),
                    normalizedY = buf.getFloat(),
                    pressure = buf.getFloat()
                )
            )
        }
        return TouchInputPacket(action, actionIndex, pointers, eventTimeMs)
    }

    fun encodeKey(packet: KeyInputPacket): ByteArray {
        val buf = ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(packet.keyCode)
        buf.putInt(packet.scanCode)
        buf.put(if (packet.isDown) 1.toByte() else 0.toByte())
        buf.putInt(packet.metaState)
        buf.putLong(packet.eventTimeMs)
        return buf.array()
    }

    fun decodeKey(bytes: ByteArray): KeyInputPacket {
        require(bytes.size == 21) { "Invalid KeyInputPacket size: ${bytes.size}" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val keyCode = buf.getInt()
        val scanCode = buf.getInt()
        val downByte = buf.get()
        require(downByte == 0.toByte() || downByte == 1.toByte()) {
            "Invalid isDown byte: $downByte"
        }
        val metaState = buf.getInt()
        val eventTimeMs = buf.getLong()
        return KeyInputPacket(keyCode, scanCode, downByte == 1.toByte(), metaState, eventTimeMs)
    }

    fun encodeGamepad(packet: GamepadInputPacket): ByteArray {
        val buf = ByteBuffer.allocate(48).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(packet.deviceId)
        buf.putFloat(packet.leftX)
        buf.putFloat(packet.leftY)
        buf.putFloat(packet.rightX)
        buf.putFloat(packet.rightY)
        buf.putFloat(packet.leftTrigger)
        buf.putFloat(packet.rightTrigger)
        buf.putFloat(packet.hatX)
        buf.putFloat(packet.hatY)
        buf.putInt(packet.buttonsMask)
        buf.putLong(packet.eventTimeMs)
        return buf.array()
    }

    fun decodeGamepad(bytes: ByteArray): GamepadInputPacket {
        require(bytes.size == 48) { "Invalid GamepadInputPacket size: ${bytes.size}" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return GamepadInputPacket(
            deviceId = buf.getInt(),
            leftX = buf.getFloat(),
            leftY = buf.getFloat(),
            rightX = buf.getFloat(),
            rightY = buf.getFloat(),
            leftTrigger = buf.getFloat(),
            rightTrigger = buf.getFloat(),
            hatX = buf.getFloat(),
            hatY = buf.getFloat(),
            buttonsMask = buf.getInt(),
            eventTimeMs = buf.getLong()
        )
    }
}

object InputCoordinateNormalizer {
    fun clampUnit(value: Float): Float {
        if (!value.isFinite()) return 0f
        return value.coerceIn(0f, 1f)
    }

    fun clampAxis(value: Float): Float {
        if (!value.isFinite()) return 0f
        return value.coerceIn(-1f, 1f)
    }

    fun toDevicePixels(
        normalizedX: Float,
        normalizedY: Float,
        targetWidth: Int,
        targetHeight: Int
    ): Pair<Int, Int> {
        if (targetWidth <= 0 || targetHeight <= 0) {
            return 0 to 0
        }
        val x = (clampUnit(normalizedX) * (targetWidth - 1)).roundToInt().coerceIn(0, targetWidth - 1)
        val y = (clampUnit(normalizedY) * (targetHeight - 1)).roundToInt().coerceIn(0, targetHeight - 1)
        return x to y
    }
}

data class ReleaseAllBundle(
    val touchReleases: List<TouchInputPacket>,
    val keyReleases: List<KeyInputPacket>,
    val gamepadReleases: List<GamepadInputPacket>
)

class PointerLifecycleTracker {
    private val activePointers = LinkedHashMap<Int, TouchPointerSample>()
    private val heldKeys = LinkedHashSet<Int>()
    private val activeGamepadButtons = LinkedHashMap<Int, Int>()
    private val activeAnalogGamepads = LinkedHashSet<Int>()

    fun processOutgoingTouch(packet: TouchInputPacket): TouchInputPacket? {
        return when (packet.action) {
            TouchAction.DOWN -> {
                activePointers.clear()
                for (p in packet.pointers) {
                    activePointers[p.pointerId] = p
                }
                if (activePointers.isEmpty()) null else packet
            }
            TouchAction.POINTER_DOWN -> {
                for (p in packet.pointers) {
                    activePointers[p.pointerId] = p
                }
                if (packet.pointers.isEmpty()) null else packet
            }
            TouchAction.MOVE -> {
                val filtered = packet.pointers.filter { it.pointerId in activePointers }
                if (filtered.isEmpty()) {
                    null
                } else {
                    for (p in filtered) {
                        activePointers[p.pointerId] = p
                    }
                    if (filtered.size == packet.pointers.size) {
                        packet
                    } else {
                        packet.copy(pointers = filtered)
                    }
                }
            }
            TouchAction.POINTER_UP -> {
                val targetPointer = packet.pointers.getOrNull(packet.actionIndex)
                if (targetPointer == null || targetPointer.pointerId !in activePointers) {
                    null
                } else {
                    activePointers.remove(targetPointer.pointerId)
                    packet
                }
            }
            TouchAction.UP -> {
                if (activePointers.isEmpty()) {
                    null
                } else {
                    activePointers.clear()
                    packet
                }
            }
            TouchAction.CANCEL -> {
                if (activePointers.isEmpty()) {
                    null
                } else {
                    activePointers.clear()
                    packet
                }
            }
        }
    }

    fun recordKeyState(keyCode: Int, isDown: Boolean) {
        if (isDown) {
            heldKeys.add(keyCode)
        } else {
            heldKeys.remove(keyCode)
        }
    }

    fun recordGamepadButtons(deviceId: Int, buttonsMask: Int) {
        if (buttonsMask == 0) {
            activeGamepadButtons.remove(deviceId)
        } else {
            activeGamepadButtons[deviceId] = buttonsMask
        }
    }

    fun recordGamepadActivity(deviceId: Int, active: Boolean) {
        if (active) {
            activeAnalogGamepads.add(deviceId)
        } else {
            activeAnalogGamepads.remove(deviceId)
        }
    }

    fun activePointerCount(): Int = activePointers.size

    fun activeKeyCount(): Int = heldKeys.size

    fun drainAllReleases(eventTimeMs: Long): ReleaseAllBundle {
        val touchReleases = ArrayList<TouchInputPacket>()
        if (activePointers.isNotEmpty()) {
            val remaining = activePointers.values.toList()
            for (i in 0 until remaining.size - 1) {
                touchReleases.add(
                    TouchInputPacket(
                        action = TouchAction.POINTER_UP,
                        actionIndex = 0,
                        pointers = listOf(remaining[i]),
                        eventTimeMs = eventTimeMs
                    )
                )
            }
            touchReleases.add(
                TouchInputPacket(
                    action = TouchAction.UP,
                    actionIndex = 0,
                    pointers = listOf(remaining.last()),
                    eventTimeMs = eventTimeMs
                )
            )
            touchReleases.add(
                TouchInputPacket(
                    action = TouchAction.CANCEL,
                    actionIndex = 0,
                    pointers = remaining,
                    eventTimeMs = eventTimeMs
                )
            )
            activePointers.clear()
        }

        val keyReleases = heldKeys.map { keyCode ->
            KeyInputPacket(
                keyCode = keyCode,
                scanCode = 0,
                isDown = false,
                metaState = 0,
                eventTimeMs = eventTimeMs
            )
        }
        heldKeys.clear()

        val gamepadIds = LinkedHashSet<Int>(activeGamepadButtons.size + activeAnalogGamepads.size)
        gamepadIds.addAll(activeGamepadButtons.keys)
        gamepadIds.addAll(activeAnalogGamepads)
        val gamepadReleases = gamepadIds.map { deviceId ->
            GamepadInputPacket(
                deviceId = deviceId,
                leftX = 0f,
                leftY = 0f,
                rightX = 0f,
                rightY = 0f,
                leftTrigger = 0f,
                rightTrigger = 0f,
                hatX = 0f,
                hatY = 0f,
                buttonsMask = 0,
                eventTimeMs = eventTimeMs
            )
        }
        activeGamepadButtons.clear()
        activeAnalogGamepads.clear()

        return ReleaseAllBundle(
            touchReleases = touchReleases,
            keyReleases = keyReleases,
            gamepadReleases = gamepadReleases
        )
    }
}
