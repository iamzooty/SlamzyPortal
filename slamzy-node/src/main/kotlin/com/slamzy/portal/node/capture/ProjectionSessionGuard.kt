package com.slamzy.portal.node.capture

import com.slamzy.portal.core.session.SessionRestoreModel
import java.util.Collections

enum class ProjectionState {
    IDLE,
    ACTIVE,
    STOPPED_BY_SYSTEM,
    RELEASED
}

/**
 * Pure Kotlin state guard enforcing:
 * 1. Fresh MediaProjection consent per session (zero token/Intent caching or reuse).
 * 2. MediaProjection.Callback.onStop() tracking and idempotent cleanup.
 * 3. Deterministic VirtualDisplay + MediaProjection release.
 */
class ProjectionSessionGuard(
    private val restoreModel: SessionRestoreModel? = null
) {
    private val lock = Any()
    private val consumedConsentTokens: MutableSet<String> = Collections.synchronizedSet(HashSet())

    @Volatile
    var state: ProjectionState = ProjectionState.IDLE
        private set

    @Volatile
    var callbackRegisteredBeforeVirtualDisplay: Boolean = false
        private set

    @Volatile
    var virtualDisplayCreated: Boolean = false
        private set

    @Volatile
    var foregroundStartedBeforeGetProjection: Boolean = false
        private set

    private var activeTokenId: String? = null
    private var releaseAction: (() -> Unit)? = null
    private var onSystemStopAction: (() -> Unit)? = null

    fun markForegroundStarted() {
        synchronized(lock) {
            foregroundStartedBeforeGetProjection = true
        }
    }

    fun beginSession(
        consentTokenId: String,
        onRelease: () -> Unit = {},
        onSystemStop: () -> Unit = {}
    ): Result<Unit> {
        synchronized(lock) {
            if (!foregroundStartedBeforeGetProjection) {
                return Result.failure(
                    IllegalStateException(
                        "startForeground(FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) must precede getMediaProjection"
                    )
                )
            }
            if (consentTokenId.isBlank()) {
                return Result.failure(IllegalArgumentException("MediaProjection consent token must not be blank"))
            }
            if (state == ProjectionState.ACTIVE) {
                return Result.failure(IllegalStateException("MediaProjection session already active"))
            }
            if (consumedConsentTokens.contains(consentTokenId)) {
                return Result.failure(
                    SecurityException("MediaProjection consent token reuse is forbidden; request fresh user consent")
                )
            }
            consumedConsentTokens.add(consentTokenId)
            activeTokenId = consentTokenId
            releaseAction = onRelease
            onSystemStopAction = onSystemStop
            callbackRegisteredBeforeVirtualDisplay = false
            virtualDisplayCreated = false
            state = ProjectionState.ACTIVE
            restoreModel?.markMediaProjectionActive(true)
            return Result.success(Unit)
        }
    }

    fun markCallbackRegistered() {
        synchronized(lock) {
            callbackRegisteredBeforeVirtualDisplay = true
        }
    }

    fun markVirtualDisplayCreated(): Result<Unit> {
        synchronized(lock) {
            if (state != ProjectionState.ACTIVE) {
                return Result.failure(IllegalStateException("Cannot create VirtualDisplay when session is $state"))
            }
            if (!callbackRegisteredBeforeVirtualDisplay) {
                return Result.failure(
                    IllegalStateException("MediaProjection.Callback must be registered before createVirtualDisplay()")
                )
            }
            virtualDisplayCreated = true
            return Result.success(Unit)
        }
    }

    fun onProjectionStoppedBySystem() {
        val stopCb: (() -> Unit)?
        synchronized(lock) {
            if (state != ProjectionState.ACTIVE) return
            state = ProjectionState.STOPPED_BY_SYSTEM
            stopCb = onSystemStopAction
        }
        releaseAll()
        stopCb?.invoke()
    }

    fun releaseAll() {
        val releaseCb: (() -> Unit)?
        synchronized(lock) {
            if (state == ProjectionState.RELEASED || state == ProjectionState.IDLE) {
                restoreModel?.markMediaProjectionActive(false)
                return
            }
            releaseCb = releaseAction
            releaseAction = null
            onSystemStopAction = null
            virtualDisplayCreated = false
            callbackRegisteredBeforeVirtualDisplay = false
            foregroundStartedBeforeGetProjection = false
            activeTokenId = null
            state = ProjectionState.RELEASED
            restoreModel?.markMediaProjectionActive(false)
        }
        runCatching { releaseCb?.invoke() }
    }

    fun resetForNextConsent() {
        synchronized(lock) {
            if (state == ProjectionState.ACTIVE) {
                releaseAll()
            }
            state = ProjectionState.IDLE
        }
    }

    fun consumedTokenCount(): Int = consumedConsentTokens.size
}
