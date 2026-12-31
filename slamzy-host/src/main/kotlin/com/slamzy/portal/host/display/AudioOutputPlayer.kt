package com.slamzy.portal.host.display

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.slamzy.portal.core.transport.ConnectionConstants
import kotlin.math.abs

class AudioOutputPlayer(
    private val sampleRateHz: Int = ConnectionConstants.AUDIO_SAMPLE_RATE
) {

    companion object {
        private const val MAX_AV_DRIFT_US = 80_000L
    }

    private val lock = Any()
    private var audioTrack: AudioTrack? = null
    private var clockOffsetUs: Long? = null

    @Volatile
    var isEnabled: Boolean = true
        private set

    fun start(enabled: Boolean = true) {
        synchronized(lock) {
            isEnabled = enabled
            if (!enabled) {
                stopLocked()
                return
            }
            if (audioTrack != null) return

            val channelMask = AudioFormat.CHANNEL_OUT_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBufferBytes = AudioTrack.getMinBufferSize(sampleRateHz, channelMask, encoding)
                .coerceAtLeast(ConnectionConstants.AUDIO_FRAME_SAMPLES * ConnectionConstants.AUDIO_CHANNELS * 2 * 4)

            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val format = AudioFormat.Builder()
                .setSampleRate(sampleRateHz)
                .setChannelMask(channelMask)
                .setEncoding(encoding)
                .build()

            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
                    .also { it.play() }
            } catch (_: Throwable) {
                try {
                    AudioTrack.Builder()
                        .setAudioAttributes(attributes)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(minBufferBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                        .build()
                        .also { it.play() }
                } catch (_: Throwable) {
                    isEnabled = false
                    return
                }
            }

            audioTrack = track
            clockOffsetUs = null
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (enabled) {
            start(true)
        } else {
            synchronized(lock) {
                isEnabled = false
                stopLocked()
            }
        }
    }

    fun writePcmFrame(pcmBytes: ByteArray, audioTimestampUs: Long, referenceVideoTimestampUs: Long) {
        if (!isEnabled || pcmBytes.isEmpty()) return

        synchronized(lock) {
            // Rebase initial or jumped audio-vs-video clock offset before evaluating late-frame drop threshold
            if (referenceVideoTimestampUs > 0L && audioTimestampUs > 0L) {
                var offset = clockOffsetUs
                if (offset == null) {
                    val rawDiff = referenceVideoTimestampUs - audioTimestampUs
                    offset = if (abs(rawDiff) > MAX_AV_DRIFT_US * 4) rawDiff else 0L
                    clockOffsetUs = offset
                }
                var driftUs = (referenceVideoTimestampUs - offset) - audioTimestampUs
                if (abs(driftUs) > MAX_AV_DRIFT_US * 4) {
                    offset = referenceVideoTimestampUs - audioTimestampUs
                    clockOffsetUs = offset
                    driftUs = 0L
                }
                if (driftUs > MAX_AV_DRIFT_US) {
                    return
                }
            }

            val track = audioTrack ?: return
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.write(pcmBytes, 0, pcmBytes.size, AudioTrack.WRITE_NON_BLOCKING)
            }
        }
    }

    private fun stopLocked() {
        clockOffsetUs = null
        val track = audioTrack ?: return
        audioTrack = null
        try {
            track.pause()
            track.flush()
        } catch (_: Throwable) {
        }
        try {
            track.release()
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        synchronized(lock) {
            isEnabled = false
            stopLocked()
        }
    }
}
