package com.slamzy.portal.node

import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.display.VideoCodec
import com.slamzy.portal.core.input.GamepadButtonBits
import com.slamzy.portal.core.input.GamepadInputPacket
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.input.TouchInputPacket
import com.slamzy.portal.core.input.TouchPointerSample
import com.slamzy.portal.core.security.RootCommandSpec
import com.slamzy.portal.core.session.RestoreStep
import com.slamzy.portal.core.session.SessionRestoreModel
import com.slamzy.portal.node.capture.ProjectionSessionGuard
import com.slamzy.portal.node.capture.ProjectionState
import com.slamzy.portal.node.root.DeviceController
import com.slamzy.portal.node.root.DisplayController
import com.slamzy.portal.node.root.InputInjector
import com.slamzy.portal.node.root.ProcessRootExecutor
import com.slamzy.portal.node.root.RootCommandResult
import com.slamzy.portal.node.root.RootExecutor
import com.slamzy.portal.node.root.RootManager
import com.slamzy.portal.node.root.UinputProtocol
import com.slamzy.portal.node.ui.NodeOnboardingChecker
import com.slamzy.portal.node.ui.NodeOnboardingProbe
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NodeRootAndSafetyTest {

    private class FakeRootExecutor(
        private var suPath: String? = "/system/bin/su",
        private var framework: String = "Magisk",
        private var idStdout: String = "uid=0(root) gid=0(root)",
        private var wmSizeStdout: String = "Physical size: 1080x2400",
        private var wmDensityStdout: String = "Physical density: 420",
        private var failCommandsContaining: String? = null
    ) : RootExecutor {
        val executedSpecs = mutableListOf<RootCommandSpec>()

        override fun execute(spec: RootCommandSpec, timeoutMs: Long): RootCommandResult {
            executedSpecs.add(spec)
            val cmd = spec.argv.joinToString(" ")
            val failNeedle = failCommandsContaining
            if (failNeedle != null && cmd.contains(failNeedle)) {
                return RootCommandResult(1, "", "Simulated failure for $cmd")
            }
            return when {
                cmd.startsWith("id") -> RootCommandResult(0, idStdout, "")
                cmd == "wm size" -> RootCommandResult(0, wmSizeStdout, "")
                cmd == "wm density" -> RootCommandResult(0, wmDensityStdout, "")
                else -> RootCommandResult(0, "ok", "")
            }
        }

        override fun findSuBinary(): String? = suPath
        override fun detectRootFramework(): String = framework
    }

    @Test
    fun rootManagerRejectsUnauthenticatedAndShellInjection() {
        val executor = FakeRootExecutor()
        val rootManager = RootManager(executor)

        val unauth = rootManager.executeNamedOperation(
            opName = "set_display_size",
            params = mapOf("width" to "1920", "height" to "1080"),
            authenticated = false
        )
        assertTrue("Unauthenticated operation must fail", unauth.isFailure)

        val rawShell = rootManager.executeNamedOperation(
            opName = "shell",
            params = mapOf("cmd" to "rm -rf /"),
            authenticated = true
        )
        assertTrue("Unknown shell operation must fail", rawShell.isFailure)

        val metachar = rootManager.executeNamedOperation(
            opName = "set_display_size",
            params = mapOf("width" to "1920;id", "height" to "1080"),
            authenticated = true
        )
        assertTrue("Shell metacharacters must fail", metachar.isFailure)

        val outOfRange = rootManager.executeNamedOperation(
            opName = "set_display_size",
            params = mapOf("width" to "99999", "height" to "1080"),
            authenticated = true
        )
        assertTrue("Out-of-range resolution must fail", outOfRange.isFailure)

        assertTrue("No commands should have reached executor", executor.executedSpecs.isEmpty())

        val valid = rootManager.executeNamedOperation(
            opName = "set_display_size",
            params = mapOf("width" to "1920", "height" to "1080"),
            authenticated = true
        )
        assertTrue("Valid allowlisted operation must succeed", valid.isSuccess)
        assertEquals(listOf("wm", "size", "1920x1080"), executor.executedSpecs.single().argv)
    }

    @Test
    fun rootVerificationRequiresRealUid0ExecutionNotSuPresenceAlone() {
        val nonRootExecutor = FakeRootExecutor(
            suPath = "/system/bin/su",
            idStdout = "uid=2000(shell) gid=2000(shell)"
        )
        val nonRootMgr = RootManager(nonRootExecutor)
        val statusFail = nonRootMgr.verifyRootExecution()
        assertTrue(statusFail.suBinaryFound)
        assertFalse("uid=2000 must not pass real uid=0 verification", statusFail.realUid0Verified)

        val uid0Executor = FakeRootExecutor(
            suPath = "/system/bin/su",
            idStdout = "uid=0(root) gid=0(root)"
        )
        val uid0Mgr = RootManager(uid0Executor)
        val statusPass = uid0Mgr.verifyRootExecution()
        assertTrue(statusPass.suBinaryFound)
        assertTrue(statusPass.realUid0Verified)
    }

    @Test
    fun processRootExecutorRejectsShellMetacharactersInArgvJoin() {
        val safe = ProcessRootExecutor.joinValidatedArgv(listOf("tee", "/sys/class/leds/lcd-backlight/brightness"))
        assertEquals("tee /sys/class/leds/lcd-backlight/brightness", safe)

        var threw = false
        try {
            ProcessRootExecutor.joinValidatedArgv(listOf("echo", "1;rm -rf /"))
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("joinValidatedArgv must reject shell metacharacters", threw)
    }

    @Test
    fun uinputProtocolEncodesExactLittleEndianBinaryLayout() {
        // CMD_CREATE_DEVICE: [0x01][deviceType][width:u16 LE][height:u16 LE]
        val createBytes = UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_TOUCH, 1920, 1080)
        assertEquals(6, createBytes.size)
        val createBuf = ByteBuffer.wrap(createBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(UinputProtocol.CMD_CREATE_DEVICE, createBuf.get())
        assertEquals(UinputProtocol.DEVICE_TOUCH, createBuf.get())
        assertEquals(1920.toShort(), createBuf.short)
        assertEquals(1080.toShort(), createBuf.short)

        // CMD_INPUT_EVENT: [0x02][deviceType][type:u16 LE][code:u16 LE][value:s32 LE]
        val eventBytes = UinputProtocol.encodeInputEvent(
            UinputProtocol.DEVICE_TOUCH,
            UinputProtocol.EV_ABS,
            UinputProtocol.ABS_MT_TRACKING_ID,
            -1
        )
        assertEquals(10, eventBytes.size)
        val evBuf = ByteBuffer.wrap(eventBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(UinputProtocol.CMD_INPUT_EVENT, evBuf.get())
        assertEquals(UinputProtocol.DEVICE_TOUCH, evBuf.get())
        assertEquals(UinputProtocol.EV_ABS.toShort(), evBuf.short)
        assertEquals(UinputProtocol.ABS_MT_TRACKING_ID.toShort(), evBuf.short)
        assertEquals(-1, evBuf.int)

        // CMD_DESTROY_DEVICE & CMD_SHUTDOWN
        assertArrayEquals(
            byteArrayOf(UinputProtocol.CMD_DESTROY_DEVICE, UinputProtocol.DEVICE_GAMEPAD),
            UinputProtocol.encodeDestroyDevice(UinputProtocol.DEVICE_GAMEPAD)
        )
        assertArrayEquals(
            byteArrayOf(UinputProtocol.CMD_SHUTDOWN),
            UinputProtocol.encodeShutdown()
        )
    }

    @Test
    fun uinputProtocolTranslatesTouchKeyAndGamepadPackets() {
        val slots = mutableMapOf<Int, Int>()
        val downEvents = UinputProtocol.translateTouchPacket(
            TouchInputPacket(
                action = TouchAction.DOWN,
                actionIndex = 0,
                pointers = listOf(TouchPointerSample(pointerId = 7, normalizedX = 0.5f, normalizedY = 0.5f, pressure = 1.0f)),
                eventTimeMs = 100L
            ),
            targetWidth = 1000,
            targetHeight = 2000,
            activeSlots = slots
        )
        assertTrue(downEvents.any { it.type == UinputProtocol.EV_ABS && it.code == UinputProtocol.ABS_MT_POSITION_X && it.value == 500 })
        assertTrue(downEvents.any { it.type == UinputProtocol.EV_ABS && it.code == UinputProtocol.ABS_MT_POSITION_Y && it.value == 1000 })
        assertTrue(downEvents.any { it.type == UinputProtocol.EV_KEY && it.code == UinputProtocol.BTN_TOUCH && it.value == 1 })
        assertEquals(UinputProtocol.SYN_REPORT, downEvents.last().code)

        val cancelEvents = UinputProtocol.translateTouchPacket(
            TouchInputPacket(TouchAction.CANCEL, 0, emptyList(), 120L),
            1000,
            2000,
            slots
        )
        assertTrue(slots.isEmpty())
        assertTrue(cancelEvents.any { it.code == UinputProtocol.ABS_MT_TRACKING_ID && it.value == -1 })
        assertTrue(cancelEvents.any { it.code == UinputProtocol.BTN_TOUCH && it.value == 0 })

        val keyEvents = UinputProtocol.translateKeyPacket(KeyInputPacket(66, 0, isDown = true, metaState = 0, eventTimeMs = 130L))
        assertEquals(UinputProtocol.EV_KEY, keyEvents[0].type)
        assertEquals(28, keyEvents[0].code) // ENTER -> KEY_ENTER(28)
        assertEquals(1, keyEvents[0].value)

        val gamepadEvents = UinputProtocol.translateGamepadPacket(
            GamepadInputPacket(
                deviceId = 1,
                leftX = 1.0f,
                leftY = -1.0f,
                rightX = 0f,
                rightY = 0f,
                leftTrigger = 0.5f,
                rightTrigger = 1.0f,
                hatX = -1f,
                hatY = 1f,
                buttonsMask = GamepadButtonBits.A or GamepadButtonBits.R1,
                eventTimeMs = 140L
            )
        )
        assertTrue(gamepadEvents.any { it.code == UinputProtocol.ABS_X && it.value == UinputProtocol.AXIS_RANGE })
        assertTrue(gamepadEvents.any { it.code == UinputProtocol.ABS_Y && it.value == -UinputProtocol.AXIS_RANGE })
        assertTrue(gamepadEvents.any { it.code == UinputProtocol.BTN_SOUTH && it.value == 1 })
        assertTrue(gamepadEvents.any { it.code == UinputProtocol.BTN_TR && it.value == 1 })
        assertTrue(gamepadEvents.any { it.code == UinputProtocol.BTN_EAST && it.value == 0 })
    }

    @Test
    fun uinputProtocolTranslatesAndroidKeyCodesToLinuxKeyCodes() {
        val expectedMappings = listOf(
            29 to 30,   // KEYCODE_A -> KEY_A
            51 to 17,   // KEYCODE_W -> KEY_W
            47 to 31,   // KEYCODE_S -> KEY_S
            32 to 32,   // KEYCODE_D -> KEY_D
            54 to 44,   // KEYCODE_Z -> KEY_Z
            7 to 11,    // KEYCODE_0 -> KEY_0
            8 to 2,     // KEYCODE_1 -> KEY_1
            16 to 10,   // KEYCODE_9 -> KEY_9
            62 to 57,   // KEYCODE_SPACE -> KEY_SPACE
            66 to 28,   // KEYCODE_ENTER -> KEY_ENTER
            67 to 14,   // KEYCODE_DEL -> KEY_BACKSPACE
            111 to 1,   // KEYCODE_ESCAPE -> KEY_ESC
            61 to 15,   // KEYCODE_TAB -> KEY_TAB
            59 to 42,   // KEYCODE_SHIFT_LEFT -> KEY_LEFTSHIFT
            60 to 54,   // KEYCODE_SHIFT_RIGHT -> KEY_RIGHTSHIFT
            113 to 29,  // KEYCODE_CTRL_LEFT -> KEY_LEFTCTRL
            114 to 97,  // KEYCODE_CTRL_RIGHT -> KEY_RIGHTCTRL
            57 to 56,   // KEYCODE_ALT_LEFT -> KEY_LEFTALT
            58 to 100,  // KEYCODE_ALT_RIGHT -> KEY_RIGHTALT
            19 to 103,  // KEYCODE_DPAD_UP -> KEY_UP
            20 to 108,  // KEYCODE_DPAD_DOWN -> KEY_DOWN
            21 to 105,  // KEYCODE_DPAD_LEFT -> KEY_LEFT
            22 to 106,  // KEYCODE_DPAD_RIGHT -> KEY_RIGHT
            23 to 28,   // KEYCODE_DPAD_CENTER -> KEY_ENTER
            131 to 59,  // KEYCODE_F1 -> KEY_F1
            142 to 88,  // KEYCODE_F12 -> KEY_F12
            999 to 240  // unknown -> KEY_UNKNOWN
        )
        for ((androidCode, linuxCode) in expectedMappings) {
            assertEquals(
                "Android keycode $androidCode must map to Linux keycode $linuxCode",
                linuxCode,
                UinputProtocol.mapAndroidKeyToLinuxKey(androidCode)
            )
        }
    }

    @Test
    fun uinputProtocolAlignsGamepadButtonBitsAndTriggerScaling() {
        val fullMask = GamepadButtonBits.L2 or
            GamepadButtonBits.R2 or
            GamepadButtonBits.SELECT or
            GamepadButtonBits.START or
            GamepadButtonBits.THUMBL or
            GamepadButtonBits.THUMBR or
            GamepadButtonBits.MODE or
            GamepadButtonBits.DPAD_UP or
            GamepadButtonBits.DPAD_LEFT

        val events = UinputProtocol.translateGamepadPacket(
            GamepadInputPacket(
                deviceId = 2,
                leftX = 0f,
                leftY = 0f,
                rightX = 0f,
                rightY = 0f,
                leftTrigger = 0.5f,
                rightTrigger = 1.0f,
                hatX = 0f,
                hatY = 0f,
                buttonsMask = fullMask,
                eventTimeMs = 200L
            )
        )

        assertTrue(events.any { it.code == UinputProtocol.ABS_Z && it.value in 16383..16384 })
        assertTrue(events.any { it.code == UinputProtocol.ABS_RZ && it.value == 32767 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_TL2 && it.value == 1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_TR2 && it.value == 1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_SELECT && it.value == 1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_START && it.value == 1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_THUMBL && it.value == 1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_THUMBR && it.value == 1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_MODE && it.value == 1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_DPAD_UP && it.value == 1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_DPAD_LEFT && it.value == 1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_DPAD_DOWN && it.value == 0 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_DPAD_RIGHT && it.value == 0 })
        assertTrue(events.any { it.code == UinputProtocol.ABS_HAT0Y && it.value == -1 })
        assertTrue(events.any { it.code == UinputProtocol.ABS_HAT0X && it.value == -1 })
        assertTrue(events.any { it.code == UinputProtocol.BTN_SOUTH && it.value == 0 })
    }

    @Test
    fun deviceControllerBlocksBlankingUntilStreamStableAndRestoresIdempotently() {
        val executor = FakeRootExecutor()
        val rootManager = RootManager(executor)
        val restoreModel = SessionRestoreModel()
        val displayController = DisplayController(rootManager, restoreModel)
        val inputInjector = InputInjector(rootManager, restoreModel)
        val backlightPath = DeviceController.BACKLIGHT_CANDIDATES.first()
        val chargingPath = DeviceController.CHARGING_CANDIDATES.first()

        val deviceController = DeviceController(
            rootManager = rootManager,
            displayController = displayController,
            inputInjector = inputInjector,
            restoreModel = restoreModel,
            fileExistsCheck = { path -> path == backlightPath || path == chargingPath || path == "/dev/uinput" },
            fileReadCheck = { path ->
                when (path) {
                    backlightPath -> "180"
                    chargingPath -> "1"
                    else -> null
                }
            }
        )

        // 1. Blanking must be blocked before stream is stable
        val blocked = deviceController.setScreenBlanked(blanked = true)
        assertTrue("Blanking must fail when streamStable == false", blocked.isFailure)

        // 2. Apply display scaling & charging modification
        displayController.applyNegotiatedScaling(
            DisplayNegotiationResult(
                streamWidth = 1280,
                streamHeight = 720,
                targetFps = 60,
                bitrateBps = 8_000_000,
                codec = VideoCodec.H264,
                applyNodeScaling = true,
                nodeTargetWidth = 1280,
                nodeTargetHeight = 720,
                nodeTargetDensityDpi = 240
            )
        )
        assertTrue(deviceController.setChargingEnabled(false).isSuccess)

        // 3. Once stream is stable, blanking succeeds via tee + stdin
        deviceController.markStreamStable(true)
        val allowed = deviceController.setScreenBlanked(blanked = true, dimLevel = 1)
        assertTrue("Blanking must succeed once streamStable == true", allowed.isSuccess)
        val teeWriteSpec = executor.executedSpecs.last()
        assertEquals(listOf("tee", backlightPath), teeWriteSpec.argv)
        assertEquals("1", teeWriteSpec.stdinInput)

        // 4. Restore executes in exact deterministic order (without uinputActive) and is idempotent
        var projectionReleasedCount = 0
        restoreModel.markMediaProjectionActive(true)
        val steps = deviceController.executeIdempotentRestore {
            projectionReleasedCount++
            restoreModel.markMediaProjectionActive(false)
        }
        assertEquals(
            listOf(
                RestoreStep.RESTORE_DISPLAY_SIZE,
                RestoreStep.RESTORE_DISPLAY_DENSITY,
                RestoreStep.RESTORE_SCREEN_BLANK_AND_BRIGHTNESS,
                RestoreStep.RESTORE_CHARGING,
                RestoreStep.RELEASE_MEDIA_PROJECTION
            ),
            steps
        )
        assertEquals(1, projectionReleasedCount)
        assertFalse(deviceController.streamStable)
        assertFalse(restoreModel.isRestorePending())

        // Second restore call is a no-op (idempotent)
        val secondSteps = deviceController.executeIdempotentRestore { projectionReleasedCount++ }
        assertTrue(secondSteps.isEmpty())
        assertEquals(1, projectionReleasedCount)
    }

    @Test
    fun deviceControllerRestoreIncludesReleaseAndDestroyWhenUinputActive() {
        val executor = FakeRootExecutor(
            wmSizeStdout = "Physical size: 1080x2400\nOverride size: 1080x2400",
            wmDensityStdout = "Physical density: 420\nOverride density: 380"
        )
        val rootManager = RootManager(executor)
        val restoreModel = SessionRestoreModel()
        val displayController = DisplayController(rootManager, restoreModel)
        val inputInjector = InputInjector(rootManager, restoreModel)
        val backlightPath = DeviceController.BACKLIGHT_CANDIDATES.first()
        val chargingPath = DeviceController.CHARGING_CANDIDATES.first()

        val deviceController = DeviceController(
            rootManager = rootManager,
            displayController = displayController,
            inputInjector = inputInjector,
            restoreModel = restoreModel,
            fileExistsCheck = { path -> path == backlightPath || path == chargingPath || path == "/dev/uinput" },
            fileReadCheck = { path ->
                when (path) {
                    backlightPath -> "180"
                    chargingPath -> "1"
                    else -> null
                }
            }
        )

        displayController.applyNegotiatedScaling(
            DisplayNegotiationResult(
                streamWidth = 1280,
                streamHeight = 720,
                targetFps = 60,
                bitrateBps = 8_000_000,
                codec = VideoCodec.H264,
                applyNodeScaling = true,
                nodeTargetWidth = 1280,
                nodeTargetHeight = 720,
                nodeTargetDensityDpi = 240
            )
        )
        deviceController.setChargingEnabled(false)
        deviceController.markStreamStable(true)
        deviceController.setScreenBlanked(blanked = true, dimLevel = 1)
        restoreModel.markUinputActive(true)
        restoreModel.markMediaProjectionActive(true)

        val steps = deviceController.executeIdempotentRestore {
            restoreModel.markMediaProjectionActive(false)
        }
        assertEquals(
            listOf(
                RestoreStep.RELEASE_INPUTS,
                RestoreStep.DESTROY_UINPUT,
                RestoreStep.RESTORE_DISPLAY_SIZE,
                RestoreStep.RESTORE_DISPLAY_DENSITY,
                RestoreStep.RESTORE_SCREEN_BLANK_AND_BRIGHTNESS,
                RestoreStep.RESTORE_CHARGING,
                RestoreStep.RELEASE_MEDIA_PROJECTION
            ),
            steps
        )
        assertFalse(restoreModel.isRestorePending())
        // Verify original override density (380) was captured via wm density and restored
        assertTrue(executor.executedSpecs.any { it.argv == listOf("wm", "density") })
        assertTrue(executor.executedSpecs.any { it.argv == listOf("wm", "density", "380") })
    }

    @Test
    fun deviceControllerDoesNotMarkRestoreCompletedWhenStepFails() {
        val executor = FakeRootExecutor(failCommandsContaining = "wm density reset")
        val rootManager = RootManager(executor)
        val restoreModel = SessionRestoreModel()
        val displayController = DisplayController(rootManager, restoreModel)
        val inputInjector = InputInjector(rootManager, restoreModel)
        val deviceController = DeviceController(
            rootManager = rootManager,
            displayController = displayController,
            inputInjector = inputInjector,
            restoreModel = restoreModel,
            fileExistsCheck = { false }
        )

        // Probe must not falsely report backlight/charging when parent ls output has no matching files
        val caps = deviceController.probeCapabilities()
        assertEquals(null, caps.backlightPath)
        assertEquals(null, caps.chargingControlPath)

        displayController.applyNegotiatedScaling(
            DisplayNegotiationResult(
                streamWidth = 1280,
                streamHeight = 720,
                targetFps = 60,
                bitrateBps = 8_000_000,
                codec = VideoCodec.H264,
                applyNodeScaling = true,
                nodeTargetWidth = 1280,
                nodeTargetHeight = 720,
                nodeTargetDensityDpi = 240
            )
        )
        deviceController.executeIdempotentRestore()
        assertTrue(
            "Restore must remain pending when RESTORE_DISPLAY_DENSITY fails",
            restoreModel.isRestorePending()
        )
    }

    @Test
    fun projectionSessionGuardEnforcesForegroundFreshConsentNoReuseAndOnStop() {
        val restoreModel = SessionRestoreModel()
        val guard = ProjectionSessionGuard(restoreModel)

        // Cannot begin session before startForeground(FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        assertTrue(guard.beginSession("token-1").isFailure)

        guard.markForegroundStarted()
        var releasedCount = 0
        var systemStopCount = 0

        assertTrue(
            guard.beginSession(
                consentTokenId = "token-1",
                onRelease = { releasedCount++ },
                onSystemStop = { systemStopCount++ }
            ).isSuccess
        )

        // Cannot create VirtualDisplay before MediaProjection.Callback is registered
        assertTrue(guard.markVirtualDisplayCreated().isFailure)
        guard.markCallbackRegistered()
        assertTrue(guard.markVirtualDisplayCreated().isSuccess)

        // System invokes MediaProjection.Callback.onStop()
        guard.onProjectionStoppedBySystem()
        assertEquals(ProjectionState.RELEASED, guard.state)
        assertEquals(1, releasedCount)
        assertEquals(1, systemStopCount)

        // Reusing the same consent token for a new session must fail
        guard.resetForNextConsent()
        guard.markForegroundStarted()
        val reuseAttempt = guard.beginSession("token-1")
        assertTrue("Reusing consent token must be rejected", reuseAttempt.isFailure)
        assertTrue(reuseAttempt.exceptionOrNull() is SecurityException)

        // A brand-new consent token succeeds
        assertTrue(guard.beginSession("token-2").isSuccess)
        assertEquals(2, guard.consumedTokenCount())
    }

    @Test
    fun nodeOnboardingCheckerDecouplesRootUinputHelperAndPermissions() {
        val probe = object : NodeOnboardingProbe {
            override fun hasSuBinary(): Boolean = true
            override fun detectRootFramework(): String = "KernelSU"
            override fun verifyRealUid0(): Pair<Boolean, String> = false to "uid=2000(shell)"
            override fun checkUinputAccess(): Boolean = true
            override fun findUinputHelperPath(): String? = null
            override fun checkDisplayControl(): Boolean = true
            override fun checkBacklightSysfs(): Boolean = false
            override fun checkChargingSysfs(): Boolean = false
            override fun hasNotificationsPermission(): Boolean = true
            override fun hasRecordAudioPermission(): Boolean = false
            override fun hasOverlayPermission(): Boolean = false
        }

        val report = NodeOnboardingChecker(probe).runChecks()
        assertTrue(report.suBinaryPresent)
        assertFalse(report.realUid0RootVerified)
        assertTrue(report.uinputDeviceAccessible)
        assertFalse(report.uinputHelperBinaryPresent)
        assertTrue(report.displayControlSupported)
        assertFalse(report.backlightControlSupported)
        assertFalse(report.chargingControlSupported)
        assertTrue(report.notificationsGranted)
        assertFalse(report.recordAudioGranted)
        assertFalse(report.overlayGranted)
        assertTrue(report.canStartProjectionSession)
        assertFalse(report.fullRootInputReady)
    }
}
