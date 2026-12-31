package com.slamzy.portal.node.root

import com.slamzy.portal.core.security.DeviceInterfaceKind
import com.slamzy.portal.core.security.ValidatedRootOperation
import com.slamzy.portal.core.session.RestoreStep
import com.slamzy.portal.core.session.SessionRestoreModel
import java.io.File

data class DeviceInterfaceCapabilities(
    val backlightPath: String?,
    val chargingControlPath: String?,
    val displayControlAvailable: Boolean,
    val uinputAvailable: Boolean
)

class DeviceController(
    private val rootManager: RootManager,
    private val displayController: DisplayController,
    private val inputInjector: InputInjector,
    private val restoreModel: SessionRestoreModel,
    private val fileExistsCheck: (String) -> Boolean = { path -> File(path).exists() },
    private val fileReadCheck: (String) -> String? = { path ->
        try {
            File(path).readText().trim()
        } catch (_: Exception) {
            null
        }
    }
) {
    private var cachedCapabilities: DeviceInterfaceCapabilities? = null
    private var originalBrightnessValue: String? = null
    private var originalChargingValue: String? = null
    private var brightnessModified = false
    private var chargingModified = false

    @Volatile
    var streamStable: Boolean = false
        private set

    fun probeCapabilities(): DeviceInterfaceCapabilities {
        val backlightPath = BACKLIGHT_CANDIDATES.firstOrNull { fileExistsCheck(it) }
            ?: run {
                val probeOut = rootManager.probeInterface(DeviceInterfaceKind.BACKLIGHT)
                    .getOrNull()
                    ?.stdout
                    ?.split(Regex("\\s+"))
                    ?.filter { it.isNotBlank() }
                    ?.toSet()
                    .orEmpty()
                BACKLIGHT_CANDIDATES.firstOrNull { candidate ->
                    // ProbeInterface(BACKLIGHT) lists /sys/class/backlight subdirectories
                    val prefix = "/sys/class/backlight/"
                    candidate.startsWith(prefix) &&
                        candidate.removePrefix(prefix).substringBefore('/') in probeOut
                }
            }

        val chargingPath = CHARGING_CANDIDATES.firstOrNull { fileExistsCheck(it) }
            ?: run {
                val probeOut = rootManager.probeInterface(DeviceInterfaceKind.CHARGING_CONTROL)
                    .getOrNull()
                    ?.stdout
                    ?.split(Regex("\\s+"))
                    ?.filter { it.isNotBlank() }
                    ?.toSet()
                    .orEmpty()
                CHARGING_CANDIDATES.firstOrNull { candidate ->
                    val fileName = candidate.substringAfterLast('/')
                    fileName in probeOut
                }
            }

        val displayOk = rootManager.executeValidated(ValidatedRootOperation.QueryDisplayConfig).isSuccess
        val uinputOk = fileExistsCheck("/dev/uinput") || rootManager.checkUinputNode().isSuccess

        val caps = DeviceInterfaceCapabilities(
            backlightPath = backlightPath,
            chargingControlPath = chargingPath,
            displayControlAvailable = displayOk,
            uinputAvailable = uinputOk
        )
        cachedCapabilities = caps
        return caps
    }

    fun markStreamStable(stable: Boolean) {
        streamStable = stable
    }

    /**
     * Screen dimming/blanking is strictly gated on [streamStable] == true so the user is never
     * left with a black Compute screen while capture/transport is failing to establish.
     */
    fun setScreenBlanked(blanked: Boolean, dimLevel: Int = 1): Result<Unit> {
        if (blanked && !streamStable) {
            return Result.failure(
                IllegalStateException("Screen blanking blocked: video stream is not yet stable")
            )
        }
        val caps = cachedCapabilities ?: probeCapabilities()
        val path = caps.backlightPath
            ?: return Result.failure(IllegalStateException("No supported backlight sysfs node found"))

        if (blanked) {
            if (originalBrightnessValue == null) {
                originalBrightnessValue = fileReadCheck(path)?.takeIf { it.all(Char::isDigit) } ?: "128"
            }
            val safeDim = dimLevel.coerceIn(0, 255).toString()
            val res = rootManager.writeAllowlistedSysfs(DeviceInterfaceKind.BACKLIGHT, path, safeDim)
            if (res.isFailure) return res.map { }
            brightnessModified = true
            restoreModel.markDevicePowerModified(
                blanked = true,
                brightnessModified = true,
                chargingModified = chargingModified
            )
            return Result.success(Unit)
        } else {
            return restoreBrightnessAndBlanking()
        }
    }

    fun setChargingEnabled(enabled: Boolean): Result<Unit> {
        val caps = cachedCapabilities ?: probeCapabilities()
        val path = caps.chargingControlPath
            ?: return Result.failure(IllegalStateException("No supported charging sysfs control found"))

        if (originalChargingValue == null) {
            originalChargingValue = fileReadCheck(path)?.takeIf { it.all(Char::isDigit) } ?: "1"
        }

        val valueToWrite = if (path.endsWith("input_suspend")) {
            if (enabled) "0" else "1"
        } else {
            if (enabled) "1" else "0"
        }

        val res = rootManager.writeAllowlistedSysfs(DeviceInterfaceKind.CHARGING_CONTROL, path, valueToWrite)
        if (res.isFailure) return res.map { }
        chargingModified = true
        restoreModel.markDevicePowerModified(
            blanked = brightnessModified,
            brightnessModified = brightnessModified,
            chargingModified = true
        )
        return Result.success(Unit)
    }

    fun restoreBrightnessAndBlanking(): Result<Unit> {
        if (!brightnessModified) return Result.success(Unit)
        val path = cachedCapabilities?.backlightPath ?: BACKLIGHT_CANDIDATES.firstOrNull { fileExistsCheck(it) }
        val restoreVal = originalBrightnessValue ?: "128"
        if (path == null) {
            brightnessModified = false
            return Result.success(Unit)
        }
        val res = rootManager.writeAllowlistedSysfs(DeviceInterfaceKind.BACKLIGHT, path, restoreVal)
        if (res.isSuccess) {
            brightnessModified = false
        }
        return res.map { }
    }

    fun restoreCharging(): Result<Unit> {
        if (!chargingModified) return Result.success(Unit)
        val path = cachedCapabilities?.chargingControlPath ?: CHARGING_CANDIDATES.firstOrNull { fileExistsCheck(it) }
        val restoreVal = originalChargingValue ?: if (path?.endsWith("input_suspend") == true) "0" else "1"
        if (path == null) {
            chargingModified = false
            return Result.success(Unit)
        }
        val res = rootManager.writeAllowlistedSysfs(DeviceInterfaceKind.CHARGING_CONTROL, path, restoreVal)
        if (res.isSuccess) {
            chargingModified = false
        }
        return res.map { }
    }

    /**
     * Executes idempotent restoration ordered by [SessionRestoreModel.planRestoreSteps].
     * Only marks restore completed when all planned restore steps succeed.
     */
    fun executeIdempotentRestore(releaseMediaProjection: () -> Unit = {}): List<RestoreStep> {
        streamStable = false
        val steps = restoreModel.planRestoreSteps()
        if (steps.isEmpty()) return emptyList()

        var allSucceeded = true
        for (step in steps) {
            val stepSucceeded = when (step) {
                RestoreStep.RELEASE_INPUTS -> runCatching { inputInjector.releaseAllInputs() }.isSuccess
                RestoreStep.DESTROY_UINPUT -> runCatching { inputInjector.destroyVirtualDevices() }.isSuccess
                RestoreStep.RESTORE_DISPLAY_SIZE -> runCatching { displayController.restoreSizeOnly() }
                    .getOrNull()?.isSuccess == true
                RestoreStep.RESTORE_DISPLAY_DENSITY -> runCatching { displayController.restoreDensityOnly() }
                    .getOrNull()?.isSuccess == true
                RestoreStep.RESTORE_SCREEN_BLANK_AND_BRIGHTNESS -> runCatching { restoreBrightnessAndBlanking() }
                    .getOrNull()?.isSuccess == true
                RestoreStep.RESTORE_CHARGING -> runCatching { restoreCharging() }
                    .getOrNull()?.isSuccess == true
                RestoreStep.RELEASE_MEDIA_PROJECTION -> runCatching { releaseMediaProjection() }.isSuccess
            }
            if (!stepSucceeded) {
                allSucceeded = false
            }
        }
        if (allSucceeded) {
            restoreModel.markRestoreCompleted()
        }
        return steps
    }

    companion object {
        val BACKLIGHT_CANDIDATES = listOf(
            "/sys/class/leds/lcd-backlight/brightness",
            "/sys/class/backlight/panel0-backlight/brightness"
        )

        val CHARGING_CANDIDATES = listOf(
            "/sys/class/power_supply/battery/charging_enabled",
            "/sys/class/power_supply/battery/input_suspend"
        )
    }
}
