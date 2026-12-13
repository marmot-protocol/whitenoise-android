package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSentence
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechContext
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechMappingKind
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechMode
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechPreparation
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechPreparationRequest
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechPreparationResult
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceRun
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceSpan
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechStructure
import dev.ipf.whitenoise.android.audio.tts.speech.SpokenOriginRun

/** Prepare the original projected payload once, then compose its mapping with rendered leaves. */
internal fun TtsSpeakableEntry.prepareSpeech(
    context: SpeechContext,
    isCancelled: () -> Boolean = { false },
): PreparedSpeechMessage? {
    val runs = preparationRuns(context.mode)
    val request = SpeechPreparationRequest(messageIdHex, projectionId, runs, context)
    val prepared = prepareBatches(request, isCancelled)?.let { joinBatches(it, isCancelled) } ?: return null
    return mapSentences(prepared, isCancelled)?.let { sentences ->
        prepared.copy(
            sentences = sentences,
            displayPreview = visibleLeaves.values.singleOrNull() ?: text,
            sourceRuns =
                if (visibleLeaves.isEmpty()) {
                    prepared.sourceRuns
                } else {
                    visibleLeaves.map { (leafId, original) ->
                        speechRoles[leafId] ?: SpeechSourceRun(leafId, original, SpeechRole.Prose)
                    }
                },
        )
    }
}

private fun TtsSpeakableEntry.mapSentences(
    prepared: PreparedSpeechMessage,
    isCancelled: () -> Boolean,
): List<PreparedSentence>? {
    val sortedSpans = spokenTextSpans.sortedBy { it.spoken.start }
    val prefixMaxEnd =
        IntArray(sortedSpans.size).also { array ->
            var runningMax = Int.MIN_VALUE
            for (index in sortedSpans.indices) {
                val end = sortedSpans[index].spoken.end
                if (end > runningMax) runningMax = end
                array[index] = runningMax
            }
        }
    return prepared.sentences.map { sentence ->
        if (isCancelled()) return null
        sentence.copy(
            utterance =
                sentence.utterance.copy(
                    originRuns =
                        sentence.utterance.originRuns.flatMap { run ->
                            mapOrigin(run, sortedSpans, prefixMaxEnd)
                        },
                ),
        )
    }
}

/** Builds ordered preparation runs, keeping table cell structure and inline-code prose punctuation intact. */
private fun TtsSpeakableEntry.preparationRuns(mode: SpeechMode): List<SpeechSourceRun> {
    val runs = mutableListOf<SpeechSourceRun>()
    val groups = preparationGroups()
    val proseAppender =
        ProseRunAppender(
            text = text,
            sortedSpans = spokenTextSpans.sortedBy { it.spoken.start },
            mergeInlineCode = mode != SpeechMode.LiteralCode,
            runs = runs,
        )
    var cursor = 0
    var prevWasInlineCode = false
    for (spans in groups) {
        val start = spans.minOf { it.spoken.start }
        val end = spans.maxOf { it.spoken.end }
        val firstLeaf = spans.first().visible.leafId
        val isTable = tablePath.matches(firstLeaf)
        val nextRoleRun = if (isTable) null else speechRoles.getValue(firstLeaf)
        val nextIsInlineCode = nextRoleRun?.role == SpeechRole.InlineCode
        if (cursor < start) proseAppender.append(cursor, start, prevWasInlineCode, nextIsInlineCode)
        if (isTable) {
            runs += tableRuns(spans, start, end)
            prevWasInlineCode = false
        } else {
            runs += requireNotNull(nextRoleRun)
            prevWasInlineCode = nextIsInlineCode
        }
        cursor = end
    }
    if (cursor < text.length) proseAppender.append(cursor, text.length, prevWasInlineCode, nextIsInlineCode = false)
    return runs
}

/** Emits prose runs between structured groups with amortized O(1) synthetic-boundary skipping. */
private class ProseRunAppender(
    private val text: String,
    private val sortedSpans: List<TtsSpokenTextSpan>,
    private val mergeInlineCode: Boolean,
    private val runs: MutableList<SpeechSourceRun>,
) {
    private var spanCursor = 0

    /** Appends a prose run for `[start, end)` when it carries spoken content or a needed inline boundary. */
    fun append(
        start: Int,
        end: Int,
        afterInlineCode: Boolean,
        nextIsInlineCode: Boolean,
    ) {
        val effectiveStart =
            if (!mergeInlineCode && afterInlineCode) {
                skipLeadingSyntheticBoundary(start, end)
            } else {
                start
            }
        if (effectiveStart >= end) return
        val part = text.substring(effectiveStart, end)
        if (part.shouldEmitProse(mergeInlineCode, afterInlineCode, nextIsInlineCode)) {
            runs += SpeechSourceRun("projection:$effectiveStart", part, SpeechRole.Prose)
        }
    }

    /** Advances past synthetic terminal punctuation and spacing left after a detached inline-code run. */
    private fun skipLeadingSyntheticBoundary(
        start: Int,
        end: Int,
    ): Int {
        while (spanCursor < sortedSpans.size && sortedSpans[spanCursor].spoken.end <= start) {
            spanCursor++
        }
        val firstMapped =
            sortedSpans
                .getOrNull(spanCursor)
                ?.takeIf { it.spoken.start < end }
                ?.let { maxOf(start, it.spoken.start) }
                ?: end
        var index = start
        while (index < firstMapped && (text[index].isWhitespace() || text[index] in ".!?")) {
            index++
        }
        return index
    }
}

/** Returns true when a prose slice carries spoken text or an inline-code boundary needed in Default mode. */
private fun String.shouldEmitProse(
    mergeInlineCode: Boolean,
    afterInlineCode: Boolean,
    nextIsInlineCode: Boolean,
): Boolean {
    val keepInlineBoundary = mergeInlineCode && afterInlineCode
    val hasContent = any { !it.isWhitespace() && it !in ".!?" }
    val hasInlinePunct = keepInlineBoundary && any { !it.isWhitespace() }
    val isInlineCodeSeparator = keepInlineBoundary && nextIsInlineCode && isNotEmpty()
    return hasContent || hasInlinePunct || isInlineCodeSeparator
}

private fun prepareBatches(
    request: SpeechPreparationRequest,
    isCancelled: () -> Boolean,
): List<PreparedSpeechMessage>? {
    var result = SpeechPreparation.prepare(request, isCancelled)
    val batches = mutableListOf<PreparedSpeechMessage>()
    while (true) {
        when (val batch = result) {
            is SpeechPreparationResult.Unavailable -> return null
            is SpeechPreparationResult.Complete -> {
                batches += batch.message
                break
            }
            is SpeechPreparationResult.Continuation -> {
                batches += batch.message
                result = SpeechPreparation.prepare(request.copy(cursor = batch.cursor), isCancelled)
            }
        }
    }
    return batches
}

private fun joinBatches(
    batches: List<PreparedSpeechMessage>,
    isCancelled: () -> Boolean,
): PreparedSpeechMessage? {
    val joined = mutableListOf<PreparedSentence>()
    for (sentence in batches.flatMap { it.sentences }) {
        if (isCancelled()) return null
        val previous = joined.lastOrNull()
        if (previous?.sentenceId == sentence.sentenceId) {
            val offset = previous.utterance.engineText.length
            joined[joined.lastIndex] =
                previous.copy(
                    utterance =
                        previous.utterance.copy(
                            engineText = previous.utterance.engineText + sentence.utterance.engineText,
                            originRuns =
                                previous.utterance.originRuns +
                                    sentence.utterance.originRuns.map { run ->
                                        run.copy(
                                            spoken =
                                                TtsTextRange(
                                                    run.spoken.start + offset,
                                                    run.spoken.end + offset,
                                                ),
                                        )
                                    },
                        ),
                )
        } else {
            joined += sentence
        }
    }
    val prepared = batches.first().copy(sentences = joined)
    return prepared
}

/** Composes prepared origin runs back onto rendered leaf coordinates while preserving direct role spans. */
private fun TtsSpeakableEntry.mapOrigin(
    run: SpokenOriginRun,
    sortedSpans: List<TtsSpokenTextSpan>,
    prefixMaxEnd: IntArray,
): List<SpokenOriginRun> {
    if (run.kind == SpeechMappingKind.Synthetic || run.sources.all { it.leafId in speechRoles }) return listOf(run)
    val resultRuns = mutableListOf<SpokenOriginRun>()
    var spokenCursor = run.spoken.start
    for (localSource in run.sources) {
        val localLen = localSource.end - localSource.start
        if (localSource.leafId in speechRoles) {
            resultRuns +=
                if (run.kind == SpeechMappingKind.Identity) {
                    SpokenOriginRun(TtsTextRange(spokenCursor, spokenCursor + localLen), listOf(localSource), run.kind)
                } else {
                    run.copy(sources = listOf(localSource))
                }
        } else {
            val offset = localSource.leafId.substringAfter(":").toIntOrNull() ?: 0
            val source = localSource.copy(start = localSource.start + offset, end = localSource.end + offset)
            val overlaps = overlappingSpans(sortedSpans, prefixMaxEnd, source.start, source.end)
            if (run.kind == SpeechMappingKind.Replacement) {
                val visible =
                    overlaps.map { (span, start, end) ->
                        SpeechSourceSpan(
                            span.visible.leafId,
                            span.visible.start + start - span.spoken.start,
                            span.visible.start + end - span.spoken.start,
                        )
                    }
                if (visible.isNotEmpty()) resultRuns += run.copy(sources = visible)
            } else {
                overlaps.forEach { (span, start, end) ->
                    resultRuns +=
                        SpokenOriginRun(
                            TtsTextRange(
                                spokenCursor + start - source.start,
                                spokenCursor + end - source.start,
                            ),
                            listOf(
                                SpeechSourceSpan(
                                    span.visible.leafId,
                                    span.visible.start + start - span.spoken.start,
                                    span.visible.start + end - span.spoken.start,
                                ),
                            ),
                            SpeechMappingKind.Identity,
                        )
                }
            }
        }
        if (run.kind == SpeechMappingKind.Identity) spokenCursor += localLen
    }
    return resultRuns
}

/** Finds all projection spans overlapping `[sourceStart, sourceEnd)` in O(log N + k) time via [prefixMaxEnd]. */
private fun overlappingSpans(
    sortedSpans: List<TtsSpokenTextSpan>,
    prefixMaxEnd: IntArray,
    sourceStart: Int,
    sourceEnd: Int,
): List<Triple<TtsSpokenTextSpan, Int, Int>> {
    var low = 0
    var high = prefixMaxEnd.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (prefixMaxEnd[mid] <= sourceStart) {
            low = mid + 1
        } else {
            high = mid
        }
    }
    var index = low
    val overlaps = ArrayList<Triple<TtsSpokenTextSpan, Int, Int>>(2)
    while (index < sortedSpans.size && sortedSpans[index].spoken.start < sourceEnd) {
        val span = sortedSpans[index]
        val start = maxOf(sourceStart, span.spoken.start)
        val end = minOf(sourceEnd, span.spoken.end)
        if (start < end) overlaps += Triple(span, start, end)
        index++
    }
    return overlaps
}

private val tablePath = Regex("^(.*)/(h([0-9]+)|r([0-9]+)/c([0-9]+))(?:/.*)?$")

/** Groups table cells first (so inline code inside cells stays attached to its cell) and non-table role spans. */
private fun TtsSpeakableEntry.preparationGroups(): List<List<TtsSpokenTextSpan>> =
    spokenTextSpans
        .filter { tablePath.matches(it.visible.leafId) || it.visible.leafId in speechRoles }
        .groupBy { span ->
            val tableMatch = tablePath.matchEntire(span.visible.leafId)
            if (tableMatch != null) {
                "${tableMatch.groupValues[1]}/${tableMatch.groupValues[2]}"
            } else {
                span.visible.leafId
            }
        }.values
        .sortedBy { spans -> spans.minOf { it.spoken.start } }

/** Builds ordered runs for one table header or cell, preserving [SpeechStructure] across inline-code spans. */
@Suppress("MagicNumber")
private fun TtsSpeakableEntry.tableRuns(
    spans: List<TtsSpokenTextSpan>,
    start: Int,
    end: Int,
): List<SpeechSourceRun> {
    val match = requireNotNull(tablePath.matchEntire(spans.first().visible.leafId))
    val tableId = match.groupValues[1]
    val structure =
        if (match.groupValues[3].isNotEmpty()) {
            SpeechStructure.TableHeader(match.groupValues[3].toInt(), tableId = tableId)
        } else {
            SpeechStructure.TableCell(match.groupValues[4].toInt(), match.groupValues[5].toInt(), tableId = tableId)
        }
    val roleGroups =
        spans
            .filter { it.visible.leafId in speechRoles }
            .groupBy { it.visible.leafId }
            .values
            .sortedBy { roleSpans -> roleSpans.minOf { it.spoken.start } }
    if (roleGroups.isEmpty()) {
        return listOf(
            SpeechSourceRun("projection:$start", text.substring(start, end), SpeechRole.Prose, structure = structure),
        )
    }
    val runs = mutableListOf<SpeechSourceRun>()
    var cellCursor = start
    for (roleSpans in roleGroups) {
        val roleStart = roleSpans.minOf { it.spoken.start }
        val roleEnd = roleSpans.maxOf { it.spoken.end }
        if (cellCursor < roleStart) {
            runs +=
                SpeechSourceRun(
                    "projection:$cellCursor",
                    text.substring(cellCursor, roleStart),
                    SpeechRole.Prose,
                    structure = structure,
                )
        }
        runs += speechRoles.getValue(roleSpans.first().visible.leafId).copy(structure = structure)
        cellCursor = roleEnd
    }
    if (cellCursor < end) {
        runs +=
            SpeechSourceRun(
                "projection:$cellCursor",
                text.substring(cellCursor, end),
                SpeechRole.Prose,
                structure = structure,
            )
    }
    return runs
}
