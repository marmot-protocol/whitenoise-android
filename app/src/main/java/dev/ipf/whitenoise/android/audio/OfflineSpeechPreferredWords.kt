package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager

/** Service meta-data declaring how many preferred words one request accepts. Absent means the build ignores them. */
internal const val OFFLINE_SPEECH_TO_TEXT_CAPABILITY_PREFERRED_WORDS =
    "app.offlinespeechtotext.capability.BIASING_STRINGS_MAX_COUNT"

/** `RecognizerIntent.EXTRA_BIASING_STRINGS`, named here because the provider reads it on every Android version. */
internal const val EXTRA_PREFERRED_WORDS = "android.speech.extra.BIASING_STRINGS"

/** The provider weighs the first words most, so a longer list would cost memory without helping recognition. */
internal const val MAX_PREFERRED_WORDS = 128
internal const val MAX_PREFERRED_WORD_CODE_POINTS = 80
internal const val MAX_PREFERRED_WORDS_UTF8_BYTES = 8 * 1_024

/** Entries looked at before giving up, so a large group cannot make every request scan its whole roster. */
private const val MAX_EXAMINED_WORDS = 512

/** Words people say in White Noise that a general speech model has rarely heard. */
internal val preferredDomainWords = listOf("White Noise", "Marmot", "Nostr")

private val whitespace = Regex("\\s+")

/** Markers a speech model could read as control tokens instead of as a name. */
private val controlTokens = listOf("<|", "|>")

/**
 * The preferred words one verified request may carry, most useful first, or an empty list to send none.
 *
 * Names and titles come from other people, so each entry is cleaned and bounded on its own: an unusable one is
 * dropped alone, repeats count once whatever their case, and the list stops at [declaredMax] or this app's limits.
 */
internal fun preferredSpeechWords(
    candidates: Sequence<String>,
    declaredMax: Int,
): ArrayList<String> {
    val words = ArrayList<String>()
    val seen = HashSet<String>()
    var bytes = 0
    val usable =
        candidates
            .take(MAX_EXAMINED_WORDS)
            .mapNotNull(::usablePreferredWord)
            .filter { seen.add(it.lowercase()) }
    for (word in usable.take(declaredMax.coerceIn(0, MAX_PREFERRED_WORDS))) {
        bytes += word.toByteArray().size
        if (bytes > MAX_PREFERRED_WORDS_UTF8_BYTES) break
        words += word
    }
    return words
}

/** Collapses [raw] to one spoken line, or null when it is empty, too long, unspeakable or malformed. */
private fun usablePreferredWord(raw: String): String? {
    val word = raw.trim().replace(whitespace, " ")
    return word.takeIf {
        it.codePoints().anyMatch(Character::isLetterOrDigit) &&
            it.codePointCount(0, it.length) <= MAX_PREFERRED_WORD_CODE_POINTS &&
            it.isWellFormedText()
    }
}

/** False for control characters, lone surrogates and model control tokens. */
private fun String.isWellFormedText(): Boolean {
    val plain = none(Char::isISOControl) && controlTokens.none(::contains)
    return plain && Charsets.UTF_8.newEncoder().canEncode(this)
}

/** Reads how many preferred words the offline service accepts, and 0 for any other service or an older build. */
internal fun PackageManager.preferredWordsLimit(service: ComponentName): Int {
    if (service != offlineSpeechRecognitionService) return 0
    return runCatching {
        getServiceInfo(service, PackageManager.GET_META_DATA)
            .metaData
            ?.getInt(OFFLINE_SPEECH_TO_TEXT_CAPABILITY_PREFERRED_WORDS, 0)
    }.getOrNull() ?: 0
}

/**
 * Returns a copy of this request that carries [words], or this request itself when there are none.
 *
 * Only a request sent straight to the verified offline service may carry them. The plain intent shared with
 * probes, readiness checks and provider Activities never does.
 */
internal fun Intent.withPreferredWords(words: ArrayList<String>): Intent =
    if (words.isEmpty()) this else Intent(this).putStringArrayListExtra(EXTRA_PREFERRED_WORDS, words)
