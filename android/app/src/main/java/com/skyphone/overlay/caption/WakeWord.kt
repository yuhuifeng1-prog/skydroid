package com.skyphone.overlay.caption

import android.content.Context

internal object WakeWord {
    const val PREF_ENABLED = "wake_enabled"
    const val PREF_KEY = "wake_word"
    const val PREF_VARIANTS = "wake_variants"
    const val DEFAULT_PHRASE = "你好小天"

    private val splitter = Regex("[，,、；;\\r\\n]+")
    private val stripNoise = Regex("[\\s\\p{Punct}，。！？、·“”‘’《》【】（）—…]+")

    fun normalize(raw: String): String = raw.replace(stripNoise, "").lowercase()

    fun cleanSingle(raw: String?): String =
        raw?.trim()?.replace(stripNoise, "")?.take(16).orEmpty()

    fun sanitizeConfigured(raw: String?): String {
        val first = raw?.split(splitter)?.map(::cleanSingle)?.firstOrNull { it.length >= 2 }.orEmpty()
        return first.ifEmpty { DEFAULT_PHRASE }
    }

    fun parsePhraseList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(splitter)
            .map(::cleanSingle)
            .filter { it.length >= 2 }
            .distinctBy { it.lowercase() }
            .take(6)
    }

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
            .getBoolean(PREF_ENABLED, true)

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_ENABLED, value).apply()
    }

    fun current(context: Context): String {
        val prefs = context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
        return sanitizeConfigured(prefs.getString(PREF_KEY, DEFAULT_PHRASE))
    }

    fun allPhrases(context: Context): List<String> {
        val prefs = context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
        val primary = sanitizeConfigured(prefs.getString(PREF_KEY, DEFAULT_PHRASE))
        val extra = parsePhraseList(prefs.getString(PREF_VARIANTS, ""))
        return (listOf(primary) + extra).distinctBy { it.lowercase() }.take(6)
    }

    /** Save user-typed wake word(s). Supports comma-separated aliases; replaces old settings cleanly. */
    fun save(context: Context, rawInput: String): List<String> {
        val parsed = parsePhraseList(rawInput)
        val finalPhrases = parsed.ifEmpty { listOf(DEFAULT_PHRASE) }
        val primary = finalPhrases.first()
        val extras = finalPhrases.drop(1).joinToString("\n")
        context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_KEY, primary)
            .putString(PREF_VARIANTS, extras)
            .apply()
        return finalPhrases
    }

    /**
     * Save wake word captured directly from user voice recording via offline FunASR.
     * When appendVariant is true, keeps primary phrase and adds the newly recognized
     * pronunciation spelling so noisy livestreams match reliably.
     */
    fun saveFromRecording(context: Context, recognized: String, appendVariant: Boolean): List<String>? {
        val cleaned = cleanSingle(recognized)
        if (cleaned.length < 2) return null
        val updated = if (appendVariant) {
            (allPhrases(context) + cleaned).distinctBy { it.lowercase() }.take(6)
        } else {
            listOf(cleaned)
        }
        val primary = updated.first()
        val extras = updated.drop(1).joinToString("\n")
        context.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_KEY, primary)
            .putString(PREF_VARIANTS, extras)
            .apply()
        return updated
    }

    fun matchPhrase(transcript: String, configuredPhrases: List<String>): String? {
        val text = normalize(transcript)
        if (text.length < 2) return null
        for (phrase in configuredPhrases) {
            val target = normalize(phrase)
            if (target.length >= 2 && text.contains(target)) {
                return phrase
            }
        }
        return null
    }

    fun matches(transcript: String, configured: String = DEFAULT_PHRASE): Boolean {
        val list = parsePhraseList(configured).ifEmpty { listOf(sanitizeConfigured(configured)) }
        return matchPhrase(transcript, list) != null
    }

    fun matches(transcript: String, configuredPhrases: List<String>): Boolean =
        matchPhrase(transcript, configuredPhrases) != null
}
