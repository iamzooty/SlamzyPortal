package com.slamzy.portal.node

import com.slamzy.portal.core.input.GamepadButtonBits
import com.slamzy.portal.core.input.GamepadInputPacket
import com.slamzy.portal.core.input.KeyInputPacket
import com.slamzy.portal.core.input.TouchAction
import com.slamzy.portal.core.input.TouchInputPacket
import com.slamzy.portal.core.input.TouchPointerSample
import com.slamzy.portal.core.security.RootCommandSpec
import com.slamzy.portal.core.session.RestoreStep
import com.slamzy.portal.core.session.SessionRestoreModel
import com.slamzy.portal.node.root.DeviceController
import com.slamzy.portal.node.root.DisplayPowerController
import com.slamzy.portal.node.root.InputEventFallback
import com.slamzy.portal.node.root.InputInjector
import com.slamzy.portal.node.root.ProcessRootExecutor
import com.slamzy.portal.node.root.RootCommandResult
import com.slamzy.portal.node.root.RootExecutor
import com.slamzy.portal.node.root.RootManager
import com.slamzy.portal.node.root.UinputProtocol
import com.slamzy.portal.node.root.UinputSink
import com.slamzy.portal.node.ui.NodeOnboardingChecker
import com.slamzy.portal.node.ui.NodeOnboardingProbe
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class NodeRootAndSafetyTest {

    private class FakeRootExecutor(
        private var suPath: String? = "/system/bin/su",
        private var framework: String = "Magisk",
        private var idStdout: String = "uid=0(root) gid=0(root)",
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
                else -> RootCommandResult(0, "ok", "")
            }
        }

        override fun findSuBinary(): String? = suPath
        override fun detectRootFramework(): String = framework
    }

    private class FakeUinputSink : UinputSink {
        val writtenFrames = mutableListOf<ByteArray>()
        var opened = false
        var closed = false

        override fun open(): Boolean {
            opened = true
            return true
        }

        override fun writeBytes(bytes: ByteArray): Boolean {
            writtenFrames.add(bytes.copyOf())
            return true
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun rootManagerRejectsWmDisplayMutationUnauthenticatedAndShellInjection() {
        val executor = FakeRootExecutor()
        val rootManager = RootManager(executor)

        val unauth = rootManager.executeNamedOperation(
            opName = "set_charging_enabled",
            params = mapOf("enabled" to "false"),
            authenticated = false
        )
        assertTrue("Unauthenticated operation must fail", unauth.isFailure)

        for (wmOp in listOf("set_display_size", "reset_display_size", "set_display_density", "reset_display_density")) {
            assertTrue(
                "wm display mutation $wmOp must be rejected",
                rootManager.executeNamedOperation(
                    opName = wmOp,
                    params = mapOf("width" to "1280", "height" to "720", "dpi" to "320"),
                    authenticated = true
                ).isFailure
            )
        }

        val rawShell = rootManager.executeNamedOperation(
            opName = "shell",
            params = mapOf("cmd" to "rm -rf /"),
            authenticated = true
        )
        assertTrue("Unknown shell operation must fail", rawShell.isFailure)

        val metachar = rootManager.executeNamedOperation(
            opName = "set_usb_function",
            params = mapOf("function" to "rndis;id"),
            authenticated = true
        )
        assertTrue("Shell metacharacters must fail", metachar.isFailure)

        assertTrue("No commands should have reached executor", executor.executedSpecs.isEmpty())

        val valid = rootManager.executeNamedOperation(
            opName = "set_usb_function",
            params = mapOf("function" to "rndis,adb"),
            authenticated = true
        )
        assertTrue("Valid allowlisted operation must succeed", valid.isSuccess)
        assertEquals(listOf("svc", "usb", "setFunctions", "rndis,adb"), executor.executedSpecs.single().argv)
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
        val createBytes = UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_TOUCH, 1920, 1080)
        assertEquals(6, createBytes.size)
        val createBuf = ByteBuffer.wrap(createBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(UinputProtocol.CMD_CREATE_DEVICE, createBuf.get())
        assertEquals(UinputProtocol.DEVICE_TOUCH, createBuf.get())
        assertEquals(1920.toShort(), createBuf.short)
        assertEquals(1080.toShort(), createBuf.short)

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

        assertArrayEquals(
            byteArrayOf(UinputProtocol.CMD_DESTROY_DEVICE, UinputProtocol.DEVICE_GAMEPAD),
            UinputProtocol.encodeDestroyDevice(UinputProtocol.DEVICE_GAMEPAD)
        )
        assertArrayEquals(
            byteArrayOf(UinputProtocol.CMD_RELEASE_ALL),
            UinputProtocol.encodeReleaseAll()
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
        assertEquals(UinputProtocol.DEVICE_KEYBOARD, keyEvents[0].deviceType)
        assertEquals(UinputProtocol.EV_KEY, keyEvents[0].type)
        assertEquals(28, keyEvents[0].code)
        assertEquals(1, keyEvents[0].value)

        // Gamepad keycodes 96..110 (e.g. KEYCODE_BUTTON_A = 96) route to DEVICE_GAMEPAD
        val btnAEvents = UinputProtocol.translateKeyPacket(KeyInputPacket(96, 0, isDown = true, metaState = 0, eventTimeMs = 135L))
        assertEquals(UinputProtocol.DEVICE_GAMEPAD, btnAEvents[0].deviceType)
        assertEquals(UinputProtocol.EV_KEY, btnAEvents[0].type)
        assertEquals(UinputProtocol.BTN_SOUTH, btnAEvents[0].code)
        assertEquals(1, btnAEvents[0].value)
        assertEquals(UinputProtocol.DEVICE_GAMEPAD, btnAEvents[1].deviceType)

        // Multi-touch slots are strictly capped at MAX_MT_SLOTS (0..9)
        val manySlots = mutableMapOf<Int, Int>()
        val pointers12 = (0 until 12).map { pid ->
            TouchPointerSample(pointerId = pid + 100, normalizedX = 0.5f, normalizedY = 0.5f, pressure = 1.0f)
        }
        val multiEvents = UinputProtocol.translateTouchPacket(
            TouchInputPacket(TouchAction.DOWN, 0, pointers12, eventTimeMs = 138L),
            targetWidth = 1000,
            targetHeight = 2000,
            activeSlots = manySlots
        )
        assertEquals(UinputProtocol.MAX_MT_SLOTS, manySlots.size)
        val emittedSlots = multiEvents.filter { it.code == UinputProtocol.ABS_MT_SLOT }.map { it.value }
        assertEquals(10, emittedSlots.size)
        assertTrue(emittedSlots.all { it in 0 until UinputProtocol.MAX_MT_SLOTS })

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
            29 to 30, 51 to 17, 47 to 31, 32 to 32, 54 to 44,
            7 to 11, 8 to 2, 16 to 10, 62 to 57, 66 to 28,
            67 to 14, 111 to 1, 61 to 15, 59 to 42, 60 to 54,
            113 to 29, 114 to 97, 57 to 56, 58 to 100,
            19 to 103, 20 to 108, 21 to 105, 22 to 106, 23 to 28,
            131 to 59, 142 to 88, 999 to 240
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
    fun inputInjectorPrefersNativeLibraryDirRecreatesTouchOnRotationAndFallsBackGracefully() {
        val tempNativeDir = Files.createTempDirectory("slamzy-native-lib").toFile()
        val tempFilesDir = Files.createTempDirectory("slamzy-files").toFile()
        try {
            val bundledSo = File(tempNativeDir, "libslamzy_uinput.so").apply { writeText("elf-stub") }
            File(tempFilesDir, "slamzy_uinput").apply { writeText("legacy-stub") }

            val executor = FakeRootExecutor()
            val rootManager = RootManager(executor)
            val restoreModel = SessionRestoreModel()
            val fakeSink = FakeUinputSink()
            var selectedHelperPath: String? = null

            val injector = InputInjector(
                rootManager = rootManager,
                restoreModel = restoreModel,
                runningAsRoot = true,
                nativeLibDir = tempNativeDir,
                appFilesDir = tempFilesDir,
                sinkFactory = { path ->
                    selectedHelperPath = path
                    fakeSink
                }
            )

            assertEquals(bundledSo.absolutePath, injector.findHelperBinary())
            assertTrue(injector.start(720, 1612))
            assertEquals(bundledSo.absolutePath, selectedHelperPath)
            assertTrue(fakeSink.opened)
            assertTrue(injector.isActive())
            assertFalse(injector.isUsingFallback())
            assertTrue(restoreModel.uinputActive)

            // Simulate touch + mid-session rotation to 1612x720
            injector.injectTouch(
                TouchInputPacket(
                    action = TouchAction.DOWN,
                    actionIndex = 0,
                    pointers = listOf(TouchPointerSample(1, 0.5f, 0.5f, 1.0f)),
                    eventTimeMs = 50L
                )
            )
            fakeSink.writtenFrames.clear()
            assertTrue(injector.updateDimensions(1612, 720))
            assertEquals(1612 to 720, injector.currentTargetDimensions())
            assertTrue(
                "updateDimensions must emit CMD_RELEASE_ALL",
                fakeSink.writtenFrames.any { it.contentEquals(UinputProtocol.encodeReleaseAll()) }
            )
            assertTrue(
                "updateDimensions must recreate DEV_TOUCH with rotated dimensions",
                fakeSink.writtenFrames.any {
                    it.contentEquals(UinputProtocol.encodeCreateDevice(UinputProtocol.DEVICE_TOUCH, 1612, 720))
                }
            )

            injector.destroyVirtualDevices()
            assertFalse(injector.isActive())
            assertTrue(fakeSink.closed)

            // Verify fallback to InputEventFallback when /dev/uinput check fails
            val failingUinputExec = FakeRootExecutor(failCommandsContaining = "/dev/uinput")
            val touchInjected = mutableListOf<Pair<Int, Int>>()
            val fallback = object : InputEventFallback {
                override fun isAvailable(): Boolean = true
                override fun injectTouch(packet: TouchInputPacket, targetWidth: Int, targetHeight: Int, displayId: Int) {
                    touchInjected.add(targetWidth to targetHeight)
                }
                override fun injectKey(packet: KeyInputPacket, displayId: Int) = Unit
            }
            val fbInjector = InputInjector(
                rootManager = RootManager(failingUinputExec),
                restoreModel = SessionRestoreModel(),
                nativeLibDir = tempNativeDir,
                fallbackInjector = fallback
            )
            assertTrue(fbInjector.start(720, 1612))
            assertTrue(fbInjector.isUsingFallback())
            fbInjector.injectTouch(
                TouchInputPacket(
                    action = TouchAction.DOWN,
                    actionIndex = 0,
                    pointers = listOf(TouchPointerSample(0, 0.5f, 0.5f, 1.0f)),
                    eventTimeMs = 100L
                )
            )
            assertEquals(listOf(720 to 1612), touchInjected)
        } finally {
            tempNativeDir.deleteRecursively()
            tempFilesDir.deleteRecursively()
        }
    }

    @Test
    fun deviceControllerUsesSurfaceControlPowerModeAndRestoresIdempotentlyWithoutWmSize() {
        val executor = FakeRootExecutor()
        val rootManager = RootManager(executor)
        val restoreModel = SessionRestoreModel()
        val inputInjector = InputInjector(rootManager, restoreModel)
        val powerStates = mutableListOf<Boolean>()
        val powerController = object : DisplayPowerController {
            override fun setDisplayPowerMode(blanked: Boolean): Result<Unit> {
                powerStates.add(blanked)
                return Result.success(Unit)
            }
        }
        val chargingPath = DeviceController.CHARGING_CANDIDATES.first()

        val deviceController = DeviceController(
            rootManager = rootManager,
            inputInjector = inputInjector,
            restoreModel = restoreModel,
            displayPowerController = powerController,
            fileExistsCheck = { path -> path == chargingPath || path == "/dev/uinput" },
            fileReadCheck = { path -> if (path == chargingPath) "1" else null }
        )

        // 1. Blanking must be blocked before stream is stable
        assertTrue(deviceController.setScreenBlanked(blanked = true).isFailure)
        assertTrue(powerStates.isEmpty())

        // 2. Disable charging
        assertTrue(deviceController.setChargingEnabled(false).isSuccess)

        // 3. Once stream is stable, blanking succeeds via SurfaceControlDisplayPowerController
        deviceController.markStreamStable(true)
        assertTrue(deviceController.setScreenBlanked(blanked = true).isSuccess)
        assertEquals(listOf(true), powerStates)

        // 4. Restore executes in exact deterministic order without any wm commands and is idempotent
        var capturerReleasedCount = 0
        restoreModel.markUinputActive(true)
        restoreModel.markCapturerActive(true)
        val steps = deviceController.executeIdempotentRestore {
            capturerReleasedCount++
            restoreModel.markCapturerActive(false)
        }
        assertEquals(
            listOf(
                RestoreStep.RELEASE_INPUTS,
                RestoreStep.DESTROY_UINPUT,
                RestoreStep.RESTORE_SCREEN_BLANK_AND_BRIGHTNESS,
                RestoreStep.RESTORE_CHARGING,
                RestoreStep.RELEASE_CAPTURER
            ),
            steps
        )
        assertEquals(1, capturerReleasedCount)
        assertEquals(listOf(true, false), powerStates)
        assertFalse(deviceController.streamStable)
        assertFalse(restoreModel.isRestorePending())
        assertTrue(
            "Node must never invoke wm size or wm density",
            executor.executedSpecs.none { spec -> spec.argv.firstOrNull() == "wm" }
        )

        // Second restore is an idempotent no-op
        val secondSteps = deviceController.executeIdempotentRestore { capturerReleasedCount++ }
        assertTrue(secondSteps.isEmpty())
        assertEquals(1, capturerReleasedCount)
    }

    @Test
    fun deviceControllerFallsBackToBacklightSysfsAndKeepsRestorePendingOnFailure() {
        val executor = FakeRootExecutor(failCommandsContaining = "tee /sys/class/power_supply")
        val rootManager = RootManager(executor)
        val restoreModel = SessionRestoreModel()
        val inputInjector = InputInjector(rootManager, restoreModel)
        val failingPower = object : DisplayPowerController {
            override fun setDisplayPowerMode(blanked: Boolean): Result<Unit> =
                Result.failure(UnsupportedOperationException("SurfaceControl unavailable"))
        }
        val backlightPath = DeviceController.BACKLIGHT_CANDIDATES.first()

        val deviceController = DeviceController(
            rootManager = rootManager,
            inputInjector = inputInjector,
            restoreModel = restoreModel,
            displayPowerController = failingPower,
            fileExistsCheck = { path -> path == backlightPath },
            fileReadCheck = { path -> if (path == backlightPath) "180" else null }
        )

        deviceController.markStreamStable(true)
        assertTrue(deviceController.setScreenBlanked(blanked = true, dimLevel = 0).isSuccess)
        val writeSpec = executor.executedSpecs.last()
        assertEquals(listOf("tee", backlightPath), writeSpec.argv)
        assertEquals("0", writeSpec.stdinInput)

        // Charging fallback uses dumpsys battery unplug; force failure on reset
        val failResetExec = FakeRootExecutor(failCommandsContaining = "dumpsys battery reset")
        val failController = DeviceController(
            rootManager = RootManager(failResetExec),
            inputInjector = inputInjector,
            restoreModel = restoreModel,
            displayPowerController = failingPower,
            fileExistsCheck = { false }
        )
        assertTrue(failController.setChargingEnabled(false).isSuccess)
        failController.executeIdempotentRestore()
        assertTrue(
            "Restore must remain pending when RESTORE_CHARGING fails",
            restoreModel.isRestorePending()
        )
    }

    @Test
    fun nodeOnboardingCheckerDecouplesRootUinputHelperAndPermissions() {
        val probe = object : NodeOnboardingProbe {
            override fun hasSuBinary(): Boolean = true
            override fun detectRootFramework(): String = "KernelSU"
            override fun verifyRealUid0(): Pair<Boolean, String> = false to "uid=2000(shell)"
            override fun checkUinputAccess(): Boolean = true
            override fun findUinputHelperPath(): String? = null
            override fun checkBacklightSysfs(): Boolean = false
            override fun checkChargingSysfs(): Boolean = false
            override fun hasNotificationsPermission(): Boolean = true
            override fun hasRecordAudioPermission(): Boolean = false
            override fun probeEncodersSummary(): String = "H265: c2.mtk.hevc.encoder (1920x1080, maxFps=60)"
        }

        val report = NodeOnboardingChecker(probe).runChecks()
        assertTrue(report.suBinaryPresent)
        assertFalse(report.realUid0RootVerified)
        assertTrue(report.uinputDeviceAccessible)
        assertFalse(report.uinputHelperBinaryPresent)
        assertFalse(report.backlightControlSupported)
        assertFalse(report.chargingControlSupported)
        assertTrue(report.notificationsGranted)
        assertFalse(report.recordAudioGranted)
        assertFalse(report.headlessNodeReady)
        assertFalse(report.fullRootInputReady)
        assertTrue(report.toSummaryText().contains("c2.mtk.hevc.encoder"))
    }
}
