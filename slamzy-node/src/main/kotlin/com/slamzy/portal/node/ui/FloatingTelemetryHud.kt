package com.slamzy.portal.node.ui

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.slamzy.portal.core.session.TelemetrySnapshot
import com.slamzy.portal.node.R
import java.util.Locale

class FloatingTelemetryHud(
    private val context: Context,
    private val onDisconnectRequested: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var hudView: View? = null
    private var tvStats: TextView? = null
    private var tvTransport: TextView? = null

    fun show(): Boolean {
        if (!Settings.canDrawOverlays(context)) {
            return false
        }
        if (hudView != null) {
            return true
        }

        val view = LayoutInflater.from(context).inflate(R.layout.view_floating_telemetry_hud, null)
        tvStats = view.findViewById(R.id.tvHudStats)
        tvTransport = view.findViewById(R.id.tvHudTransport)
        view.findViewById<Button>(R.id.btnHudDisconnect).setOnClickListener {
            onDisconnectRequested()
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 72
        }

        return try {
            windowManager.addView(view, params)
            hudView = view
            true
        } catch (_: Exception) {
            hudView = null
            false
        }
    }

    fun update(snapshot: TelemetrySnapshot) {
        val statsText = String.format(
            Locale.US,
            "%.1f FPS | %.1f Mbps | %d ms",
            snapshot.fps,
            snapshot.bitrateMbps,
            snapshot.estimatedLatencyMs
        )
        val audioState = if (snapshot.audioEnabled) "Audio ON" else "Audio OFF"
        val transportText = String.format(
            Locale.US,
            "%s | %dx%d | Loss %.1f%% | %s",
            snapshot.transportMode.displayLabel,
            snapshot.widthPx,
            snapshot.heightPx,
            snapshot.packetLossPercent,
            audioState
        )
        tvStats?.text = statsText
        tvTransport?.text = transportText
    }

    fun hide() {
        val view = hudView ?: return
        hudView = null
        tvStats = null
        tvTransport = null
        if (view.isAttachedToWindow) {
            try {
                windowManager.removeView(view)
            } catch (_: IllegalArgumentException) {
                // Already detached
            }
        }
    }
}
