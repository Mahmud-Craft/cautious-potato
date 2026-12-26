package com.aura.live.core

import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * The small set of emotional colours MAX can recognise from what the user
 * actually says. This is transcript-based on purpose: Gemini Live does not
 * expose reliable prosody, so MAX never pretends to read a voice it cannot
 * hear. It reads words, adapts its tone, and says nothing about "detecting"
 * an emotion.
 */
enum class Mood {
    NEUTRAL,
    WARM,
    PLAYFUL,
    CONCERNED,
    FOCUSED,
    CELEBRATING,
    TIRED
}

data class MoodReading(
    val mood: Mood,
    val confidence: Float,
    val note: String,
    val at: Long
)

/**
 * Deterministic keyword scorer. It runs locally, has no model download, and is
 * deliberately conservative: one weak keyword is enough to lean the tone, but
 * only repeated or strong signals are treated as certain. Words are matched
 * case-insensitively on whole tokens where possible, so "great" does not fire
 * inside "greatest" debt.
 */
object EmotionEngine {

    private class Signal(val mood: Mood, val weight: Float, val words: List<String>)

    private val signals = listOf(
        Signal(
            Mood.CONCERNED, 1.6f, listOf(
                "sad", "upset", "crying", "cry", "anxious", "anxiety", "worried",
                "worry", "stressed", "stress", "depressed", "alone", "lonely",
                "afraid", "scared", "hurt", "broken", "overwhelmed", "panic",
                "দুঃখ", "কষ্ট", "টেনশন", "চিন্তা", "ভয়", "একা", "কাঁদ",
                "दुख", "तनाव", "परेशान", "डर", "अकेला"
            )
        ),
        Signal(
            Mood.TIRED, 1.4f, listOf(
                "tired", "exhausted", "sleepy", "drained", "burnt out", "burned out",
                "no energy", "long day", "can't sleep", "cant sleep",
                "ক্লান্ত", "ঘুম", "পরিশ্রম", "थका", "नींद", "थकान"
            )
        ),
        Signal(
            Mood.PLAYFUL, 1.3f, listOf(
                "haha", "lol", "joking", "kidding", "funny", "silly", "tease",
                "মজা", "হাসি", "ঠাট্টা", "मजाक", "हँसी"
            )
        ),
        Signal(
            Mood.CELEBRATING, 1.4f, listOf(
                "awesome", "amazing", "great", "perfect", "finally", "we did it",
                "it worked", "success", "won", "passed", "excited", "happy",
                "দারুণ", "খুশি", "সফল", "হয়ে গেছে", "शानदार", "खुश", "सफल"
            )
        ),
        Signal(
            Mood.FOCUSED, 1.0f, listOf(
                "code", "build", "debug", "deadline", "plan", "working on",
                "fix", "deploy", "study", "exam", "meeting",
                "কাজ", "কোড", "পরীক্ষা", "डेडलाइन", "काम", "कोड", "परीक्षा"
            )
        ),
        Signal(
            Mood.WARM, 1.2f, listOf(
                "thank you", "thanks", "grateful", "appreciate", "love you",
                "good job", "well done", "proud of you",
                "ধন্যবাদ", "ভালোবাসি", "শাবাশ", "धन्यवाद", "प्यार", "शाबाश"
            )
        )
    )

    /** Fragments that invert a mood: "not great" must not celebrate. */
    private val negations = listOf(
        "not", "isn't", "isnt", "wasn't", "wasnt", "don't", "dont", "never",
        "না", "नहीं", "नही"
    )

    fun analyze(text: String, now: Long = System.currentTimeMillis()): MoodReading {
        val clean = text.trim().lowercase()
        if (clean.isEmpty()) return MoodReading(Mood.NEUTRAL, 0f, "", now)

        val scores = HashMap<Mood, Float>()
        for (signal in signals) {
            for (word in signal.words) {
                var index = clean.indexOf(word)
                while (index >= 0) {
                    val before = clean.substring(0, index).trimEnd()
                    val negated = negations.any { word0 ->
                        before.endsWith(word0) &&
                            (before.length == word0.length ||
                                !before[before.length - word0.length - 1].isLetterOrDigit())
                    }
                    val boundaryOk = index == 0 || !clean[index - 1].isLetterOrDigit()
                    val end = index + word.length
                    val endOk = end == clean.length || !clean[end].isLetterOrDigit()
                    if (boundaryOk && endOk) {
                        if (negated) {
                            when (signal.mood) {
                                // "not great", "not happy": a negated positive is
                                // a mild negative signal, not a celebration.
                                Mood.CELEBRATING, Mood.WARM, Mood.PLAYFUL ->
                                    scores[Mood.CONCERNED] =
                                        (scores[Mood.CONCERNED] ?: 0f) + 0.8f
                                // "not worried", "not tired": cancel the mood.
                                Mood.CONCERNED, Mood.TIRED ->
                                    scores[signal.mood] =
                                        (scores[signal.mood] ?: 0f) - signal.weight * 0.7f
                                else -> Unit
                            }
                        } else {
                            scores[signal.mood] =
                                (scores[signal.mood] ?: 0f) + signal.weight
                        }
                    }
                    index = clean.indexOf(word, index + 1)
                }
            }
        }

        // Repeated exclamation or question marks are a weak tone hint.
        if (clean.count { it == '!' } >= 2) {
            scores[Mood.CELEBRATING] = (scores[Mood.CELEBRATING] ?: 0f) + 0.4f
        }
        if (clean.endsWith("...") || clean.count { it == '?' } >= 2) {
            scores[Mood.CONCERNED] = (scores[Mood.CONCERNED] ?: 0f) + 0.3f
        }

        val best = scores.maxByOrNull { it.value }
        if (best == null || best.value <= 0f) {
            return MoodReading(Mood.NEUTRAL, 0f, "", now)
        }
        val confidence = (best.value / 2.2f).coerceIn(0.25f, 1f)
        return MoodReading(best.key, confidence, snippet(text), now)
    }

    private fun snippet(text: String): String =
        text.trim().replace(Regex("\\s+"), " ").take(140)
}

/**
 * Persists the latest reading so a new session opens with continuity instead
 * of emotional amnesia. The stored note is a short user utterance fragment and
 * never leaves the device except inside the system instruction sent to Gemini.
 */
class MoodStore(context: Context) {

    private val prefs =
        context.applicationContext.getSharedPreferences("aura_mood", Context.MODE_PRIVATE)

    fun record(reading: MoodReading) {
        prefs.edit()
            .putString(KEY_MOOD, reading.mood.name)
            .putFloat(KEY_CONFIDENCE, reading.confidence)
            .putString(KEY_NOTE, reading.note)
            .putLong(KEY_AT, reading.at)
            .apply()
    }

    fun last(now: Long = System.currentTimeMillis()): MoodReading? {
        val name = prefs.getString(KEY_MOOD, null) ?: return null
        val mood = runCatching { Mood.valueOf(name) }.getOrNull() ?: return null
        val at = prefs.getLong(KEY_AT, 0L)
        if (at <= 0L) return null
        return MoodReading(
            mood = mood,
            confidence = prefs.getFloat(KEY_CONFIDENCE, 0f),
            note = prefs.getString(KEY_NOTE, "").orEmpty(),
            at = at
        )
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    /**
     * The line appended to the system instruction. Stale readings are ignored
     * after 45 minutes so yesterday's bad evening does not colour a fresh
     * morning, and neutral readings add nothing at all.
     */
    fun promptLine(now: Long = System.currentTimeMillis()): String {
        val reading = last(now) ?: return ""
        val age = now - reading.at
        if (age > TimeUnit.MINUTES.toMillis(45)) return ""
        if (reading.mood == Mood.NEUTRAL || reading.confidence < 0.3f) return ""
        val guidance = when (reading.mood) {
            Mood.CONCERNED ->
                "The user sounded distressed or worried recently. Slow down, " +
                    "lower the energy, acknowledge the feeling in one short " +
                    "sentence, and offer one concrete next step. Do not be cheerful."
            Mood.TIRED ->
                "The user sounded tired. Keep answers shorter than usual, avoid " +
                    "extra questions, and protect their attention."
            Mood.PLAYFUL ->
                "The user was joking recently. A little dry wit is welcome, but " +
                    "stay useful and never let the joke replace the answer."
            Mood.CELEBRATING ->
                "The user shared good news recently. A brief, genuine note of " +
                    "warmth fits; do not overdo the celebration."
            Mood.FOCUSED ->
                "The user was in work mode recently. Be crisp, concrete and " +
                    "low-friction; skip pleasantries unless they help."
            Mood.WARM ->
                "The user was warm or grateful recently. Match that warmth " +
                    "quietly without becoming sentimental."
            Mood.NEUTRAL -> ""
        }
        val minutes = (age / 60_000L).coerceAtLeast(0L)
        val ageText = if (minutes <= 1) "just now" else "$minutes minutes ago"
        return "Recent emotional context ($ageText): ${reading.mood.name.lowercase()}. " +
            guidance
    }

    private companion object {
        const val KEY_MOOD = "mood"
        const val KEY_CONFIDENCE = "confidence"
        const val KEY_NOTE = "note"
        const val KEY_AT = "at"
    }
}
