package com.slamzy.portal.node.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.slamzy.portal.core.transport.ConnectionConstants
import com.slamzy.portal.node.R
import com.slamzy.portal.node.daemon.DaemonStatusSnapshot
import com.slamzy.portal.node.daemon.NodeDaemonService
import com.slamzy.portal.node.root.RootManager
import java.util.concurrent.Executors

/**
 * Strictly passive status & diagnostics activity for the headless Compute Node.
 *
 * Ensures [NodeDaemonService] is running on launch and displays root/daemon/uinput/encoder/
 * transport diagnostics and live logs with zero interactive session/accept/MediaProjection buttons.
 */
class NodeMainActivity : AppCompatActivity() {

    private lateinit var tvDaemonStatus: TextView
    private lateinit var tvCapabilitiesStatus: TextView
    private lateinit var tvTelemetryStatus: TextView
    private lateinit var tvDaemonLogs: TextView

    private val rootManager = RootManager()
    private val probeExecutor = Executors.newSingleThreadExecutor()

    private var daemonService: NodeDaemonService? = null
    private var serviceBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? NodeDaemonService.LocalBinder ?: return
            val svc = binder.getService()
            daemonService = svc
            serviceBound = true
            svc.setStatusObserver { snapshot ->
                runOnUiThread { renderDaemonSnapshot(snapshot) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            daemonService?.setStatusObserver(null)
            daemonService = null
            serviceBound = false
            runOnUiThread {
                tvDaemonStatus.text = "Daemon service disconnected; waiting for supervisor..."
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_node_main)

        tvDaemonStatus = findViewById(R.id.tvDaemonStatus)
        tvCapabilitiesStatus = findViewById(R.id.tvCapabilitiesStatus)
        tvTelemetryStatus = findViewById(R.id.tvTelemetryStatus)
        tvDaemonLogs = findViewById(R.id.tvDaemonLogs)

        ensureDaemonRunningAndBind()
        refreshCapabilityDiagnostics()
    }

    override fun onDestroy() {
        daemonService?.setStatusObserver(null)
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
        probeExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun ensureDaemonRunningAndBind() {
        val intent = Intent(this, NodeDaemonService::class.java).apply {
            action = NodeDaemonService.ACTION_ENSURE_RUNNING
            putExtra(NodeDaemonService.EXTRA_TRIGGER_ACTION, "NodeMainActivity.onCreate")
        }
        runCatching { ContextCompat.startForegroundService(this, intent) }
        runCatching {
            bindService(
                Intent(this, NodeDaemonService::class.java),
                serviceConnection,
                Context.BIND_AUTO_CREATE
            )
        }
    }

    private fun refreshCapabilityDiagnostics() {
        probeExecutor.execute {
            val report = NodeOnboardingChecker(AndroidNodeOnboardingProbe(this, rootManager)).runChecks()
            val listenersSummary = buildString {
                appendLine(report.toSummaryText())
                appendLine("Transports     : USB-C AOA (/dev/usb_accessory), TCP 0.0.0.0:${ConnectionConstants.CONTROL_PORT}, ADB 127.0.0.1:${ConnectionConstants.ADB_FORWARD_PORT}")
                append("Discovery      : mDNS ${ConnectionConstants.MDNS_NSD_TYPE} + UDP :${ConnectionConstants.WIFI_DISCOVERY_UDP_PORT}")
            }
            runOnUiThread {
                tvCapabilitiesStatus.text = listenersSummary
            }
        }
    }

    private fun renderDaemonSnapshot(snapshot: DaemonStatusSnapshot) {
        tvDaemonStatus.text = buildString {
            appendLine("Foreground Svc : ${if (snapshot.serviceRunning) "RUNNING (connectedDevice)" else "STARTING"}")
            appendLine("Root uid=0     : ${if (snapshot.rootUid0Verified) "VERIFIED (${snapshot.rootDetails})" else "PENDING (${snapshot.rootDetails})"}")
            appendLine("uid=0 Daemon   : ${if (snapshot.daemonProcessRunning) "RUNNING (SlamzyDaemonMain)" else "STARTING / WAITING ROOT"}")
            append("NSD Broadcast  : ${if (snapshot.nsdRegistered) "ACTIVE (${ConnectionConstants.MDNS_NSD_TYPE})" else "PENDING"}")
        }
        tvTelemetryStatus.text = snapshot.latestTelemetry
        tvDaemonLogs.text = if (snapshot.recentLogs.isEmpty()) {
            "Daemon running. Waiting for Host connection..."
        } else {
            snapshot.recentLogs.joinToString("\n")
        }
    }
}
