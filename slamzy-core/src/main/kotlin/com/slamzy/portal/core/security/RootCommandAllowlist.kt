package com.slamzy.portal.core.security

enum class DeviceInterfaceKind {
    UINPUT,
    BACKLIGHT,
    CHARGING_CONTROL,
    USB_GADGET
}

sealed class ValidatedRootOperation {
    object VerifyRootIdentity : ValidatedRootOperation()
    object CheckUinputNode : ValidatedRootOperation()
    data class ProbeInterface(val kind: DeviceInterfaceKind) : ValidatedRootOperation()
    data class GrantAppPermission(
        val packageName: String,
        val permission: String
    ) : ValidatedRootOperation()

    data class SetScreenBrightness(val level: Int) : ValidatedRootOperation()
    data class SetScreenBlank(val blanked: Boolean) : ValidatedRootOperation()
    data class SetChargingEnabled(val enabled: Boolean) : ValidatedRootOperation()
    data class SetUsbFunction(val function: String) : ValidatedRootOperation()
    data class StartDaemonAppProcess(
        val apkPath: String,
        val nativeLibDir: String,
        val dataDir: String,
        val use64Bit: Boolean = true
    ) : ValidatedRootOperation()

    object KillDaemonProcess : ValidatedRootOperation()
    object ExpandStatusBar : ValidatedRootOperation()
    data class LaunchHomeOnDisplay(val displayId: Int) : ValidatedRootOperation()
    data class WriteSysfsControl(
        val kind: DeviceInterfaceKind,
        val path: String,
        val value: String
    ) : ValidatedRootOperation()
}

data class RootCommandSpec(
    val argv: List<String>,
    val stdinInput: String? = null
)

object RootCommandAllowlist {
    private val BRIGHTNESS_RANGE = 0..255
    private val ALLOWED_USB_FUNCTIONS = setOf(
        "adb",
        "mtp",
        "ncm",
        "rndis",
        "rndis,adb",
        "accessory",
        "accessory,adb"
    )
    private val SHELL_METACHARS = charArrayOf(';', '|', '&', '$', '`', '>', '<', '\n', '\r', '\u0000')
    private val PACKAGE_NAME_REGEX = Regex("^com\\.slamzy\\.portal\\.[a-zA-Z0-9_.]+$")
    private val PERMISSION_REGEX = Regex("^android\\.permission\\.[A-Z0-9_]+$")
    private val APK_PATH_REGEX = Regex(
        "^(/data/app/|/data/local/tmp/|/system/|/vendor/|/product/)[a-zA-Z0-9_./+=~-]+\\.apk$"
    )
    private val NATIVE_LIB_DIR_REGEX = Regex(
        "^(/data/app/|/data/local/tmp/|/system/|/vendor/|/product/)[a-zA-Z0-9_./+=~-]+$"
    )
    private val DATA_DIR_REGEX = Regex(
        "^(/data/user(_de)?/[0-9]+/|/data/data/|/data/local/tmp/)[a-zA-Z0-9_./+=~-]+$"
    )
    private val SYSFS_VALUE_REGEX = Regex("^[a-zA-Z0-9._-]+( [a-zA-Z0-9._-]+)?$")
    private val SYSFS_BACKLIGHT_REGEX = Regex(
        "^(/sys/class/leds/lcd-backlight/|/sys/class/backlight/)[a-zA-Z0-9_.-]+(/[a-zA-Z0-9_.-]+)*$"
    )
    private val SYSFS_CHARGING_REGEX = Regex(
        "^(/sys/class/power_supply/(battery|mtk-master-charger|charger)/[a-zA-Z0-9_.-]+(/[a-zA-Z0-9_.-]+)*|/proc/mtk_battery_cmd/current_cmd|/sys/devices/platform/charger/tran_aichg_disable_charger)$"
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
                    DeviceInterfaceKind.CHARGING_CONTROL -> listOf("ls", "/sys/class/power_supply")
                    DeviceInterfaceKind.USB_GADGET -> listOf("ls", "/config/usb_gadget")
                }

                is ValidatedRootOperation.GrantAppPermission -> {
                    validateSafeToken(op.packageName, "packageName")
                    validateSafeToken(op.permission, "permission")
                    require(PACKAGE_NAME_REGEX.matches(op.packageName)) {
                        "Package name '${op.packageName}' is not in com.slamzy.portal.* allowlist"
                    }
                    require(PERMISSION_REGEX.matches(op.permission)) {
                        "Permission '${op.permission}' is not a valid android.permission.* constant"
                    }
                    listOf("pm", "grant", op.packageName, op.permission)
                }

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

                is ValidatedRootOperation.SetUsbFunction -> {
                    validateSafeToken(op.function, "usb function")
                    require(op.function in ALLOWED_USB_FUNCTIONS) {
                        "USB function '${op.function}' not in allowlist $ALLOWED_USB_FUNCTIONS"
                    }
                    listOf("svc", "usb", "setFunctions", op.function)
                }

                is ValidatedRootOperation.StartDaemonAppProcess -> {
                    validateSafePath(op.apkPath, "apkPath")
                    validateSafePath(op.nativeLibDir, "nativeLibDir")
                    validateSafePath(op.dataDir, "dataDir")
                    require(APK_PATH_REGEX.matches(op.apkPath)) {
                        "APK path '${op.apkPath}' not allowlisted"
                    }
                    require(NATIVE_LIB_DIR_REGEX.matches(op.nativeLibDir)) {
                        "Native lib dir '${op.nativeLibDir}' not allowlisted"
                    }
                    require(DATA_DIR_REGEX.matches(op.dataDir)) {
                        "Data dir '${op.dataDir}' not allowlisted"
                    }
                    val binary = if (op.use64Bit) {
                        "/system/bin/app_process64"
                    } else {
                        "/system/bin/app_process"
                    }
                    listOf(
                        binary,
                        "-Djava.class.path=${op.apkPath}",
                        "/system/bin",
                        "--nice-name=slamzy_node_daemon",
                        "com.slamzy.portal.node.daemon.SlamzyDaemonMain",
                        "--native-lib-dir=${op.nativeLibDir}",
                        "--data-dir=${op.dataDir}"
                    )
                }

                is ValidatedRootOperation.KillDaemonProcess ->
                    listOf("pkill", "-f", "^slamzy_node_daemon")

                is ValidatedRootOperation.ExpandStatusBar ->
                    listOf("cmd", "statusbar", "expand-notifications")

                is ValidatedRootOperation.LaunchHomeOnDisplay -> {
                    require(op.displayId in 0..64) {
                        "Invalid displayId ${op.displayId}"
                    }
                    listOf(
                        "am",
                        "start",
                        "--display",
                        op.displayId.toString(),
                        "-a",
                        "android.intent.action.MAIN",
                        "-c",
                        "android.intent.category.HOME"
                    )
                }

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
                    ValidatedRootOperation.ProbeInterface(parseInterfaceKind(kindRaw))
                }
                "grant_app_permission" -> {
                    val pkg = params["packageName"]
                        ?: throw IllegalArgumentException("Missing 'packageName' param")
                    val perm = params["permission"]
                        ?: throw IllegalArgumentException("Missing 'permission' param")
                    ValidatedRootOperation.GrantAppPermission(pkg, perm)
                }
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
                "set_usb_function" -> {
                    val function = params["function"]
                        ?: throw IllegalArgumentException("Missing 'function' param")
                    ValidatedRootOperation.SetUsbFunction(function)
                }
                "start_daemon_app_process" -> {
                    val apkPath = params["apkPath"]
                        ?: throw IllegalArgumentException("Missing 'apkPath' param")
                    val nativeLibDir = params["nativeLibDir"]
                        ?: throw IllegalArgumentException("Missing 'nativeLibDir' param")
                    val dataDir = params["dataDir"]
                        ?: throw IllegalArgumentException("Missing 'dataDir' param")
                    val use64Bit = params["use64Bit"]?.let { parseBooleanStrict(it, "use64Bit") } ?: true
                    ValidatedRootOperation.StartDaemonAppProcess(apkPath, nativeLibDir, dataDir, use64Bit)
                }
                "kill_daemon_process" -> ValidatedRootOperation.KillDaemonProcess
                "expand_status_bar" -> ValidatedRootOperation.ExpandStatusBar
                "launch_home_on_display" -> {
                    val displayId = params["displayId"]?.toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid or missing 'displayId'")
                    ValidatedRootOperation.LaunchHomeOnDisplay(displayId)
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

    private fun validateSafeToken(value: String, fieldName: String) {
        require(value.isNotEmpty()) { "$fieldName must not be empty" }
        require(!containsShellMetachars(value)) {
            "Shell metacharacters rejected in $fieldName"
        }
        require(!value.contains("..") && !value.any { it.isWhitespace() }) {
            "Traversal or whitespace rejected in $fieldName"
        }
    }

    private fun validateSafePath(path: String, fieldName: String) {
        validateSafeToken(path, fieldName)
        require(path.startsWith("/")) { "$fieldName must be an absolute path: $path" }
    }

    private fun validateSysfsWrite(kind: DeviceInterfaceKind, path: String, value: String) {
        validateSafePath(path, "sysfs path")
        require(!containsShellMetachars(value)) {
            "Shell metacharacters rejected in sysfs value"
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
