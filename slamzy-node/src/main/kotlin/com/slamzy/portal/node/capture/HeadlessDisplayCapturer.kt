package com.slamzy.portal.node.capture

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import android.view.Surface
import com.slamzy.portal.core.display.CaptureMode
import kotlin.math.roundToInt

data class NodeDisplayMetrics(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val physicalRefreshRateHz: Int,
    val rotation: Int
)

/**
 * Headless display capturer running inside `uid=0` `SlamzyDaemonMain`.
 *
 * - Primary ([CaptureMode.MIRROR]): `SurfaceControl.createDisplay("slamzy-mirror", true)` mirroring
 *   layerStack 0 onto the encoder `InputSurface` (zero MediaProjection, zero `wm size` mutation).
 * - Secondary ([CaptureMode.VIRTUAL_DISPLAY]): `DisplayManager` / `DisplayManagerGlobal` virtual display.
 * - Watches `DisplayManager.DisplayListener` for mid-session rotation / dimension changes.
 */
class HeadlessDisplayCapturer(
    private val context: Context?,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
    private val onDisplayChanged: (NodeDisplayMetrics) -> Unit = {}
) {
    private var surfaceControlDisplayToken: IBinder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var displayListenerRegistered = false
    private var lastKnownMetrics: NodeDisplayMetrics? = null
    private var currentCaptureMode: CaptureMode = CaptureMode.MIRROR

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val updated = queryDisplayMetrics()
            val prev = lastKnownMetrics
            if (prev == null ||
                prev.widthPx != updated.widthPx ||
                prev.heightPx != updated.heightPx ||
                prev.rotation != updated.rotation
            ) {
                lastKnownMetrics = updated
                onDisplayChanged(updated)
            }
        }
    }

    fun startDisplayListener() {
        if (displayListenerRegistered) return
        val dm = context?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        lastKnownMetrics = queryDisplayMetrics()
        runCatching {
            dm.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
        }
    }

    fun stopDisplayListener() {
        if (!displayListenerRegistered) return
        val dm = context?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        if (dm != null) {
            runCatching { dm.unregisterDisplayListener(displayListener) }
        }
        displayListenerRegistered = false
    }

    fun queryDisplayMetrics(): NodeDisplayMetrics {
        // Prefer DisplayManagerGlobal.getDisplayInfo(0) as it reflects current logical rotation & density
        val dmgInfo = runCatching {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getMethod("getInstance").invoke(null)
            val info = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(dmg, Display.DEFAULT_DISPLAY)
            if (info != null) {
                val cls = info.javaClass
                val lw = cls.getField("logicalWidth").getInt(info)
                val lh = cls.getField("logicalHeight").getInt(info)
                val dpi = cls.getField("logicalDensityDpi").getInt(info)
                val rot = cls.getField("rotation").getInt(info)
                val refresh = runCatching {
                    val mode = cls.getMethod("getMode").invoke(info)
                    val rr = mode?.javaClass?.getMethod("getRefreshRate")?.invoke(mode) as? Float
                    rr?.roundToInt() ?: 60
                }.getOrDefault(60)
                if (lw > 0 && lh > 0) {
                    NodeDisplayMetrics(
                        widthPx = lw,
                        heightPx = lh,
                        densityDpi = dpi.coerceAtLeast(160),
                        physicalRefreshRateHz = refresh.coerceAtLeast(30),
                        rotation = rot
                    )
                } else null
            } else null
        }.getOrNull()

        if (dmgInfo != null) {
            return dmgInfo
        }

        val dm = context?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val point = android.graphics.Point()
            @Suppress("DEPRECATION")
            display.getRealSize(point)
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            val refresh = runCatching { display.mode.refreshRate.roundToInt() }.getOrDefault(60)
            if (point.x > 0 && point.y > 0) {
                return NodeDisplayMetrics(
                    widthPx = point.x,
                    heightPx = point.y,
                    densityDpi = metrics.densityDpi.coerceAtLeast(160),
                    physicalRefreshRateHz = refresh.coerceAtLeast(30),
                    rotation = display.rotation
                )
            }
        }

        return NodeDisplayMetrics(
            widthPx = 720,
            heightPx = 1612,
            densityDpi = 320,
            physicalRefreshRateHz = 90,
            rotation = Surface.ROTATION_0
        )
    }

    fun startCapture(
        mode: CaptureMode,
        surface: Surface,
        streamWidth: Int,
        streamHeight: Int
    ): Result<CaptureMode> {
        stopCapture()
        currentCaptureMode = mode
        val metrics = queryDisplayMetrics()
        lastKnownMetrics = metrics

        if (mode == CaptureMode.MIRROR) {
            val scRes = startSurfaceControlMirror(
                surface = surface,
                sourceWidth = metrics.widthPx,
                sourceHeight = metrics.heightPx,
                streamWidth = streamWidth,
                streamHeight = streamHeight
            )
            if (scRes.isSuccess) {
                return Result.success(CaptureMode.MIRROR)
            }
        }

        val vdRes = startVirtualDisplay(
            mode = mode,
            surface = surface,
            width = streamWidth,
            height = streamHeight,
            densityDpi = metrics.densityDpi
        )
        return if (vdRes.isSuccess) {
            Result.success(mode)
        } else {
            Result.failure(vdRes.exceptionOrNull() ?: IllegalStateException("Failed to start headless display capture"))
        }
    }

    fun updateSurfaceAndProjection(
        surface: Surface,
        streamWidth: Int,
        streamHeight: Int
    ): Boolean {
        val metrics = queryDisplayMetrics()
        lastKnownMetrics = metrics

        val token = surfaceControlDisplayToken
        if (token != null) {
            return runCatching {
                applySurfaceControlState(
                    token = token,
                    surface = surface,
                    sourceWidth = metrics.widthPx,
                    sourceHeight = metrics.heightPx,
                    streamWidth = streamWidth,
                    streamHeight = streamHeight
                )
            }.isSuccess
        }

        val vd = virtualDisplay
        if (vd != null) {
            return runCatching {
                vd.resize(streamWidth, streamHeight, metrics.densityDpi)
                vd.setSurface(surface)
            }.isSuccess
        }
        return false
    }

    fun detachSurface() {
        val token = surfaceControlDisplayToken
        if (token != null) {
            runCatching {
                val scClass = Class.forName("android.view.SurfaceControl")
                scClass.getMethod("openTransaction").invoke(null)
                try {
                    scClass.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
                        .invoke(null, token, null)
                } finally {
                    scClass.getMethod("closeTransaction").invoke(null)
                }
            }
        }
        runCatching { virtualDisplay?.setSurface(null) }
    }

    fun stopCapture() {
        val token = surfaceControlDisplayToken
        surfaceControlDisplayToken = null
        if (token != null) {
            runCatching {
                val scClass = Class.forName("android.view.SurfaceControl")
                scClass.getMethod("openTransaction").invoke(null)
                try {
                    scClass.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
                        .invoke(null, token, null)
                } finally {
                    scClass.getMethod("closeTransaction").invoke(null)
                }
                scClass.getMethod("destroyDisplay", IBinder::class.java).invoke(null, token)
            }
        }
        val vd = virtualDisplay
        virtualDisplay = null
        if (vd != null) {
            runCatching {
                vd.setSurface(null)
                vd.release()
            }
        }
    }

    private fun startSurfaceControlMirror(
        surface: Surface,
        sourceWidth: Int,
        sourceHeight: Int,
        streamWidth: Int,
        streamHeight: Int
    ): Result<Unit> = runCatching {
        val scClass = Class.forName("android.view.SurfaceControl")
        val createDisplay = scClass.getMethod(
            "createDisplay",
            String::class.java,
            Boolean::class.javaPrimitiveType
        )
        val token = createDisplay.invoke(null, "slamzy-mirror", true) as? IBinder
            ?: throw IllegalStateException("SurfaceControl.createDisplay returned null")

        try {
            applySurfaceControlState(
                token = token,
                surface = surface,
                sourceWidth = sourceWidth,
                sourceHeight = sourceHeight,
                streamWidth = streamWidth,
                streamHeight = streamHeight
            )
            surfaceControlDisplayToken = token
        } catch (t: Throwable) {
            runCatching { scClass.getMethod("destroyDisplay", IBinder::class.java).invoke(null, token) }
            throw t
        }
    }

    private fun applySurfaceControlState(
        token: IBinder,
        surface: Surface,
        sourceWidth: Int,
        sourceHeight: Int,
        streamWidth: Int,
        streamHeight: Int
    ) {
        val scClass = Class.forName("android.view.SurfaceControl")
        val openTx = scClass.getMethod("openTransaction")
        val closeTx = scClass.getMethod("closeTransaction")
        val setSurface = scClass.getMethod("setDisplaySurface", IBinder::class.java, Surface::class.java)
        val setLayerStack = scClass.getMethod("setDisplayLayerStack", IBinder::class.java, Int::class.javaPrimitiveType)
        val setProjection = scClass.getMethod(
            "setDisplayProjection",
            IBinder::class.java,
            Int::class.javaPrimitiveType,
            Rect::class.java,
            Rect::class.java
        )

        val layerStackRect = Rect(0, 0, sourceWidth, sourceHeight)
        val displayRect = Rect(0, 0, streamWidth, streamHeight)

        openTx.invoke(null)
        try {
            setSurface.invoke(null, token, surface)
            setProjection.invoke(null, token, 0, layerStackRect, displayRect)
            setLayerStack.invoke(null, token, 0)
        } finally {
            closeTx.invoke(null)
        }
    }

    private fun startVirtualDisplay(
        mode: CaptureMode,
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int
    ): Result<Unit> = runCatching {
        val dm = context?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            ?: throw IllegalStateException("DisplayManager unavailable")
        val flags = if (mode == CaptureMode.MIRROR) {
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        } else {
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        }
        val vd = dm.createVirtualDisplay(
            "SlamzyPortalVirtualDisplay",
            width,
            height,
            densityDpi,
            surface,
            flags
        ) ?: throw IllegalStateException("DisplayManager.createVirtualDisplay returned null")
        virtualDisplay = vd
    }
}
