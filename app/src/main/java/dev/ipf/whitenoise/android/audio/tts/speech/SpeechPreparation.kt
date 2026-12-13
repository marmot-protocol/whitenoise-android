package dev.ipf.whitenoise.android.audio.tts.speech

import dev.ipf.whitenoise.android.audio.tts.TtsTextRange

data class SpeechPreparationCursor(
    val sourceRevisionId: String,
    val sourceOffset: Int,
    val nextSentenceOrdinal: Int,
    val leafPath: String,
    val provenance: SpeechProvenance? = null,
    val runIndex: Int = 0,
    val unitIndex: Int = 0,
    val traversalOffset: Int = 0,
    val pendingSentence: PreparedSentence? = null,
    val pendingSpokenOffset: Int = 0,
)

data class SpeechPreparationRequest(
    val messageIdHex: String,
    val sourceRevisionId: String,
    val runs: List<SpeechSourceRun>,
    val context: SpeechContext,
    val senderAnnouncement: String? = null,
    val maxOutputChars: Int = SPEECH_PREPARATION_MAX_OUTPUT_CHARS,
    val cursor: SpeechPreparationCursor? = null,
)

enum class SpeechUnavailableReason { BlankSource, Cancelled, IncompatibleCursor, UnsupportedInput }

sealed interface SpeechPreparationResult {
    data class Complete(
        val message: PreparedSpeechMessage,
    ) : SpeechPreparationResult

    data class Continuation(
        val message: PreparedSpeechMessage,
        val cursor: SpeechPreparationCursor,
    ) : SpeechPreparationResult

    data class Unavailable(
        val reason: SpeechUnavailableReason,
    ) : SpeechPreparationResult
}

object SpeechPreparation {
    /** Prepares bounded, resumable spoken sentences and source provenance for [request]. */
    fun prepare(
        request: SpeechPreparationRequest,
        isCancelled: () -> Boolean = { false },
    ): SpeechPreparationResult {
        val provenance = request.context.provenance(request.sourceRevisionId)
        val reason =
            when {
                isCancelled() -> SpeechUnavailableReason.Cancelled
                request.cursor?.isCompatible(request.sourceRevisionId, provenance) == false ->
                    SpeechUnavailableReason.IncompatibleCursor
                request.runs.all { it.text.isBlank() } -> SpeechUnavailableReason.BlankSource
                request.maxOutputChars <= 0 || request.runs.size > SPEECH_PREPARATION_MAX_NODES ->
                    SpeechUnavailableReason.UnsupportedInput
                else -> null
            }
        return if (reason != null) unavailable(reason) else PreparationTraversal(request, isCancelled).prepare()
    }
}

private fun SpeechPreparationCursor.isCompatible(
    revision: String,
    expected: SpeechProvenance,
): Boolean = sourceRevisionId == revision && (provenance == null || provenance == expected)

private fun unavailable(reason: SpeechUnavailableReason) = SpeechPreparationResult.Unavailable(reason)

private class PreparationTraversal(
    private val request: SpeechPreparationRequest,
    private val isCancelled: () -> Boolean,
) {
    private val provenance = request.context.provenance(request.sourceRevisionId)
    private val cursor = request.cursor
    private val budget = minOf(request.maxOutputChars, SPEECH_PREPARATION_MAX_OUTPUT_CHARS)
    private val output = mutableListOf<PreparedSentence>()
    private var used = 0
    private var ordinal = cursor?.nextSentenceOrdinal ?: 0
    private var runIndex = cursor?.runIndex ?: 0
    private var absoluteOffset = cursor?.traversalOffset ?: 0
    private var unitIndex = 0

    private val resumeUnit: Int get() = if (runIndex == cursor?.runIndex) cursor.unitIndex else 0

    private fun message() =
        PreparedSpeechMessage(
            request.messageIdHex,
            output.toList(),
            provenance,
            request.runs.joinToString("") {
                it.text
            },
            request.runs.toList(),
        )

    /** Checks cancellation and skips blank narration before appending or splitting a prepared sentence. */
    private fun accept(
        value: VerbalizedText,
        role: SpeechRole,
        leaf: String,
        offset: Int,
    ): SpeechPreparationResult? =
        when {
            isCancelled() -> unavailable(SpeechUnavailableReason.Cancelled)
            value.text.isBlank() -> null
            else -> acceptSentence(value, role, leaf, offset, ordinal++)
        }

    private fun acceptSentence(
        value: VerbalizedText,
        role: SpeechRole,
        leaf: String,
        offset: Int,
        current: Int,
    ): SpeechPreparationResult? {
        val preparedSentence = prepareSentence(request, provenance, value, role, current)
        val spoken = preparedSentence.utterance.engineText
        if (used + spoken.length > budget &&
            output.isNotEmpty()
        ) {
            return SpeechPreparationResult.Continuation(
                message(),
                SpeechPreparationCursor(
                    request.sourceRevisionId,
                    offset,
                    current,
                    leaf,
                    provenance,
                    runIndex,
                    unitIndex,
                    absoluteOffset,
                ),
            )
        }
        return if (spoken.length > budget) {
            splitSentence(preparedSentence, offset, current, leaf)
        } else {
            used += spoken.length
            output += preparedSentence
            null
        }
    }

    private fun splitSentence(
        preparedSentence: PreparedSentence,
        offset: Int,
        current: Int,
        leaf: String,
    ): SpeechPreparationResult {
        val spoken = preparedSentence.utterance.engineText
        val boundary =
            graphemeBoundaries(spoken).lastOrNull { it in 1..budget }
                ?: return unavailable(SpeechUnavailableReason.UnsupportedInput)
        output += preparedSentence.slice(0, boundary)
        return SpeechPreparationResult.Continuation(
            message(),
            SpeechPreparationCursor(
                request.sourceRevisionId,
                offset,
                current + 1,
                leaf,
                provenance,
                runIndex,
                unitIndex + 1,
                absoluteOffset,
                preparedSentence.slice(boundary, spoken.length),
                boundary,
            ),
        )
    }

    /** Traverses source runs within the character budget, resuming any pending split sentence first. */
    fun prepare(): SpeechPreparationResult {
        var result = resumePending()
        while (result == null && runIndex < request.runs.size) {
            val run = request.runs[runIndex]
            result =
                when {
                    isCancelled() -> unavailable(SpeechUnavailableReason.Cancelled)
                    run.structure != null -> prepareTable()
                    request.context.mode == SpeechMode.LiteralCode &&
                        run.role != SpeechRole.Prose &&
                        run.role != SpeechRole.Diagram -> prepareLiteral(run)
                    run.role == SpeechRole.Diagram -> prepareDiagram(run)
                    else -> prepareSentences(run)
                }
        }
        return result ?: if (isCancelled()) {
            unavailable(SpeechUnavailableReason.Cancelled)
        } else {
            SpeechPreparationResult.Complete(message())
        }
    }

    private fun resumePending(): SpeechPreparationResult? {
        val pending = cursor?.pendingSentence ?: return null
        val length = pending.utterance.engineText.length
        return if (length > budget) {
            splitPending(pending, length)
        } else {
            output += pending
            used += length
            null
        }
    }

    private fun splitPending(
        pending: PreparedSentence,
        length: Int,
    ): SpeechPreparationResult {
        val boundary =
            graphemeBoundaries(pending.utterance.engineText).lastOrNull { it in 1..budget }
                ?: return unavailable(SpeechUnavailableReason.UnsupportedInput)
        output += pending.slice(0, boundary)
        val resume = requireNotNull(cursor)
        return SpeechPreparationResult.Continuation(
            message(),
            resume.copy(
                pendingSentence = pending.slice(boundary, length),
                pendingSpokenOffset = resume.pendingSpokenOffset + boundary,
            ),
        )
    }

    /** Prepares one table scoped by [SpeechStructure.tableId], including inline code and header-only tables. */
    private fun prepareTable(): SpeechPreparationResult? {
        val firstTableId = requireNotNull(request.runs[runIndex].structure).tableId
        val table = request.runs.drop(runIndex).takeWhile { it.structure?.tableId == firstTableId }
        val headers =
            table
                .filter { it.structure is SpeechStructure.TableHeader }
                .groupBy { (it.structure as SpeechStructure.TableHeader).column }
        val rows =
            table
                .filter { it.structure is SpeechStructure.TableCell }
                .groupBy { (it.structure as SpeechStructure.TableCell).row }
                .toSortedMap()
        var result: SpeechPreparationResult? = null
        if (rows.isEmpty()) {
            if (headers.isNotEmpty() && resumeUnit == 0) {
                unitIndex = 0
                val built = buildHeaderOnlyTable(headers, request.context)
                val firstLeaf =
                    headers
                        .toSortedMap()
                        .values
                        .first()
                        .first()
                        .leafId
                result = accept(built, SpeechRole.Prose, firstLeaf, absoluteOffset)
            }
        } else {
            for ((rowIndex, row) in rows.entries.withIndex()) {
                if (rowIndex >= resumeUnit) {
                    unitIndex = rowIndex
                    val built = buildTableRow(headers, row.value, request.context)
                    result = accept(built, SpeechRole.Prose, row.value.first().leafId, absoluteOffset)
                    if (result != null) break
                }
            }
        }
        if (result == null) {
            absoluteOffset += table.sumOf { it.text.length }
            runIndex += table.size
        }
        return result
    }

    /** Prepares a code or math block line by line in LiteralCode mode without synthetic Indent announcements. */
    private fun prepareLiteral(run: SpeechSourceRun): SpeechPreparationResult? {
        val lines = run.text.split('\n')
        var lineOffset = 0
        var result: SpeechPreparationResult? = null
        for ((lineIndex, line) in lines.withIndex()) {
            if (lineIndex >= resumeUnit) {
                unitIndex = lineIndex
                val value = buildLiteralLine(line, lineIndex, run.leafId, lineOffset, request.context)
                result = accept(value, run.role, run.leafId, absoluteOffset + lineOffset)
                if (result != null) break
            }
            lineOffset += line.length + 1
        }
        if (result == null) {
            absoluteOffset += run.text.length
            runIndex++
        }
        return result
    }

    private fun prepareDiagram(run: SpeechSourceRun): SpeechPreparationResult? {
        val narration = DiagramSpeech.narrate(run.text, run.leafId, run.languageTag, request.context)
        val ranges =
            narration.relations.map { it.spoken }.ifEmpty {
                listOf(
                    TtsTextRange(0, narration.verbalized.text.length),
                )
            }
        for ((relationIndex, range) in ranges.withIndex()) {
            if (relationIndex < resumeUnit) continue
            unitIndex = relationIndex
            val value = narration.verbalized
            accept(
                VerbalizedText(
                    value.text.substring(range.start, range.end),
                    value.runs.mapNotNull {
                        it.slice(range, range.start)
                    },
                ),
                run.role,
                run.leafId,
                absoluteOffset,
            )?.let { return it }
        }
        absoluteOffset += run.text.length
        runIndex++
        return null
    }

    /** Groups adjacent Prose and InlineCode runs into one paragraph and segments sentences safely. */
    private fun prepareSentences(run: SpeechSourceRun): SpeechPreparationResult? {
        val group =
            if (isInlineRole(run.role)) {
                collectInlineGroup(request.runs, runIndex, request.context.mode)
            } else {
                listOf(run)
            }
        val sentenceRole = if (group.any { it.role == SpeechRole.Prose }) SpeechRole.Prose else run.role
        val narration = SpeechRunGroup(group, request.context)
        val source = narration.source
        var previousIndent = 0
        var result: SpeechPreparationResult? = null
        val segmented =
            SpeechSentenceSegmenter.segment(
                source,
                sentenceRole,
                request.context,
                request.sourceRevisionId,
                narration.inlineCodeRanges,
            )
        for ((sentenceIndex, sentence) in segmented.withIndex()) {
            if (isCancelled()) return unavailable(SpeechUnavailableReason.Cancelled)
            if (sentenceIndex < resumeUnit) {
                previousIndent = narration.indentAfterSkipped(sentence, previousIndent)
            } else {
                unitIndex = sentenceIndex
                val (narrated, indent) = narration.narrate(sentence, previousIndent)
                previousIndent = indent
                result = accept(narrated, sentenceRole, run.leafId, absoluteOffset + sentence.source.start)
                if (result != null) break
            }
        }
        if (result == null) {
            absoluteOffset += source.length
            runIndex += group.size
        }
        return result
    }
}

/** Returns true for roles that flow inline inside a prose paragraph. */
private fun isInlineRole(role: SpeechRole): Boolean = role == SpeechRole.Prose || role == SpeechRole.InlineCode

/** Collects contiguous Prose/InlineCode runs sharing one logical flow, comparing adjacent runs. */
private fun collectInlineGroup(
    runs: List<SpeechSourceRun>,
    startIndex: Int,
    mode: SpeechMode,
): List<SpeechSourceRun> {
    val result = mutableListOf(runs[startIndex])
    var index = startIndex + 1
    while (index < runs.size && sameInlineGroup(result.last(), runs[index], mode)) {
        result += runs[index]
        index++
    }
    return result
}

/** Returns true when [candidate] continues the same prose/inline-code paragraph group as [previous]. */
private fun sameInlineGroup(
    previous: SpeechSourceRun,
    candidate: SpeechSourceRun,
    mode: SpeechMode,
): Boolean {
    val roleAllowed =
        candidate.role == SpeechRole.Prose ||
            (candidate.role == SpeechRole.InlineCode && mode != SpeechMode.LiteralCode)
    if (!roleAllowed || candidate.structure != null) return false
    val previousRoot = previous.leafId.substringBefore('/')
    val candidateRoot = candidate.leafId.substringBefore('/')
    return previousRoot == candidateRoot ||
        previous.leafId.startsWith("projection:") ||
        candidate.leafId.startsWith("projection:")
}

/** Narrates a header-only table as a single sentence joining its ordered column headers. */
private fun buildHeaderOnlyTable(
    headers: Map<Int, List<SpeechSourceRun>>,
    context: SpeechContext,
): VerbalizedText {
    val builder = NarrationBuilder()
    for (headerRuns in headers.toSortedMap().values) {
        val group = SpeechRunGroup(headerRuns, context)
        builder.append(group.narrateInlineRange(0, group.source.length))
        builder.add(". ")
    }
    return builder.build()
}

/** Narrates one table row by pairing each column's cell runs with its matching header runs. */
private fun buildTableRow(
    headers: Map<Int, List<SpeechSourceRun>>,
    rowRuns: List<SpeechSourceRun>,
    context: SpeechContext,
): VerbalizedText {
    val builder = NarrationBuilder()
    val columns = rowRuns.groupBy { (it.structure as SpeechStructure.TableCell).column }.toSortedMap()
    for ((column, cellRuns) in columns) {
        val headerRuns = headers[column]
        if (headerRuns != null) {
            val headerGroup = SpeechRunGroup(headerRuns, context)
            builder.append(headerGroup.narrateInlineRange(0, headerGroup.source.length))
            builder.add(": ")
        }
        val cellGroup = SpeechRunGroup(cellRuns, context)
        builder.append(cellGroup.narrateInlineRange(0, cellGroup.source.length))
        builder.add(". ")
    }
    return builder.build()
}

/** Narrates one line of a LiteralCode block, announcing line breaks and preserving blank lines. */
private fun buildLiteralLine(
    line: String,
    lineIndex: Int,
    leafId: String,
    lineOffset: Int,
    context: SpeechContext,
): VerbalizedText {
    if (context.voiceLocale.language != "en") {
        return CodeSpeech.narrateLiteralLine(line, leafId, context, lineOffset)
    }
    val builder = NarrationBuilder()
    val trimmedLine = line.trimEnd('\r')
    if (lineIndex > 0) {
        builder.add(if (trimmedLine.isEmpty()) "New line." else "New line. ")
    }
    if (trimmedLine.isNotEmpty()) {
        builder.append(CodeSpeech.narrateLiteralLine(trimmedLine, leafId, context, lineOffset))
    }
    return builder.build()
}

private fun PreparedSentence.slice(
    start: Int,
    end: Int,
): PreparedSentence {
    val range = TtsTextRange(start, end)
    return copy(
        utterance =
            utterance.copy(
                engineText = utterance.engineText.substring(start, end),
                originRuns = utterance.originRuns.mapNotNull { it.slice(range, start) },
                senderPrefix =
                    utterance.senderPrefix?.let {
                        if (start >= it.end) null else TtsTextRange(0, minOf(end, it.end) - start)
                    },
            ),
    )
}

private fun prepareSentence(
    request: SpeechPreparationRequest,
    provenance: SpeechProvenance,
    value: VerbalizedText,
    role: SpeechRole,
    current: Int,
): PreparedSentence {
    val builder = NarrationBuilder()
    val sender = if (current == 0) request.senderAnnouncement?.takeIf { it.isNotBlank() }?.let { "$it: " } else null
    if (sender != null) builder.add(sender)
    builder.append(value)
    val spoken = builder.build()
    return PreparedSentence(
        "${request.sourceRevisionId}:${provenance.effectiveLanguageTag}:${provenance.mode}:$current",
        current,
        PreparedUtterance(
            spoken.text,
            spoken.runs,
            provenance,
            sender
                ?.let {
                    TtsTextRange(0, it.length)
                },
        ),
        role,
    )
}
