package com.slamzy.portal.core

import com.slamzy.portal.core.input.GamepadButtonBits
import com.slamzy.portal.core.input.GamepadInputPacket
import com.slamzy.portal.core.input.InputCoordinateNormalizer
import com.slamzy.portal.core.input.InputProtocol
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.PointerLifecycleTracker
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.input.TouchInputPacket
import com.slamzy.portal.core.input.TouchPointerSample
import com.slamzy.portal.core.session.RestoreStep
import com.slamzy.portal.core.session.SavedNodeDeviceState
import com.slamzy.portal.core.session.SessionRestoreModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputAndRestoreModelTest {

    @Test
    fun inputProtocolRoundTripsTouchKeyAndGamepadPackets() {
        val touch = TouchInputPacket(
            action = TouchAction.POINTER_DOWN,
            actionIndex = 1,
            pointers = listOf(
                TouchPointerSample(0, 0.25f, 0.50f, 0.8f),
                TouchPointerSample(1, 0.75f, 0.25f, 0.9f)
            ),
            eventTimeMs = 123456L
        )
        assertEquals(touch, InputProtocol.decodeTouch(InputProtocol.encodeTouch(touch)))

        val key = KeyInputPacket(keyCode = 29, scanCode = 30, isDown = true, metaState = 0, eventTimeMs = 200L)
        assertEquals(key, InputProtocol.decodeKey(InputProtocol.encodeKey(key)))

        val gamepad = GamepadInputPacket(
            deviceId = 7,
            leftX = -0.5f,
            leftY = 0.75f,
            rightX = 0.1f,
            rightY = -0.9f,
            leftTrigger = 0.4f,
            rightTrigger = 1.0f,
            hatX = -1.0f,
            hatY = 0.0f,
            buttonsMask = 0x105,
            eventTimeMs = 300L
        )
        assertEquals(gamepad, InputProtocol.decodeGamepad(InputProtocol.encodeGamepad(gamepad)))

        assertEquals(0f, InputCoordinateNormalizer.clampUnit(-0.5f), 0.0001f)
        assertEquals(1f, InputCoordinateNormalizer.clampUnit(1.5f), 0.0001f)
        assertEquals(-1f, InputCoordinateNormalizer.clampAxis(-2.0f), 0.0001f)
        assertEquals(1919 to 1079, InputCoordinateNormalizer.toDevicePixels(1f, 1f, 1920, 1080))
    }

    @Test
    fun pointerLifecycleTrackerDropsStaleMoveAndDrainsAllReleasesOnDisconnect() {
        val tracker = PointerLifecycleTracker()

        val staleMove = TouchInputPacket(
            action = TouchAction.MOVE,
            actionIndex = 0,
            pointers = listOf(TouchPointerSample(0, 0.5f, 0.5f, 1.0f)),
            eventTimeMs = 10L
        )
        assertNull(tracker.processOutgoingTouch(staleMove))

        val down = TouchInputPacket(
            action = TouchAction.DOWN,
            actionIndex = 0,
            pointers = listOf(TouchPointerSample(0, 0.2f, 0.2f, 1.0f)),
            eventTimeMs = 20L
        )
        assertNotNull(tracker.processOutgoingTouch(down))

        val pointerDown = TouchInputPacket(
            action = TouchAction.POINTER_DOWN,
            actionIndex = 1,
            pointers = listOf(
                TouchPointerSample(0, 0.2f, 0.2f, 1.0f),
                TouchPointerSample(1, 0.8f, 0.8f, 1.0f)
            ),
            eventTimeMs = 30L
        )
        assertNotNull(tracker.processOutgoingTouch(pointerDown))
        assertEquals(2, tracker.activePointerCount())

        tracker.recordKeyState(keyCode = 62, isDown = true)
        tracker.recordKeyState(keyCode = 29, isDown = true)
        tracker.recordKeyState(keyCode = 29, isDown = false)
        assertEquals(1, tracker.activeKeyCount())

        tracker.recordGamepadButtons(deviceId = 5, buttonsMask = 0x0F)

        val bundle = tracker.drainAllReleases(eventTimeMs = 999L)
        assertEquals(0, tracker.activePointerCount())
        assertEquals(0, tracker.activeKeyCount())

        assertTrue(bundle.touchReleases.isNotEmpty())
        assertTrue(bundle.touchReleases.any { it.action == TouchAction.CANCEL })
        assertEquals(1, bundle.keyReleases.size)
        assertEquals(62, bundle.keyReleases.first().keyCode)
        assertFalse(bundle.keyReleases.first().isDown)
        assertEquals(1, bundle.gamepadReleases.size)
        assertEquals(0, bundle.gamepadReleases.first().buttonsMask)
        assertEquals(0f, bundle.gamepadReleases.first().leftTrigger, 0.0001f)
    }

    @Test
    fun gamepadButtonBitsAreDistinctAndAnalogOnlyGamepadDrainsOnDisconnect() {
        val bits = listOf(
            GamepadButtonBits.A,
            GamepadButtonBits.B,
            GamepadButtonBits.X,
            GamepadButtonBits.Y,
            GamepadButtonBits.L1,
            GamepadButtonBits.R1,
            GamepadButtonBits.L2,
            GamepadButtonBits.R2,
            GamepadButtonBits.SELECT,
            GamepadButtonBits.START,
            GamepadButtonBits.THUMBL,
            GamepadButtonBits.THUMBR,
            GamepadButtonBits.MODE,
            GamepadButtonBits.DPAD_UP,
            GamepadButtonBits.DPAD_DOWN,
            GamepadButtonBits.DPAD_LEFT,
            GamepadButtonBits.DPAD_RIGHT
        )
        assertEquals(17, bits.toSet().size)
        assertTrue(bits.all { it != 0 && (it and (it - 1)) == 0 })

        val tracker = PointerLifecycleTracker()
        tracker.recordGamepadActivity(deviceId = 12, active = true)
        val bundle = tracker.drainAllReleases(eventTimeMs = 1500L)
        assertEquals(1, bundle.gamepadReleases.size)
        val release = bundle.gamepadReleases.first()
        assertEquals(12, release.deviceId)
        assertEquals(0, release.buttonsMask)
        assertEquals(0f, release.leftX, 0.0001f)
        assertEquals(0f, release.rightTrigger, 0.0001f)

        assertTrue(tracker.drainAllReleases(eventTimeMs = 1600L).gamepadReleases.isEmpty())
    }

    @Test
    fun sessionRestoreModelPlansOrderedIdempotentRestoreWithoutWmSizeOrDensity() {
        val model = SessionRestoreModel()
        model.captureBaseline(
            SavedNodeDeviceState(
                originalBrightness = 120,
                originalScreenBlanked = false,
                chargingModified = false,
                originalChargingEnabled = true,
                uinputDevicesActive = false,
                capturerActive = false
            )
        )

        assertFalse(model.isRestorePending())
        assertTrue(model.planRestoreSteps().isEmpty())

        model.markUinputActive(true)
        model.markDevicePowerModified(blanked = true, brightnessModified = true, chargingModified = true)
        model.markCapturerActive(true)

        assertTrue(model.uinputActive)
        assertTrue(model.powerModeBlanked)
        assertTrue(model.brightnessModified)
        assertTrue(model.chargingModified)
        assertTrue(model.capturerActive)
        assertTrue(model.isRestorePending())
        assertEquals(
            listOf(
                RestoreStep.RELEASE_INPUTS,
                RestoreStep.DESTROY_UINPUT,
                RestoreStep.RESTORE_SCREEN_BLANK_AND_BRIGHTNESS,
                RestoreStep.RESTORE_CHARGING,
                RestoreStep.RELEASE_CAPTURER
            ),
            model.planRestoreSteps()
        )

        model.markRestoreCompleted()
        assertFalse(model.isRestorePending())
        assertFalse(model.uinputActive)
        assertFalse(model.powerModeBlanked)
        assertFalse(model.brightnessModified)
        assertFalse(model.chargingModified)
        assertFalse(model.capturerActive)
        assertTrue(model.planRestoreSteps().isEmpty())
    }
}
