package com.skyphone.overlay.caption

import kotlin.math.sqrt

/**
 * Capture just enough speech for one provisional decode. Never pad the stream
 * used to produce normal partials and the final transcript.
 */
internal class FirstCaption(private val rate: Int) {
    private val lead = ArrayDeque<FloatArray>()
    private var count = 0
    private var voiced = 0
    private var elapsed = 0
    private var done = false

    fun push(frame: FloatArray, playback: Boolean): FloatArray? {
        if (done || frame.isEmpty()) return null
        var energy = 0f
        for (v in frame) energy += v * v
        val strong = sqrt(energy / frame.size) * 32768 >= if (playback) 1100f else 360f
        if (elapsed == 0 && !strong) {
            lead.addLast(frame)
            count += frame.size
            while (lead.isNotEmpty() && count - lead.first().size >= rate / 20)
                count -= lead.removeFirst().size
            return null
        }
        lead.addLast(frame)
        count += frame.size
        elapsed += frame.size
        if (strong) voiced += frame.size
        // A transient click isn't a reason to launch another inference.
        if (elapsed >= rate / 20 && voiced < rate / 50) {
            elapsed = 0
            voiced = 0
            lead.clear()
            count = 0
            return null
        }
        if (elapsed < rate * 29 / 100) return null
        done = true
        val result = if (voiced >= rate / 10) {
            // The first Paraformer window needs ~640 ms. Supply silence on this copy only.
            val input = FloatArray(maxOf(rate * 7 / 10, count))
            var i = 0
            for (chunk in lead) {
                chunk.copyInto(input, i)
                i += chunk.size
            }
            input
        } else null
        lead.clear()
        return result
    }
}

// The rest of the first syllables can change substantially with more context.
internal fun firstHan(text: String): String =
    text.trimStart().firstOrNull()?.takeIf { it in '一'..'鿿' }?.toString().orEmpty()
