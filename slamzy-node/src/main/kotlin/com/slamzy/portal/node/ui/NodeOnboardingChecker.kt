package com.slamzy.portal.node.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.slamzy.portal.core.security.DeviceInterfaceKind
import com.slamzy.portal.node.capture.VideoEncoderPipeline
import com.slamzy.portal.node.root.DeviceController
import com.slamzy.portal.node.root.RootManager
import java.io.File

data class NodeOnboardingReport(
    val suBinaryPresent: Boolean,
    val detectedRootFramework: String,
    val realUid0RootVerified: Boolean,
    val rootDetails: String,
    val uinputDeviceAccessible: Boolean,
    val uinputHelperBinaryPresent: Boolean,
    val uinputHelperPath: String?,
    val backlightControlSupported: Boolean,
    val chargingControlSupported: Boolean,
    val notificationsGranted: Boolean,
    val recordAudioGranted: Boolean,
    val hardwareEncodersSummary: String = "Probing..."
) {
    val headlessNodeReady: Boolean
        get() = realUid0RootVerified && notificationsGranted

    val fullRootInputReady: Boolean
        get() = realUid0RootVerified && uinputDeviceAccessible && uinputHelperBinaryPresent

    fun toSummaryText(): String = buildString {
        appendLine("Root Framework : $detectedRootFramework (su=${yesNo(suBinaryPresent)})")
        appendLine("Real uid=0 Exec: ${if (realUid0RootVerified) "PASS ($rootDetails)" else "FAIL ($rootDetails)"}")
        appendLine("/dev/uinput Node: ${if (uinputDeviceAccessible) "ACCESSIBLE" else "UNAVAILABLE (InputManagerGlobal fallback)"}")
        appendLine("uinput Binary  : ${if (uinputHelperBinaryPresent) "FOUND ($uinputHelperPath)" else "MISSING"}")
        appendLine("Backlight Sysfs: ${if (backlightControlSupported) "SUPPORTED" else "SurfaceControl fallback"}")
        appendLine("Charging Sysfs : ${if (chargingControlSupported) "SUPPORTED" else "dumpsys battery fallback"}")
        appendLine("Notifications  : ${if (notificationsGranted) "GRANTED" else "AUTO-GRANTING VIA ROOT"}")
        appendLine("Record Audio   : ${if (recordAudioGranted) "GRANTED" else "OPTIONAL (REMOTE_SUBMIX)"}")
        append("Encoders       : $hardwareEncodersSummary")
    }

    private fun yesNo(v: Boolean) = if (v) "yes" else "no"
}

interface NodeOnboardingProbe {
    fun hasSuBinary(): Boolean
    fun detectRootFramework(): String
    fun verifyRealUid0(): Pair<Boolean, String>
    fun checkUinputAccess(): Boolean
    fun findUinputHelperPath(): String?
    fun checkBacklightSysfs(): Boolean
    fun checkChargingSysfs(): Boolean
    fun hasNotificationsPermission(): Boolean
    fun hasRecordAudioPermission(): Boolean
    fun probeEncodersSummary(): String
}

class AndroidNodeOnboardingProbe(
    private val context: Context,
    private val rootManager: RootManager
) : NodeOnboardingProbe {

    override fun hasSuBinary(): Boolean = rootManager.findSuBinary() != null

    override fun detectRootFramework(): String = rootManager.detectRootFramework()

    override fun verifyRealUid0(): Pair<Boolean, String> {
        val status = rootManager.verifyRootExecution()
        return status.realUid0Verified to status.details
    }

    override fun checkUinputAccess(): Boolean {
        return File("/dev/uinput").exists() || rootManager.checkUinputNode().isSuccess
    }

    override fun findUinputHelperPath(): String? {
        val nativeDir = context.applicationInfo?.nativeLibraryDir
        val candidates = buildList {
            if (!nativeDir.isNullOrBlank()) {
                add(File(nativeDir, "libslamzy_uinput.so").absolutePath)
            }
            add(File(context.filesDir, "slamzy_uinput").absolutePath)
            add("/data/local/tmp/slamzy_uinput")
            add("/system/bin/slamzy_uinput")
            add("/vendor/bin/slamzy_uinput")
        }
        return candidates.firstOrNull { path ->
            val file = File(path)
            file.exists() && file.isFile
        }
    }

    override fun checkBacklightSysfs(): Boolean {
        if (DeviceController.BACKLIGHT_CANDIDATES.any { File(it).exists() }) {
            return true
        }
        val entries = rootManager.probeInterface(DeviceInterfaceKind.BACKLIGHT)
            .getOrNull()?.stdout?.split(Regex("\\s+"))?.toSet().orEmpty()
        return DeviceController.BACKLIGHT_CANDIDATES.any { candidate ->
            val prefix = "/sys/class/backlight/"
            candidate.startsWith(prefix) && candidate.removePrefix(prefix).substringBefore('/') in entries
        }
    }

    override fun checkChargingSysfs(): Boolean {
        if (DeviceController.CHARGING_CANDIDATES.any { File(it).exists() }) {
            return true
        }
        val entries = rootManager.probeInterface(DeviceInterfaceKind.CHARGING_CONTROL)
            .getOrNull()?.stdout?.split(Regex("\\s+"))?.toSet().orEmpty()
        return DeviceController.CHARGING_CANDIDATES.any { candidate ->
            val afterPrefix = candidate.removePrefix("/sys/class/power_supply/")
            afterPrefix.substringBefore('/') in entries
        }
    }

    override fun hasNotificationsPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    override fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    override fun probeEncodersSummary(): String {
        return VideoEncoderPipeline.describeAvailableEncoders().replace("\n", " | ")
    }
}

/**
 * Passive capability & onboarding checker evaluating headless readiness:
 * - real `uid=0` root execution (never satisfied by `su` binary presence alone)
 * - `/dev/uinput` node access
 * - bundled `libslamzy_uinput.so` / helper binary presence
 * - hardware MediaTek encoders, backlight/charging sysfs, and permissions
 */
class NodeOnboardingChecker(
    private val probe: NodeOnboardingProbe
) {
    fun runChecks(): NodeOnboardingReport {
        val suPresent = probe.hasSuBinary()
        val framework = probe.detectRootFramework()
        val (uid0Ok, uid0Details) = probe.verifyRealUid0()
        val uinputAccess = probe.checkUinputAccess()
        val helperPath = probe.findUinputHelperPath()
        val backlightOk = probe.checkBacklightSysfs()
        val chargingOk = probe.checkChargingSysfs()
        val notifOk = probe.hasNotificationsPermission()
        val audioOk = probe.hasRecordAudioPermission()
        val encoders = probe.probeEncodersSummary()

        return NodeOnboardingReport(
            suBinaryPresent = suPresent,
            detectedRootFramework = framework,
            realUid0RootVerified = uid0Ok,
            rootDetails = uid0Details,
            uinputDeviceAccessible = uinputAccess,
            uinputHelperBinaryPresent = helperPath != null,
            uinputHelperPath = helperPath,
            backlightControlSupported = backlightOk,
            chargingControlSupported = chargingOk,
            notificationsGranted = notifOk,
            recordAudioGranted = audioOk,
            hardwareEncodersSummary = encoders
        )
    }
}
