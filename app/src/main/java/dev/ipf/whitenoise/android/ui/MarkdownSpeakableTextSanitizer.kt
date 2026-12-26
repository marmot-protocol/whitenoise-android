package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.audio.tts.speech.scanAll
import java.net.URI
import java.util.Locale

private val speakableUrl = Regex("(?i)\\b(?:https?://|www\\.)[^\\s<>\\]}\"']+")
private val speakableScheme = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)
internal val speakableWhitespace = Regex("\\s+")
internal val emptySpeakableDelimiters = Regex("\\(\\s*\\)|\\[\\s*\\]|\\{\\s*\\}")
internal val spaceBeforeSpeakablePunctuation = Regex("\\s+([,.;:!?])")

internal data class SpeakableUrlOmission(
    val start: Int,
    val end: Int,
    val preservedSuffixStart: Int,
)

/** URL-safe last-resort projection when legacy content has no usable Markdown AST. */
internal fun legacyTextToSpeakableText(text: String): String = legacyTextToSpeakableProjection(text).text

/** Every URL in [text] that speech omits, keeping an unmatched closing parenthesis after it as text to read. */
internal fun speakableUrlOmissions(text: String): List<SpeakableUrlOmission> =
    speakableUrl
        .scanAll(text)
        .map { match ->
            val end = match.range.last + 1
            val suffixLength = match.value.unmatchedClosingParenthesisSuffix().length
            SpeakableUrlOmission(
                start = match.range.first,
                end = end,
                preservedSuffixStart = end - suffixLength,
            )
        }.toList()

private fun String.unmatchedClosingParenthesisSuffix(): String {
    var openParentheses = 0
    forEachIndexed { index, character ->
        when (character) {
            '(' -> openParentheses++
            ')' ->
                if (openParentheses == 0) {
                    return substring(index)
                } else {
                    openParentheses--
                }
        }
    }
    return ""
}

/** True when a web link's entire visible label names the destination host. */
internal fun isSpeakableUrlLabel(
    label: String,
    destination: String,
    destinationIsWeb: Boolean,
): Boolean {
    val candidate = label.trim().trimEnd('.', ',', ';', ':', '!', '?')
    val labelHost = candidate.takeIf { destinationIsWeb && it.isNotEmpty() }?.speakableWebHost()
    val destinationHost = destination.takeIf { destinationIsWeb }?.speakableWebHost()
    return labelHost != null && labelHost == destinationHost
}

private fun String.speakableWebHost(): String? =
    runCatching {
        val url =
            when {
                startsWith("//") -> "https:$this"
                speakableScheme.containsMatchIn(this) -> this
                else -> "https://$this"
            }
        URI(url)
            .host
            ?.lowercase(Locale.ROOT)
            ?.removePrefix("www.")
            ?.takeIf(String::isNotEmpty)
    }.getOrNull()

internal fun String.safeUtf16Prefix(maxChars: Int): String =
    when {
        length <= maxChars -> this
        maxChars <= 0 -> ""
        else -> {
            var end = maxChars
            if (this[end - 1].isHighSurrogate() && this[end].isLowSurrogate()) end--
            substring(0, end)
        }
    }
