package com.skyphone.overlay.caption

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A bounded copy of PCM for offline FunASR subtitles. Never block the RTC callback. */
internal class LiveTranscriber(
    context: Context,
    private val failed: () -> Unit,
    private val caption: (String, Boolean) -> Unit,
) : AutoCloseable {
    private data class Frame(val pcm: ByteArray, val channels: Int, val rate: Int, val epoch: Long, val id: Long)
    private val main = Handler(Looper.getMainLooper())
    private val frames = Channel<Frame>(200, BufferOverflow.DROP_OLDEST)
    private var serial = 0L
    @Volatile private var epoch = 0L
    @Volatile private var enabled = true
    @Volatile var wakeMode = false
    @Volatile private var closed = false
    private val assets = context.applicationContext.assets
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val worker = CoroutineScope(Dispatchers.Default).launch {
        try {
            // A rapid stop/restart must not load two copies of the model simultaneously.
            modelLock.withLock {
                val model = OnlineModelConfig(
                    paraformer = OnlineParaformerModelConfig(
                        encoder = "funasr/encoder.int8.onnx",
                        decoder = "funasr/decoder.int8.onnx"
                    ),
                    tokens = "funasr/tokens.txt",
                    numThreads = 2,
                    modelType = "paraformer"
                )
                val recognizer = OnlineRecognizer(assets, OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                    modelConfig = model, enableEndpoint = false
                ))
                try { consume(recognizer) } finally { recognizer.release() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            frames.cancel()
            main.post { if (!closed) failed() }
        }
    }

    private fun firstCharacter(recognizer: OnlineRecognizer, input: FloatArray, rate: Int): String {
        val prefix = recognizer.createStream()
        try {
            prefix.acceptWaveform(input, rate)
            if (!recognizer.isReady(prefix)) return ""
            recognizer.decode(prefix)
            return firstHan(recognizer.getResult(prefix).text)
        } finally { prefix.release() }
    }

    private fun publish(token: Long, text: String, final: Boolean) {
        main.post { if (!closed && enabled && token == epoch) caption(text, final) }
    }

    private suspend fun consume(recognizer: OnlineRecognizer) {
        var stream: OnlineStream? = null
        var audio = CaptionAudio(16000)
        var last: Frame? = null
        var previous = ""
        var pollIn = 0
        var first: FirstCaption? = null
        var draft = ""
        try {
            for (frame in frames) {
                currentCoroutineContext().ensureActive()
                if (!enabled || epoch != frame.epoch) continue
                val prior = last
                if (prior == null || prior.rate != frame.rate || prior.epoch != frame.epoch ||
                    prior.id + 1 != frame.id) {
                    stream?.release()
                    stream = null
                    audio = CaptionAudio(frame.rate)
                    first = null
                    draft = ""
                    pollIn = 0
                    previous = ""
                }
                last = frame
                if (pollIn <= 0) {
                    audio.mediaPlaying = runCatching { audioManager.isMusicActive }.getOrDefault(false)
                    pollIn = frame.rate / 2
                }
                audio.wakeListening = wakeMode
                pollIn -= frame.pcm.size / (2 * frame.channels)
                var prefix: FloatArray? = null
                val final = audio.accept(samples(frame.pcm, frame.channels)) { input ->
                    val current = stream ?: recognizer.createStream().also {
                        stream = it
                        first = FirstCaption(frame.rate)
                    }
                    current.acceptWaveform(input, frame.rate)
                    if (prefix == null) prefix = first?.push(input, audio.mediaPlaying)
                }
                val current = stream ?: continue
                // Prefer a regular result when already available. Never wait for a draft.
                if (!final && !recognizer.isReady(current)) prefix?.let {
                    first = null
                    draft = firstCharacter(recognizer, it, frame.rate)
                    if (draft.isNotEmpty()) publish(frame.epoch, draft, false)
                }
                if (final) {
                    // Flush Paraformer's right context immediately instead of waiting for more mic audio.
                    current.acceptWaveform(FloatArray(frame.rate * 8 / 10), frame.rate)
                    current.inputFinished()
                }
                var decoded = false
                while (recognizer.isReady(current)) {
                    currentCoroutineContext().ensureActive()
                    recognizer.decode(current)
                    decoded = true
                }
                if (decoded || final) {
                    val text = cleanTranscript(recognizer.getResult(current).text)
                    if (text.isNotEmpty() && (final || text != previous)) {
                        first = null
                        if (final || text != draft) publish(frame.epoch, text, final)
                        draft = ""
                        previous = text
                    } else if (final && draft.isNotEmpty()) {
                        publish(frame.epoch, "", true)
                    }
                }
                if (final) {
                    current.release()
                    stream = null
                    first = null
                    draft = ""
                    previous = ""
                }
            }
        } finally { stream?.release() }
    }

    fun offer(pcm: ByteArray, rate: Int, channels: Int = 1) {
        val token = epoch
        if (!enabled || closed || rate !in 8000..96000 || channels !in 1..2 || pcm.size < 2*channels) return
        frames.trySend(Frame(pcm.copyOf(), channels, rate, token, serial++))
    }

    fun listen(on: Boolean) {
        if (enabled != on) {
            enabled = false
            epoch++
            enabled = on
        }
    }

    override fun close() {
        closed = true
        frames.cancel()
        worker.cancel()
    }

    private companion object {
        val modelLock = Mutex()
    }
}
