package com.skyphone.overlay.caption

import kotlin.math.sqrt

/** Mono PCM16 from the local recorder or WebRTC. Never change the RTC buffer. */
internal fun samples(pcm: ByteArray, channels: Int): FloatArray {
    fun value(offset: Int) = (pcm[offset].toInt() and 255) or (pcm[offset + 1].toInt() shl 8)
    return FloatArray(pcm.size / (2 * channels)) { i ->
        val offset = i * 2 * channels
        if (channels == 1) value(offset) / 32768f
        else (value(offset) + value(offset + 2)) / 65536f
    }
}

/**
 * Keep a short pre-roll for initial consonants. Only skip audio between utterances,
 * never gate individual phonemes. Levels are measured in PCM16 units.
 */
internal class CaptionAudio(private val rate: Int) {
    private val lead = ArrayDeque<FloatArray>()
    private var retained = 0
    private var floor = 45f
    private var peak = 0f
    private var attack = 0
    private var quiet = 0
    private var duration = 0
    private var active = false
    var mediaPlaying = false
    var wakeListening = false

    fun accept(data: FloatArray, feed: (FloatArray) -> Unit): Boolean {
        if (data.isEmpty()) return false
        var power = 0f
        for (sample in data) power += sample * sample
        val rms = sqrt(power / data.size) * 32768f
        // In wake-word standby, hardware AEC cancels most speaker output; keep threshold low enough
        // to hear normal user voice over a livestream and segment every ~4s so right-context flushes promptly.
        val threshold = when {
            wakeListening -> (floor * 1.9f).coerceIn(85f, 320f)
            mediaPlaying -> (floor * 2.5f).coerceIn(420f, 980f)
            else -> (floor * 2.5f).coerceIn(95f, 520f)
        }
        if (!active) {
            lead.addLast(data)
            retained += data.size
            while (lead.size > 1 && retained - lead.first().size >= rate * 18 / 100)
                retained -= lead.removeFirst().size
            if (rms < threshold) {
                floor += (rms - floor) * .04f
                attack = 0
                return false
            }
            attack += data.size
            val minAttack = rate / (if (!wakeListening && mediaPlaying) 25 else 50)
            if (attack < minAttack) return false
            active = true
            peak = rms
            lead.forEach(feed)
            lead.clear()
            retained = 0
        } else {
            if (rms > peak) peak = rms else peak = maxOf(threshold, peak * .995f)
            feed(data)
        }
        duration += data.size
        val releaseLevel = if (wakeListening) maxOf(threshold * .88f, peak * .42f) else threshold * .85f
        quiet = if (rms < releaseLevel) quiet + data.size else 0
        val quietNeeded = if (wakeListening) rate * 24 / 100 else rate * 45 / 100
        val maxDuration = if (wakeListening) rate * 4 else rate * 22
        if (quiet < quietNeeded && duration < maxDuration) return false
        active = false
        peak = 0f
        duration = 0
        attack = 0
        quiet = 0
        return true
    }
}

private val hanSpace = Regex("(?<=[一-鿿]) +(?=[一-鿿])")
private val appName = Regex(
    "(打开|启动|进入|切换到|回到|退出|关闭|运行|前往|在|用|去)\\s*" +
        "(哔哩哔哩|比利比利|哔里哔里|哔哩哔里|bili\\s*bili|b\\s*[站战]|[必毕哔]站|微新|威信|微讯|抖因|逗音|小红薯|淘包|支富宝)" +
        "(?=$|[，。！？、\\s]|搜索|播放|看|发|的|里|上|扫|帮|找|打开|给|查看|直播|视频|首页|然后)",
    RegexOption.IGNORE_CASE
)

/** Correct common homophones only in app-control contexts, never in the audio sent upstream. */
internal fun cleanTranscript(raw: String): String {
    val text = raw.trim().replace(hanSpace, "").takeLast(160)
    val corrected = appName.replace(text) { match ->
        val app = when (match.groupValues[2]) {
            "微新", "威信", "微讯" -> "微信"
            "抖因", "逗音" -> "抖音"
            "淘包" -> "淘宝"
            "小红薯" -> "小红书"
            "支富宝" -> "支付宝"
            else -> "哔哩哔哩"
        }
        match.groupValues[1] + app
    }
    return corrected.replace(hanSpace, "")
}
