package com.slamzy.portal.host.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.slamzy.portal.core.display.CaptureMode
import com.slamzy.portal.core.display.CodecPreference
import com.slamzy.portal.core.display.DisplayProfile
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.security.SessionAuth
import com.slamzy.portal.core.transport.TransportMode
import com.slamzy.portal.core.transport.WiFiGamingNotice
import com.slamzy.portal.host.R
import com.slamzy.portal.host.databinding.ActivityHostMainBinding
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
import kotlin.math.max
import kotlin.math.roundToInt

class HostMainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHostMainBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var connectJob: Job? = null

    private lateinit var orchestrator: HostTransportOrchestrator
    private lateinit var displayProfile: DisplayProfile
    private var logsExpanded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHostMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        orchestrator = HostSessionBridge.getOrCreateOrchestrator(this)
        HostSessionBridge.logListener = { msg -> runOnUiThread { appendHostLog(msg) } }
        HostSessionBridge.recentLogs().forEach { appendHostLog(it) }

        binding.etPairingSecret.setText(HostSessionBridge.pairingSecret)
        binding.etManualWifiIp.setText(HostSessionBridge.manualWifiIp)

        refreshDisplayProfile()
        setupSettingsUi()
        setupTransportRadioListener()
        setupButtons()
        handleUsbIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshDisplayProfile()
        val hasActiveSession = orchestrator.activeChannel?.isConnected == true
        if (!hasActiveSession && connectJob?.isActive != true) {
            binding.btnConnectStart.isEnabled = true
            binding.btnDisconnect.isEnabled = false
        }
    }

    override fun onDestroy() {
        HostSessionBridge.logListener = null
        super.onDestroy()
        uiScope.cancel()
    }

    private fun refreshDisplayProfile() {
        displayProfile = DisplayProfiler(this).profile()
        val codecLines = displayProfile.supportedCodecs.joinToString(" · ") { codec ->
            val range = displayProfile.decoderCapabilitiesFor(codec)
            val fps720 = range.maxFpsFor(1280, 720)
            val fps1080 = range.maxFpsFor(1920, 1080)
            "${codec.name}: up to ${range.maxWidth}x${range.maxHeight} (720p@${fps720}fps / 1080p@${fps1080}fps)"
        }
        binding.tvDisplayProfile.text =
            "Panel: ${displayProfile.widthPx}x${displayProfile.heightPx} (${displayProfile.densityDpi} dpi)\n" +
                "Max Host Refresh Rate: ${displayProfile.maxRefreshRateHz} Hz (probed dynamically, uncapped)\n" +
                "HW Decoders: $codecLines"

        val maxSliderFps = max(displayProfile.maxRefreshRateHz, 165).toFloat()
        binding.sliderTargetFps.stepSize = 1f
        binding.sliderTargetFps.valueFrom = 30f
        binding.sliderTargetFps.valueTo = maxSliderFps
        if (binding.swAutoFps.isChecked) {
            binding.sliderTargetFps.value = displayProfile.maxRefreshRateHz
                .coerceIn(30, maxSliderFps.toInt())
                .toFloat()
        } else {
            binding.sliderTargetFps.value = binding.sliderTargetFps.value
                .roundToInt()
                .coerceIn(30, maxSliderFps.toInt())
                .toFloat()
        }
        updateFpsText()
    }

    private fun setupSettingsUi() {
        val current = HostSessionBridge.currentSettings
        when {
            current.maxShortEdgePx == 1080 -> binding.chipScale1080p.isChecked = true
            current.maxShortEdgePx == 720 -> binding.chipScale720p.isChecked = true
            current.resolutionScale <= 0.55f -> binding.chipScale50.isChecked = true
            current.resolutionScale <= 0.80f -> binding.chipScale75.isChecked = true
            else -> binding.chipScaleNative.isChecked = true
        }

        val autoFps = current.fpsLimit <= 0
        binding.swAutoFps.isChecked = autoFps
        binding.sliderTargetFps.isEnabled = !autoFps
        if (!autoFps) {
            binding.sliderTargetFps.value = current.fpsLimit.toFloat()
                .coerceIn(binding.sliderTargetFps.valueFrom, binding.sliderTargetFps.valueTo)
        }
        updateFpsText()

        binding.swAutoFps.setOnCheckedChangeListener { _, isChecked ->
            binding.sliderTargetFps.isEnabled = !isChecked
            updateFpsText()
        }
        binding.sliderTargetFps.addOnChangeListener { _, _, _ -> updateFpsText() }

        when (current.codecPreference) {
            CodecPreference.AUTO -> binding.chipCodecAuto.isChecked = true
            CodecPreference.H265 -> binding.chipCodecH265.isChecked = true
            CodecPreference.H264 -> binding.chipCodecH264.isChecked = true
        }

        val autoBitrate = current.bitrateBps <= 0
        binding.swAutoBitrate.isChecked = autoBitrate
        binding.sliderBitrateMbps.isEnabled = !autoBitrate
        if (!autoBitrate) {
            binding.sliderBitrateMbps.value = (current.bitrateBps / 1_000_000f)
                .roundToInt()
                .coerceIn(2, 50)
                .toFloat()
        }
        updateBitrateText()

        binding.swAutoBitrate.setOnCheckedChangeListener { _, isChecked ->
            binding.sliderBitrateMbps.isEnabled = !isChecked
            updateBitrateText()
        }
        binding.sliderBitrateMbps.addOnChangeListener { _, _, _ -> updateBitrateText() }

        if (current.captureMode == CaptureMode.VIRTUAL_DISPLAY) {
            binding.chipCaptureVirtual.isChecked = true
        } else {
            binding.chipCaptureMirror.isChecked = true
        }
        binding.swEnableAudio.isChecked = current.audioEnabled
        binding.swBlankNodeScreen.isChecked = current.blankNodeScreen
        binding.swDisableCharging.isChecked = current.disableNodeCharging
    }

    private fun updateFpsText() {
        binding.tvTargetFpsValue.text = if (binding.swAutoFps.isChecked) {
            "Auto Max: negotiates up to ${displayProfile.maxRefreshRateHz} Hz (Host) & Node encoder limit"
        } else {
            "Custom Target FPS: ${binding.sliderTargetFps.value.roundToInt()} FPS"
        }
    }

    private fun updateBitrateText() {
        binding.tvBitrateValue.text = if (binding.swAutoBitrate.isChecked) {
            "Auto Bitrate: dynamically scaled from resolution, FPS & codec"
        } else {
            "Custom Bitrate: ${binding.sliderBitrateMbps.value.roundToInt()} Mbps"
        }
    }

    private fun setupTransportRadioListener() {
        binding.rgTransportMode.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == R.id.rbWifiFallback) {
                val event = orchestrator.notifyWifiSelectedByUser()
                binding.tvWifiWarningBanner.text = "${WiFiGamingNotice.TITLE}\n${WiFiGamingNotice.MESSAGE}"
                binding.cardWifiWarningBanner.visibility = View.VISIBLE
                binding.tilManualWifiIp.visibility = View.VISIBLE
                WifiNoticeDialogHelper.showNoticeDialog(
                    activity = this,
                    event = event,
                    onSwitchToUsb = { binding.rbAutoUsb.isChecked = true },
                    onProceedWifi = { /* Persistent banner remains visible; user acknowledged notice */ }
                )
            } else {
                binding.cardWifiWarningBanner.visibility = View.GONE
                binding.tilManualWifiIp.visibility = View.GONE
            }
        }
    }

    private fun setupButtons() {
        binding.btnToggleLogs.setOnClickListener {
            logsExpanded = !logsExpanded
            binding.tvHostLog.visibility = if (logsExpanded) View.VISIBLE else View.GONE
            binding.btnToggleLogs.setText(
                if (logsExpanded) R.string.btn_hide_logs else R.string.btn_toggle_logs
            )
        }

        binding.btnConnectStart.setOnClickListener {
            startConnectionFlow()
        }

        binding.btnDisconnect.setOnClickListener {
            connectJob?.cancel()
            uiScope.launch {
                orchestrator.disconnectGracefully("User clicked Disconnect")
                setUiIdleState("Disconnected cleanly.")
            }
        }
    }

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action == "android.hardware.usb.action.USB_DEVICE_ATTACHED") {
            binding.tvConnectionStatus.text = "USB-C device attached — ready for primary USB-C connection."
            if (binding.rbWifiFallback.isChecked) {
                binding.rbAutoUsb.isChecked = true
            }
        }
    }

    private fun selectedExplicitMode(): TransportMode? = when (binding.rgTransportMode.checkedRadioButtonId) {
        R.id.rbUsbAoa -> TransportMode.USB_AOA
        R.id.rbUsbEthernet -> TransportMode.USB_ETHERNET
        R.id.rbUsbAdb -> TransportMode.USB_ADB
        R.id.rbWifiFallback -> TransportMode.WIFI_NSD
        else -> null
    }

    private fun collectStreamSettings(): StreamSettings {
        val (scale, maxShort) = when (binding.cgResolutionScale.checkedChipId) {
            R.id.chipScale75 -> 0.75f to 0
            R.id.chipScale50 -> 0.50f to 0
            R.id.chipScale1080p -> 1.0f to 1080
            R.id.chipScale720p -> 1.0f to 720
            else -> 1.0f to 0
        }
        val fpsLimit = if (binding.swAutoFps.isChecked) 0 else binding.sliderTargetFps.value.roundToInt()
        val codecPref = when (binding.cgCodec.checkedChipId) {
            R.id.chipCodecH265 -> CodecPreference.H265
            R.id.chipCodecH264 -> CodecPreference.H264
            else -> CodecPreference.AUTO
        }
        val bitrateBps = if (binding.swAutoBitrate.isChecked) {
            0
        } else {
            binding.sliderBitrateMbps.value.roundToInt() * 1_000_000
        }
        val captureMode = if (binding.cgCaptureMode.checkedChipId == R.id.chipCaptureVirtual) {
            CaptureMode.VIRTUAL_DISPLAY
        } else {
            CaptureMode.MIRROR
        }

        return StreamSettings(
            resolutionScale = scale,
            maxShortEdgePx = maxShort,
            fpsLimit = fpsLimit,
            codecPreference = codecPref,
            bitrateBps = bitrateBps,
            audioEnabled = binding.swEnableAudio.isChecked,
            blankNodeScreen = binding.swBlankNodeScreen.isChecked,
            disableNodeCharging = binding.swDisableCharging.isChecked,
            captureMode = captureMode
        )
    }

    private fun startConnectionFlow() {
        if (connectJob?.isActive == true) return
        val secretInput = binding.etPairingSecret.text?.toString()?.trim().orEmpty()
            .ifEmpty { SessionAuth.DEFAULT_USB_PAIRING_TOKEN }
        HostSessionBridge.manualWifiIp = binding.etManualWifiIp.text?.toString()?.trim().orEmpty()
        orchestrator = HostSessionBridge.getOrCreateOrchestrator(this, secretInput)

        val explicitMode = selectedExplicitMode()
        val streamSettings = collectStreamSettings()
        HostSessionBridge.currentSettings = streamSettings

        binding.btnConnectStart.isEnabled = false
        binding.btnDisconnect.isEnabled = true
        binding.tvConnectionStatus.text = if (explicitMode == null) {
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
                            onSwitchToUsb = { binding.rbAutoUsb.isChecked = true }
                        )
                    }
                )

                when (outcome) {
                    is TransportSelectionOutcome.CancelledByWifiNotice -> {
                        setUiIdleState("Wi-Fi connection cancelled — switch to USB-C recommended.")
                        return@launch
                    }
                    is TransportSelectionOutcome.Connected -> {
                        binding.tvConnectionStatus.text =
                            "Connected on ${outcome.mode.displayLabel}. Authenticating HMAC session…"
                        appendHostLog("Connected on ${outcome.mode.displayLabel}; starting handshake...")

                        val config = ActiveSessionConfig(
                            displayProfile = displayProfile,
                            hostDeviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                            streamSettings = streamSettings
                        )
                        val negotiated = orchestrator.performHandshake(
                            channel = outcome.channel,
                            config = config,
                            onProgress = { step ->
                                runOnUiThread {
                                    binding.tvConnectionStatus.text = step
                                    appendHostLog(step)
                                }
                            }
                        )
                        HostSessionBridge.activeConfig = config
                        HostSessionBridge.negotiationResult = negotiated

                        binding.tvConnectionStatus.text =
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
        val current = binding.tvHostLog.text?.toString().orEmpty()
        val lines = (current.lines().filter { it.isNotBlank() } + message).takeLast(20)
        binding.tvHostLog.text = lines.joinToString("\n")
    }

    private fun setUiIdleState(message: String) {
        binding.btnConnectStart.isEnabled = true
        binding.btnDisconnect.isEnabled = false
        binding.tvConnectionStatus.text = message
    }
}
