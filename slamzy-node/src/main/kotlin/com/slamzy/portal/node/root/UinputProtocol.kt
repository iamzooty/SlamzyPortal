package com.slamzy.portal.node.root

import com.slamzy.portal.core.input.GamepadButtonBits
import com.slamzy.portal.core.input.GamepadInputPacket
import com.slamzy.portal.core.input.InputCoordinateNormalizer
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.input.TouchInputPacket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Pure Kotlin encoder for the little-endian stdin protocol consumed by `slamzy_uinput.c`.
 *
 * Frame formats (Little-Endian):
 * - CMD_CREATE_DEVICE (0x01): [0x01][deviceType:u8][width:u16][height:u16] = 6 bytes
 * - CMD_INPUT_EVENT   (0x02): [0x02][deviceType:u8][type:u16][code:u16][value:s32] = 10 bytes
 * - CMD_DESTROY_DEVICE(0x03): [0x03][deviceType:u8] = 2 bytes
 * - CMD_RELEASE_ALL   (0x04): [0x04] = 1 byte
 * - CMD_SHUTDOWN      (0xFF): [0xFF] = 1 byte
 */
object UinputProtocol {

    const val CMD_CREATE_DEVICE: Byte = 0x01
    const val CMD_INPUT_EVENT: Byte = 0x02
    const val CMD_DESTROY_DEVICE: Byte = 0x03
    const val CMD_RELEASE_ALL: Byte = 0x04
    const val CMD_TOUCH_DOWN: Byte = 0x10
    const val CMD_TOUCH_MOVE: Byte = 0x11
    const val CMD_TOUCH_UP: Byte = 0x12
    const val CMD_KEY_EVENT: Byte = 0x13
    const val CMD_GAMEPAD_EVENT: Byte = 0x14
    const val CMD_SHUTDOWN: Byte = 0xFF.toByte()

    const val DEVICE_TOUCH: Byte = 1
    const val DEVICE_KEYBOARD: Byte = 2
    const val DEVICE_GAMEPAD: Byte = 3

    // Linux input event types
    const val EV_SYN: Int = 0x00
    const val EV_KEY: Int = 0x01
    const val EV_ABS: Int = 0x03

    // Synchronization codes
    const val SYN_REPORT: Int = 0x00

    // Multi-touch codes
    const val ABS_MT_SLOT: Int = 0x2f
    const val ABS_MT_TOUCH_MAJOR: Int = 0x30
    const val ABS_MT_POSITION_X: Int = 0x35
    const val ABS_MT_POSITION_Y: Int = 0x36
    const val ABS_MT_TRACKING_ID: Int = 0x39
    const val ABS_MT_PRESSURE: Int = 0x3a

    const val BTN_TOUCH: Int = 0x14a

    // Gamepad analog axes
    const val ABS_X: Int = 0x00
    const val ABS_Y: Int = 0x01
    const val ABS_Z: Int = 0x02
    const val ABS_RX: Int = 0x03
    const val ABS_RY: Int = 0x04
    const val ABS_RZ: Int = 0x05
    const val ABS_GAS: Int = 0x09
    const val ABS_BRAKE: Int = 0x0a
    const val ABS_HAT0X: Int = 0x10
    const val ABS_HAT0Y: Int = 0x11

    // Gamepad button codes
    const val BTN_SOUTH: Int = 0x130 // A (304)
    const val BTN_EAST: Int = 0x131  // B (305)
    const val BTN_C: Int = 0x132     // C (306)
    const val BTN_NORTH: Int = 0x133 // X (307)
    const val BTN_WEST: Int = 0x134  // Y (308)
    const val BTN_Z: Int = 0x135     // Z (309)
    const val BTN_TL: Int = 0x136    // L1 (310)
    const val BTN_TR: Int = 0x137    // R1 (311)
    const val BTN_TL2: Int = 0x138   // L2 (312)
    const val BTN_TR2: Int = 0x139   // R2 (313)
    const val BTN_SELECT: Int = 0x13a // (314)
    const val BTN_START: Int = 0x13b  // (315)
    const val BTN_MODE: Int = 0x13c   // (316)
    const val BTN_THUMBL: Int = 0x13d // (317)
    const val BTN_THUMBR: Int = 0x13e // (318)
    const val BTN_DPAD_UP: Int = 0x220    // (544)
    const val BTN_DPAD_DOWN: Int = 0x221  // (545)
    const val BTN_DPAD_LEFT: Int = 0x222  // (546)
    const val BTN_DPAD_RIGHT: Int = 0x223 // (547)

    const val MAX_MT_SLOTS = 10
    const val AXIS_RANGE = 32767

    data class LinuxInputEvent(
        val deviceType: Byte,
        val type: Int,
        val code: Int,
        val value: Int
    )

    fun encodeCreateDevice(deviceType: Byte, width: Int, height: Int): ByteArray {
        require(deviceType == DEVICE_TOUCH || deviceType == DEVICE_KEYBOARD || deviceType == DEVICE_GAMEPAD) {
            "Unsupported deviceType: $deviceType"
        }
        require(width in 0..65535 && height in 0..65535) {
            "Dimensions out of u16 bounds: ${width}x$height"
        }
        return ByteBuffer.allocate(6)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(CMD_CREATE_DEVICE)
            .put(deviceType)
            .putShort(width.toShort())
            .putShort(height.toShort())
            .array()
    }

    fun encodeInputEvent(deviceType: Byte, type: Int, code: Int, value: Int): ByteArray {
        require(type in 0..65535 && code in 0..65535) {
            "Event type/code out of u16 bounds: type=$type code=$code"
        }
        return ByteBuffer.allocate(10)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(CMD_INPUT_EVENT)
            .put(deviceType)
            .putShort(type.toShort())
            .putShort(code.toShort())
            .putInt(value)
            .array()
    }

    fun encodeInputEvent(event: LinuxInputEvent): ByteArray {
        return encodeInputEvent(event.deviceType, event.type, event.code, event.value)
    }

    fun encodeDestroyDevice(deviceType: Byte): ByteArray {
        return byteArrayOf(CMD_DESTROY_DEVICE, deviceType)
    }

    fun encodeReleaseAll(): ByteArray {
        return byteArrayOf(CMD_RELEASE_ALL)
    }

    fun encodeShutdown(): ByteArray {
        return byteArrayOf(CMD_SHUTDOWN)
    }

    fun translateTouchPacket(
        packet: TouchInputPacket,
        targetWidth: Int,
        targetHeight: Int,
        activeSlots: MutableMap<Int, Int>
    ): List<LinuxInputEvent> {
        val events = ArrayList<LinuxInputEvent>(packet.pointers.size * 6 + 4)
        val w = targetWidth.coerceAtLeast(1)
        val h = targetHeight.coerceAtLeast(1)

        when (packet.action) {
            TouchAction.CANCEL -> {
                for ((pointerId, slot) in activeSlots.toList()) {
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_ABS, ABS_MT_SLOT, slot)
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_ABS, ABS_MT_TRACKING_ID, -1)
                    activeSlots.remove(pointerId)
                }
                events += LinuxInputEvent(DEVICE_TOUCH, EV_KEY, BTN_TOUCH, 0)
                events += LinuxInputEvent(DEVICE_TOUCH, EV_SYN, SYN_REPORT, 0)
                return events
            }
            TouchAction.UP, TouchAction.POINTER_UP -> {
                val upPointer = packet.pointers.getOrNull(packet.actionIndex)
                    ?: packet.pointers.firstOrNull()
                if (upPointer != null) {
                    val slot = activeSlots.remove(upPointer.pointerId)
                    if (slot != null) {
                        events += LinuxInputEvent(DEVICE_TOUCH, EV_ABS, ABS_MT_SLOT, slot)
                        events += LinuxInputEvent(DEVICE_TOUCH, EV_ABS, ABS_MT_TRACKING_ID, -1)
                    }
                }
                if (activeSlots.isEmpty()) {
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_KEY, BTN_TOUCH, 0)
                }
                events += LinuxInputEvent(DEVICE_TOUCH, EV_SYN, SYN_REPORT, 0)
                return events
            }
            TouchAction.DOWN, TouchAction.POINTER_DOWN, TouchAction.MOVE -> {
                val hadPointers = activeSlots.isNotEmpty()
                for (pointer in packet.pointers) {
                    val slot = activeSlots[pointer.pointerId]
                        ?: allocateSlot(activeSlots.values)?.also { activeSlots[pointer.pointerId] = it }
                        ?: continue
                    val (px, py) = InputCoordinateNormalizer.toDevicePixels(
                        pointer.normalizedX,
                        pointer.normalizedY,
                        w,
                        h
                    )
                    val pressure = (InputCoordinateNormalizer.clampUnit(pointer.pressure) * 255f)
                        .toInt()
                        .coerceIn(1, 255)
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_ABS, ABS_MT_SLOT, slot)
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_ABS, ABS_MT_TRACKING_ID, pointer.pointerId + 1)
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_ABS, ABS_MT_POSITION_X, px)
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_ABS, ABS_MT_POSITION_Y, py)
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_ABS, ABS_MT_PRESSURE, pressure)
                }
                if (!hadPointers && activeSlots.isNotEmpty()) {
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_KEY, BTN_TOUCH, 1)
                }
                if (events.isNotEmpty()) {
                    events += LinuxInputEvent(DEVICE_TOUCH, EV_SYN, SYN_REPORT, 0)
                }
                return events
            }
        }
    }

    private fun allocateSlot(usedSlots: Collection<Int>): Int? {
        var slot = 0
        while (slot < MAX_MT_SLOTS && usedSlots.contains(slot)) {
            slot++
        }
        return if (slot < MAX_MT_SLOTS) slot else null
    }

    fun translateKeyPacket(packet: KeyInputPacket): List<LinuxInputEvent> {
        val linuxKeyCode = mapAndroidKeyToLinuxKey(packet.keyCode)
        val targetDevice = if (packet.keyCode in 96..110 || linuxKeyCode >= BTN_SOUTH) {
            DEVICE_GAMEPAD
        } else {
            DEVICE_KEYBOARD
        }
        val value = if (packet.isDown) 1 else 0
        return listOf(
            LinuxInputEvent(targetDevice, EV_KEY, linuxKeyCode, value),
            LinuxInputEvent(targetDevice, EV_SYN, SYN_REPORT, 0)
        )
    }

    fun translateGamepadPacket(packet: GamepadInputPacket): List<LinuxInputEvent> {
        val lx = scaleStickAxis(packet.leftX)
        val ly = scaleStickAxis(packet.leftY)
        val rx = scaleStickAxis(packet.rightX)
        val ry = scaleStickAxis(packet.rightY)
        val lt = scaleTriggerAxis(packet.leftTrigger)
        val rt = scaleTriggerAxis(packet.rightTrigger)
        val m = packet.buttonsMask

        val dpadUp = (m and GamepadButtonBits.DPAD_UP) != 0 || packet.hatY <= -0.5f
        val dpadDown = (m and GamepadButtonBits.DPAD_DOWN) != 0 || packet.hatY >= 0.5f
        val dpadLeft = (m and GamepadButtonBits.DPAD_LEFT) != 0 || packet.hatX <= -0.5f
        val dpadRight = (m and GamepadButtonBits.DPAD_RIGHT) != 0 || packet.hatX >= 0.5f

        val hx = when {
            dpadLeft && !dpadRight -> -1
            dpadRight && !dpadLeft -> 1
            else -> packet.hatX.coerceIn(-1f, 1f).roundToInt()
        }
        val hy = when {
            dpadUp && !dpadDown -> -1
            dpadDown && !dpadUp -> 1
            else -> packet.hatY.coerceIn(-1f, 1f).roundToInt()
        }

        return listOf(
            LinuxInputEvent(DEVICE_GAMEPAD, EV_ABS, ABS_X, lx),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_ABS, ABS_Y, ly),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_ABS, ABS_RX, rx),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_ABS, ABS_RY, ry),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_ABS, ABS_Z, lt),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_ABS, ABS_RZ, rt),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_ABS, ABS_HAT0X, hx),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_ABS, ABS_HAT0Y, hy),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_SOUTH, if ((m and GamepadButtonBits.A) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_EAST, if ((m and GamepadButtonBits.B) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_NORTH, if ((m and GamepadButtonBits.X) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_WEST, if ((m and GamepadButtonBits.Y) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_TL, if ((m and GamepadButtonBits.L1) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_TR, if ((m and GamepadButtonBits.R1) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_TL2, if ((m and GamepadButtonBits.L2) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_TR2, if ((m and GamepadButtonBits.R2) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_SELECT, if ((m and GamepadButtonBits.SELECT) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_START, if ((m and GamepadButtonBits.START) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_THUMBL, if ((m and GamepadButtonBits.THUMBL) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_THUMBR, if ((m and GamepadButtonBits.THUMBR) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_MODE, if ((m and GamepadButtonBits.MODE) != 0) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_DPAD_UP, if (dpadUp) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_DPAD_DOWN, if (dpadDown) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_DPAD_LEFT, if (dpadLeft) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_KEY, BTN_DPAD_RIGHT, if (dpadRight) 1 else 0),
            LinuxInputEvent(DEVICE_GAMEPAD, EV_SYN, SYN_REPORT, 0)
        )
    }

    private fun scaleStickAxis(value: Float): Int {
        return (InputCoordinateNormalizer.clampAxis(value) * AXIS_RANGE).toInt()
    }

    private fun scaleTriggerAxis(value: Float): Int {
        return (InputCoordinateNormalizer.clampUnit(value) * AXIS_RANGE).toInt()
    }

    /**
     * Maps Android KeyEvent codes to Linux input-event-codes.h values.
     */
    fun mapAndroidKeyToLinuxKey(androidKeyCode: Int): Int {
        return when (androidKeyCode) {
            3 -> 172   // KEYCODE_HOME -> KEY_HOMEPAGE
            4 -> 158   // KEYCODE_BACK -> KEY_BACK

            // Digits 0..9 (KEYCODE_0 = 7 .. KEYCODE_9 = 16)
            7 -> 11    // KEYCODE_0 -> KEY_0
            8 -> 2     // KEYCODE_1 -> KEY_1
            9 -> 3     // KEYCODE_2 -> KEY_2
            10 -> 4    // KEYCODE_3 -> KEY_3
            11 -> 5    // KEYCODE_4 -> KEY_4
            12 -> 6    // KEYCODE_5 -> KEY_5
            13 -> 7    // KEYCODE_6 -> KEY_6
            14 -> 8    // KEYCODE_7 -> KEY_7
            15 -> 9    // KEYCODE_8 -> KEY_8
            16 -> 10   // KEYCODE_9 -> KEY_9

            // D-Pad
            19 -> 103  // KEYCODE_DPAD_UP -> KEY_UP
            20 -> 108  // KEYCODE_DPAD_DOWN -> KEY_DOWN
            21 -> 105  // KEYCODE_DPAD_LEFT -> KEY_LEFT
            22 -> 106  // KEYCODE_DPAD_RIGHT -> KEY_RIGHT
            23 -> 28   // KEYCODE_DPAD_CENTER -> KEY_ENTER

            // Volume & Power
            24 -> 115  // KEYCODE_VOLUME_UP -> KEY_VOLUMEUP
            25 -> 114  // KEYCODE_VOLUME_DOWN -> KEY_VOLUMEDOWN
            26 -> 116  // KEYCODE_POWER -> KEY_POWER

            // Letters A..Z (KEYCODE_A = 29 .. KEYCODE_Z = 54)
            29 -> 30   // KEYCODE_A -> KEY_A
            30 -> 48   // KEYCODE_B -> KEY_B
            31 -> 46   // KEYCODE_C -> KEY_C
            32 -> 32   // KEYCODE_D -> KEY_D
            33 -> 18   // KEYCODE_E -> KEY_E
            34 -> 33   // KEYCODE_F -> KEY_F
            35 -> 34   // KEYCODE_G -> KEY_G
            36 -> 35   // KEYCODE_H -> KEY_H
            37 -> 23   // KEYCODE_I -> KEY_I
            38 -> 36   // KEYCODE_J -> KEY_J
            39 -> 37   // KEYCODE_K -> KEY_K
            40 -> 38   // KEYCODE_L -> KEY_L
            41 -> 50   // KEYCODE_M -> KEY_M
            42 -> 49   // KEYCODE_N -> KEY_N
            43 -> 24   // KEYCODE_O -> KEY_O
            44 -> 25   // KEYCODE_P -> KEY_P
            45 -> 16   // KEYCODE_Q -> KEY_Q
            46 -> 19   // KEYCODE_R -> KEY_R
            47 -> 31   // KEYCODE_S -> KEY_S
            48 -> 20   // KEYCODE_T -> KEY_T
            49 -> 22   // KEYCODE_U -> KEY_U
            50 -> 47   // KEYCODE_V -> KEY_V
            51 -> 17   // KEYCODE_W -> KEY_W
            52 -> 45   // KEYCODE_X -> KEY_X
            53 -> 21   // KEYCODE_Y -> KEY_Y
            54 -> 44   // KEYCODE_Z -> KEY_Z

            // Punctuation, whitespace & modifiers
            55 -> 51   // KEYCODE_COMMA -> KEY_COMMA
            56 -> 52   // KEYCODE_PERIOD -> KEY_DOT
            57 -> 56   // KEYCODE_ALT_LEFT -> KEY_LEFTALT
            58 -> 100  // KEYCODE_ALT_RIGHT -> KEY_RIGHTALT
            59 -> 42   // KEYCODE_SHIFT_LEFT -> KEY_LEFTSHIFT
            60 -> 54   // KEYCODE_SHIFT_RIGHT -> KEY_RIGHTSHIFT
            61 -> 15   // KEYCODE_TAB -> KEY_TAB
            62 -> 57   // KEYCODE_SPACE -> KEY_SPACE
            66 -> 28   // KEYCODE_ENTER -> KEY_ENTER
            67 -> 14   // KEYCODE_DEL -> KEY_BACKSPACE
            68 -> 41   // KEYCODE_GRAVE -> KEY_GRAVE
            69 -> 12   // KEYCODE_MINUS -> KEY_MINUS
            70 -> 13   // KEYCODE_EQUALS -> KEY_EQUAL
            71 -> 26   // KEYCODE_LEFT_BRACKET -> KEY_LEFTBRACE
            72 -> 27   // KEYCODE_RIGHT_BRACKET -> KEY_RIGHTBRACE
            73 -> 43   // KEYCODE_BACKSLASH -> KEY_BACKSLASH
            74 -> 39   // KEYCODE_SEMICOLON -> KEY_SEMICOLON
            75 -> 40   // KEYCODE_APOSTROPHE -> KEY_APOSTROPHE
            76 -> 53   // KEYCODE_SLASH -> KEY_SLASH

            92 -> 104  // KEYCODE_PAGE_UP -> KEY_PAGEUP
            93 -> 109  // KEYCODE_PAGE_DOWN -> KEY_PAGEDOWN

            // Gamepad buttons forwarded via KeyEvent fallback
            96 -> BTN_SOUTH
            97 -> BTN_EAST
            98 -> BTN_C
            99 -> BTN_NORTH
            100 -> BTN_WEST
            101 -> BTN_Z
            102 -> BTN_TL
            103 -> BTN_TR
            104 -> BTN_TL2
            105 -> BTN_TR2
            106 -> BTN_THUMBL
            107 -> BTN_THUMBR
            108 -> BTN_START
            109 -> BTN_SELECT
            110 -> BTN_MODE

            // Escape, Delete, Ctrl, CapsLock, Meta, Nav
            111 -> 1   // KEYCODE_ESCAPE -> KEY_ESC
            112 -> 111 // KEYCODE_FORWARD_DEL -> KEY_DELETE
            113 -> 29  // KEYCODE_CTRL_LEFT -> KEY_LEFTCTRL
            114 -> 97  // KEYCODE_CTRL_RIGHT -> KEY_RIGHTCTRL
            115 -> 58  // KEYCODE_CAPS_LOCK -> KEY_CAPSLOCK
            116 -> 70  // KEYCODE_SCROLL_LOCK -> KEY_SCROLLLOCK
            117 -> 125 // KEYCODE_META_LEFT -> KEY_LEFTMETA
            118 -> 126 // KEYCODE_META_RIGHT -> KEY_RIGHTMETA
            120 -> 99  // KEYCODE_SYSRQ -> KEY_SYSRQ
            121 -> 119 // KEYCODE_BREAK -> KEY_PAUSE
            122 -> 102 // KEYCODE_MOVE_HOME -> KEY_HOME
            123 -> 107 // KEYCODE_MOVE_END -> KEY_END
            124 -> 110 // KEYCODE_INSERT -> KEY_INSERT

            // Function keys F1..F12 (KEYCODE_F1 = 131 .. KEYCODE_F12 = 142)
            131 -> 59  // KEYCODE_F1 -> KEY_F1
            132 -> 60  // KEYCODE_F2 -> KEY_F2
            133 -> 61  // KEYCODE_F3 -> KEY_F3
            134 -> 62  // KEYCODE_F4 -> KEY_F4
            135 -> 63  // KEYCODE_F5 -> KEY_F5
            136 -> 64  // KEYCODE_F6 -> KEY_F6
            137 -> 65  // KEYCODE_F7 -> KEY_F7
            138 -> 66  // KEYCODE_F8 -> KEY_F8
            139 -> 67  // KEYCODE_F9 -> KEY_F9
            140 -> 68  // KEYCODE_F10 -> KEY_F10
            141 -> 87  // KEYCODE_F11 -> KEY_F11
            142 -> 88  // KEYCODE_F12 -> KEY_F12

            143 -> 69  // KEYCODE_NUM_LOCK -> KEY_NUMLOCK
            144 -> 82  // KEYCODE_NUMPAD_0 -> KEY_KP0
            145 -> 79  // KEYCODE_NUMPAD_1 -> KEY_KP1
            146 -> 80  // KEYCODE_NUMPAD_2 -> KEY_KP2
            147 -> 81  // KEYCODE_NUMPAD_3 -> KEY_KP3
            148 -> 75  // KEYCODE_NUMPAD_4 -> KEY_KP4
            149 -> 76  // KEYCODE_NUMPAD_5 -> KEY_KP5
            150 -> 77  // KEYCODE_NUMPAD_6 -> KEY_KP6
            151 -> 71  // KEYCODE_NUMPAD_7 -> KEY_KP7
            152 -> 72  // KEYCODE_NUMPAD_8 -> KEY_KP8
            153 -> 73  // KEYCODE_NUMPAD_9 -> KEY_KP9

            187 -> 580 // KEYCODE_APP_SWITCH -> KEY_APPSELECT

            else -> 240 // KEY_UNKNOWN
        }
    }
}
