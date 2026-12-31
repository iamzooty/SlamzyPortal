package com.slamzy.portal.node.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import androidx.core.content.ContextCompat
import com.slamzy.portal.core.protocol.FrameFragmenter
import com.slamzy.portal.core.protocol.PortalChannel
import com.slamzy.portal.core.protocol.PortalFrame
import com.slamzy.portal.core.protocol.PortalOpcode
import com.slamzy.portal.core.protocol.PortalProtocol
import com.slamzy.portal.core.transport.ConnectionConstants
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AudioCapturePipeline(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val onAudioFrame: (PortalFrame) -> Unit,
    private val onError: (Throwable) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private val sequenceCounter = AtomicInteger(0)
    private val frameIdCounter = AtomicInteger(0)
    private val fragmenter = FrameFragmenter(PortalProtocol.DEFAULT_MAX_FRAGMENT_PAYLOAD)

    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null

    fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!hasRecordPermission()) {
            return false
        }

        val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(ConnectionConstants.AUDIO_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val frameBytes = ConnectionConstants.AUDIO_FRAME_SAMPLES *
            ConnectionConstants.AUDIO_CHANNELS *
            (ConnectionConstants.AUDIO_BITS_PER_SAMPLE / 8)

        val minBuf = AudioRecord.getMinBufferSize(
            ConnectionConstants.AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameBytes * 4)

        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (t: Throwable) {
            onError(t)
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        audioRecord = record
        running.set(true)
        record.startRecording()

        val thread = Thread({ readLoop(record, frameBytes) }, "slamzy-audio-capture")
        captureThread = thread
        thread.start()
        return true
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            releaseRecord()
            return
        }
        runCatching { audioRecord?.stop() }
        runCatching { captureThread?.join(500L) }
        captureThread = null
        releaseRecord()
    }

    private fun releaseRecord() {
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    private fun readLoop(record: AudioRecord, frameBytes: Int) {
        val pcmBuffer = ByteArray(frameBytes)
        try {
            while (running.get()) {
                var offset = 0
                while (offset < frameBytes && running.get()) {
                    val read = record.read(pcmBuffer, offset, frameBytes - offset)
                    if (read <= 0) {
                        break
                    }
                    offset += read
                }
                if (offset == frameBytes && running.get()) {
                    val payload = pcmBuffer.copyOf()
                    val frameId = frameIdCounter.incrementAndGet()
                    val baseSeq = sequenceCounter.get()
                    val tsUs = System.nanoTime() / 1_000L
                    val fragments = fragmenter.fragment(
                        opcode = PortalOpcode.AUDIO_PCM_FRAME,
                        channel = PortalChannel.AUDIO,
                        flags = 0,
                        baseSequence = baseSeq,
                        frameId = frameId,
                        timestampUs = tsUs,
                        payload = payload
                    )
                    sequenceCounter.addAndGet(fragments.size)
                    for (frag in fragments) {
                        onAudioFrame(frag)
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                onError(t)
            }
        }
    }
}
