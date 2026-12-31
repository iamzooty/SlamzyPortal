package com.slamzy.portal.node.ui

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.WiFiGamingNotice
import com.slamzy.portal.core.transport.WiFiGamingNoticeTracker
import com.slamzy.portal.core.transport.WiFiNoticeTriggerReason
import com.slamzy.portal.node.R
import com.slamzy.portal.node.capture.MediaProjectionCaptureService
import com.slamzy.portal.node.root.RootManager
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

class NodeMainActivity : AppCompatActivity() {

    private lateinit var tvOnboardingStatus: TextView
    private lateinit var tvWifiWarning: TextView
    private lateinit var tvTelemetryStatus: TextView
    private lateinit var tvSessionLog: TextView
    private lateinit var rgTransportMode: RadioGroup
    private lateinit var rbUsbAoa: RadioButton
    private lateinit var rbUsbEth: RadioButton
    private lateinit var rbUsbAdb: RadioButton
    private lateinit var rbWifiFallback: RadioButton
    private lateinit var cbAudioCapture: CheckBox
    private lateinit var cbDisplayScaling: CheckBox
    private lateinit var cbScreenBlank: CheckBox
    private lateinit var cbChargingControl: CheckBox
    private lateinit var cbFloatingHud: CheckBox
    private lateinit var etPairingToken: EditText
    private lateinit var btnStartSession: Button
    private lateinit var btnStopSession: Button

    private val rootManager = RootManager()
    private val wifiNoticeTracker = WiFiGamingNoticeTracker()
    private val backgroundExecutor = Executors.newSingleThreadExecutor()

    private var selectedMode: TransportMode = TransportMode.USB_AOA
    private var captureService: MediaProjectionCaptureService? = null
    private var serviceBound = false
    private var floatingHud: FloatingTelemetryHud? = null
    private var suppressRadioCallback = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? MediaProjectionCaptureService.LocalBinder ?: return
            val svc = binder.getService()
            captureService = svc
            serviceBound = true
            svc.setListeners(
                onStatus = { msg -> runOnUiThread { appendLog(msg) } },
                onTelemetry = { snap ->
                    runOnUiThread {
                        floatingHud?.update(snap)
                        val audioTag = if (snap.audioEnabled) "ON" else "OFF"
                        tvTelemetryStatus.text = String.format(
                            Locale.US,
                            "Telemetry: %.1f FPS | %.1f Mbps | %s | %d ms RTT | %dx%d | Loss %.1f%% | Audio %s",
                            snap.fps,
                            snap.bitrateMbps,
                            snap.transportMode.displayLabel,
                            snap.estimatedLatencyMs,
                            snap.widthPx,
                            snap.heightPx,
                            snap.packetLossPercent,
                            audioTag
                        )
                    }
                },
                onStopped = {
                    runOnUiThread {
                        updateSessionButtons(active = false)
                        floatingHud?.hide()
                        tvTelemetryStatus.text = "Telemetry: idle"
                    }
                }
            )
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            captureService = null
            serviceBound = false
            runOnUiThread {
                updateSessionButtons(active = false)
                floatingHud?.hide()
            }
        }
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshOnboardingChecks()
        }

    private val audioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshOnboardingChecks()
        }

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshOnboardingChecks()
        }

    private val mediaProjectionConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                launchCaptureServiceWithFreshConsent(result.resultCode, result.data!!)
            } else {
                appendLog("MediaProjection consent denied by user.")
                updateSessionButtons(active = false)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_node_main)

        tvOnboardingStatus = findViewById(R.id.tvOnboardingStatus)
        tvWifiWarning = findViewById(R.id.tvWifiWarning)
        tvTelemetryStatus = findViewById(R.id.tvTelemetryStatus)
        tvSessionLog = findViewById(R.id.tvSessionLog)
        rgTransportMode = findViewById(R.id.rgTransportMode)
        rbUsbAoa = findViewById(R.id.rbUsbAoa)
        rbUsbEth = findViewById(R.id.rbUsbEth)
        rbUsbAdb = findViewById(R.id.rbUsbAdb)
        rbWifiFallback = findViewById(R.id.rbWifiFallback)
        cbAudioCapture = findViewById(R.id.cbAudioCapture)
        cbDisplayScaling = findViewById(R.id.cbDisplayScaling)
        cbScreenBlank = findViewById(R.id.cbScreenBlank)
        cbChargingControl = findViewById(R.id.cbChargingControl)
        cbFloatingHud = findViewById(R.id.cbFloatingHud)
        etPairingToken = findViewById(R.id.etPairingToken)
        btnStartSession = findViewById(R.id.btnStartSession)
        btnStopSession = findViewById(R.id.btnStopSession)

        findViewById<Button>(R.id.btnRunChecks).setOnClickListener { refreshOnboardingChecks() }
        findViewById<Button>(R.id.btnGrantNotifications).setOnClickListener { requestNotifications() }
        findViewById<Button>(R.id.btnGrantAudio).setOnClickListener { requestAudio() }
        findViewById<Button>(R.id.btnGrantOverlay).setOnClickListener { requestOverlay() }

        rgTransportMode.setOnCheckedChangeListener { _, checkedId ->
            if (suppressRadioCallback) return@setOnCheckedChangeListener
            when (checkedId) {
                R.id.rbUsbAoa -> selectUsbTransport(TransportMode.USB_AOA)
                R.id.rbUsbEth -> selectUsbTransport(TransportMode.USB_ETHERNET)
                R.id.rbUsbAdb -> selectUsbTransport(TransportMode.USB_ADB)
                R.id.rbWifiFallback -> handleWifiSelected()
            }
        }

        btnStartSession.setOnClickListener { onStartSessionClicked() }
        btnStopSession.setOnClickListener { stopCaptureSession() }

        refreshOnboardingChecks()
        handleUsbAccessoryIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbAccessoryIntent(intent)
    }

    private fun handleUsbAccessoryIntent(intent: Intent?) {
        if (intent?.action == android.hardware.usb.UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            appendLog("USB Accessory attached intent received by Compute Node!")
        }
    }

    override fun onDestroy() {
        floatingHud?.hide()
        if (serviceBound) {
            runCatching { unbindService(serviceConnection) }
            serviceBound = false
        }
        backgroundExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun selectUsbTransport(mode: TransportMode) {
        selectedMode = mode
        tvWifiWarning.visibility = View.GONE
        appendLog("Primary USB-C transport selected: ${mode.displayLabel}")
    }

    private fun handleWifiSelected() {
        val event = wifiNoticeTracker.onTransportSelectedOrUsed(
            TransportMode.WIFI_NSD,
            WiFiNoticeTriggerReason.USER_SELECTED_WIFI
        )
        tvWifiWarning.visibility = View.VISIBLE
        if (event != null) {
            showWifiGamingNoticeDialog(
                title = event.title,
                message = event.message,
                onProceed = {
                    selectedMode = TransportMode.WIFI_NSD
                    appendLog("Wi-Fi fallback selected (notice #${event.triggerCount}). USB-C advised for competitive gaming.")
                },
                onSwitchToUsb = {
                    revertToUsbPrimary()
                }
            )
        }
    }

    private fun revertToUsbPrimary() {
        suppressRadioCallback = true
        rbUsbAoa.isChecked = true
        suppressRadioCallback = false
        selectUsbTransport(TransportMode.USB_AOA)
    }

    private fun showWifiGamingNoticeDialog(
        title: String,
        message: String,
        onProceed: () -> Unit,
        onSwitchToUsb: () -> Unit
    ) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(WiFiGamingNotice.ACTION_SWITCH_USB) { _, _ ->
                onSwitchToUsb()
            }
            .setNegativeButton(WiFiGamingNotice.ACTION_PROCEED_WIFI) { _, _ ->
                onProceed()
            }
            .show()
    }

    private fun onStartSessionClicked() {
        if (selectedMode == TransportMode.WIFI_NSD) {
            val event = wifiNoticeTracker.onTransportSelectedOrUsed(
                TransportMode.WIFI_NSD,
                WiFiNoticeTriggerReason.CONNECTION_STARTED
            )
            if (event != null) {
                showWifiGamingNoticeDialog(
                    title = event.title,
                    message = event.message,
                    onProceed = { requestFreshMediaProjectionConsent() },
                    onSwitchToUsb = { revertToUsbPrimary() }
                )
                return
            }
        }
        requestFreshMediaProjectionConsent()
    }

    /**
     * Always requests fresh MediaProjection user consent per session (no token caching/reuse).
     */
    private fun requestFreshMediaProjectionConsent() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionConsentLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun launchCaptureServiceWithFreshConsent(resultCode: Int, data: Intent) {
        val tokenId = UUID.randomUUID().toString()
        val pairingSecret = etPairingToken.text?.toString()?.takeIf { it.isNotBlank() }
            ?: SessionAuth.DEFAULT_USB_PAIRING_TOKEN

        val serviceIntent = Intent(this, MediaProjectionCaptureService::class.java).apply {
            action = MediaProjectionCaptureService.ACTION_START_CAPTURE
            putExtra(MediaProjectionCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(MediaProjectionCaptureService.EXTRA_PROJECTION_DATA, data)
            putExtra(MediaProjectionCaptureService.EXTRA_CONSENT_TOKEN_ID, tokenId)
            putExtra(MediaProjectionCaptureService.EXTRA_TRANSPORT_MODE, selectedMode.wireId)
            putExtra(MediaProjectionCaptureService.EXTRA_PAIRING_SECRET, pairingSecret)
            putExtra(MediaProjectionCaptureService.EXTRA_AUDIO_ENABLED, cbAudioCapture.isChecked)
            putExtra(MediaProjectionCaptureService.EXTRA_DISPLAY_SCALING, cbDisplayScaling.isChecked)
            putExtra(MediaProjectionCaptureService.EXTRA_SCREEN_BLANK, cbScreenBlank.isChecked)
            putExtra(MediaProjectionCaptureService.EXTRA_CHARGING_CONTROL, cbChargingControl.isChecked)
        }

        ContextCompat.startForegroundService(this, serviceIntent)
        bindService(
            Intent(this, MediaProjectionCaptureService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )

        if (cbFloatingHud.isChecked) {
            if (Settings.canDrawOverlays(this)) {
                val hud = FloatingTelemetryHud(this) { stopCaptureSession() }
                if (hud.show()) {
                    floatingHud = hud
                }
            } else {
                appendLog("Floating HUD skipped: SYSTEM_ALERT_WINDOW not granted.")
            }
        }

        updateSessionButtons(active = true)
        appendLog("Starting Compute session on ${selectedMode.displayLabel} (fresh consent $tokenId)")
    }

    private fun stopCaptureSession() {
        floatingHud?.hide()
        floatingHud = null
        val svc = captureService
        captureService = null
        if (svc != null) {
            svc.stopCaptureSession("Stopped by user")
            if (serviceBound) {
                runCatching { unbindService(serviceConnection) }
                serviceBound = false
            }
        } else {
            if (serviceBound) {
                runCatching { unbindService(serviceConnection) }
                serviceBound = false
            }
            val stopIntent = Intent(this, MediaProjectionCaptureService::class.java).apply {
                action = MediaProjectionCaptureService.ACTION_STOP_CAPTURE
            }
            runCatching { startService(stopIntent) }
        }
        tvTelemetryStatus.text = "Telemetry: idle"
        updateSessionButtons(active = false)
    }

    private fun updateSessionButtons(active: Boolean) {
        btnStartSession.isEnabled = !active
        btnStopSession.isEnabled = active
    }

    private fun refreshOnboardingChecks() {
        tvOnboardingStatus.text = "Running root uid=0, /dev/uinput, and interface checks..."
        backgroundExecutor.execute {
            val checker = NodeOnboardingChecker(AndroidNodeOnboardingProbe(this, rootManager))
            val report = checker.runChecks()
            runOnUiThread {
                tvOnboardingStatus.text = report.toSummaryText()
                if (!report.backlightControlSupported) {
                    cbScreenBlank.isChecked = false
                }
                if (!report.chargingControlSupported) {
                    cbChargingControl.isChecked = false
                }
            }
        }
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            refreshOnboardingChecks()
        }
    }

    private fun requestAudio() {
        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun requestOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
        } else {
            refreshOnboardingChecks()
        }
    }

    private fun appendLog(message: String) {
        val current = tvSessionLog.text?.toString().orEmpty()
        val lines = (current.lines().filter { it.isNotBlank() } + message).takeLast(18)
        tvSessionLog.text = lines.joinToString("\n")
    }
}
