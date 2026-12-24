package com.skyphone.overlay.webrtc

import android.content.Context
import android.os.SystemClock
import com.skyphone.overlay.OverlayLog
import com.skyphone.overlay.net.Credentials
import com.skyphone.overlay.net.SkydiveApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface RtcEvent {
    data object FirstSample : RtcEvent
    data object AudioFailure : RtcEvent
    data class Speaking(val active: Boolean) : RtcEvent
    data object ChannelOpen : RtcEvent
    data class SessionCreated(val raw: JSONObject, val atMs: Long) : RtcEvent
    data class InputAccepted(val raw: JSONObject) : RtcEvent
    data class CommandBatch(
        val batchSeq: Long?,
        val updates: List<RemoteCommandUpdate>,
        val receivedAtMs: Long,
    ) : RtcEvent
    data class StateChanged(val state: String) : RtcEvent
    data class ServerError(val code: String?, val message: String?) : RtcEvent
    data object ChannelLost : RtcEvent
    data object ServerClosed : RtcEvent
    data class Info(val message: String) : RtcEvent
}

data class RemoteCommandUpdate(
    val commandId: String,
    val op: String,
    val inputVideoCaptureNtpMs: Long?,
    val command: JSONObject,
)

class SkydiveRtcClient(
    private val context: Context,
    private val onPcm: ((ByteArray, Int, Int) -> Unit)? = null,
    private val onEvent: (RtcEvent) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioTrack: AudioTrack? = null
    private var dataChannel: DataChannel? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var statsJob: Job? = null
    private var connectStartMs = 0L
    @Volatile private var firstSample = true
    private val meter = TurnMeter { line -> scope.launch { OverlayLog.i(line) } }
    @Volatile private var muted = false
    @Volatile private var localCaptureEnabled = true

    private var releaseMic: Job? = null

    // All track changes and disposal run on the service's main thread.
    fun setMuted(value: Boolean, stopping: Boolean = false) {
        setAudioState(muteCloud = value, captureLocalPcm = !value, stopping = stopping)
    }

    fun setAudioState(muteCloud: Boolean, captureLocalPcm: Boolean = !muteCloud, stopping: Boolean = false) {
        releaseMic?.cancel()
        releaseMic = null
        muted = muteCloud
        localCaptureEnabled = !stopping && captureLocalPcm
        meter.setMuted(muteCloud)
        val muteHardware = stopping || (muteCloud && !localCaptureEnabled)
        audioDeviceModule?.setMicrophoneMute(muteHardware)
        if (muteCloud && !stopping) {
            if (muteHardware) {
                // ADM already zeroes PCM. Abrupt RTP suspension can leave the receiver's
                // jitter buffer holding the last syllable until the next unmute.
                releaseMic = scope.launch(Dispatchers.Main.immediate) {
                    delay(240)
                    audioTrack?.setEnabled(false)
                }
            } else {
                // Keep local PCM flowing to offline FunASR wake-word while immediately cutting cloud RTP audio.
                audioTrack?.setEnabled(false)
            }
        } else {
            audioTrack?.setEnabled(!muteCloud)
        }
    }

    fun duck(value: Boolean) {
        audioDeviceModule?.setSpeakerMute(value)
    }

    fun firstAction(receivedAtMs: Long) =
        meter.response(SystemClock.elapsedRealtime(), false, receivedAtMs)

    private var generation = 0L
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile
    var isChannelOpen: Boolean = false
        private set

    @Volatile
    var sessionId: String? = null
        private set

    fun createCapturerObserver(): Pair<SurfaceTextureHelper, CapturerObserver> {
        val f = ensureFactory()
        val egl = checkNotNull(eglBase)
        val helper = surfaceTextureHelper ?: SurfaceTextureHelper.create("SkyCaptureThread", egl.eglBaseContext)
            .also { surfaceTextureHelper = it }
        val vs = videoSource ?: f.createVideoSource(true).also { videoSource = it }
        return helper to vs.capturerObserver
    }

    companion object {
        private var initialized = false

        @Synchronized fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
                .builder(context.applicationContext).createInitializationOptions())
            initialized = true
        }

        fun buildSessionClose(eventId: String = UUID.randomUUID().toString()): JSONObject =
            JSONObject()
                .put("type", "session.close")
                .put("event_id", eventId)

        fun buildCommandResultsPayload(
            results: List<JSONObject>,
            heldModifiers: List<String>,
            eventId: String = UUID.randomUUID().toString(),
        ): JSONObject {
            val arr = JSONArray()
            for (r in results) arr.put(r)
            val held = JSONArray()
            for (m in heldModifiers) held.put(m)
            return JSONObject()
                .put("type", "computer.command.results")
                .put("event_id", eventId)
                .put("results", arr)
                .put("held_modifiers", held)
        }

        fun normalizeModifier(raw: String?): String? {
            var name = raw?.trim()?.lowercase() ?: return null
            for (prefix in listOf("left_", "left-", "left ", "left", "right_", "right-", "right ", "right")) {
                if (name.startsWith(prefix) && name.length > prefix.length) {
                    name = name.removePrefix(prefix)
                    break
                }
            }
            for (suffix in listOf("_left", "-left", " left", "left", "_right", "-right", " right", "right")) {
                if (name.endsWith(suffix) && name.length > suffix.length) {
                    name = name.removeSuffix(suffix)
                    break
                }
            }
            return when (name) {
                "shift" -> "shift"
                "alt", "option" -> "option"
                "ctrl", "control" -> "ctrl"
                "cmd", "command", "meta", "super" -> "cmd"
                else -> null
            }
        }

        fun symbolicHotkeyChord(name: String?, held: List<String> = emptyList()): String? {
            val normalized = name?.trim()?.lowercase()?.replace('-', '_') ?: return null
            val base = when (normalized) {
                "select_all", "selectall" -> "ctrl+a"
                "copy" -> "ctrl+c"
                "cut" -> "ctrl+x"
                "paste" -> "ctrl+v"
                "undo" -> "ctrl+z"
                "redo" -> "ctrl+shift+z"
                else -> return null
            }
            if ("option" in held) return null
            return if ("shift" in held && base == "ctrl+z") "ctrl+shift+z" else base
        }

        fun editorChord(raw: String, held: List<String>): String? {
            val trimmed = raw.trim()
            val parts = if (trimmed.contains('+') && trimmed.length > 1) {
                trimmed.split('+').map { it.trim() }
            } else {
                listOf(trimmed)
            }
            val key = parts.last().lowercase().replace("_", "").replace("-", "")
            if (key.isEmpty()) return null
            val mods = ArrayList(held)
            for (part in parts.dropLast(1)) {
                val mod = normalizeModifier(part) ?: return null
                if (mod !in mods) mods.add(mod)
            }
            if (mods.isEmpty()) return null
            val shift = "shift" in mods
            val option = "option" in mods
            val ctrlOrCmd = "ctrl" in mods || "cmd" in mods
            if (ctrlOrCmd && !option) {
                when (key) {
                    "a" -> if (!shift) return "ctrl+a"
                    "c" -> if (!shift) return "ctrl+c"
                    "x" -> if (!shift) return "ctrl+x"
                    "v" -> if (!shift) return "ctrl+v"
                    "z" -> return if (shift) "ctrl+shift+z" else "ctrl+z"
                    "y" -> if (!shift) return "ctrl+shift+z"
                }
            }
            return null
        }
    }

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        initialize(context)
        val egl = eglBase ?: EglBase.create().also { eglBase = it }
        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
        val adm = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseLowLatency(true)
            .setEnableVolumeLogger(false)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(error: String) = onEvent(RtcEvent.AudioFailure)
                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode,
                    error: String) = onEvent(RtcEvent.AudioFailure)
                override fun onWebRtcAudioRecordError(error: String) = onEvent(RtcEvent.AudioFailure)
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(error: String) = onEvent(RtcEvent.AudioFailure)
                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode,
                    error: String) = onEvent(RtcEvent.AudioFailure)
                override fun onWebRtcAudioTrackError(error: String) = onEvent(RtcEvent.AudioFailure)
            })
            .setSamplesReadyCallback { samples ->
                if (firstSample) {
                    firstSample = false
                    onEvent(RtcEvent.FirstSample)
                }
                val loud = !muted && TurnMeter.audible(ByteBuffer.wrap(samples.data), 700)
                if (localCaptureEnabled && samples.audioFormat == android.media.AudioFormat.ENCODING_PCM_16BIT) {
                    onPcm?.invoke(samples.data, samples.sampleRate, samples.channelCount)
                }
                meter.input(SystemClock.elapsedRealtime(), loud)?.let { onEvent(RtcEvent.Speaking(it)) }
            }
            .createAudioDeviceModule().also { audioDeviceModule = it }
        return PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()
            .also { factory = it }
    }

    suspend fun connect(
        creds: Credentials,
        proxyUrl: String?,
    ) {
        disconnectPeerOnly()
        connectStartMs = SystemClock.elapsedRealtime()
        val iceGatheringDone = CompletableDeferred<Unit>()
        val epoch = generation
        // A disposed peer may have already queued commands or a close callback.
        val emit: (RtcEvent) -> Unit = { event ->
            main.post {
                if (epoch == generation) {
                    if (event == RtcEvent.ChannelOpen) isChannelOpen = true
                    if (event == RtcEvent.ChannelLost) isChannelOpen = false
                    onEvent(event)
                }
            }
        }

        val f = ensureFactory()
        val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                OverlayLog.i("ICE state: $state (+${SystemClock.elapsedRealtime() - connectStartMs}ms)")
                emit(RtcEvent.StateChanged("ICE: $state"))
            }

            override fun onConnectionChange(state: PeerConnection.PeerConnectionState?) {
                OverlayLog.i("PeerConnection state: $state (+${SystemClock.elapsedRealtime() - connectStartMs}ms)")
                emit(RtcEvent.StateChanged("PC: $state"))
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                OverlayLog.i("ICE gathering: $state")
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    iceGatheringDone.complete(Unit)
                }
            }

            override fun onIceCandidate(candidate: IceCandidate?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {
                OverlayLog.i("Remote DataChannel")
            }

            override fun onRenegotiationNeeded() {}

            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val track = receiver?.track()
                OverlayLog.i("Remote track added")
                if (track is AudioTrack) {
                    track.setEnabled(true)
                    track.setVolume(1.0)
                    var firstDecoded = true
                    track.addSink { pcm, bits, _, _, _, _ ->
                        if (bits == 16 && TurnMeter.audible(pcm, 160)) {
                            val decoded = SystemClock.elapsedRealtime()
                            if (firstDecoded) {
                                firstDecoded = false
                                scope.launch { OverlayLog.i("voice remoteDecodedMs=${decoded - connectStartMs}") }
                            }
                            meter.response(decoded, true)
                        }
                    }
                }
            }
        }

        val pc = f.createPeerConnection(rtcConfig, observer) ?: error("createPeerConnection returned null")
        peerConnection = pc

        val vs = videoSource ?: f.createVideoSource(true).also { videoSource = it }
        val vt = videoTrack ?: f.createVideoTrack("video0", vs).also { videoTrack = it }
        val aConstraints = MediaConstraints()
        val asrc = audioSource ?: f.createAudioSource(aConstraints).also { audioSource = it }
        val at = audioTrack ?: f.createAudioTrack("audio0", asrc).also { audioTrack = it }

        val videoSender = pc.addTrack(vt, listOf("stream0"))
        val audioSender = pc.addTrack(at, listOf("stream0"))
        // Let WebRTC allocate bandwidth to speech before screen detail on constrained uplinks.
        audioSender?.let { sender ->
            runCatching {
                val params = sender.parameters
                params.encodings.firstOrNull()?.let {
                    it.bitratePriority = 2.0
                    if (!sender.setParameters(params)) OverlayLog.w("Audio priority unchanged")
                }
            }.onFailure { OverlayLog.w("Using default audio priority") }
        }

        videoSender?.let { sender ->
            val params = sender.parameters
            val enc = params.encodings.firstOrNull()
            if (enc != null) {
                enc.minBitrateBps = null
                enc.maxBitrateBps = 2_500_000
                enc.maxFramerate = 15
                runCatching { check(sender.setParameters(params)) }
                    .onSuccess { OverlayLog.i("Video RtpSender bitrate set: min=auto max=2500kbps maxFps=15") }
                    .onFailure { OverlayLog.w("Failed to set RtpSender parameters") }
            }
        }

        preferH264Baseline(f, pc)

        val dcInit = DataChannel.Init().apply {
            ordered = true
        }
        val dc = pc.createDataChannel("skydive_v1", dcInit)
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                val state = dc.state()
                OverlayLog.i("DataChannel skydive_v1 state=$state (+${SystemClock.elapsedRealtime() - connectStartMs}ms)")
                if (state == DataChannel.State.OPEN) {
                    emit(RtcEvent.ChannelOpen)
                } else if (state == DataChannel.State.CLOSED) {
                    emit(RtcEvent.ChannelLost)
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || buffer.binary) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val text = String(bytes, StandardCharsets.UTF_8)
                handleServerMessage(text, emit)
            }
        })
        dataChannel = dc

        val offerT0 = SystemClock.elapsedRealtime()
        val offer = createOffer(pc)
        setLocalDescription(pc, offer)
        withTimeoutOrNull(5000) { iceGatheringDone.await() }
        val localSdp = pc.localDescription?.description ?: error("Missing local SDP after ICE gathering")
        OverlayLog.i("Offer SDP ready in ${SystemClock.elapsedRealtime() - offerT0}ms (${localSdp.length} chars)")

        val hs = withContext(Dispatchers.IO) {
            val client = SkydiveApi.buildClient(proxyUrl)
            SkydiveApi.createSession(client, creds, localSdp)
        }
        sessionId = hs.sessionId
        OverlayLog.i(
            "Handshake HTTP 201 in ${hs.httpMs}ms " +
                "(total +${SystemClock.elapsedRealtime() - connectStartMs}ms, H264_in_answer=${hs.answerSdp.contains("H264/90000")})",
        )
        logAnswerSummary(hs.answerSdp)

        val answer = SessionDescription(SessionDescription.Type.ANSWER, hs.answerSdp)
        setRemoteDescription(pc, answer)
        startStatsLoop(pc)
    }

    fun sendCommandResults(results: List<JSONObject>, heldModifiers: List<String> = emptyList()): Boolean {
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN || results.isEmpty()) return false
        return sendDcText(buildCommandResultsPayload(results, heldModifiers).toString())
    }

    fun sendSessionClose(): Boolean {
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        return sendDcText(buildSessionClose().toString())
    }

    private fun sendDcText(payload: String): Boolean {
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val buf = ByteBuffer.wrap(payload.toByteArray(StandardCharsets.UTF_8))
        return dc.send(DataChannel.Buffer(buf, false))
    }

    private fun handleServerMessage(raw: String, onEvent: (RtcEvent) -> Unit) {
        val now = SystemClock.elapsedRealtime()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (val type = json.optString("type")) {
            "session.created" -> {
                OverlayLog.i("Event session.created (+${now - connectStartMs}ms since connect start)")
                onEvent(RtcEvent.SessionCreated(json, now))
            }
            "input.accepted" -> onEvent(RtcEvent.InputAccepted(json))
            "computer.commands" -> {
                val batchSeq = if (json.has("batch_seq")) json.optLong("batch_seq") else null
                val arr = json.optJSONArray("updates") ?: JSONArray()
                val updates = ArrayList<RemoteCommandUpdate>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val op = item.optString("op", "")
                    // Previews and cancellations are neither executed nor shown as activity.
                    if (op.isNotEmpty() && op != "ready") continue
                    val cmd = item.optJSONObject("command") ?: continue
                    val commandId = item.optString("command_id", "")
                    val ntp = if (item.has("input_video_capture_ntp_ms")) {
                        item.optLong("input_video_capture_ntp_ms")
                    } else {
                        null
                    }
                    updates.add(RemoteCommandUpdate(commandId, op, ntp, cmd))
                }
                if (updates.isNotEmpty()) {
                    onEvent(RtcEvent.CommandBatch(batchSeq, updates, now))
                }
            }
            "computer.safety.started" -> onEvent(RtcEvent.Info("computer.safety.started"))
            "computer.safety.finished" -> onEvent(RtcEvent.Info("computer.safety.finished"))
            "error" -> {
                val err = json.optJSONObject("error") ?: json
                onEvent(RtcEvent.ServerError(err.optString("code").ifEmpty { null }, err.optString("message").ifEmpty { null }))
            }
            "closed", "session.closed" -> {
                OverlayLog.i("Event $type from server")
                onEvent(RtcEvent.ServerClosed)
            }
            "telemetry.report" -> {}
            else -> OverlayLog.i("Unhandled event")
        }
    }

    private fun preferH264Baseline(f: PeerConnectionFactory, pc: PeerConnection) {
        val caps = f.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) ?: return
        val h264Baseline = caps.codecs.filter {
            it.name.equals("H264", ignoreCase = true) &&
                it.parameters["profile-level-id"]?.equals("42e01f", ignoreCase = true) == true
        }
        val otherH264 = caps.codecs.filter {
            it.name.equals("H264", ignoreCase = true) && it !in h264Baseline
        }
        val rest = caps.codecs.filter { !it.name.equals("H264", ignoreCase = true) && !it.name.equals("rtx", ignoreCase = true) }
        if (h264Baseline.isNotEmpty()) {
            val ordered: List<RtpCapabilities.CodecCapability> = h264Baseline + otherH264 + rest
            for (t in pc.transceivers) {
                if (t.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) {
                    t.setCodecPreferences(ordered)
                    OverlayLog.i("Video codec preference set: H264/42e01f first (${ordered.size} codecs)")
                }
            }
        }
    }

    private fun logAnswerSummary(sdp: String) {
        val candidateCount = sdp.lineSequence().count { it.startsWith("a=candidate:") }
        OverlayLog.i("Answer candidate count=$candidateCount")
    }

    private fun startStatsLoop(pc: PeerConnection) {
        statsJob?.cancel()
        var lastBytes = 0L
        var lastFramesSent = 0L
        var lastAt = SystemClock.elapsedRealtime()
        statsJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(5000)
                val currentPc = peerConnection ?: break
                if (currentPc !== pc) break
                currentPc.getStats { report ->
                    var outVideo = false
                    var encoder = ""
                    var fps = 0.0
                    var bytesSent = 0L
                    var framesSent = 0L
                    var frameW = 0L
                    var frameH = 0L
                    var rttMs = -1.0
                    for (s in report.statsMap.values) {
                        if (s.type == "outbound-rtp" && s.members["kind"] == "video") {
                            outVideo = true
                            encoder = s.members["encoderImplementation"]?.toString().orEmpty()
                            fps = (s.members["framesPerSecond"] as? Number)?.toDouble() ?: 0.0
                            bytesSent = (s.members["bytesSent"] as? Number)?.toLong() ?: 0L
                            framesSent = (s.members["framesSent"] as? Number)?.toLong() ?: 0L
                            frameW = (s.members["frameWidth"] as? Number)?.toLong() ?: 0L
                            frameH = (s.members["frameHeight"] as? Number)?.toLong() ?: 0L
                        }
                        if (s.type == "candidate-pair" && s.members["state"] == "succeeded") {
                            val rtt = (s.members["currentRoundTripTime"] as? Number)?.toDouble()
                            if (rtt != null) rttMs = rtt * 1000.0
                        }
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (outVideo) {
                        val elapsedMs = (now - lastAt).coerceAtLeast(1)
                        val kbps = (bytesSent - lastBytes) * 8.0 / elapsedMs
                        val avgFps = (framesSent - lastFramesSent) * 1000.0 / elapsedMs
                        OverlayLog.i(
                            "RTC video ${frameW}x${frameH} fps=${"%.1f".format(fps)} avgFps=${"%.1f".format(avgFps)} " +
                                "kbps=${"%.0f".format(kbps)} framesSent=$framesSent encoder=$encoder rtt=${"%.1f".format(rttMs)}ms",
                        )
                        lastBytes = bytesSent
                        lastFramesSent = framesSent
                        lastAt = now
                    }
                }
            }
        }
    }

    private suspend fun createOffer(pc: PeerConnection): SessionDescription =
        suspendCancellableCoroutine { cont ->
            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc != null) cont.resume(desc) else cont.resumeWithException(IllegalStateException("null offer"))
                }

                override fun onCreateFailure(error: String?) {
                    cont.resumeWithException(IllegalStateException("createOffer failed: $error"))
                }

                override fun onSetSuccess() {}
                override fun onSetFailure(error: String?) {}
            }, MediaConstraints())
        }

    private suspend fun setLocalDescription(pc: PeerConnection, desc: SessionDescription) =
        suspendCancellableCoroutine<Unit> { cont ->
            pc.setLocalDescription(object : SdpObserver {
                override fun onSetSuccess() = cont.resume(Unit)
                override fun onSetFailure(error: String?) =
                    cont.resumeWithException(IllegalStateException("setLocalDescription failed: $error"))

                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onCreateFailure(p0: String?) {}
            }, desc)
        }

    private suspend fun setRemoteDescription(pc: PeerConnection, desc: SessionDescription) =
        suspendCancellableCoroutine<Unit> { cont ->
            pc.setRemoteDescription(object : SdpObserver {
                override fun onSetSuccess() = cont.resume(Unit)
                override fun onSetFailure(error: String?) =
                    cont.resumeWithException(IllegalStateException("setRemoteDescription failed: $error"))

                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onCreateFailure(p0: String?) {}
            }, desc)
        }

    // Retain the same tracks, capturer and MediaProjection across peer replacements.
    fun disconnectPeerOnly() {
        generation++
        sessionId = null
        statsJob?.cancel()
        isChannelOpen = false
        runCatching { dataChannel?.unregisterObserver() }
        runCatching { peerConnection?.close() }
        runCatching { dataChannel?.dispose() }
        dataChannel = null
        runCatching { peerConnection?.dispose() }
        peerConnection = null
    }

    fun close() {
        releaseMic?.cancel()
        disconnectPeerOnly()
        runCatching { videoTrack?.dispose() }
        runCatching { audioTrack?.dispose() }
        runCatching { videoSource?.dispose() }
        runCatching { audioSource?.dispose() }
        videoTrack = null
        audioTrack = null
        videoSource = null
        audioSource = null
        runCatching { surfaceTextureHelper?.dispose() }
        surfaceTextureHelper = null
        runCatching { factory?.dispose() }
        factory = null
        runCatching { audioDeviceModule?.release() }
        audioDeviceModule = null
        runCatching { eglBase?.release() }
        eglBase = null
        scope.cancel()
    }
}
