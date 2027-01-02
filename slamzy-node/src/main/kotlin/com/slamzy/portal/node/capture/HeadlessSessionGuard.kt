package com.slamzy.portal.node.capture

import com.slamzy.portal.core.session.SessionRestoreModel
import java.util.concurrent.atomic.AtomicReference

enum class HeadlessCaptureState {
    IDLE,
    ACTIVE,
    RELEASED
}

/**
 * Enforces single-active-session semantics and idempotent cleanup for the headless
 * `uid=0` display capture pipeline (zero MediaProjection consent tokens).
 */
class HeadlessSessionGuard(
    private val restoreModel: SessionRestoreModel
) {
    private val stateRef = AtomicReference(HeadlessCaptureState.IDLE)
    private var releaseCallback: (() -> Unit)? = null

    val state: HeadlessCaptureState
        get() = stateRef.get()

    @Synchronized
    fun beginSession(onRelease: () -> Unit = {}): Result<Unit> {
        if (stateRef.get() == HeadlessCaptureState.ACTIVE) {
            return Result.failure(IllegalStateException("Headless capture session already active"))
        }
        releaseCallback = onRelease
        stateRef.set(HeadlessCaptureState.ACTIVE)
        restoreModel.markCapturerActive(true)
        return Result.success(Unit)
    }

    @Synchronized
    fun releaseAll() {
        val prev = stateRef.getAndSet(HeadlessCaptureState.RELEASED)
        if (prev == HeadlessCaptureState.RELEASED && releaseCallback == null) {
            restoreModel.markCapturerActive(false)
            return
        }
        val cb = releaseCallback
        releaseCallback = null
        runCatching { cb?.invoke() }
        restoreModel.markCapturerActive(false)
    }

    @Synchronized
    fun resetForNextSession() {
        if (stateRef.get() != HeadlessCaptureState.ACTIVE) {
            releaseCallback = null
            stateRef.set(HeadlessCaptureState.IDLE)
            restoreModel.markCapturerActive(false)
        }
    }
}
