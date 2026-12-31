package com.slamzy.portal.node.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.slamzy.portal.core.security.DeviceInterfaceKind
import com.slamzy.portal.core.security.ValidatedRootOperation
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
    val displayControlSupported: Boolean,
    val backlightControlSupported: Boolean,
    val chargingControlSupported: Boolean,
    val notificationsGranted: Boolean,
    val recordAudioGranted: Boolean,
    val overlayGranted: Boolean
) {
    val canStartProjectionSession: Boolean
        get() = notificationsGranted

    val fullRootInputReady: Boolean
        get() = realUid0RootVerified && uinputDeviceAccessible && uinputHelperBinaryPresent

    fun toSummaryText(): String = buildString {
        appendLine("Root Framework : $detectedRootFramework (su=${yesNo(suBinaryPresent)})")
        appendLine("Real uid=0 Exec: ${if (realUid0RootVerified) "PASS ($rootDetails)" else "FAIL ($rootDetails)"}")
        appendLine("/dev/uinput Node: ${if (uinputDeviceAccessible) "ACCESSIBLE" else "UNAVAILABLE"}")
        appendLine("slamzy_uinput  : ${if (uinputHelperBinaryPresent) "FOUND ($uinputHelperPath)" else "MISSING (deploy helper for input)"}")
        appendLine("Display Control: ${if (displayControlSupported) "SUPPORTED (wm size/density)" else "UNAVAILABLE"}")
        appendLine("Backlight Sysfs: ${if (backlightControlSupported) "SUPPORTED" else "UNSUPPORTED"}")
        appendLine("Charging Sysfs : ${if (chargingControlSupported) "SUPPORTED (experimental)" else "UNSUPPORTED"}")
        appendLine("Notifications  : ${if (notificationsGranted) "GRANTED" else "REQUIRED"}")
        appendLine("Record Audio   : ${if (recordAudioGranted) "GRANTED" else "OPTIONAL (for internal audio)"}")
        append("Overlay HUD    : ${if (overlayGranted) "GRANTED" else "OPTIONAL (for floating HUD)"}")
    }

    private fun yesNo(v: Boolean) = if (v) "yes" else "no"
}

interface NodeOnboardingProbe {
    fun hasSuBinary(): Boolean
    fun detectRootFramework(): String
    fun verifyRealUid0(): Pair<Boolean, String>
    fun checkUinputAccess(): Boolean
    fun findUinputHelperPath(): String?
    fun checkDisplayControl(): Boolean
    fun checkBacklightSysfs(): Boolean
    fun checkChargingSysfs(): Boolean
    fun hasNotificationsPermission(): Boolean
    fun hasRecordAudioPermission(): Boolean
    fun hasOverlayPermission(): Boolean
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
        val candidates = listOf(
            File(context.filesDir, "slamzy_uinput").absolutePath,
            "/data/local/tmp/slamzy_uinput",
            "/system/bin/slamzy_uinput",
            "/vendor/bin/slamzy_uinput"
        )
        return candidates.firstOrNull { path ->
            val file = File(path)
            file.exists() && file.isFile
        }
    }

    override fun checkDisplayControl(): Boolean {
        return rootManager.executeValidated(ValidatedRootOperation.QueryDisplayConfig).isSuccess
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
            candidate.substringAfterLast('/') in entries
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

    override fun hasOverlayPermission(): Boolean {
        return Settings.canDrawOverlays(context)
    }
}

/**
 * Decoupled onboarding checker evaluating each capability independently:
 * - real uid=0 root execution (never satisfied by su binary existence alone)
 * - /dev/uinput node access
 * - slamzy_uinput helper binary presence
 * - display / backlight / charging interfaces
 * - Android runtime & special permissions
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
        val displayOk = probe.checkDisplayControl()
        val backlightOk = probe.checkBacklightSysfs()
        val chargingOk = probe.checkChargingSysfs()
        val notifOk = probe.hasNotificationsPermission()
        val audioOk = probe.hasRecordAudioPermission()
        val overlayOk = probe.hasOverlayPermission()

        return NodeOnboardingReport(
            suBinaryPresent = suPresent,
            detectedRootFramework = framework,
            realUid0RootVerified = uid0Ok,
            rootDetails = uid0Details,
            uinputDeviceAccessible = uinputAccess,
            uinputHelperBinaryPresent = helperPath != null,
            uinputHelperPath = helperPath,
            displayControlSupported = displayOk,
            backlightControlSupported = backlightOk,
            chargingControlSupported = chargingOk,
            notificationsGranted = notifOk,
            recordAudioGranted = audioOk,
            overlayGranted = overlayOk
        )
    }
}
