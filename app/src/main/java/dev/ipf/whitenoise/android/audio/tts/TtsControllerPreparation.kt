package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.whitenoise.android.audio.tts.speech.PreparedRenderedHit
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekResolver
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekTarget
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Locale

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

/**
 * A genuine end of history keeps the pre-paging semantics of the tap that armed
 * the request: newer completes the session, older restarts the window.
 */
internal fun TtsHistoryDirection.endOfHistorySettlement(): TtsEdgeSettlement =
    when (this) {
        TtsHistoryDirection.Older -> TtsEdgeSettlement.RestartedWindow
        TtsHistoryDirection.Newer -> TtsEdgeSettlement.CompletedSession
    }

/** Extends the queue with a pre-prepared edge-walk projection and updates live-tail ownership. */
internal fun TtsController.applyHistoryExtension(request: TtsHistoryExtensionRequest): TtsHistoryProjection.Tail? {
    val targetId =
        when (request.direction) {
            TtsHistoryDirection.Older -> request.entries.last().messageIdHex
            TtsHistoryDirection.Newer -> request.entries.first().messageIdHex
        }
    val tailBefore = queuedMessageIds().lastOrNull()
    val extended =
        extendReadAloudWindow(
            request.direction,
            request.entries,
            targetId,
            request.targetSentence,
            request.prepared,
        )
    if (!extended) return null
    val tailAfter = queuedMessageIds().lastOrNull()
    var knownTailId: String? = null
    val attached =
        when (request.direction) {
            TtsHistoryDirection.Older -> request.liveTailAttached && tailAfter == tailBefore
            TtsHistoryDirection.Newer -> {
                val timelineTailId =
                    request.pager
                        .timelineRecords()
                        .lastOrNull()
                        ?.messageIdHex
                val isAtTail = !request.pager.hasMoreAfter && timelineTailId != null && timelineTailId == tailAfter
                if (isAtTail) knownTailId = timelineTailId
                isAtTail
            }
        }
    return TtsHistoryProjection.Tail(attached, knownTailId)
}
