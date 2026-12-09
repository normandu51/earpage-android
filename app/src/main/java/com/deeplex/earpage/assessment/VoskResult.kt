package com.deeplex.earpage.assessment

import org.json.JSONObject

/** One timed word from a Vosk segment. */
internal data class VoskWord(
    val text: String,
    val startMs: Int,
    val endMs: Int,
    val confidence: Double?,
)

/** The text and word timings from one Vosk endpoint or final result. */
internal data class VoskSegment(
    val text: String,
    val words: List<VoskWord>,
)

/** The combined transcript and words across all Vosk segments of a take. */
internal data class VoskTranscript(
    val text: String,
    val words: List<VoskWord>,
)

/** Parses one Vosk JSON result; malformed or empty content becomes empty. */
internal fun parseVoskSegment(json: String): VoskSegment {
    val obj = runCatching { JSONObject(json) }.getOrNull()
        ?: return VoskSegment("", emptyList())

    val text = obj.optString("text").trim()
    val array = obj.optJSONArray("result")
    val words = ArrayList<VoskWord>()
    if (array != null) {
        for (index in 0 until array.length()) {
            val word = array.optJSONObject(index) ?: continue
            val value = word.optString("word").trim()
            if (value.isEmpty()) continue
            val start = word.optDouble("start", -1.0)
            val end = word.optDouble("end", -1.0)
            if (start < 0.0 || end < 0.0) continue
            val confidence = if (word.has("conf")) word.optDouble("conf") else null
            words.add(
                VoskWord(
                    text = value,
                    startMs = (start * 1_000).toInt(),
                    endMs = (end * 1_000).toInt(),
                    confidence = confidence,
                )
            )
        }
    }
    return VoskSegment(text, words)
}

/** Extracts the transcript text from one Vosk endpoint or final JSON result. */
internal fun voskResultText(json: String): String = parseVoskSegment(json).text

/** Joins non-blank Vosk segment texts into one transcript. */
internal fun joinVoskTexts(texts: List<String>): String =
    texts.map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" ")
