package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.audio.tts.speech.scanAll

internal data class VisibleSource(
    val leafId: String,
    val offset: Int,
)

internal data class MappedText(
    val text: String,
    val sources: List<VisibleSource?>,
) {
    init {
        require(text.length == sources.size)
    }

    fun safePrefix(maxChars: Int): MappedText {
        val end =
            when {
                text.length <= maxChars -> text.length
                maxChars <= 0 -> 0
                text[maxChars - 1].isHighSurrogate() && text[maxChars].isLowSurrogate() -> maxChars - 1
                else -> maxChars
            }
        return when (end) {
            0 -> EMPTY
            text.length -> this
            else -> slice(0, end)
        }
    }

    fun slice(
        start: Int,
        end: Int,
    ): MappedText = MappedText(text.substring(start, end), sources.subList(start, end))

    fun lines(): List<MappedText> {
        val lines = ArrayList<MappedText>()
        var start = 0
        var index = 0
        while (index < text.length) {
            if (text[index] == '\n' || text[index] == '\r') {
                lines += slice(start, index)
                if (text[index] == '\r' && index + 1 < text.length && text[index + 1] == '\n') index++
                start = index + 1
            }
            index++
        }
        lines += slice(start, text.length)
        return lines
    }

    fun toProjection(): SpeakableTextProjection {
        val spans = ArrayList<SpeakableTextProjectionSpan>()
        var spokenStart = 0
        while (spokenStart < sources.size) {
            val source = sources[spokenStart]
            if (source == null) {
                spokenStart++
                continue
            }
            var spokenEnd = spokenStart + 1
            var visibleEnd = source.offset + 1
            while (
                spokenEnd < sources.size &&
                sources[spokenEnd]?.leafId == source.leafId &&
                sources[spokenEnd]?.offset == visibleEnd
            ) {
                spokenEnd++
                visibleEnd++
            }
            spans +=
                SpeakableTextProjectionSpan(
                    spokenStart = spokenStart,
                    spokenEnd = spokenEnd,
                    leafId = source.leafId,
                    visibleStart = source.offset,
                    visibleEnd = visibleEnd,
                )
            spokenStart = spokenEnd
        }
        return SpeakableTextProjection(text, spans)
    }

    companion object {
        val EMPTY = MappedText("", emptyList())

        fun direct(
            visible: String,
            leafId: String,
        ): MappedText =
            MappedText(
                text = visible,
                sources = visible.indices.map { offset -> VisibleSource(leafId, offset) },
            )

        fun synthetic(value: String): MappedText = MappedText(value, List(value.length) { null })

        /** Maps sanitized speech back to the same sanitized text the renderer shows. */
        fun visibleLeaf(
            content: String,
            leafId: String,
            maxChars: Int,
        ): MappedText {
            if (maxChars <= 0) return EMPTY
            val visible = markdownSafeDisplayText(content, maxChars)
            return direct(visible, leafId).withoutSpeakableUrls().safePrefix(maxChars)
        }
    }
}

/** True when a speakable segment already ends with authored punctuation or an emoji. */
@Suppress("MaxLineLength")
internal fun String.endsWithSpeakableSentenceTerminal(): Boolean = hasAuthoredSpeakableTerminalPunctuation() || endsWithSpeakableEmojiSequence()

private fun String.hasAuthoredSpeakableTerminalPunctuation(): Boolean = isEmpty() || last() in ".!?;:,"

internal fun MappedText.asSpeakableSentence(): MappedText {
    var normalized = trimWhitespace()
    normalized = normalized.replaceMatches(emptySpeakableDelimiters) { MappedText.synthetic(" ") }
    normalized = normalized.replaceMatches(speakableWhitespace, MappedText::normalizedSpace)
    normalized =
        normalized.replaceMatches(spaceBeforeSpeakablePunctuation) { match ->
            match.slice(match.text.lastIndex, match.text.length)
        }
    normalized = normalized.trimWhitespace()
    if (normalized.text.isEmpty() || normalized.text.endsWithSpeakableSentenceTerminal()) return normalized
    return MappedTextBuilder()
        .apply {
            append(normalized)
            appendSynthetic(".")
        }.build()
}

/** Normalizes code/math text without stripping URLs or delimiters, keeping collapsed runs synthetic. */
internal fun MappedText.asVerbatimSpeakableSentence(): MappedText {
    val normalized =
        trimWhitespace()
            .replaceMatches(speakableWhitespace, MappedText::normalizedVerbatimSpace)
            .trimWhitespace()
    if (normalized.text.isEmpty() || normalized.text.endsWithSpeakableSentenceTerminal()) return normalized
    return MappedTextBuilder()
        .apply {
            append(normalized)
            appendSynthetic(".")
        }.build()
}

/** Keeps an authored single space mapped and turns newlines, tabs, and multi-space runs synthetic. */
private fun MappedText.normalizedVerbatimSpace(): MappedText = if (text == " ") this else MappedText.synthetic(" ")

/** Collapses prose whitespace onto the first sourced literal space, or synthetic when none exists. */
private fun MappedText.normalizedSpace(): MappedText {
    val visibleSpaceSource =
        text.indices
            .firstOrNull { index -> text[index] == ' ' && sources[index] != null }
            ?.let(sources::get)
    return MappedText(" ", listOf(visibleSpaceSource))
}

internal fun MappedText.withoutSpeakableUrls(): MappedText {
    val omissions = speakableUrlOmissions(text)
    if (omissions.isEmpty()) return this
    val builder = MappedTextBuilder()
    var sourceStart = 0
    omissions.forEach { omission ->
        builder.append(slice(sourceStart, omission.start))
        builder.appendSynthetic(" ")
        builder.append(slice(omission.preservedSuffixStart, omission.end))
        sourceStart = omission.end
    }
    builder.append(slice(sourceStart, text.length))
    return builder.build().trimWhitespace(endOnly = true).trimEnd(':', ';', ',')
}

/** Replaces each match of [regex] with what [replacement] makes of it, keeping the source mapping of the rest. */
private fun MappedText.replaceMatches(
    regex: Regex,
    replacement: (MappedText) -> MappedText,
): MappedText {
    val matches = regex.scanAll(text).toList()
    if (matches.isEmpty()) return this
    val builder = MappedTextBuilder()
    var sourceStart = 0
    matches.forEach { match ->
        val matchEnd = match.range.last + 1
        builder.append(slice(sourceStart, match.range.first))
        builder.append(replacement(slice(match.range.first, matchEnd)))
        sourceStart = matchEnd
    }
    builder.append(slice(sourceStart, text.length))
    return builder.build()
}

internal fun MappedText.trimWhitespace(endOnly: Boolean = false): MappedText {
    var start = 0
    if (!endOnly) {
        while (start < text.length && text[start].isWhitespace()) start++
    }
    var end = text.length
    while (end > start && text[end - 1].isWhitespace()) end--
    return when {
        start == 0 && end == text.length -> this
        start >= end -> MappedText.EMPTY
        else -> slice(start, end)
    }
}

private fun MappedText.trimEnd(vararg characters: Char): MappedText {
    var end = text.length
    while (end > 0 && text[end - 1] in characters) end--
    return if (end == text.length) this else slice(0, end)
}

internal class MappedTextBuilder {
    private val text = StringBuilder()
    private val sources = ArrayList<VisibleSource?>()

    val length: Int
        get() = text.length

    fun append(mapped: MappedText) {
        text.append(mapped.text)
        sources.addAll(mapped.sources)
    }

    fun appendSynthetic(value: String) {
        text.append(value)
        repeat(value.length) { sources += null }
    }

    fun build(): MappedText = MappedText(text.toString(), sources.toList())
}
