package com.slamzy.portal.node.root

import android.os.IBinder
import com.slamzy.portal.core.security.DeviceInterfaceKind
import com.slamzy.portal.core.session.RestoreStep
import com.slamzy.portal.core.session.SessionRestoreModel
import java.io.File

data class DeviceInterfaceCapabilities(
    val backlightPath: String?,
    val chargingControlPath: String?,
    val uinputAvailable: Boolean
)

interface DisplayPowerController {
    fun setDisplayPowerMode(blanked: Boolean): Result<Unit>
}

class SurfaceControlDisplayPowerController(
    private val rootManager: RootManager
) : DisplayPowerController {

    override fun setDisplayPowerMode(blanked: Boolean): Result<Unit> {
        val powerMode = if (blanked) POWER_MODE_OFF else POWER_MODE_NORMAL
        val scResult = runCatching {
            val scClass = Class.forName("android.view.SurfaceControl")
            val token = resolveInternalDisplayToken(scClass)
                ?: throw IllegalStateException("Internal display token unavailable")
            val setPower = scClass.getMethod(
                "setDisplayPowerMode",
                IBinder::class.java,
                Int::class.javaPrimitiveType
            )
            setPower.invoke(null, token, powerMode)
        }
        if (scResult.isSuccess) {
            return Result.success(Unit)
        }
        return rootManager.setScreenBlank(blanked).map { }
    }

    private fun resolveInternalDisplayToken(scClass: Class<*>): IBinder? {
        runCatching {
            val m = scClass.getMethod("getInternalDisplayToken")
            val t = m.invoke(null) as? IBinder
            if (t != null) return t
        }
        runCatching {
            val idsMethod = scClass.getMethod("getPhysicalDisplayIds")
            val ids = idsMethod.invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                val tokMethod = scClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                val t = tokMethod.invoke(null, ids[0]) as? IBinder
                if (t != null) return t
            }
        }
        runCatching {
            val m = Class.forName("com.android.server.display.DisplayControl")
                .getMethod("getPhysicalDisplayIds")
            val ids = m.invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                val tokMethod = Class.forName("com.android.server.display.DisplayControl")
                    .getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                val t = tokMethod.invoke(null, ids[0]) as? IBinder
                if (t != null) return t
            }
        }
        runCatching {
            val m = scClass.getMethod("getBuiltInDisplay", Int::class.javaPrimitiveType)
            val t = m.invoke(null, 0) as? IBinder
            if (t != null) return t
        }
        return null
    }

    companion object {
        const val POWER_MODE_OFF = 0
        const val POWER_MODE_NORMAL = 2
    }
}

class DeviceController(
    private val rootManager: RootManager,
    private val inputInjector: InputInjector,
    private val restoreModel: SessionRestoreModel,
    private val displayPowerController: DisplayPowerController = SurfaceControlDisplayPowerController(rootManager),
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
    private var powerModeBlanked = false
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
                    val afterPrefix = candidate.removePrefix("/sys/class/power_supply/")
                    val supplier = afterPrefix.substringBefore('/')
                    supplier in probeOut && fileExistsCheck(candidate)
                }
            }

        val uinputOk = fileExistsCheck("/dev/uinput") || rootManager.checkUinputNode().isSuccess

        val caps = DeviceInterfaceCapabilities(
            backlightPath = backlightPath,
            chargingControlPath = chargingPath,
            uinputAvailable = uinputOk
        )
        cachedCapabilities = caps
        return caps
    }

    fun markStreamStable(stable: Boolean) {
        streamStable = stable
    }

    /**
     * Screen blanking uses `SurfaceControl.setDisplayPowerMode(POWER_MODE_OFF=0 / POWER_MODE_NORMAL=2)`
     * with backlight sysfs fallback, strictly gated on [streamStable] == true so the Node never
     * gets stuck with a black screen when a stream fails to stabilize.
     */
    fun setScreenBlanked(blanked: Boolean, dimLevel: Int = 1): Result<Unit> {
        if (blanked && !streamStable) {
            return Result.failure(
                IllegalStateException("Screen blanking blocked: video stream is not yet stable")
            )
        }

        if (!blanked) {
            return restoreBrightnessAndBlanking()
        }

        val powerResult = displayPowerController.setDisplayPowerMode(blanked = true)
        if (powerResult.isSuccess) {
            powerModeBlanked = true
            restoreModel.markPowerModeBlanked(true)
            return Result.success(Unit)
        }

        val caps = cachedCapabilities ?: probeCapabilities()
        val path = caps.backlightPath
            ?: return Result.failure(
                powerResult.exceptionOrNull()
                    ?: IllegalStateException("No SurfaceControl power mode or backlight sysfs node available")
            )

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
    }

    fun setChargingEnabled(enabled: Boolean): Result<Unit> {
        val caps = cachedCapabilities ?: probeCapabilities()
        val path = caps.chargingControlPath
        if (path != null) {
            if (originalChargingValue == null) {
                originalChargingValue = when {
                    path == MTK_CURRENT_CMD_PATH -> "0 0"
                    path.endsWith("input_suspend") || path.endsWith("disable_charger") ->
                        fileReadCheck(path)?.takeIf { it.all(Char::isDigit) } ?: "0"
                    else -> fileReadCheck(path)?.takeIf { it.all(Char::isDigit) } ?: "1"
                }
            }

            val valueToWrite = when {
                path == MTK_CURRENT_CMD_PATH -> if (enabled) "0 0" else "0 1"
                path.endsWith("input_suspend") || path.endsWith("disable_charger") ->
                    if (enabled) "0" else "1"
                else -> if (enabled) "1" else "0"
            }

            val res = rootManager.writeAllowlistedSysfs(DeviceInterfaceKind.CHARGING_CONTROL, path, valueToWrite)
            if (res.isSuccess) {
                chargingModified = true
                restoreModel.markChargingModified(true)
                return Result.success(Unit)
            }
        }

        val fallback = rootManager.setChargingEnabled(enabled)
        if (fallback.isSuccess) {
            chargingModified = true
            restoreModel.markChargingModified(true)
            return Result.success(Unit)
        }
        return fallback.map { }
    }

    fun restoreBrightnessAndBlanking(): Result<Unit> {
        var lastError: Throwable? = null
        if (powerModeBlanked) {
            val res = displayPowerController.setDisplayPowerMode(blanked = false)
            if (res.isSuccess) {
                powerModeBlanked = false
                restoreModel.markPowerModeBlanked(false)
            } else {
                lastError = res.exceptionOrNull()
            }
        }
        if (brightnessModified) {
            val path = cachedCapabilities?.backlightPath ?: BACKLIGHT_CANDIDATES.firstOrNull { fileExistsCheck(it) }
            val restoreVal = originalBrightnessValue ?: "128"
            if (path == null) {
                brightnessModified = false
                restoreModel.markBrightnessModified(false)
            } else {
                val res = rootManager.writeAllowlistedSysfs(DeviceInterfaceKind.BACKLIGHT, path, restoreVal)
                if (res.isSuccess) {
                    brightnessModified = false
                    restoreModel.markBrightnessModified(false)
                } else {
                    lastError = res.exceptionOrNull()
                }
            }
        }
        return if (lastError == null) Result.success(Unit) else Result.failure(lastError)
    }

    fun restoreCharging(): Result<Unit> {
        if (!chargingModified) return Result.success(Unit)
        val path = cachedCapabilities?.chargingControlPath ?: CHARGING_CANDIDATES.firstOrNull { fileExistsCheck(it) }
        if (path != null) {
            val restoreVal = originalChargingValue ?: when {
                path == MTK_CURRENT_CMD_PATH -> "0 0"
                path.endsWith("input_suspend") || path.endsWith("disable_charger") -> "0"
                else -> "1"
            }
            val res = rootManager.writeAllowlistedSysfs(DeviceInterfaceKind.CHARGING_CONTROL, path, restoreVal)
            if (res.isSuccess) {
                chargingModified = false
                restoreModel.markChargingModified(false)
                return Result.success(Unit)
            }
        }
        val fallback = rootManager.setChargingEnabled(true)
        if (fallback.isSuccess) {
            chargingModified = false
            restoreModel.markChargingModified(false)
            return Result.success(Unit)
        }
        return fallback.map { }
    }

    /**
     * Executes idempotent restoration ordered by [SessionRestoreModel.planRestoreSteps].
     * Only marks restore completed when all planned restore steps succeed.
     */
    fun executeIdempotentRestore(releaseCapturer: () -> Unit = {}): List<RestoreStep> {
        streamStable = false
        val steps = restoreModel.planRestoreSteps()
        if (steps.isEmpty()) return emptyList()

        var allSucceeded = true
        for (step in steps) {
            val stepSucceeded = when (step) {
                RestoreStep.RELEASE_INPUTS -> runCatching { inputInjector.releaseAllInputs() }.isSuccess
                RestoreStep.DESTROY_UINPUT -> runCatching { inputInjector.destroyVirtualDevices() }.isSuccess
                RestoreStep.RESTORE_SCREEN_BLANK_AND_BRIGHTNESS -> runCatching { restoreBrightnessAndBlanking() }
                    .getOrNull()?.isSuccess == true
                RestoreStep.RESTORE_CHARGING -> runCatching { restoreCharging() }
                    .getOrNull()?.isSuccess == true
                RestoreStep.RELEASE_CAPTURER -> runCatching { releaseCapturer() }.isSuccess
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

        const val MTK_CURRENT_CMD_PATH = "/proc/mtk_battery_cmd/current_cmd"

        val CHARGING_CANDIDATES = listOf(
            "/sys/class/power_supply/mtk-master-charger/charging_enabled",
            "/sys/class/power_supply/mtk-master-charger/input_suspend",
            "/sys/class/power_supply/charger/charging_enabled",
            "/sys/class/power_supply/charger/input_suspend",
            "/sys/class/power_supply/battery/charging_enabled",
            "/sys/class/power_supply/battery/input_suspend",
            MTK_CURRENT_CMD_PATH,
            "/sys/devices/platform/charger/tran_aichg_disable_charger"
        )
    }
}
