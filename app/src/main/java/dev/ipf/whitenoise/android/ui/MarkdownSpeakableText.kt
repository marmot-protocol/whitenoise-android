@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi
import dev.ipf.whitenoise.android.audio.tts.speech.DiagramSpeech
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceRun
import dev.ipf.whitenoise.android.audio.tts.speech.scanAll
import java.security.MessageDigest
import java.util.Locale

internal const val MARKDOWN_SPEAKABLE_MAX_LENGTH = 32_000
internal const val MARKDOWN_SPEAKABLE_MAX_NODES = 4_096

/** One reversible run in a speakable projection. Ranges are half-open UTF-16 offsets. */
internal data class SpeakableTextProjectionSpan(
    val spokenStart: Int,
    val spokenEnd: Int,
    val leafId: String,
    val visibleStart: Int,
    val visibleEnd: Int,
)

/** Visible speech text plus deterministic rendered-leaf coordinates. */
internal data class SpeakableTextProjection(
    val text: String,
    val spans: List<SpeakableTextProjectionSpan>,
    val projectionId: String = speakableProjectionId(text, spans),
    val visibleLeaves: Map<String, String> = emptyMap(),
    val speechRoles: Map<String, SpeechSourceRun> = emptyMap(),
)

private fun speakableProjectionId(
    text: String,
    spans: List<SpeakableTextProjectionSpan>,
    leaves: Map<String, String> = emptyMap(),
    roles: Map<String, SpeechSourceRun> = emptyMap(),
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.updateString("whitenoise-speakable-projection-v1")
    digest.updateString(text)
    digest.updateInt(spans.size)
    spans.forEach { span ->
        digest.updateInt(span.spokenStart)
        digest.updateInt(span.spokenEnd)
        digest.updateString(span.leafId)
        digest.updateInt(span.visibleStart)
        digest.updateInt(span.visibleEnd)
    }
    if (leaves.isNotEmpty() || roles.isNotEmpty()) {
        digest.updateString("visible-source-and-roles-v1")
        leaves.toSortedMap().forEach { (id, original) ->
            digest.updateString(id)
            digest.updateString(original)
        }
        roles.toSortedMap().forEach { (id, run) ->
            digest.updateString(id)
            digest.updateString(run.role.name)
            digest.updateString(run.languageTag.orEmpty())
            digest.updateString(run.text)
        }
    }
    return buildString(SHA_256_HEX_LENGTH) {
        digest.digest().forEach { byte ->
            val value = byte.toInt() and UNSIGNED_BYTE_MASK
            append(HEX_DIGITS[value ushr NIBBLE_BITS])
            append(HEX_DIGITS[value and NIBBLE_MASK])
        }
    }
}

private fun MessageDigest.updateString(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    updateInt(bytes.size)
    update(bytes)
}

private fun MessageDigest.updateInt(value: Int) {
    update((value ushr INT_BYTE_THREE_SHIFT).toByte())
    update((value ushr INT_BYTE_TWO_SHIFT).toByte())
    update((value ushr INT_BYTE_ONE_SHIFT).toByte())
    update(value.toByte())
}

private const val HEX_DIGITS = "0123456789abcdef"
private const val SHA_256_HEX_LENGTH = 64
private const val UNSIGNED_BYTE_MASK = 0xff
private const val NIBBLE_BITS = 4
private const val NIBBLE_MASK = 0x0f
private const val INT_BYTE_THREE_SHIFT = 24
private const val INT_BYTE_TWO_SHIFT = 16
private const val INT_BYTE_ONE_SHIFT = 8

/**
 * Pure Markdown AST projection for speech. Formatting nodes contribute only
 * their visible text; block boundaries become sentence boundaries so the TTS
 * sentence chunker does not turn a structured document into one run-on line.
 */
internal fun markdownDocumentToSpeakableText(
    document: MarkdownDocumentFfi,
    mentionDisplayName: ((String) -> String?)? = null,
): String = markdownDocumentToSpeakableProjection(document, mentionDisplayName).text

/** Same speech policy as [markdownDocumentToSpeakableText], with reversible leaf mappings. */
internal fun markdownDocumentToSpeakableProjection(
    document: MarkdownDocumentFfi,
    mentionDisplayName: ((String) -> String?)? = null,
): SpeakableTextProjection {
    val collector = SpeakableCollector()
    val blockLimit = minOf(document.blocks.size, MARKDOWN_MAX_CONTAINER_SIBLINGS)
    for (blockIndex in 0 until blockLimit) {
        if (collector.exhausted) break
        val block = document.blocks[blockIndex]
        collectSpeakableBlock(
            block = block,
            collector = collector,
            mentionDisplayName = mentionDisplayName,
            depth = 0,
            path = "b$blockIndex",
        )
    }
    return collector.build()
}

private val legacySpeakableNostrBech32 =
    Regex(
        "(?i)(?<![\\p{L}\\p{N}_])(?:(?:nostr:|@)|(?<!:))" +
            "(?:npub|nprofile|note|nevent|naddr|nsec)1[qpzry9x8gf2tvdw0s3jn54khce6mua7l]{35,}(?![\\p{L}\\p{N}])",
    )
private const val LEGACY_MIN_BECH32_LENGTH = 40

/** One rendered part of a plain text. [endsLine] when a newline follows it, which no part shows. */
internal data class PlainTextLeaf(
    val leafId: String,
    val text: String,
    val endsLine: Boolean = false,
)

/** Last-resort plain projection uses one stable visible leaf. */
internal fun legacyTextToSpeakableProjection(text: String): SpeakableTextProjection {
    val leaf = PlainTextLeaf("plain", text)
    return plainLeavesToSpeakableProjection(sequenceOf(leaf))
}

/** Speaks consecutive parts of one plain text as that text, with every span mapped to the part that shows it. */
internal fun plainLeavesToSpeakableProjection(leaves: Sequence<PlainTextLeaf>): SpeakableTextProjection {
    val collector = SpeakableCollector()
    val source = MappedTextBuilder()
    var budget = MARKDOWN_SPEAKABLE_MAX_LENGTH
    leaves.takeWhile { budget > 0 }.forEach { leaf ->
        val visible = markdownSafeDisplayText(leaf.text, budget)
        collector.recordVisible(visible, leaf.leafId)
        source.append(MappedText.direct(visible, leaf.leafId))
        if (leaf.endsLine) source.appendSynthetic("\n")
        budget -= visible.codePointCount(0, visible.length) + if (leaf.endsLine) 1 else 0
    }
    source
        .build()
        .lines()
        .forEach { line ->
            if (!collector.exhausted) {
                collector.addSegment(line.withoutSpeakableUrls().withoutSpeakableNostrBech32())
            }
        }
    return collector.build()
}

/** Omits raw Nostr bech32 tokens in legacy plain-text projections, matching Markdown AST speech policy. */
private fun MappedText.withoutSpeakableNostrBech32(): MappedText {
    val matches =
        legacySpeakableNostrBech32
            .scanAll(text)
            .filter { match ->
                match.value
                    .lowercase(Locale.ROOT)
                    .removePrefix("nostr:")
                    .removePrefix("@")
                    .length >= LEGACY_MIN_BECH32_LENGTH
            }.toList()
    if (matches.isEmpty()) return this
    val builder = MappedTextBuilder()
    var cursor = 0
    matches.forEach { match ->
        builder.append(slice(cursor, match.range.first))
        builder.appendSynthetic(" ")
        cursor = match.range.last + 1
    }
    builder.append(slice(cursor, text.length))
    return builder.build()
}

/** Projects native blocks, including disclosure headers and bodies, onto their renderer leaf paths. */
private fun collectSpeakableBlock(
    block: MarkdownBlockFfi,
    collector: SpeakableCollector,
    mentionDisplayName: ((String) -> String?)?,
    depth: Int,
    path: String,
) {
    if (markdownDepthExceeded(depth) || !collector.visitNode()) return
    when (block) {
        is MarkdownBlockFfi.Paragraph ->
            collectSpeakableInlineSegment(block.inlines, collector, mentionDisplayName, path)
        is MarkdownBlockFfi.Heading ->
            collectSpeakableInlineSegment(block.inlines, collector, mentionDisplayName, path)
        MarkdownBlockFfi.ThematicBreak -> Unit
        is MarkdownBlockFfi.CodeBlock -> collector.addCodeSegment(block.content, "$path/code", block.info)
        is MarkdownBlockFfi.BlockQuote ->
            collectSpeakableBlocks(block.blocks, collector, mentionDisplayName, depth + 1, "$path/q")
        is MarkdownBlockFfi.ListBlock ->
            collectSpeakableList(block, collector, mentionDisplayName, depth + 1, path)
        is MarkdownBlockFfi.Details -> {
            collectSpeakableInlineSegment(block.summary, collector, mentionDisplayName, "$path/summary")
            collectSpeakableBlocks(block.body, collector, mentionDisplayName, depth + 1, "$path/d")
        }
        is MarkdownBlockFfi.Table ->
            collectSpeakableTable(block, collector, mentionDisplayName, path)
        is MarkdownBlockFfi.MathBlock ->
            collector.addVerbatimLeafSegment(block.content, "$path/math", SpeechRole.Math)
    }
}

private fun collectSpeakableBlocks(
    blocks: List<MarkdownBlockFfi>,
    collector: SpeakableCollector,
    mentionDisplayName: ((String) -> String?)?,
    depth: Int,
    path: String,
) {
    val blockLimit = minOf(blocks.size, MARKDOWN_MAX_CONTAINER_SIBLINGS)
    for (blockIndex in 0 until blockLimit) {
        if (collector.exhausted) break
        val block = blocks[blockIndex]
        collectSpeakableBlock(
            block,
            collector,
            mentionDisplayName,
            depth,
            "$path/b$blockIndex",
        )
    }
}

private fun collectSpeakableList(
    list: MarkdownBlockFfi.ListBlock,
    collector: SpeakableCollector,
    mentionDisplayName: ((String) -> String?)?,
    depth: Int,
    path: String,
) {
    val itemLimit = minOf(list.items.size, MARKDOWN_MAX_CONTAINER_SIBLINGS)
    for (itemIndex in 0 until itemLimit) {
        if (!collector.visitNode()) break
        val item = list.items[itemIndex]
        collectSpeakableBlocks(
            item.blocks,
            collector,
            mentionDisplayName,
            depth,
            "$path/i$itemIndex",
        )
    }
}

private fun collectSpeakableTable(
    table: MarkdownBlockFfi.Table,
    collector: SpeakableCollector,
    mentionDisplayName: ((String) -> String?)?,
    path: String,
) {
    var remainingCells = MARKDOWN_MAX_TABLE_CELLS

    fun collectRow(
        cells: List<MarkdownTableCellFfi>,
        rowPath: String,
    ) {
        val cellLimit = minOf(cells.size, MARKDOWN_MAX_TABLE_COLUMNS, remainingCells)
        for (cellIndex in 0 until cellLimit) {
            if (!collector.visitNode()) return
            remainingCells--
            val cell = cells[cellIndex]
            collectSpeakableInlineSegment(
                cell.inlines,
                collector,
                mentionDisplayName,
                "$rowPath$cellIndex",
            )
        }
    }

    collectRow(table.header, "$path/h")
    val rowLimit = minOf(table.rows.size, MARKDOWN_MAX_CONTAINER_SIBLINGS)
    for (rowIndex in 0 until rowLimit) {
        if (collector.exhausted || remainingCells <= 0) break
        collectRow(table.rows[rowIndex], "$path/r$rowIndex/c")
    }
}

private fun collectSpeakableInlineSegment(
    inlines: List<MarkdownInlineFfi>,
    collector: SpeakableCollector,
    mentionDisplayName: ((String) -> String?)?,
    path: String,
) {
    val text =
        MappedTextBuilder()
            .apply {
                appendSpeakableInlines(
                    inlines = inlines,
                    collector = collector,
                    mentionDisplayName = mentionDisplayName,
                    depth = 0,
                    maxChars = collector.remainingChars,
                    path = path,
                )
            }.build()
    for (line in text.lines()) {
        if (collector.exhausted) break
        collector.addSegment(line)
    }
}

/** Collects visible inline speech and render paths within the depth, node and character budgets. */
@Suppress("CyclomaticComplexMethod", "LongMethod")
private fun MappedTextBuilder.appendSpeakableInlines(
    inlines: List<MarkdownInlineFfi>,
    collector: SpeakableCollector,
    mentionDisplayName: ((String) -> String?)?,
    depth: Int,
    maxChars: Int,
    path: String,
) {
    if (markdownInlineDepthExceeded(depth)) return
    val inlineLimit = minOf(inlines.size, MARKDOWN_MAX_CONTAINER_SIBLINGS)
    for (inlineIndex in 0 until inlineLimit) {
        if (length >= maxChars || !collector.visitNode()) break
        val inline = inlines[inlineIndex]
        val inlinePath = "$path/n$inlineIndex"
        when (inline) {
            is MarkdownInlineFfi.Text ->
                append(collector.visibleLeaf(inline.content, inlinePath, maxChars - length))
            MarkdownInlineFfi.SoftBreak, MarkdownInlineFfi.HardBreak -> appendSynthetic("\n")
            is MarkdownInlineFfi.Code ->
                append(collector.visibleCodeLeaf(inline.content, inlinePath, maxChars - length, SpeechRole.InlineCode))
            is MarkdownInlineFfi.Emph ->
                appendSpeakableInlines(
                    inline.children,
                    collector,
                    mentionDisplayName,
                    depth + 1,
                    maxChars,
                    inlinePath,
                )
            is MarkdownInlineFfi.Strong ->
                appendSpeakableInlines(
                    inline.children,
                    collector,
                    mentionDisplayName,
                    depth + 1,
                    maxChars,
                    inlinePath,
                )
            is MarkdownInlineFfi.Strikethrough ->
                appendSpeakableInlines(
                    inline.children,
                    collector,
                    mentionDisplayName,
                    depth + 1,
                    maxChars,
                    inlinePath,
                )
            is MarkdownInlineFfi.Link ->
                appendSpeakableLinkLabel(
                    children = inline.children,
                    destination = inline.dest,
                    destinationIsWeb = inline.classification == MarkdownLinkDestinationKindFfi.WEB,
                    collector = collector,
                    mentionDisplayName = mentionDisplayName,
                    depth = depth + 1,
                    maxChars = maxChars - length,
                    path = inlinePath,
                )
            is MarkdownInlineFfi.Image ->
                appendSpeakableLinkLabel(
                    children = inline.alt,
                    destination = inline.dest,
                    destinationIsWeb = inline.classification == MarkdownLinkDestinationKindFfi.WEB,
                    collector = collector,
                    mentionDisplayName = mentionDisplayName,
                    depth = depth + 1,
                    maxChars = maxChars - length,
                    path = inlinePath,
                )
            is MarkdownInlineFfi.Autolink ->
                if (inline.kind == MarkdownAutolinkKindFfi.EMAIL) {
                    append(collector.visibleLeaf(inline.url, inlinePath, maxChars - length))
                }
            is MarkdownInlineFfi.Timestamp ->
                append(collector.visibleLeaf(inline.localLabel(), inlinePath, maxChars - length))
            is MarkdownInlineFfi.Math ->
                append(collector.visibleLeaf(inline.content, inlinePath, maxChars - length))
            is MarkdownInlineFfi.NostrMention ->
                appendSpeakableNostrEntity(
                    entity = inline.entity,
                    isMention = true,
                    mentionDisplayName = mentionDisplayName,
                    maxChars = maxChars - length,
                    leafId = inlinePath,
                )
            is MarkdownInlineFfi.NostrUri ->
                appendSpeakableNostrEntity(
                    entity = inline.entity,
                    isMention = false,
                    mentionDisplayName = mentionDisplayName,
                    maxChars = maxChars - length,
                    leafId = inlinePath,
                )
        }
    }
}

private fun MappedTextBuilder.appendSpeakableLinkLabel(
    children: List<MarkdownInlineFfi>,
    destination: String,
    destinationIsWeb: Boolean,
    collector: SpeakableCollector,
    mentionDisplayName: ((String) -> String?)?,
    depth: Int,
    maxChars: Int,
    path: String,
) {
    val label =
        MappedTextBuilder()
            .apply {
                appendSpeakableInlines(
                    inlines = children,
                    collector = collector,
                    mentionDisplayName = mentionDisplayName,
                    depth = depth,
                    maxChars = maxChars,
                    path = path,
                )
            }.build()
    if (!isSpeakableUrlLabel(label.text, destination, destinationIsWeb)) append(label)
}

private fun MappedTextBuilder.appendSpeakableNostrEntity(
    entity: MarkdownNostrEntityFfi,
    isMention: Boolean,
    mentionDisplayName: ((String) -> String?)?,
    maxChars: Int,
    leafId: String,
) {
    val resolved =
        markdownNostrEntityDisplay(
            entity = entity,
            mention = isMention,
            mentionDisplayName = mentionDisplayName,
        )
    // With no profile to name the key, the bubble still shows a shortened
    // bech32 because it is selectable and tappable. Speech has neither
    // affordance, so reading it aloud spells sixty characters of base32 that
    // carry nothing. Omit it the same way an unreadable URL is omitted, and
    // leave the visible token unmapped so the highlight simply skips it.
    if (resolved.name == null) {
        appendSynthetic(" ")
        return
    }
    append(MappedText.direct(resolved.visibleText.safeUtf16Prefix(maxChars), leafId))
}

private class SpeakableCollector {
    private val output = MappedTextBuilder()
    private var visitedNodes = 0
    private val visibleLeaves = linkedMapOf<String, String>()

    fun recordVisible(
        text: String,
        leafId: String,
    ) {
        visibleLeaves[leafId] = text
    }

    fun visibleLeaf(
        text: String,
        leafId: String,
        maxChars: Int,
    ): MappedText {
        val visible = markdownSafeDisplayText(text, maxChars)
        recordVisible(visible, leafId)
        return MappedText.visibleLeaf(text, leafId, maxChars)
    }

    private val speechRoles = linkedMapOf<String, SpeechSourceRun>()

    /** Records a sanitized inline code/math leaf and its matching speech role within [maxChars]. */
    fun visibleCodeLeaf(
        content: String,
        leafId: String,
        maxChars: Int,
        role: SpeechRole,
    ): MappedText {
        val visible = markdownSafeDisplayText(content, maxChars).safeUtf16Prefix(maxChars)
        if (visible.isNotEmpty()) {
            recordVisible(visible, leafId)
            speechRoles[leafId] = SpeechSourceRun(leafId, visible, role)
        }
        return MappedText.visibleLeaf(content, leafId, maxChars)
    }

    /** Records a fenced or indented code block, classifying untagged diagrams before clipping. */
    fun addCodeSegment(
        content: String,
        leafId: String,
        languageTag: String?,
    ) {
        val language = languageTag?.trim()?.substringBefore(' ')?.takeIf { it.isNotBlank() }
        addVerbatimLeafSegment(content, leafId, SpeechRole.CodeBlock, language)
    }

    val exhausted: Boolean
        get() = output.length >= MARKDOWN_SPEAKABLE_MAX_LENGTH || visitedNodes >= MARKDOWN_SPEAKABLE_MAX_NODES

    val remainingChars: Int
        get() = (MARKDOWN_SPEAKABLE_MAX_LENGTH - output.length).coerceAtLeast(0)

    fun visitNode(): Boolean {
        if (exhausted) return false
        visitedNodes++
        return true
    }

    /**
     * Projects code/math leaves against their exact rendered characters (preserving delimiters and
     * URLs, and marking collapsed newlines/indent runs as synthetic spaces) so direct rendered-leaf
     * span mapping succeeds for highlighting, seeking, and follow-along on multi-line code blocks.
     */
    fun addVerbatimLeafSegment(
        content: String,
        leafId: String,
        role: SpeechRole,
        languageTag: String? = null,
    ) {
        val separatorBudget = if (output.length > 0) 1 else 0
        val contentBudget = remainingChars - separatorBudget
        if (contentBudget <= 0) return
        val visible = markdownSafeDisplayText(content, contentBudget).trimEnd('\n').safeUtf16Prefix(contentBudget)
        val normalized =
            if (visible.isEmpty()) {
                MappedText.EMPTY
            } else {
                MappedText.direct(visible, leafId).asVerbatimSpeakableSentence()
            }
        if (normalized.text.isEmpty()) return
        val fullTrimmed =
            if (role == SpeechRole.CodeBlock && languageTag == null) {
                markdownSafeDisplayText(content, MARKDOWN_SPEAKABLE_MAX_LENGTH).trimEnd('\n')
            } else {
                visible
            }
        val resolvedRole =
            if (role == SpeechRole.CodeBlock && languageTag == null && DiagramSpeech.recognizes(fullTrimmed)) {
                SpeechRole.Diagram
            } else {
                role
            }
        recordVisible(visible, leafId)
        speechRoles[leafId] = SpeechSourceRun(leafId, visible, resolvedRole, languageTag = languageTag)
        if (output.length > 0) output.appendSynthetic(" ")
        output.append(normalized.safePrefix(remainingChars))
    }

    fun addSegment(segment: MappedText) {
        val normalized = segment.asSpeakableSentence()
        if (normalized.text.isEmpty() || output.length >= MARKDOWN_SPEAKABLE_MAX_LENGTH) return
        if (output.length > 0) output.appendSynthetic(" ")
        output.append(normalized.safePrefix(remainingChars))
    }

    fun build(): SpeakableTextProjection =
        output
            .build()
            .trimWhitespace(endOnly = true)
            .toProjection()
            .let { projection ->
                projection.copy(
                    projectionId = speakableProjectionId(projection.text, projection.spans, visibleLeaves, speechRoles),
                    speechRoles = speechRoles.toMap(),
                    visibleLeaves = visibleLeaves.toMap(),
                )
            }
}
