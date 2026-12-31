package com.slamzy.portal.core.security

enum class DeviceInterfaceKind {
    UINPUT,
    BACKLIGHT,
    CHARGING_CONTROL,
    USB_GADGET
}

sealed class ValidatedRootOperation {
    object VerifyRootIdentity : ValidatedRootOperation()
    data class ProbeInterface(val kind: DeviceInterfaceKind) : ValidatedRootOperation()
    data class SetDisplaySize(val widthPx: Int, val heightPx: Int) : ValidatedRootOperation()
    object ResetDisplaySize : ValidatedRootOperation()
    data class SetDisplayDensity(val dpi: Int) : ValidatedRootOperation()
    object ResetDisplayDensity : ValidatedRootOperation()
    object QueryDisplayConfig : ValidatedRootOperation()
    object QueryDisplayDensity : ValidatedRootOperation()
    data class SetScreenBrightness(val level: Int) : ValidatedRootOperation()
    data class SetScreenBlank(val blanked: Boolean) : ValidatedRootOperation()
    data class SetChargingEnabled(val enabled: Boolean) : ValidatedRootOperation()
    data class SetUsbAoaGadget(val enabled: Boolean) : ValidatedRootOperation()
    data class WriteSysfsControl(
        val kind: DeviceInterfaceKind,
        val path: String,
        val value: String
    ) : ValidatedRootOperation()

    object CheckUinputNode : ValidatedRootOperation()
}

data class RootCommandSpec(
    val argv: List<String>,
    val stdinInput: String? = null
)

object RootCommandAllowlist {
    private val WIDTH_HEIGHT_RANGE = 320..4096
    private val DPI_RANGE = 120..640
    private val BRIGHTNESS_RANGE = 0..255
    private val SHELL_METACHARS = charArrayOf(';', '|', '&', '$', '`', '>', '<', '\n', '\r', '\u0000')
    private val SYSFS_VALUE_REGEX = Regex("^[a-zA-Z0-9._-]+$")
    private val SYSFS_BACKLIGHT_REGEX = Regex(
        "^(/sys/class/leds/lcd-backlight/|/sys/class/backlight/)[a-zA-Z0-9_.-]+(/[a-zA-Z0-9_.-]+)*$"
    )
    private val SYSFS_CHARGING_REGEX = Regex(
        "^/sys/class/power_supply/battery/[a-zA-Z0-9_.-]+(/[a-zA-Z0-9_.-]+)*$"
    )
    private val SYSFS_USB_GADGET_REGEX = Regex(
        "^(/config/usb_gadget/|/sys/class/android_usb/)[a-zA-Z0-9_.-]+(/[a-zA-Z0-9_.-]+)*$"
    )

    fun validate(op: ValidatedRootOperation): Result<List<String>> {
        return runCatching {
            when (op) {
                is ValidatedRootOperation.VerifyRootIdentity ->
                    listOf("id", "-u")

                is ValidatedRootOperation.CheckUinputNode ->
                    listOf("test", "-c", "/dev/uinput")

                is ValidatedRootOperation.ProbeInterface -> when (op.kind) {
                    DeviceInterfaceKind.UINPUT -> listOf("test", "-c", "/dev/uinput")
                    DeviceInterfaceKind.BACKLIGHT -> listOf("ls", "/sys/class/backlight")
                    DeviceInterfaceKind.CHARGING_CONTROL -> listOf("ls", "/sys/class/power_supply/battery")
                    DeviceInterfaceKind.USB_GADGET -> listOf("ls", "/config/usb_gadget")
                }

                is ValidatedRootOperation.SetDisplaySize -> {
                    require(op.widthPx in WIDTH_HEIGHT_RANGE && op.heightPx in WIDTH_HEIGHT_RANGE) {
                        "Display dimensions ${op.widthPx}x${op.heightPx} out of range $WIDTH_HEIGHT_RANGE"
                    }
                    listOf("wm", "size", "${op.widthPx}x${op.heightPx}")
                }

                is ValidatedRootOperation.ResetDisplaySize ->
                    listOf("wm", "size", "reset")

                is ValidatedRootOperation.SetDisplayDensity -> {
                    require(op.dpi in DPI_RANGE) {
                        "Display density ${op.dpi} out of range $DPI_RANGE"
                    }
                    listOf("wm", "density", op.dpi.toString())
                }

                is ValidatedRootOperation.ResetDisplayDensity ->
                    listOf("wm", "density", "reset")

                is ValidatedRootOperation.QueryDisplayConfig ->
                    listOf("wm", "size")

                is ValidatedRootOperation.QueryDisplayDensity ->
                    listOf("wm", "density")

                is ValidatedRootOperation.SetScreenBrightness -> {
                    require(op.level in BRIGHTNESS_RANGE) {
                        "Brightness ${op.level} out of range $BRIGHTNESS_RANGE"
                    }
                    listOf("settings", "put", "system", "screen_brightness", op.level.toString())
                }

                is ValidatedRootOperation.SetScreenBlank ->
                    listOf(
                        "service",
                        "call",
                        "SurfaceFlinger",
                        "1000",
                        "i32",
                        if (op.blanked) "0" else "2"
                    )

                is ValidatedRootOperation.SetChargingEnabled ->
                    listOf("dumpsys", "battery", if (op.enabled) "reset" else "unplug")

                is ValidatedRootOperation.SetUsbAoaGadget ->
                    listOf("setprop", "sys.usb.config", if (op.enabled) "accessory,adb" else "mtp")

                is ValidatedRootOperation.WriteSysfsControl -> {
                    validateSysfsWrite(op.kind, op.path, op.value)
                    listOf("tee", op.path)
                }
            }
        }
    }

    fun buildCommandSpec(op: ValidatedRootOperation): Result<RootCommandSpec> {
        return validate(op).map { argv ->
            when (op) {
                is ValidatedRootOperation.WriteSysfsControl ->
                    RootCommandSpec(argv = argv, stdinInput = op.value)
                else ->
                    RootCommandSpec(argv = argv, stdinInput = null)
            }
        }
    }

    fun parseAndValidateNamedOperation(
        opName: String,
        params: Map<String, String>,
        authenticated: Boolean
    ): Result<ValidatedRootOperation> {
        if (!authenticated) {
            return Result.failure(SecurityException("Unauthenticated root operation rejected"))
        }

        if (containsShellMetachars(opName)) {
            return Result.failure(IllegalArgumentException("Shell metacharacters rejected in operation name"))
        }
        for ((k, v) in params) {
            if (containsShellMetachars(k) || containsShellMetachars(v)) {
                return Result.failure(IllegalArgumentException("Shell metacharacters rejected in parameter '$k'"))
            }
        }

        val opResult: Result<ValidatedRootOperation> = runCatching {
            when (opName.trim().lowercase()) {
                "verify_root_identity" -> ValidatedRootOperation.VerifyRootIdentity
                "check_uinput_node" -> ValidatedRootOperation.CheckUinputNode
                "probe_interface" -> {
                    val kindRaw = params["kind"] ?: throw IllegalArgumentException("Missing 'kind' param")
                    val kind = parseInterfaceKind(kindRaw)
                    ValidatedRootOperation.ProbeInterface(kind)
                }
                "set_display_size" -> {
                    val w = params["width"]?.toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid or missing 'width'")
                    val h = params["height"]?.toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid or missing 'height'")
                    ValidatedRootOperation.SetDisplaySize(w, h)
                }
                "reset_display_size" -> ValidatedRootOperation.ResetDisplaySize
                "set_display_density" -> {
                    val dpi = params["dpi"]?.toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid or missing 'dpi'")
                    ValidatedRootOperation.SetDisplayDensity(dpi)
                }
                "reset_display_density" -> ValidatedRootOperation.ResetDisplayDensity
                "query_display_config" -> ValidatedRootOperation.QueryDisplayConfig
                "query_display_density" -> ValidatedRootOperation.QueryDisplayDensity
                "set_screen_brightness" -> {
                    val level = params["level"]?.toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid or missing 'level'")
                    ValidatedRootOperation.SetScreenBrightness(level)
                }
                "set_screen_blank" -> {
                    val blanked = parseBooleanStrict(params["blanked"], "blanked")
                    ValidatedRootOperation.SetScreenBlank(blanked)
                }
                "set_charging_enabled" -> {
                    val enabled = parseBooleanStrict(params["enabled"], "enabled")
                    ValidatedRootOperation.SetChargingEnabled(enabled)
                }
                "set_usb_aoa_gadget" -> {
                    val enabled = parseBooleanStrict(params["enabled"], "enabled")
                    ValidatedRootOperation.SetUsbAoaGadget(enabled)
                }
                "write_sysfs_control" -> {
                    val kindRaw = params["kind"] ?: throw IllegalArgumentException("Missing 'kind' param")
                    val kind = parseInterfaceKind(kindRaw)
                    val path = params["path"] ?: throw IllegalArgumentException("Missing 'path' param")
                    val value = params["value"] ?: throw IllegalArgumentException("Missing 'value' param")
                    ValidatedRootOperation.WriteSysfsControl(kind, path, value)
                }
                else -> throw IllegalArgumentException("Unsupported root operation: $opName")
            }
        }

        return opResult.fold(
            onSuccess = { op -> validate(op).map { op } },
            onFailure = { err -> Result.failure(err) }
        )
    }

    private fun validateSysfsWrite(kind: DeviceInterfaceKind, path: String, value: String) {
        require(!containsShellMetachars(path) && !containsShellMetachars(value)) {
            "Shell metacharacters rejected in sysfs control"
        }
        require(!path.contains("..") && !path.contains(' ')) {
            "Path traversal or whitespace rejected in sysfs path: $path"
        }
        require(SYSFS_VALUE_REGEX.matches(value)) {
            "Invalid sysfs value: $value"
        }
        val pathMatches = when (kind) {
            DeviceInterfaceKind.BACKLIGHT -> SYSFS_BACKLIGHT_REGEX.matches(path)
            DeviceInterfaceKind.CHARGING_CONTROL -> SYSFS_CHARGING_REGEX.matches(path)
            DeviceInterfaceKind.USB_GADGET -> SYSFS_USB_GADGET_REGEX.matches(path)
            DeviceInterfaceKind.UINPUT -> false
        }
        require(pathMatches) {
            "Sysfs path '$path' not allowlisted for interface $kind"
        }
    }

    private fun parseInterfaceKind(raw: String): DeviceInterfaceKind {
        return DeviceInterfaceKind.values().firstOrNull {
            it.name.equals(raw.trim(), ignoreCase = true)
        } ?: throw IllegalArgumentException("Unknown DeviceInterfaceKind: $raw")
    }

    private fun parseBooleanStrict(raw: String?, fieldName: String): Boolean {
        return when (raw?.trim()?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("Invalid or missing boolean '$fieldName'")
        }
    }

    private fun containsShellMetachars(value: String): Boolean {
        return value.any { ch -> ch in SHELL_METACHARS }
    }
}
