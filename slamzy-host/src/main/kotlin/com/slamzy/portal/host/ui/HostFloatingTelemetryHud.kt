package com.slamzy.portal.host.ui

import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.slamzy.portal.core.session.TelemetrySnapshot
import com.slamzy.portal.host.R
import java.util.Locale

class HostFloatingTelemetryHud(
    private val context: Context,
    private val onDisconnectClick: () -> Unit
) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var hudView: View? = null
    private var metricsText: TextView? = null

    val isShowing: Boolean
        get() = hudView != null

    fun show(): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            return false
        }
        if (hudView != null) {
            return true
        }

        val view = LayoutInflater.from(context).inflate(R.layout.view_host_telemetry_hud, null)
        val tvMetrics = view.findViewById<TextView>(R.id.tvFloatingHudMetrics)
        val btnDisconnect = view.findViewById<Button>(R.id.btnFloatingHudDisconnect)
        btnDisconnect.setOnClickListener {
            onDisconnectClick()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 24
        }

        return try {
            windowManager.addView(view, params)
            hudView = view
            metricsText = tvMetrics
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun update(snapshot: TelemetrySnapshot) {
        val tv = metricsText ?: return
        tv.text = formatTelemetryLine(snapshot)
    }

    fun hide() {
        val view = hudView ?: return
        hudView = null
        metricsText = null
        if (view.isAttachedToWindow) {
            try {
                windowManager.removeView(view)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    companion object {
        fun formatTelemetryLine(snapshot: TelemetrySnapshot): String {
            return String.format(
                Locale.US,
                "%.1f FPS | %.1f Mbps | %s | %d ms | %dx%d",
                snapshot.fps,
                snapshot.bitrateMbps,
                snapshot.transportMode.displayLabel,
                snapshot.estimatedLatencyMs,
                snapshot.widthPx,
                snapshot.heightPx
            )
        }
    }
}
