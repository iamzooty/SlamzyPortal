package com.slamzy.portal.host.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.StreamQualityPreset
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.WiFiGamingNotice
import com.slamzy.portal.host.R
import com.slamzy.portal.host.display.DisplayProfiler
import com.slamzy.portal.host.transport.ActiveSessionConfig
import com.slamzy.portal.host.transport.HostTransportOrchestrator
import com.slamzy.portal.host.transport.TransportSelectionOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class HostMainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var connectJob: Job? = null

    private lateinit var orchestrator: HostTransportOrchestrator
    private lateinit var displayProfile: DisplayProfile

    private lateinit var tvDisplayProfile: TextView
    private lateinit var rgTransportMode: RadioGroup
    private lateinit var rbAutoUsb: RadioButton
    private lateinit var rbUsbAoa: RadioButton
    private lateinit var rbUsbEthernet: RadioButton
    private lateinit var rbUsbAdb: RadioButton
    private lateinit var rbWifiFallback: RadioButton
    private lateinit var tvWifiWarningBanner: TextView
    private lateinit var spinnerQualityPreset: Spinner
    private lateinit var cbEnableAudio: CheckBox
    private lateinit var cbPreferH265: CheckBox
    private lateinit var cbNodeScaling: CheckBox
    private lateinit var cbFloatingHud: CheckBox
    private lateinit var etPairingSecret: EditText
    private lateinit var btnGrantOverlay: Button
    private lateinit var tvConnectionStatus: TextView
    private lateinit var tvHostLog: TextView
    private lateinit var btnConnectStart: Button
    private lateinit var btnDisconnect: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_host_main)

        orchestrator = HostSessionBridge.getOrCreateOrchestrator(this)
        bindViews()
        HostSessionBridge.logListener = { msg -> runOnUiThread { appendHostLog(msg) } }
        etPairingSecret.setText(HostSessionBridge.pairingSecret)
        setupQualitySpinner()
        refreshDisplayProfile()
        setupTransportRadioListener()
        setupButtons()
        updateOverlayButtonVisibility()
        handleUsbIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updateOverlayButtonVisibility()
        val hasActiveSession = orchestrator.activeChannel?.isConnected == true
        if (!hasActiveSession && connectJob?.isActive != true) {
            btnConnectStart.isEnabled = true
            btnDisconnect.isEnabled = false
        }
    }

    override fun onDestroy() {
        HostSessionBridge.logListener = null
        super.onDestroy()
        uiScope.cancel()
    }

    private fun bindViews() {
        tvDisplayProfile = findViewById(R.id.tvDisplayProfile)
        rgTransportMode = findViewById(R.id.rgTransportMode)
        rbAutoUsb = findViewById(R.id.rbAutoUsb)
        rbUsbAoa = findViewById(R.id.rbUsbAoa)
        rbUsbEthernet = findViewById(R.id.rbUsbEthernet)
        rbUsbAdb = findViewById(R.id.rbUsbAdb)
        rbWifiFallback = findViewById(R.id.rbWifiFallback)
        tvWifiWarningBanner = findViewById(R.id.tvWifiWarningBanner)
        spinnerQualityPreset = findViewById(R.id.spinnerQualityPreset)
        cbEnableAudio = findViewById(R.id.cbEnableAudio)
        cbPreferH265 = findViewById(R.id.cbPreferH265)
        cbNodeScaling = findViewById(R.id.cbNodeScaling)
        cbFloatingHud = findViewById(R.id.cbFloatingHud)
        etPairingSecret = findViewById(R.id.etPairingSecret)
        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)
        tvConnectionStatus = findViewById(R.id.tvConnectionStatus)
        tvHostLog = findViewById(R.id.tvHostLog)
        btnConnectStart = findViewById(R.id.btnConnectStart)
        btnDisconnect = findViewById(R.id.btnDisconnect)
    }

    private fun setupQualitySpinner() {
        val labels = StreamQualityPreset.values().map { preset ->
            "${preset.name}: ${preset.maxWidth}x${preset.maxHeight} @ ${preset.targetFps} FPS (${preset.targetBitrateBps / 1_000_000} Mbps)"
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerQualityPreset.adapter = adapter
        spinnerQualityPreset.setSelection(1) // Default FHD_60
    }

    private fun refreshDisplayProfile() {
        displayProfile = DisplayProfiler(this).profile()
        val codecsText = displayProfile.supportedCodecs.joinToString(", ") { it.name }
        tvDisplayProfile.text =
            "Resolution: ${displayProfile.widthPx}x${displayProfile.heightPx} (${displayProfile.densityDpi} dpi)\n" +
                "Max Refresh: ${displayProfile.refreshRateHz} Hz\n" +
                "Decoders: $codecsText (max ${displayProfile.maxDecodeWidth}x${displayProfile.maxDecodeHeight} @ ${displayProfile.maxDecodeFps} FPS)"
    }

    private fun setupTransportRadioListener() {
        rgTransportMode.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == R.id.rbWifiFallback) {
                val event = orchestrator.notifyWifiSelectedByUser()
                tvWifiWarningBanner.text = "${WiFiGamingNotice.TITLE}: ${WiFiGamingNotice.MESSAGE}"
                tvWifiWarningBanner.visibility = View.VISIBLE
                WifiNoticeDialogHelper.showNoticeDialog(
                    activity = this,
                    event = event,
                    onSwitchToUsb = { rbAutoUsb.isChecked = true },
                    onProceedWifi = { /* User explicitly acknowledged Wi-Fi fallback notice */ }
                )
            } else {
                tvWifiWarningBanner.visibility = View.GONE
            }
        }
    }

    private fun setupButtons() {
        cbFloatingHud.setOnCheckedChangeListener { _, _ ->
            updateOverlayButtonVisibility()
        }

        btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnConnectStart.setOnClickListener {
            startConnectionFlow()
        }

        btnDisconnect.setOnClickListener {
            connectJob?.cancel()
            uiScope.launch {
                orchestrator.disconnectGracefully("User clicked Disconnect")
                setUiIdleState("Disconnected cleanly.")
            }
        }
    }

    private fun updateOverlayButtonVisibility() {
        val needsOverlayPerm = cbFloatingHud.isChecked && !Settings.canDrawOverlays(this)
        btnGrantOverlay.visibility = if (needsOverlayPerm) View.VISIBLE else View.GONE
    }

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action == "android.hardware.usb.action.USB_DEVICE_ATTACHED") {
            tvConnectionStatus.text = "USB-C device attached — ready for primary USB-C connection."
            if (rbWifiFallback.isChecked) {
                rbAutoUsb.isChecked = true
            }
        }
    }

    private fun selectedExplicitMode(): TransportMode? = when (rgTransportMode.checkedRadioButtonId) {
        R.id.rbUsbAoa -> TransportMode.USB_AOA
        R.id.rbUsbEthernet -> TransportMode.USB_ETHERNET
        R.id.rbUsbAdb -> TransportMode.USB_ADB
        R.id.rbWifiFallback -> TransportMode.WIFI_NSD
        else -> null // Auto USB-C Primary
    }

    private fun startConnectionFlow() {
        if (connectJob?.isActive == true) return
        val secretInput = etPairingSecret.text?.toString()?.trim().orEmpty()
            .ifEmpty { SessionAuth.DEFAULT_USB_PAIRING_TOKEN }
        orchestrator = HostSessionBridge.getOrCreateOrchestrator(this, secretInput)

        val explicitMode = selectedExplicitMode()
        val preset = StreamQualityPreset.values()[
            spinnerQualityPreset.selectedItemPosition.coerceIn(0, StreamQualityPreset.values().lastIndex)
        ]

        btnConnectStart.isEnabled = false
        btnDisconnect.isEnabled = true
        tvConnectionStatus.text = if (explicitMode == null) {
            "Discovering USB-C primary transport (AOA > ECM/RNDIS > ADB)…"
        } else {
            "Connecting via ${explicitMode.displayLabel}…"
        }

        connectJob = uiScope.launch {
            try {
                val outcome = orchestrator.selectAndConnect(
                    explicitMode = explicitMode,
                    allowWifiFallback = explicitMode == TransportMode.WIFI_NSD,
                    onWifiNoticeRequired = { event ->
                        WifiNoticeDialogHelper.confirmWifiUsage(
                            activity = this@HostMainActivity,
                            event = event,
                            onSwitchToUsb = { rbAutoUsb.isChecked = true }
                        )
                    }
                )

                when (outcome) {
                    is TransportSelectionOutcome.CancelledByWifiNotice -> {
                        setUiIdleState("Wi-Fi connection cancelled — switch to USB-C recommended.")
                        return@launch
                    }
                    is TransportSelectionOutcome.Connected -> {
                        tvConnectionStatus.text =
                            "Connected on ${outcome.mode.displayLabel}. Authenticating HMAC session…"
                        appendHostLog("Connected on ${outcome.mode.displayLabel}; starting handshake...")
                        val config = ActiveSessionConfig(
                            displayProfile = displayProfile,
                            hostDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                            audioEnabled = cbEnableAudio.isChecked,
                            preferH265 = cbPreferH265.isChecked,
                            targetBitrateBps = preset.targetBitrateBps,
                            requestedPreset = preset,
                            allowNodeScaling = cbNodeScaling.isChecked
                        )
                        val negotiated = orchestrator.performHandshake(
                            channel = outcome.channel,
                            config = config,
                            onProgress = { step ->
                                runOnUiThread {
                                    tvConnectionStatus.text = step
                                    appendHostLog(step)
                                }
                            }
                        )
                        HostSessionBridge.activeConfig = config
                        HostSessionBridge.negotiationResult = negotiated
                        HostSessionBridge.floatingHudEnabled = cbFloatingHud.isChecked

                        tvConnectionStatus.text =
                            "Streaming ${negotiated.streamWidth}x${negotiated.streamHeight} @ ${negotiated.targetFps} FPS (${negotiated.codec.name})"
                        startActivity(Intent(this@HostMainActivity, HostStreamActivity::class.java))
                    }
                }
            } catch (t: Throwable) {
                orchestrator.disconnectGracefully(t.message ?: "Connection failed")
                appendHostLog("ERROR: ${t.message ?: t.javaClass.simpleName}")
                setUiIdleState("Error: ${t.message ?: "Unable to connect"}")
            }
        }
    }

    private fun appendHostLog(message: String) {
        val current = tvHostLog.text?.toString().orEmpty()
        val lines = (current.lines().filter { it.isNotBlank() } + message).takeLast(14)
        tvHostLog.text = lines.joinToString("\n")
    }

    private fun setUiIdleState(message: String) {
        btnConnectStart.isEnabled = true
        btnDisconnect.isEnabled = false
        tvConnectionStatus.text = message
    }
}
