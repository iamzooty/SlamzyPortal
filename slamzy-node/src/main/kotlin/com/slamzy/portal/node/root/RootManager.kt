package com.slamzy.portal.node.root

import com.slamzy.portal.core.security.DeviceInterfaceKind
import com.slamzy.portal.core.security.RootCommandAllowlist
import com.slamzy.portal.core.security.RootCommandSpec
import com.slamzy.portal.core.security.ValidatedRootOperation
import java.io.File
import java.util.concurrent.TimeUnit

data class RootCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
) {
    val isSuccess: Boolean get() = exitCode == 0
}

data class RootVerificationStatus(
    val suBinaryFound: Boolean,
    val detectedFramework: String,
    val realUid0Verified: Boolean,
    val details: String
)

interface RootExecutor {
    fun execute(spec: RootCommandSpec, timeoutMs: Long = 5_000L): RootCommandResult
    fun findSuBinary(): String?
    fun detectRootFramework(): String
}

class ProcessRootExecutor(
    private val suCandidatePaths: List<String> = DEFAULT_SU_PATHS,
    private val runningAsRoot: Boolean = false
) : RootExecutor {

    override fun findSuBinary(): String? {
        for (path in suCandidatePaths) {
            val file = File(path)
            if (file.exists() && file.canExecute()) {
                return path
            }
        }
        return null
    }

    override fun detectRootFramework(): String {
        return when {
            File("/data/adb/ksu").exists() || File("/data/adb/ksud").exists() -> "KernelSU"
            File("/data/adb/apatch").exists() || File("/data/adb/apd").exists() -> "APatch"
            File("/data/adb/magisk").exists() ||
                File("/sbin/magisk").exists() ||
                File("/debug_ramdisk/magisk").exists() -> "Magisk"
            findSuBinary() != null -> "Generic su"
            runningAsRoot -> "Direct uid=0"
            else -> "None detected"
        }
    }

    override fun execute(spec: RootCommandSpec, timeoutMs: Long): RootCommandResult {
        if (spec.argv.isEmpty()) {
            return RootCommandResult(-1, "", "Empty command argv rejected")
        }
        val process = try {
            if (runningAsRoot) {
                ProcessBuilder(spec.argv).start()
            } else {
                val joinedArgv = joinValidatedArgv(spec.argv)
                val suExecutable = findSuBinary() ?: "su"
                ProcessBuilder(suExecutable, "-c", joinedArgv).start()
            }
        } catch (e: Exception) {
            return RootCommandResult(-1, "", "Failed to spawn root command: ${e.message}")
        }

        return try {
            val stdin = spec.stdinInput
            if (stdin != null) {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(stdin)
                    if (!stdin.endsWith("\n")) {
                        writer.newLine()
                    }
                    writer.flush()
                }
            } else {
                process.outputStream.close()
            }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return RootCommandResult(-1, "", "Root command timed out after ${timeoutMs}ms")
            }

            val stdout = process.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
            val stderr = process.errorStream.bufferedReader(Charsets.UTF_8).readText().trim()
            RootCommandResult(process.exitValue(), stdout, stderr)
        } catch (e: Exception) {
            process.destroyForcibly()
            RootCommandResult(-1, "", "Root command execution error: ${e.message}")
        }
    }

    companion object {
        val DEFAULT_SU_PATHS = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/vendor/bin/su",
            "/su/bin/su"
        )

        private val FORBIDDEN_SHELL_CHARS = Regex("[;|&$`><\\n\\r]")

        fun joinValidatedArgv(argv: List<String>): String {
            require(argv.isNotEmpty()) { "argv must not be empty" }
            return argv.joinToString(" ") { token ->
                require(!FORBIDDEN_SHELL_CHARS.containsMatchIn(token)) {
                    "Forbidden shell metacharacter in validated argv token"
                }
                if (token.any { it.isWhitespace() || it == '\'' || it == '"' }) {
                    "'" + token.replace("'", "'\\''") + "'"
                } else {
                    token
                }
            }
        }
    }
}

/**
 * Centralized Root Controller entry point.
 *
 * Accepts ONLY [ValidatedRootOperation] or allowlisted named operations gated by
 * [RootCommandAllowlist] and an authenticated session flag. Never exposes arbitrary shell execution
 * and never runs `wm size` or `wm density`.
 */
class RootManager(
    private val executor: RootExecutor = ProcessRootExecutor()
) {
    fun executeValidated(op: ValidatedRootOperation, timeoutMs: Long = 5_000L): Result<RootCommandResult> {
        val specResult = RootCommandAllowlist.buildCommandSpec(op)
        if (specResult.isFailure) {
            return Result.failure(specResult.exceptionOrNull() ?: IllegalArgumentException("Allowlist rejected operation"))
        }
        val spec = specResult.getOrThrow()
        val result = executor.execute(spec, timeoutMs)
        return if (result.isSuccess) {
            Result.success(result)
        } else {
            Result.failure(IllegalStateException("Root command failed (${result.exitCode}): ${result.stderr}"))
        }
    }

    fun executeNamedOperation(
        opName: String,
        params: Map<String, String>,
        authenticated: Boolean,
        timeoutMs: Long = 5_000L
    ): Result<RootCommandResult> {
        val parsed = RootCommandAllowlist.parseAndValidateNamedOperation(opName, params, authenticated)
        if (parsed.isFailure) {
            return Result.failure(parsed.exceptionOrNull() ?: SecurityException("Operation rejected"))
        }
        return executeValidated(parsed.getOrThrow(), timeoutMs)
    }

    fun verifyRootExecution(): RootVerificationStatus {
        val suPath = executor.findSuBinary()
        val framework = executor.detectRootFramework()
        // Allow up to 20s for interactive Magisk/KernelSU superuser grant prompt on first launch
        val idResult = executeValidated(ValidatedRootOperation.VerifyRootIdentity, timeoutMs = 20_000L)
        if (idResult.isFailure) {
            return RootVerificationStatus(
                suBinaryFound = suPath != null,
                detectedFramework = framework,
                realUid0Verified = false,
                details = idResult.exceptionOrNull()?.message ?: "Root verification failed"
            )
        }
        val stdout = idResult.getOrThrow().stdout
        val isUid0 = stdout == "0" || stdout.contains("uid=0(") || stdout.split(Regex("\\s+")).contains("0")
        return RootVerificationStatus(
            suBinaryFound = suPath != null,
            detectedFramework = framework,
            realUid0Verified = isUid0,
            details = if (isUid0) "uid=0 verified ($framework): $stdout" else "Non-root id output: $stdout"
        )
    }

    fun probeInterface(kind: DeviceInterfaceKind): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.ProbeInterface(kind))
    }

    fun checkUinputNode(): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.CheckUinputNode)
    }

    fun grantPermission(packageName: String, permission: String): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.GrantAppPermission(packageName, permission))
    }

    fun setUsbFunction(function: String): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.SetUsbFunction(function))
    }

    fun setChargingEnabled(enabled: Boolean): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.SetChargingEnabled(enabled))
    }

    fun setScreenBlank(blanked: Boolean): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.SetScreenBlank(blanked))
    }

    fun killDaemonProcess(): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.KillDaemonProcess)
    }

    fun expandNotifications(): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.ExpandStatusBar)
    }

    fun launchHomeOnDisplay(displayId: Int): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.LaunchHomeOnDisplay(displayId))
    }

    fun buildStartDaemonSpec(
        apkPath: String,
        nativeLibDir: String,
        dataDir: String,
        use64Bit: Boolean = true
    ): Result<RootCommandSpec> {
        return RootCommandAllowlist.buildCommandSpec(
            ValidatedRootOperation.StartDaemonAppProcess(apkPath, nativeLibDir, dataDir, use64Bit)
        )
    }

    fun writeAllowlistedSysfs(kind: DeviceInterfaceKind, path: String, value: String): Result<RootCommandResult> {
        return executeValidated(ValidatedRootOperation.WriteSysfsControl(kind, path, value))
    }

    fun findSuBinary(): String? = executor.findSuBinary()

    fun detectRootFramework(): String = executor.detectRootFramework()
}
