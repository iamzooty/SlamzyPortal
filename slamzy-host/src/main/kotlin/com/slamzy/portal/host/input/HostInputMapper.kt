package com.slamzy.portal.host.input

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.slamzy.portal.core.display.DisplayScalerMath
import com.slamzy.portal.core.display.ViewportRect
import com.slamzy.portal.core.input.GamepadButtonBits
import com.slamzy.portal.core.input.GamepadInputPacket
import com.slamzy.portal.core.input.InputCoordinateNormalizer
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.PointerLifecycleTracker
import com.slamzy.portal.core.input.ReleaseAllBundle
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.input.TouchInputPacket
import com.slamzy.portal.core.input.TouchPointerSample
import kotlin.math.abs
import kotlin.math.max

data class RawTouchPointer(
    val pointerId: Int,
    val viewX: Float,
    val viewY: Float,
    val pressure: Float
)

sealed class MappedHostInput {
    data class Touch(val packet: TouchInputPacket) : MappedHostInput()
    data class Key(val packet: KeyInputPacket) : MappedHostInput()
    data class Gamepad(val packet: GamepadInputPacket) : MappedHostInput()
}

class HostInputMapper(
    private val tracker: PointerLifecycleTracker = PointerLifecycleTracker()
) {

    companion object {
        private const val STICK_DEADZONE = 0.04f
    }

    private data class GamepadDeviceState(
        var leftX: Float = 0f,
        var leftY: Float = 0f,
        var rightX: Float = 0f,
        var rightY: Float = 0f,
        var leftTrigger: Float = 0f,
        var rightTrigger: Float = 0f,
        var hatX: Float = 0f,
        var hatY: Float = 0f,
        var buttonsMask: Int = 0
    )

    private var viewport: ViewportRect = ViewportRect(0f, 0f, 1920f, 1080f)
    private val gamepadStates = mutableMapOf<Int, GamepadDeviceState>()

    fun updateViewport(viewWidth: Float, viewHeight: Float, streamWidth: Int, streamHeight: Int) {
        viewport = DisplayScalerMath.computeAspectFitViewport(viewWidth, viewHeight, streamWidth, streamHeight)
    }

    fun currentViewport(): ViewportRect = viewport

    fun activePointerCount(): Int = tracker.activePointerCount()

    fun activeKeyCount(): Int = tracker.activeKeyCount()

    fun mapTouch(
        action: TouchAction,
        actionIndex: Int,
        pointers: List<RawTouchPointer>,
        eventTimeMs: Long
    ): TouchInputPacket? {
        if (pointers.isEmpty()) return null
        val samples = pointers.mapNotNull { pointer ->
            val norm = DisplayScalerMath.normalizeViewCoordinate(
                pointer.viewX,
                pointer.viewY,
                viewport
            ) ?: return@mapNotNull null
            TouchPointerSample(
                pointerId = pointer.pointerId,
                normalizedX = InputCoordinateNormalizer.clampUnit(norm.first),
                normalizedY = InputCoordinateNormalizer.clampUnit(norm.second),
                pressure = InputCoordinateNormalizer.clampUnit(pointer.pressure)
            )
        }
        if (samples.isEmpty()) return null
        val clampedIndex = actionIndex.coerceIn(0, samples.lastIndex)
        val packet = TouchInputPacket(
            action = action,
            actionIndex = clampedIndex,
            pointers = samples,
            eventTimeMs = eventTimeMs
        )
        return tracker.processOutgoingTouch(packet)
    }

    fun mapKeyEvent(
        keyCode: Int,
        scanCode: Int,
        isDown: Boolean,
        metaState: Int,
        eventTimeMs: Long
    ): KeyInputPacket {
        tracker.recordKeyState(keyCode, isDown)
        return KeyInputPacket(
            keyCode = keyCode,
            scanCode = scanCode,
            isDown = isDown,
            metaState = metaState,
            eventTimeMs = eventTimeMs
        )
    }

    fun mapGamepadMotion(
        deviceId: Int,
        leftX: Float,
        leftY: Float,
        rightX: Float,
        rightY: Float,
        leftTrigger: Float,
        rightTrigger: Float,
        hatX: Float,
        hatY: Float,
        eventTimeMs: Long
    ): GamepadInputPacket {
        val state = gamepadStates.getOrPut(deviceId) { GamepadDeviceState() }
        state.leftX = applyStickDeadzone(InputCoordinateNormalizer.clampAxis(leftX))
        state.leftY = applyStickDeadzone(InputCoordinateNormalizer.clampAxis(leftY))
        state.rightX = applyStickDeadzone(InputCoordinateNormalizer.clampAxis(rightX))
        state.rightY = applyStickDeadzone(InputCoordinateNormalizer.clampAxis(rightY))
        state.leftTrigger = InputCoordinateNormalizer.clampUnit(leftTrigger)
        state.rightTrigger = InputCoordinateNormalizer.clampUnit(rightTrigger)
        state.hatX = InputCoordinateNormalizer.clampAxis(hatX)
        state.hatY = InputCoordinateNormalizer.clampAxis(hatY)

        tracker.recordGamepadActivity(deviceId, true)
        tracker.recordGamepadButtons(deviceId, state.buttonsMask)
        return GamepadInputPacket(
            deviceId = deviceId,
            leftX = state.leftX,
            leftY = state.leftY,
            rightX = state.rightX,
            rightY = state.rightY,
            leftTrigger = state.leftTrigger,
            rightTrigger = state.rightTrigger,
            hatX = state.hatX,
            hatY = state.hatY,
            buttonsMask = state.buttonsMask,
            eventTimeMs = eventTimeMs
        )
    }

    fun mapGamepadButton(
        deviceId: Int,
        keyCode: Int,
        isDown: Boolean,
        eventTimeMs: Long
    ): GamepadInputPacket? {
        val bit = keyCodeToGamepadBit(keyCode) ?: return null
        val state = gamepadStates.getOrPut(deviceId) { GamepadDeviceState() }
        state.buttonsMask = if (isDown) {
            state.buttonsMask or bit
        } else {
            state.buttonsMask and bit.inv()
        }
        tracker.recordGamepadActivity(deviceId, true)
        tracker.recordGamepadButtons(deviceId, state.buttonsMask)
        return GamepadInputPacket(
            deviceId = deviceId,
            leftX = state.leftX,
            leftY = state.leftY,
            rightX = state.rightX,
            rightY = state.rightY,
            leftTrigger = state.leftTrigger,
            rightTrigger = state.rightTrigger,
            hatX = state.hatX,
            hatY = state.hatY,
            buttonsMask = state.buttonsMask,
            eventTimeMs = eventTimeMs
        )
    }

    fun drainAllReleases(eventTimeMs: Long): ReleaseAllBundle {
        val bundle = tracker.drainAllReleases(eventTimeMs)
        gamepadStates.clear()
        return bundle
    }

    fun onAndroidTouchEvent(event: MotionEvent): TouchInputPacket? {
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> TouchAction.DOWN
            MotionEvent.ACTION_MOVE -> TouchAction.MOVE
            MotionEvent.ACTION_UP -> TouchAction.UP
            MotionEvent.ACTION_POINTER_DOWN -> TouchAction.POINTER_DOWN
            MotionEvent.ACTION_POINTER_UP -> TouchAction.POINTER_UP
            MotionEvent.ACTION_CANCEL -> TouchAction.CANCEL
            else -> return null
        }

        val pointers = ArrayList<RawTouchPointer>(event.pointerCount)
        for (i in 0 until event.pointerCount) {
            pointers.add(
                RawTouchPointer(
                    pointerId = event.getPointerId(i),
                    viewX = event.getX(i),
                    viewY = event.getY(i),
                    pressure = event.getPressure(i)
                )
            )
        }
        return mapTouch(action, event.actionIndex, pointers, event.eventTime)
    }

    fun onAndroidGenericMotionEvent(event: MotionEvent): GamepadInputPacket? {
        val isJoystick = (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        if (!isJoystick || event.action != MotionEvent.ACTION_MOVE) return null

        val lt = max(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE)
        )
        val rt = max(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        )

        return mapGamepadMotion(
            deviceId = event.deviceId,
            leftX = event.getAxisValue(MotionEvent.AXIS_X),
            leftY = event.getAxisValue(MotionEvent.AXIS_Y),
            rightX = event.getAxisValue(MotionEvent.AXIS_Z),
            rightY = event.getAxisValue(MotionEvent.AXIS_RZ),
            leftTrigger = lt,
            rightTrigger = rt,
            hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X),
            hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y),
            eventTimeMs = event.eventTime
        )
    }

    fun onAndroidKeyEvent(event: KeyEvent): MappedHostInput? {
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
            return null
        }
        val isDown = event.action == KeyEvent.ACTION_DOWN
        if (event.repeatCount > 0 && isDown) {
            return null
        }

        val isGamepadSource = (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

        if (isGamepadSource || KeyEvent.isGamepadButton(event.keyCode)) {
            val gamepad = mapGamepadButton(event.deviceId, event.keyCode, isDown, event.eventTime)
            if (gamepad != null) {
                return MappedHostInput.Gamepad(gamepad)
            }
        }

        return MappedHostInput.Key(
            mapKeyEvent(
                keyCode = event.keyCode,
                scanCode = event.scanCode,
                isDown = isDown,
                metaState = event.metaState,
                eventTimeMs = event.eventTime
            )
        )
    }

    private fun applyStickDeadzone(value: Float): Float {
        return if (abs(value) < STICK_DEADZONE) 0f else value
    }

    private fun keyCodeToGamepadBit(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> GamepadButtonBits.A
        KeyEvent.KEYCODE_BUTTON_B -> GamepadButtonBits.B
        KeyEvent.KEYCODE_BUTTON_X -> GamepadButtonBits.X
        KeyEvent.KEYCODE_BUTTON_Y -> GamepadButtonBits.Y
        KeyEvent.KEYCODE_BUTTON_L1 -> GamepadButtonBits.L1
        KeyEvent.KEYCODE_BUTTON_R1 -> GamepadButtonBits.R1
        KeyEvent.KEYCODE_BUTTON_L2 -> GamepadButtonBits.L2
        KeyEvent.KEYCODE_BUTTON_R2 -> GamepadButtonBits.R2
        KeyEvent.KEYCODE_BUTTON_SELECT -> GamepadButtonBits.SELECT
        KeyEvent.KEYCODE_BUTTON_START -> GamepadButtonBits.START
        KeyEvent.KEYCODE_BUTTON_THUMBL -> GamepadButtonBits.THUMBL
        KeyEvent.KEYCODE_BUTTON_THUMBR -> GamepadButtonBits.THUMBR
        KeyEvent.KEYCODE_BUTTON_MODE -> GamepadButtonBits.MODE
        KeyEvent.KEYCODE_DPAD_UP -> GamepadButtonBits.DPAD_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> GamepadButtonBits.DPAD_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> GamepadButtonBits.DPAD_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> GamepadButtonBits.DPAD_RIGHT
        else -> null
    }
}
