package com.slamzy.portal.node.root

import com.slamzy.portal.core.display.DisplayNegotiationResult
import com.slamzy.portal.core.security.ValidatedRootOperation
import com.slamzy.portal.core.session.SessionRestoreModel

data class DisplayBaseline(
    val physicalSize: String?,
    val overrideSize: String?,
    val physicalDensity: Int?,
    val overrideDensity: Int?
)

class DisplayController(
    private val rootManager: RootManager,
    private val restoreModel: SessionRestoreModel
) {
    private var baseline: DisplayBaseline? = null
    private var sizeModified: Boolean = false
    private var densityModified: Boolean = false

    fun queryCurrentBaseline(): DisplayBaseline? {
        val sizeResult = rootManager.executeValidated(ValidatedRootOperation.QueryDisplayConfig)
        val densityResult = rootManager.executeValidated(ValidatedRootOperation.QueryDisplayDensity)
        if (sizeResult.isFailure && densityResult.isFailure) return null
        val combinedStdout = buildString {
            sizeResult.getOrNull()?.stdout?.let { appendLine(it) }
            densityResult.getOrNull()?.stdout?.let { appendLine(it) }
        }
        val parsed = parseWmOutput(combinedStdout)
        baseline = parsed
        return parsed
    }

    fun applyNegotiatedScaling(negotiation: DisplayNegotiationResult): Result<Unit> {
        if (!negotiation.applyNodeScaling) {
            return Result.success(Unit)
        }
        if (baseline == null) {
            queryCurrentBaseline()
        }

        val targetW = negotiation.nodeTargetWidth
        val targetH = negotiation.nodeTargetHeight
        if (targetW != null && targetH != null) {
            val sizeRes = rootManager.executeValidated(ValidatedRootOperation.SetDisplaySize(targetW, targetH))
            if (sizeRes.isFailure) {
                return Result.failure(sizeRes.exceptionOrNull() ?: IllegalStateException("wm size failed"))
            }
            sizeModified = true
        }

        val targetDpi = negotiation.nodeTargetDensityDpi
        if (targetDpi != null) {
            val densityRes = rootManager.executeValidated(ValidatedRootOperation.SetDisplayDensity(targetDpi))
            if (densityRes.isFailure) {
                restoreSizeOnly()
                return Result.failure(densityRes.exceptionOrNull() ?: IllegalStateException("wm density failed"))
            }
            densityModified = true
        }

        restoreModel.markDisplayModified(sizeModified = sizeModified, densityModified = densityModified)
        return Result.success(Unit)
    }

    fun restoreSizeOnly(): Result<Unit> {
        if (!sizeModified) return Result.success(Unit)
        val origOverride = baseline?.overrideSize
        val op = if (origOverride != null) {
            val parts = origOverride.split("x")
            val w = parts.getOrNull(0)?.toIntOrNull()
            val h = parts.getOrNull(1)?.toIntOrNull()
            if (w != null && h != null) {
                ValidatedRootOperation.SetDisplaySize(w, h)
            } else {
                ValidatedRootOperation.ResetDisplaySize
            }
        } else {
            ValidatedRootOperation.ResetDisplaySize
        }
        val res = rootManager.executeValidated(op)
        if (res.isSuccess) {
            sizeModified = false
        }
        return res.map { }
    }

    fun restoreDensityOnly(): Result<Unit> {
        if (!densityModified) return Result.success(Unit)
        val origDensity = baseline?.overrideDensity
        val op = if (origDensity != null) {
            ValidatedRootOperation.SetDisplayDensity(origDensity)
        } else {
            ValidatedRootOperation.ResetDisplayDensity
        }
        val res = rootManager.executeValidated(op)
        if (res.isSuccess) {
            densityModified = false
        }
        return res.map { }
    }

    fun restoreAll(): Result<Unit> {
        val r1 = restoreSizeOnly()
        val r2 = restoreDensityOnly()
        return if (r1.isFailure) r1 else r2
    }

    companion object {
        private val PHYSICAL_SIZE_REGEX = Regex("""Physical size:\s*(\d+x\d+)""")
        private val OVERRIDE_SIZE_REGEX = Regex("""Override size:\s*(\d+x\d+)""")
        private val PHYSICAL_DENSITY_REGEX = Regex("""Physical density:\s*(\d+)""")
        private val OVERRIDE_DENSITY_REGEX = Regex("""Override density:\s*(\d+)""")

        fun parseWmOutput(stdout: String): DisplayBaseline {
            return DisplayBaseline(
                physicalSize = PHYSICAL_SIZE_REGEX.find(stdout)?.groupValues?.getOrNull(1),
                overrideSize = OVERRIDE_SIZE_REGEX.find(stdout)?.groupValues?.getOrNull(1),
                physicalDensity = PHYSICAL_DENSITY_REGEX.find(stdout)?.groupValues?.getOrNull(1)?.toIntOrNull(),
                overrideDensity = OVERRIDE_DENSITY_REGEX.find(stdout)?.groupValues?.getOrNull(1)?.toIntOrNull()
            )
        }
    }
}
