package com.skyphone.overlay.service

import android.content.Context
import android.media.*
import android.os.Handler
import android.os.Looper

/**
 * Manages audio routing and detects external video/livestream playback without
 * killing the session or forcing media players into low-quality earpiece mode.
 */
class VoiceAudio(
    context: Context,
    private val focusChanged: (Int) -> Unit,
    private val mediaPlaybackChanged: (Boolean) -> Unit = {},
) : AudioDeviceCallback() {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private var hasFocus = false
    private var commMode = false
    private var lastExternalMedia = false

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setOnAudioFocusChangeListener({ change ->
            if (active) {
                if (change == AudioManager.AUDIOFOCUS_LOSS) hasFocus = false
                focusChanged(change)
            }
        }, handler)
        .build()

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            if (!active) return
            val playing = hasExternalMedia(configs)
            if (playing != lastExternalMedia) {
                lastExternalMedia = playing
                mediaPlaybackChanged(playing)
            }
        }
    }

    private fun hasExternalMedia(configs: List<AudioPlaybackConfiguration>): Boolean =
        configs.any { cfg ->
            cfg.audioAttributes.usage in setOf(
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_GAME,
                AudioAttributes.USAGE_UNKNOWN,
            )
        }

    val isPhoneCallActive: Boolean
        get() = manager.mode == AudioManager.MODE_IN_CALL || manager.mode == AudioManager.MODE_RINGTONE

    fun start() {
        check(!manager.isMicrophoneMute)
        active = true
        requestDuckFocus()
        manager.registerAudioDeviceCallback(this, handler)
        manager.registerAudioPlaybackCallback(playbackCallback, handler)
        val initialMedia = runCatching { hasExternalMedia(manager.activePlaybackConfigurations) }.getOrDefault(false) ||
            runCatching { manager.isMusicActive }.getOrDefault(false)
        lastExternalMedia = initialMedia
        setCommunicationActive(!initialMedia)
        if (initialMedia) {
            handler.post { if (active) mediaPlaybackChanged(true) }
        }
    }

    fun requestDuckFocus() {
        if (!active || hasFocus || isPhoneCallActive) return
        val res = runCatching { manager.requestAudioFocus(focus) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        hasFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    fun releaseFocusForMedia() {
        if (!hasFocus) return
        hasFocus = false
        runCatching { manager.abandonAudioFocusRequest(focus) }
    }

    fun setCommunicationActive(conversing: Boolean) {
        if (!active) return
        if (isPhoneCallActive) return
        if (conversing) {
            if (!commMode) {
                commMode = true
                runCatching { manager.mode = AudioManager.MODE_IN_COMMUNICATION }
            }
            route()
        } else if (commMode) {
            commMode = false
            runCatching { manager.clearCommunicationDevice() }
            runCatching { manager.mode = AudioManager.MODE_NORMAL }
        }
    }

    override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
        if (commMode) route()
    }

    override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
        if (commMode) route()
    }

    private fun route() {
        if (!active || !commMode || isPhoneCallActive) return
        val devices = manager.availableCommunicationDevices
        val preferred = devices.firstOrNull { it.type in setOf(AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID) }
            ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        if (preferred != null && manager.communicationDevice?.id != preferred.id) {
            runCatching { manager.setCommunicationDevice(preferred) }
        }
    }

    fun close() {
        if (!active) return
        active = false
        runCatching { manager.unregisterAudioPlaybackCallback(playbackCallback) }
        runCatching { manager.unregisterAudioDeviceCallback(this) }
        if (commMode) {
            commMode = false
            runCatching { manager.clearCommunicationDevice() }
            if (!isPhoneCallActive) runCatching { manager.mode = AudioManager.MODE_NORMAL }
        }
        hasFocus = false
        runCatching { manager.abandonAudioFocusRequest(focus) }
    }
}
