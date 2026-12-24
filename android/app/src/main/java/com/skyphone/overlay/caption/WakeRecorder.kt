package com.skyphone.overlay.caption

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.skyphone.overlay.OverlayLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated 16 kHz local microphone reader used ONLY while WebRTC's outbound
 * AudioTrack is disabled (which causes WebRTC to stop its own AudioRecord).
 * Audio never leaves the device; closing joins the reader thread before returning
 * so WebRTC can reclaim the hardware microphone without overlap.
 */
internal class WakeRecorder(
    private val onPcm: (ByteArray, Int) -> Unit,
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val thread: Thread

    init {
        thread = Thread({ recordLoop() }, "SkyWakeRecorder").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecord(source: Int, rate: Int, bufSize: Int): AudioRecord? = runCatching {
        AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
            .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            ?: run { null }
    }.getOrNull()

    @SuppressLint("MissingPermission")
    private fun recordLoop() {
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            OverlayLog.w("WakeRecorder invalid minBufferSize=$minBuf")
            return
        }
        val bufSize = (minBuf * 2).coerceAtLeast(6400)
        val record = createRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, bufSize)
            ?: createRecord(MediaRecorder.AudioSource.MIC, rate, bufSize)
        if (record == null) {
            OverlayLog.w("WakeRecorder failed to initialize AudioRecord")
            return
        }
        val aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId) else null
        }.getOrNull()
        val ns = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId) else null
        }.getOrNull()
        try {
            runCatching { aec?.enabled = true }
            runCatching { ns?.enabled = true }
            if (!running.get()) return
            record.startRecording()
            OverlayLog.i("WakeRecorder started 16kHz (aec=${aec?.enabled == true})")
            // 20 ms chunks at 16 kHz mono PCM16 = 640 bytes.
            val chunk = ByteArray(640)
            while (running.get()) {
                val read = record.read(chunk, 0, chunk.size)
                if (read > 0 && running.get()) {
                    onPcm(if (read == chunk.size) chunk else chunk.copyOf(read), rate)
                } else if (read < 0) {
                    break
                }
            }
        } catch (t: Throwable) {
            OverlayLog.w("WakeRecorder stopped on error: ${t.javaClass.simpleName}")
        } finally {
            runCatching { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { record.release() }
            OverlayLog.i("WakeRecorder released")
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        thread.interrupt()
        runCatching { thread.join(350) }
    }
}
