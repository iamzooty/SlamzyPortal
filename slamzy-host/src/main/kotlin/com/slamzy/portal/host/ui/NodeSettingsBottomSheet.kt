package com.slamzy.portal.host.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.slamzy.portal.core.display.CaptureMode
import com.slamzy.portal.core.display.CodecPreference
import com.slamzy.portal.core.display.StreamSettings
import com.slamzy.portal.core.protocol.NodeActionPayload
import com.slamzy.portal.core.protocol.NodeActionType
import com.slamzy.portal.host.R
import com.slamzy.portal.host.databinding.BottomSheetNodeSettingsBinding
import kotlin.math.max
import kotlin.math.roundToInt

class NodeSettingsBottomSheet : BottomSheetDialogFragment() {

    var onApplySettings: ((StreamSettings) -> Unit)? = null
    var onNodeAction: ((NodeActionPayload) -> Unit)? = null

    private var _binding: BottomSheetNodeSettingsBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetNodeSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val current = HostSessionBridge.currentSettings
        val negotiated = HostSessionBridge.negotiationResult
        val maxSliderFps = max(
            negotiated?.hostMaxRefreshRateHz ?: 165,
            negotiated?.nodeEncoderMaxFps ?: 165
        ).coerceAtLeast(165).toFloat()

        binding.tvSheetNegotiatedSummary.text = if (negotiated != null) {
            "${negotiated.streamWidth}x${negotiated.streamHeight} @ ${negotiated.targetFps} FPS · " +
                "${negotiated.codec.name} · Host=${negotiated.hostMaxRefreshRateHz}Hz · " +
                "NodeEncMax=${negotiated.nodeEncoderMaxFps}fps (Node Panel=${negotiated.nodePhysicalRefreshRateHz}Hz)"
        } else {
            "Stream active"
        }

        // Resolution Scale
        when {
            current.maxShortEdgePx == 1080 -> binding.chipSheetScale1080p.isChecked = true
            current.maxShortEdgePx == 720 -> binding.chipSheetScale720p.isChecked = true
            current.resolutionScale <= 0.55f -> binding.chipSheetScale50.isChecked = true
            current.resolutionScale <= 0.80f -> binding.chipSheetScale75.isChecked = true
            else -> binding.chipSheetScaleNative.isChecked = true
        }

        // FPS
        val safeMaxSliderFps = maxSliderFps.roundToInt().coerceAtLeast(165).toFloat()
        binding.sliderSheetFps.stepSize = 1f
        binding.sliderSheetFps.valueFrom = 30f
        binding.sliderSheetFps.valueTo = safeMaxSliderFps
        val autoFps = current.fpsLimit <= 0
        binding.swSheetAutoFps.isChecked = autoFps
        binding.sliderSheetFps.isEnabled = !autoFps
        val initialFps = if (autoFps) {
            (negotiated?.targetFps ?: 120).coerceIn(30, safeMaxSliderFps.toInt()).toFloat()
        } else {
            current.fpsLimit.coerceIn(30, safeMaxSliderFps.toInt()).toFloat()
        }
        binding.sliderSheetFps.value = initialFps
        updateFpsLabel()

        binding.swSheetAutoFps.setOnCheckedChangeListener { _, isChecked ->
            binding.sliderSheetFps.isEnabled = !isChecked
            updateFpsLabel()
        }
        binding.sliderSheetFps.addOnChangeListener { _, _, _ -> updateFpsLabel() }

        // Codec
        when (current.codecPreference) {
            CodecPreference.AUTO -> binding.chipSheetCodecAuto.isChecked = true
            CodecPreference.H265 -> binding.chipSheetCodecH265.isChecked = true
            CodecPreference.H264 -> binding.chipSheetCodecH264.isChecked = true
        }

        // Bitrate
        val autoBitrate = current.bitrateBps <= 0
        binding.swSheetAutoBitrate.isChecked = autoBitrate
        binding.sliderSheetBitrate.isEnabled = !autoBitrate
        val initialMbps = if (autoBitrate) {
            ((negotiated?.bitrateBps ?: 16_000_000) / 1_000_000f).roundToInt().coerceIn(2, 50)
        } else {
            (current.bitrateBps / 1_000_000f).roundToInt().coerceIn(2, 50)
        }
        binding.sliderSheetBitrate.value = initialMbps.toFloat()
        updateBitrateLabel()

        binding.swSheetAutoBitrate.setOnCheckedChangeListener { _, isChecked ->
            binding.sliderSheetBitrate.isEnabled = !isChecked
            updateBitrateLabel()
        }
        binding.sliderSheetBitrate.addOnChangeListener { _, _, _ -> updateBitrateLabel() }

        // Capture mode & device toggles
        if (current.captureMode == CaptureMode.VIRTUAL_DISPLAY) {
            binding.chipSheetVirtual.isChecked = true
        } else {
            binding.chipSheetMirror.isChecked = true
        }
        binding.swSheetAudio.isChecked = current.audioEnabled
        binding.swSheetBlankScreen.isChecked = current.blankNodeScreen
        binding.swSheetDisableCharging.isChecked = current.disableNodeCharging

        // Quick actions
        binding.btnActionKeyframe.setOnClickListener {
            onNodeAction?.invoke(NodeActionPayload(NodeActionType.REQUEST_KEYFRAME))
        }
        binding.btnActionBlank.setOnClickListener {
            binding.swSheetBlankScreen.isChecked = true
            onNodeAction?.invoke(NodeActionPayload(NodeActionType.SET_SCREEN_BLANK, enabled = true))
        }
        binding.btnActionWake.setOnClickListener {
            binding.swSheetBlankScreen.isChecked = false
            onNodeAction?.invoke(NodeActionPayload(NodeActionType.WAKE_SCREEN, enabled = false))
        }
        binding.btnActionUsbRndis.setOnClickListener {
            onNodeAction?.invoke(
                NodeActionPayload(NodeActionType.SET_USB_FUNCTION, stringArg = "rndis,adb")
            )
        }
        binding.btnActionUsbAdb.setOnClickListener {
            onNodeAction?.invoke(
                NodeActionPayload(NodeActionType.SET_USB_FUNCTION, stringArg = "adb")
            )
        }

        binding.btnApplyLiveSettings.setOnClickListener {
            val updated = collectSettings()
            HostSessionBridge.currentSettings = updated
            onApplySettings?.invoke(updated)
            dismiss()
        }
    }

    private fun updateFpsLabel() {
        binding.tvSheetFpsValue.text = if (binding.swSheetAutoFps.isChecked) {
            "FPS: Auto Max (up to ${binding.sliderSheetFps.valueTo.roundToInt()} Hz)"
        } else {
            "Target FPS: ${binding.sliderSheetFps.value.roundToInt()} FPS"
        }
    }

    private fun updateBitrateLabel() {
        binding.tvSheetBitrateValue.text = if (binding.swSheetAutoBitrate.isChecked) {
            "Bitrate: Auto (resolution & FPS scaled)"
        } else {
            "Target Bitrate: ${binding.sliderSheetBitrate.value.roundToInt()} Mbps"
        }
    }

    private fun collectSettings(): StreamSettings {
        val (scale, maxShort) = when (binding.cgSheetScale.checkedChipId) {
            R.id.chipSheetScale75 -> 0.75f to 0
            R.id.chipSheetScale50 -> 0.50f to 0
            R.id.chipSheetScale1080p -> 1.0f to 1080
            R.id.chipSheetScale720p -> 1.0f to 720
            else -> 1.0f to 0
        }
        val fpsLimit = if (binding.swSheetAutoFps.isChecked) {
            0
        } else {
            binding.sliderSheetFps.value.roundToInt()
        }
        val codecPref = when (binding.cgSheetCodec.checkedChipId) {
            R.id.chipSheetCodecH265 -> CodecPreference.H265
            R.id.chipSheetCodecH264 -> CodecPreference.H264
            else -> CodecPreference.AUTO
        }
        val bitrateBps = if (binding.swSheetAutoBitrate.isChecked) {
            0
        } else {
            binding.sliderSheetBitrate.value.roundToInt() * 1_000_000
        }
        val captureMode = if (binding.cgSheetCaptureMode.checkedChipId == R.id.chipSheetVirtual) {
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
            audioEnabled = binding.swSheetAudio.isChecked,
            blankNodeScreen = binding.swSheetBlankScreen.isChecked,
            disableNodeCharging = binding.swSheetDisableCharging.isChecked,
            captureMode = captureMode
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
