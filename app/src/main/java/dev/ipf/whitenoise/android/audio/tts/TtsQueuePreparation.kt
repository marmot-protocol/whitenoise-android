package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechContext
import java.util.Locale

/** Pure projections created for the current request, with no retained protocol data. */
internal class TtsQueuePreparation(
    private val maxChunkLength: Int,
) {
    /** Cancelling or failing any entry rejects the entire replacement queue. */
    fun List<TtsSpeakableEntry>.toQueuedMessages(
        locale: Locale,
        isCancelled: () -> Boolean = { false },
    ): List<TtsQueuedMessage> =
        boundedSpeakableEntries(this).map {
            if (isCancelled()) {
                return emptyList()
            } else {
                it.toQueuedMessage(locale, isCancelled)
                    ?: return emptyList()
            }
        }

    /** Preserves rendered mappings and entry kind while budgeting only audible sender prefixes. */
    fun TtsSpeakableEntry.toQueuedMessage(
        locale: Locale,
        isCancelled: () -> Boolean = { false },
    ): TtsQueuedMessage? {
        // Ad-hoc engine previews have no rendered projection to transform.
        return when {
            spokenTextSpans.isEmpty() && speechRoles.isEmpty() -> legacyQueuedMessage(locale)
            senderAnnouncementReserve() >= maxChunkLength -> null
            else ->
                prepareSpeech(SpeechContext(voiceLocale = locale, mode = speechMode), isCancelled)?.let { prepared ->
                    preparedQueuedMessage(
                        prepared = prepared,
                        senderKey = senderKey,
                        senderDisplayName = senderDisplayName.trim(),
                        maxChunkLength =
                            (
                                maxChunkLength -
                                    senderAnnouncementReserve()
                            ).coerceAtLeast(1),
                        timelineAt = timelineAt,
                    )?.let { queued ->
                        queued.copy(
                            preview = queued.preview.take(TTS_PREVIEW_MAX_LENGTH),
                            announcementsPrepared = false,
                            attachmentDisplayName = attachmentDisplayName,
                            presentationEntry = this,
                            conversationMemberCount = conversationMemberCount,
                        )
                    }
                }
        }
    }

    /** Maps ad-hoc text into chunks without introducing document metadata into spoken content. */
    private fun TtsSpeakableEntry.legacyQueuedMessage(locale: Locale): TtsQueuedMessage? {
        val trimStart = text.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 } ?: return null
        val trimEnd = text.indexOfLast { !it.isWhitespace() } + 1
        val trimmed = text.substring(trimStart, trimEnd)
        val announcementName = senderDisplayName.trim()
        val sentenceChunks =
            TtsChunker.chunk(
                text = trimmed,
                locale = locale,
                maxChunkLength = maxChunkLength,
                leadingChunkReserve = senderAnnouncementReserve(),
            )
        return sentenceChunks.takeIf { it.isNotEmpty() }?.let { chunks ->
            TtsQueuedMessage(
                senderKey = senderKey,
                senderDisplayName = announcementName,
                attachmentDisplayName = attachmentDisplayName,
                preview = trimmed.take(TTS_PREVIEW_MAX_LENGTH),
                // The queue reflattens indices itself — sentence identity must survive.
                chunks =
                    chunks.map { chunk ->
                        val sourceStart = trimStart + chunk.sourceStart
                        val sourceEnd = trimStart + chunk.sourceEnd
                        chunk.copy(
                            index = 0,
                            messageIdHex = messageIdHex,
                            projectionId = projectionId,
                            timelineAt = timelineAt,
                            visibleSpans = spokenTextSpans.forChunk(sourceStart, sourceEnd),
                        )
                    },
                messageIdHex = messageIdHex,
                projectionId = projectionId,
                timelineAt = timelineAt,
                presentationEntry = this,
                conversationMemberCount = conversationMemberCount,
            )
        }
    }

    /** Clips each source mapping to the chunk and rebases its spoken offsets. */
    private fun List<TtsSpokenTextSpan>.forChunk(
        sourceStart: Int,
        sourceEnd: Int,
    ): List<TtsSpokenTextSpan> =
        mapNotNull { span ->
            val start = maxOf(sourceStart, span.spoken.start)
            val end = minOf(sourceEnd, span.spoken.end)
            if (start >= end) {
                null
            } else {
                val visibleStart = span.visible.start + (start - span.spoken.start)
                TtsSpokenTextSpan(
                    spoken = TtsTextRange(start - sourceStart, end - sourceStart),
                    visible =
                        TtsVisibleTextSpan(
                            leafId = span.visible.leafId,
                            start = visibleStart,
                            end = visibleStart + (end - start),
                        ),
                )
            }
        }

    /** Only message entries reserve a spoken sender prefix; long filenames cannot reject document content. */
    private fun TtsSpeakableEntry.senderAnnouncementReserve(): Int =
        senderDisplayName
            .trim()
            .takeIf { attachmentDisplayName == null && it.isNotEmpty() }
            ?.let { "$it: ".length } ?: 0
}

/**
 * Persistence for what the timing lane has learned about a TTS engine: whether
 * it reports word ranges, and how fast its voice actually speaks.
 *
 * Both facts are engine capabilities, not protocol data — Android platform
 * preferences in the same category as the engine choice itself. Pace is keyed
 * by engine package. Range timing is keyed by engine package plus locale,
 * because setLanguage can select a voice with different callback support
 * without replacing the engine instance.
 */
interface TtsTimingStore {
    /** Persisted range verdict for [engineKey]; null while never concluded. */
    fun rangeVerdict(engineKey: String): Boolean?

    fun setRangeVerdict(
        engineKey: String,
        verdict: Boolean,
    )

    /** Learned milliseconds per speech unit at 1x for [engineKey]; null while unmeasured. */
    fun msPerUnitAt1x(engineKey: String): Double?

    fun setMsPerUnitAt1x(
        engineKey: String,
        value: Double,
    )
}

/** Stable persistence key for the smallest synthesis context Android exposes here. */
internal fun ttsRangeVerdictKey(
    engineKey: String,
    locale: Locale,
): String = if (engineKey.isEmpty()) "" else "$engineKey|locale=${locale.toLanguageTag()}"

internal interface TtsAudioFocus {
    fun acquire(
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean

    /** Requests focus appropriate for ordinary playback or explicit media mixing. */
    fun acquire(
        mode: TtsAudioFocusMode,
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean = acquire(onFocusLoss, onOwnerSurrender)

    fun release()
}

/** Audio-focus policy for the current read-aloud session. */
internal enum class TtsAudioFocusMode {
    Full,
    MediaMix,
}

/** User-relevant reason the most recent start request did not begin. */
internal enum class TtsStartFailure {
    None,
    AudioFocusDenied,
    EngineUnavailable,
    UnsupportedLanguage,
    EmptyContent,
}

internal const val TTS_PREVIEW_MAX_LENGTH = 120

/** The exact session-owned table used by the engine, shared with visible hit testing. */
internal fun resolvePreparedSpeechFor(
    controller: TtsController,
    messageIdHex: String,
    projectionId: String?,
): PreparedSpeechMessage? =
    synchronized(controller) {
        controller
            .queuedMessagesSnapshot()
            .firstOrNull { it.messageIdHex == messageIdHex && it.projectionId == projectionId }
            ?.prepared
    }

/** One active session's exact renderer coordinates, never a newly resolved profile projection. */
internal fun resolvePresentationEntryFor(
    controller: TtsController,
    sessionId: Long,
    messageIdHex: String,
    projectionId: String,
    sourceText: String?,
): TtsSpeakableEntry? =
    synchronized(controller) {
        val current = controller.state.value
        val matchesPassage =
            current.sessionId == sessionId &&
                current.passage?.messageIdHex == messageIdHex &&
                current.passage?.projectionId == projectionId
        if (!matchesPassage) {
            null
        } else {
            controller
                .queuedMessagesSnapshot()
                .firstOrNull { it.messageIdHex == messageIdHex && it.projectionId == projectionId }
                ?.presentationEntry
                ?.takeIf { sourceText != null && it.sourceText == sourceText }
        }
    }

/**
 * Learns whether the active TTS engine actually reports usable word timing.
 *
 * `UtteranceProgressListener.onRangeStart` is delivered only if the engine
 * supplies timing by calling `SynthesisCallback.rangeStart`. Many engines
 * never do, and some devices ship no range-capable engine at all, so whichever
 * engine the user selected decides whether engine-driven word highlighting is
 * possible. Capability evidence never substitutes for current playback timing.
 * Engines without usable ranges keep sentence-level highlighting.
 *
 * "Usable" is narrower than "reported": callbacks must resolve to a complete
 * visible word before they establish word-level timing capability.
 *
 * Two properties are easy to get wrong, and both were:
 *
 * **Only evidence that could have gone either way counts.** Silence is evidence
 * of an incapable engine only when the utterance contained a word the engine
 * could have named. An utterance with no visible-text mapping, or one whose
 * only words sit in a sender announcement, proves nothing about the engine, and
 * counting it lets one surface persist a verdict every other surface inherits.
 * The caller decides what was answerable; see [onUtteranceDone].
 *
 * **A verdict restored from storage is provisional.** Range capability is
 * stored per engine package, but it is not a property of the package alone: a
 * locale that falls back to another voice, a voice switched inside the same
 * engine, or an engine update can end it. A stored verdict that could never be
 * re-examined could leave diagnostics stale, so a restored verdict is held until
 * this attachment confirms it or accumulates enough answerable silence to
 * overturn it. Verdicts affect persistence only, never current word position.
 *
 * Evidence ACCUMULATES across utterances: a run of short messages is just as
 * conclusive as one long one. Requiring a single long utterance would leave a
 * chat full of short messages without a verdict forever.
 */
internal class TtsRangeCapabilityProbe(
    /** Answerable characters with no usable range before declaring the engine silent. */
    private val charsToConclude: Int = DEFAULT_CHARS_TO_CONCLUDE,
    /** Answerable characters before overturning a verdict restored from storage. */
    private val charsToOverturn: Int = DEFAULT_CHARS_TO_OVERTURN,
) {
    /** null while unknown, true once a usable range arrives, false once clearly absent. */
    var reportsRanges: Boolean? = null
        private set

    /**
     * Whether this attachment has seen the verdict happen, rather than read it.
     * A restored verdict starts unconfirmed and keeps being examined.
     */
    var isConfirmed: Boolean = false
        private set

    /** True only when this attachment has itself observed usable range timing. */
    val hasConfirmedRangeCapability: Boolean
        get() = reportsRanges == true && isConfirmed

    private var sawRangeForCurrentUtterance = false

    /** Evidence for the active utterance, used only to classify capability diagnostics. */
    val hasUsableRangeForCurrentUtterance: Boolean get() = sawRangeForCurrentUtterance

    /** True while an utterance completion still needs answerable-character evidence to settle or overturn a verdict. */
    val needsUtteranceEvidence: Boolean
        get() = !isConfirmed && !sawRangeForCurrentUtterance
    private var silentChars = 0

    fun onUtteranceStart() {
        sawRangeForCurrentUtterance = false
    }

    fun onRangeStart() {
        sawRangeForCurrentUtterance = true
        silentChars = 0
        reportsRanges = true
        isConfirmed = true
    }

    /**
     * Records one finished utterance. [answerableLength] is how much of it the
     * engine could have named a visible word in — never the payload's raw
     * length, which counts sender announcements, emoji and text with no visible
     * mapping as though the engine had stayed silent through real words.
     *
     * Returns true when this utterance CHANGED the verdict, so it can be
     * persisted. A verdict that is merely re-confirmed writes nothing.
     */
    fun onUtteranceDone(answerableLength: Int): Boolean {
        if (isConfirmed || sawRangeForCurrentUtterance) return false
        silentChars += answerableLength.coerceAtLeast(0)
        // Overturning what storage claims needs more evidence than establishing
        // a verdict from nothing: the stored value was itself earned this way.
        val threshold = if (reportsRanges == true) charsToOverturn else charsToConclude
        val concluded = silentChars >= threshold
        val changed = concluded && reportsRanges != false
        if (concluded) {
            reportsRanges = false
            isConfirmed = true
        }
        return changed
    }

    /**
     * Seeds the verdict persisted for this engine from an earlier session.
     *
     * The verdict is cheap to re-learn but not free for the listener: proving
     * an engine silent takes ~120 answerable characters. It is restored
     * unconfirmed, so it still has to hold up.
     */
    fun restore(verdict: Boolean?) {
        reportsRanges = verdict
        isConfirmed = false
        sawRangeForCurrentUtterance = false
        silentChars = 0
    }

    private companion object {
        /**
         * Roughly a message or two of ordinary prose. Lower than the 120 raw
         * payload characters this used to count, because the quantity changed:
         * only letters and digits inside a visible span count now, which is
         * about four fifths of English prose. Holding the number would have
         * quietly raised the bar and left the first session of a silent engine
         * longer without a word marker, which is the cost this probe exists to
         * keep small.
         */
        const val DEFAULT_CHARS_TO_CONCLUDE = 96

        /** Twice the above; overturning stored evidence should cost more than establishing it. */
        const val DEFAULT_CHARS_TO_OVERTURN = 192
    }
}

internal fun restoreTtsRangeCapability(
    rangeProbe: TtsRangeCapabilityProbe,
    timingStore: TtsTimingStore?,
    engineKey: String,
    locale: Locale,
): String {
    val rangeVerdictKey = ttsRangeVerdictKey(engineKey, locale)
    val scopedVerdict = timingStore?.rangeVerdict(rangeVerdictKey)
    // Older versions persisted one verdict per engine. Use it only as
    // provisional fallback evidence; the first conclusion in this
    // locale migrates it to the scoped key without deleting the legacy
    // value needed by locales that have not yet been observed.
    val legacyVerdict = if (scopedVerdict == null) timingStore?.rangeVerdict(engineKey) else null
    rangeProbe.restore(scopedVerdict ?: legacyVerdict)
    return rangeVerdictKey
}

internal fun confirmTtsRangeCapability(
    rangeProbe: TtsRangeCapabilityProbe,
    timingStore: TtsTimingStore?,
    rangeVerdictKey: String,
) {
    // A usable native range proves current timing capability. Historical confirmation
    // controls persistence only; it cannot provide timings for a later silent utterance.
    val wasProven = rangeProbe.hasConfirmedRangeCapability
    rangeProbe.onRangeStart()
    if (!wasProven) {
        if (timingStore?.rangeVerdict(rangeVerdictKey) != true) {
            timingStore?.setRangeVerdict(rangeVerdictKey, true)
        }
    }
}

internal data class TtsStartFocus(
    val requestedMode: TtsAudioFocusMode,
    val previousMode: TtsAudioFocusMode,
    val wasSpeaking: Boolean,
)
