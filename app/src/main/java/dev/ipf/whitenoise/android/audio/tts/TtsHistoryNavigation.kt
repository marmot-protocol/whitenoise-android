package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.whitenoise.android.audio.tts.speech.PreparedRenderedHit
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekResolver
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekTarget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Locale

internal class TtsHistoryNavigation(
    private val conversation: () -> TtsConversationSource?,
    private val beforeNavigate: () -> Boolean,
    private val startEdgeLoad: (TtsConversationSource, TtsHistoryDirection, TtsWindowSentenceTarget) -> Unit,
    private val clearEdge: () -> Unit,
) {
    fun navigate(
        targetSentence: TtsWindowSentenceTarget,
        skip: (Boolean) -> TtsNavigationOutcome?,
    ) {
        if (!beforeNavigate()) return
        val convo = conversation()
        if (convo == null) {
            skip(false)
            return
        }
        // The edge decision happens inside the controller lock, so a racing
        // engine callback can never turn "try to load" into an early
        // completion or an interior move into a bogus page request. A null
        // outcome is a jump whose message stopped playing first; it changes
        // nothing, including the edge state.
        when (skip(true)) {
            null -> Unit

            TtsNavigationOutcome.AtOlderEdge ->
                startEdgeLoad(convo, TtsHistoryDirection.Older, targetSentence)

            TtsNavigationOutcome.AtNewerEdge ->
                startEdgeLoad(convo, TtsHistoryDirection.Newer, targetSentence)

            else -> clearEdge()
        }
    }
}

/** Pre-prepared single queued message paired with the locale it was chunked under. */
internal class PreparedTtsMessage(
    val locale: Locale,
    val message: TtsQueuedMessage?,
)

/** Pre-prepared history-window entries paired with the locale they were chunked under. */
internal class PreparedTtsWindowExtension(
    val locale: Locale,
    val messages: List<TtsQueuedMessage>,
)

/** Prepares one [entry] off-lock on [dispatcher] using the active session's locale when available. */
internal suspend fun TtsController.prepareMessageOffLock(
    entry: TtsSpeakableEntry,
    dispatcher: CoroutineDispatcher,
    isCancelled: () -> Boolean = { false },
): PreparedTtsMessage? {
    val locale = synchronized(this) { effectiveSpeechLocale } ?: return null
    val message =
        withContext(dispatcher) {
            val context = currentCoroutineContext()
            prepareQueuedMessage(entry, locale) { !context.isActive || isCancelled() }
        }
    return PreparedTtsMessage(locale, message)
}

/** Prepares history [entries] off-lock on [dispatcher] using the active session's locale when available. */
internal suspend fun TtsController.prepareWindowEntriesOffLock(
    entries: List<TtsSpeakableEntry>,
    dispatcher: CoroutineDispatcher,
    isCancelled: () -> Boolean = { false },
): PreparedTtsWindowExtension? {
    val locale = synchronized(this) { effectiveSpeechLocale } ?: return null
    val messages =
        withContext(dispatcher) {
            val context = currentCoroutineContext()
            prepareEntriesForLocale(entries, locale) { !context.isActive || isCancelled() }
        }
    return PreparedTtsWindowExtension(locale, messages)
}

/** Prepares history [entries] under [locale] without applying the auto-read backlog cap. */
internal fun TtsController.prepareEntriesForLocale(
    entries: List<TtsSpeakableEntry>,
    locale: Locale,
    isCancelled: () -> Boolean = { false },
): List<TtsQueuedMessage> =
    buildList(entries.size) {
        for (entry in entries) {
            if (isCancelled()) return emptyList()
            prepareQueuedMessage(entry, locale, isCancelled)?.let(::add)
        }
    }

/** Inputs for preparing an async start off the controller lock. */
internal data class TtsStartPreparationRequest(
    val entries: List<TtsSpeakableEntry>,
    val locale: Locale,
    val startSentenceIndex: Int,
    val startRenderedHit: PreparedRenderedHit?,
    val isCancelled: () -> Boolean,
)

/** Inputs for applying a pre-prepared history-window extension and updating live-tail ownership. */
internal data class TtsHistoryExtensionRequest(
    val pager: TtsHistoryPager,
    val direction: TtsHistoryDirection,
    val targetSentence: TtsWindowSentenceTarget,
    val entries: List<TtsSpeakableEntry>,
    val prepared: PreparedTtsWindowExtension?,
    val liveTailAttached: Boolean,
)

/** Prepares start entries and resolves an optional rendered hit off the controller lock. */
internal suspend fun prepareStartEntriesOffLock(
    preparation: TtsQueuePreparation,
    dispatcher: CoroutineDispatcher,
    request: TtsStartPreparationRequest,
): Pair<List<TtsQueuedMessage>, Int?> =
    withContext(dispatcher) {
        val job = currentCoroutineContext()
        val messages =
            with(preparation) {
                request.entries.toQueuedMessages(request.locale) { !job.isActive || request.isCancelled() }
            }
        val resolvedStart =
            request.startRenderedHit
                ?.let { hit ->
                    messages.firstOrNull()?.prepared?.let { prepared ->
                        PreparedSeekResolver.resolve(prepared, hit)
                    }
                }.let { target ->
                    if (request.startRenderedHit == null) {
                        request.startSentenceIndex
                    } else {
                        (target as? PreparedSeekTarget.Sentence)?.ordinal
                    }
                }
        messages to resolvedStart
    }

/** Prepares a rendered seek [request] off-lock on [dispatcher] while [isCurrent] holds. */
internal suspend fun TtsQueuePreparation.prepareRenderedSeekTargetOffLock(
    dispatcher: CoroutineDispatcher,
    request: TtsRenderedSeekRequest,
    locale: Locale,
    isCurrent: () -> Boolean,
): TtsQueuedMessage? =
    withContext(dispatcher) {
        val job = currentCoroutineContext()
        request.entry.toQueuedMessage(locale) { !job.isActive || !isCurrent() }
    }

/** Resolves the target sentence ordinal for a committed rendered seek request, or null if invalid. */
internal fun renderedSeekOrdinal(
    request: TtsRenderedSeekRequest,
    target: TtsQueuedMessage,
): Int? =
    request.takeIf { it.canCommit() }?.let {
        target.prepared?.let(request.sentenceIndex)?.takeIf { ordinal ->
            target.chunks.any { it.sentenceIndex == ordinal }
        }
    }

/** Captures ownership, route, and any existing queued copy of a rendered seek target under lock. */
internal data class RenderedSeekTicket(
    val ownerEngine: TtsSpeechEngine,
    val locale: Locale,
    val seekRoute: Long,
    val queuedTarget: TtsQueuedMessage?,
)

/**
 * Resolves a rendered seek against the exact queued message when already present in the window
 * (preserving its prepared representation and [dev.ipf.whitenoise.android.audio.tts.speech.SpeechMode]),
 * or against [preparedTarget] when introducing an out-of-window message.
 */
internal fun resolveRenderedSeekTarget(
    queuedNow: TtsQueuedMessage?,
    preparedTarget: TtsQueuedMessage,
    request: TtsRenderedSeekRequest,
): Pair<TtsQueuedMessage, Int>? {
    if (queuedNow != null && queuedNow.projectionId != request.entry.projectionId) return null
    val effectiveTarget = queuedNow?.takeIf { it.prepared != null } ?: preparedTarget
    return renderedSeekOrdinal(request, effectiveTarget)?.let { effectiveTarget to it }
}

/** Outcome of handling one `onDone` callback in [TtsPlaybackQueue]. */
internal sealed interface TtsDoneOutcome {
    /** Stale, duplicate, or out-of-range callback: must remain completely inert. */
    data object Ignored : TtsDoneOutcome

    /** Future submitted chunk finished ahead of [currentIndex]; recorded for ordered drain. */
    data object Buffered : TtsDoneOutcome

    /** Playback advanced to [chunkIndex] after retiring [completedIndices]. */
    data class Advanced(
        val chunkIndex: Int,
        val completedIndices: IntRange,
    ) : TtsDoneOutcome

    /** Final chunk parked behind a pending edge/target-seek request after retiring [completedIndices]. */
    data class Parked(
        val completedIndices: IntRange,
    ) : TtsDoneOutcome

    /** Queue finished naturally after retiring [completedIndices]. */
    data class Completed(
        val completedIndices: IntRange,
    ) : TtsDoneOutcome
}

/** Prevalidated target commit inputs for [TtsController.installSeekTargetAndObserveTail]. */
internal data class TtsSeekTargetCommit(
    val entry: TtsSpeakableEntry,
    val sentenceOrdinal: Int,
    val sessionId: Long,
    val projectionId: String,
    val prepared: PreparedTtsMessage? = null,
)

/** Resolves the published playback speed for an active utterance, honoring framework-confirmed rates when reported. */
internal fun resolvePublishedPlaybackSpeed(
    engine: TtsSpeechEngine?,
    activeId: String,
    explicitRate: Float?,
    fallbackRate: Float,
): Float =
    if (engine?.reportsConfirmedSpeechRate == true) {
        explicitRate ?: engine.confirmedSpeechRateFor(activeId) ?: 0f
    } else {
        explicitRate ?: fallbackRate
    }

/** Determines whether [timelineAt] sits before or after the head of the active queue window. */
internal fun TtsController.seekDirectionFor(timelineAt: ULong): TtsHistoryDirection =
    if (timelineAt < (queuedMessagesSnapshot().firstOrNull()?.timelineAt ?: 0uL)) {
        TtsHistoryDirection.Older
    } else {
        TtsHistoryDirection.Newer
    }

/**
 * A genuine end of history keeps the pre-paging semantics of the tap that armed
 * the request: newer completes the session, older restarts the window.
 */
internal fun TtsHistoryDirection.endOfHistorySettlement(): TtsEdgeSettlement =
    when (this) {
        TtsHistoryDirection.Older -> TtsEdgeSettlement.RestartedWindow
        TtsHistoryDirection.Newer -> TtsEdgeSettlement.CompletedSession
    }
