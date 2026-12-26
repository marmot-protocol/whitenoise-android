package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit

/**
 * One translatable part of a message: its typed text, or the finished transcript of the received [recording] named by
 * its attachment key. The parts of one message share its id, [revision] and [target].
 */
internal data class TranslationSource(
    val messageId: String,
    val text: String,
    val target: String,
    val revision: String = "",
    val incomingRecordedAt: ULong? = null,
    val recording: String? = null,
) {
    /** Use the manual action's configured target or the device language when none is supported. */
    fun manualRequestSource(): TranslationSource =
        if (OfflineTranslatorLanguageCatalog.supportsTarget(target)) {
            this
        } else {
            copy(target = OfflineTranslatorLanguageCatalog.systemTarget())
        }
}

/** Names a message part, its revision and the target without its text, so it may outlive an expired message. */
private data class TranslationAttempt(
    val messageId: String,
    val revision: String,
    val target: String,
    val recording: String?,
) {
    constructor(source: TranslationSource) : this(source.messageId, source.revision, source.target, source.recording)
}

internal data class TranslationRendition(
    val text: String,
    val showTranslation: Boolean = true,
    val sourceLanguage: String? = null,
    val rowComposed: Boolean = true,
)

internal val LocalConversationTranslation = staticCompositionLocalOf<ConversationTranslationSession?> { null }

/** Owns translation requests, the bounded rendition cache and invalidation for one mounted account/group/runtime. */
internal class ConversationTranslationSession(
    private val scope: CoroutineScope,
    private val engine: suspend () -> TranslationEngine,
    private val ownerCurrent: () -> Boolean,
    private val detectIncoming: suspend (String) -> String? = { null },
    private val incomingChoice: () -> TranslationChoice = { TranslationChoice(enabled = false, target = null) },
) {
    /** This chat's effective automatic translation choice; reading it in composition follows its changes. */
    val incoming: TranslationChoice get() = incomingChoice()

    val renditions = mutableStateMapOf<TranslationSource, TranslationRendition>()
    var failure by mutableStateOf<TranslationFailure?>(null)
        private set
    private val pending = mutableStateMapOf<TranslationSource, Job>()

    // Requests the reader asked for, including a tap on automatic work that is already pending.
    private val explicit = mutableSetOf<TranslationSource>()

    // Messages whose language the translator could not detect, so their rows do not ask again on their own.
    private val undetectable = LinkedHashSet<TranslationAttempt>()
    private val room = AutomaticTranslationRoom()
    private val slots = Semaphore(2)
    var epoch by mutableStateOf(0L)
        private set
    val capacityRevision: Long get() = room.revision
    private val renditionOrder = LinkedHashSet<TranslationSource>()
    val replyLanguage = ReplyLanguageEvidence()

    /** Translates [source] unless it is pending, done or over the limits; a tap also claims work already pending. */
    fun request(
        source: TranslationSource,
        from: String = "",
        automatic: Boolean = false,
    ) {
        // Automatic window work is limited by its requests, and what the reader asked for by its messages.
        val full = if (automatic) pending.size >= MAX_PENDING_REQUESTS - 1 else explicit.refuseTapOn(source.messageId)
        val occupied = source in pending || source in renditions || full
        // Automatic work also stops while the translator is failing, and never repeats an undetectable message.
        val declined = automatic && (translatorFailed || TranslationAttempt(source) in undetectable)
        val admitted = ownerCurrent() && !occupied && !declined
        if (!automatic && (admitted || source in pending)) explicit += source
        if (!admitted) return
        val requestGeneration = epoch
        val job = scope.launch(start = CoroutineStart.LAZY) { performRequest(source, from, requestGeneration) }
        pending[source] = job
        job.start()
    }

    private val translatorFailed: Boolean get() = failure != null && failure != TranslationFailure.DETECTION

    /**
     * Translates the [parts] of a message on screen without being asked, once the cache has [room] to keep all of
     * them beside what is on screen. Until then the whole message stays original and asks again when room is freed.
     */
    fun requestAutomatic(parts: List<TranslationSource>) {
        val wanted = parts.filter { it !in renditions && it !in pending && TranslationAttempt(it) !in undetectable }
        if (wanted.isEmpty() || translatorFailed || !ownerCurrent()) return
        val onScreen = renditions.values.count { it.rowComposed }
        if (room.admit(wanted.toSet(), onScreen, pending.keys)) wanted.forEach { request(it, automatic = true) }
    }

    private suspend fun currentRequest(
        source: TranslationSource,
        generation: Long,
    ): Boolean = generation == epoch && ownerCurrent() && pending[source] === currentCoroutineContext().job

    /** Keep completed results in the bounded conversation cache. Only a tap may replace a result on screen. */
    private suspend fun publishRendition(
        source: TranslationSource,
        generation: Long,
        rendition: TranslationRendition,
    ) {
        if (!currentRequest(source, generation)) return
        // A part that finishes after the reader switched its message to the original follows that choice. The full
        // cache may drop the only part that still records it, so it is read first.
        val showTranslation = messageShowsTranslation(source)
        if (renditions.size >= MAX_RENDITIONS) {
            val offScreen = renditionOrder.firstOrNull { renditions[it]?.rowComposed == false }
            if (offScreen == null && source !in explicit) return
            val eviction = offScreen ?: renditionOrder.firstOrNull()
            eviction?.let { oldest ->
                renditionOrder.remove(oldest)
                renditions.remove(oldest)?.let { replyLanguage.retain(oldest, it) }
            }
        }
        renditions[source] = rendition.copy(showTranslation = showTranslation)
        renditionOrder.add(source)
    }

    /** Translate first and detect source language locally only for a successful incoming rendition. */
    private suspend fun performRequest(
        source: TranslationSource,
        from: String,
        requestGeneration: Long,
    ) {
        try {
            slots.withPermit {
                if (requestGeneration != epoch || !ownerCurrent()) return@withPermit
                val translated = translateWithPrivacyGate(engine(), source.text, from, source.target)
                if (!currentRequest(source, requestGeneration)) return@withPermit
                val language = source.incomingRecordedAt?.let { identifyIncoming(source.text, detectIncoming) }
                publishRendition(source, requestGeneration, TranslationRendition(translated, sourceLanguage = language))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: TranslationException) {
            if (currentRequest(source, requestGeneration)) recordFailure(source, error.failure)
        } catch (_: Exception) {
            if (currentRequest(source, requestGeneration)) failure = TranslationFailure.CONNECTION
        } finally {
            if (pending[source] === currentCoroutineContext().job) {
                pending.remove(source)
                explicit.remove(source)
                room.requestEnded(source)
            }
        }
    }

    /**
     * Keeps a translator failure for the whole chat. An undetectable language concerns only [source]: it is
     * remembered, and reported only to a reader who asked, never in place of a translator failure.
     */
    private fun recordFailure(
        source: TranslationSource,
        cause: TranslationFailure,
    ) {
        if (cause != TranslationFailure.DETECTION) {
            failure = cause
            return
        }
        undetectable.add(TranslationAttempt(source))
        if (undetectable.size > MAX_UNDETECTABLE) undetectable.remove(undetectable.first())
        if (source in explicit && failure == null) failure = cause
    }

    val isCurrent: Boolean get() = ownerCurrent()

    val pendingSources: Set<TranslationSource> get() = pending.keys

    /** Sources that still have unfinished work or cached text. */
    val trackedSources: Set<TranslationSource> get() = pending.keys + renditions.keys

    /** Scrolling cancels unfinished work and keeps the finished result and toggle choice. */
    fun rowExited(source: TranslationSource) {
        cancelPending(source)
        renditions[source]?.let {
            replyLanguage.retain(source, it)
            renditions[source] = it.copy(rowComposed = false)
        }
        room.left(source)
    }

    /** Discard all work and cached text for an invalidated source. */
    fun remove(source: TranslationSource) {
        cancelPending(source)
        renditions.remove(source)
        renditionOrder.remove(source)
        room.left(source)
    }

    /** Free a pending slot and wake visible rows waiting for capacity. */
    private fun cancelPending(source: TranslationSource) {
        pending.remove(source)?.let { job ->
            explicit.remove(source)
            job.cancel()
            room.requestEnded(source)
        }
    }

    fun retry() {
        failure = null
    }

    /** Drop all plaintext and suggestions when the route owner changes or resets. */
    fun clear() {
        epoch += 1
        pending.values.toList().forEach(Job::cancel)
        pending.clear()
        explicit.clear()
        undetectable.clear()
        room.clear()
        renditions.clear()
        renditionOrder.clear()
        replyLanguage.clear()
        failure = null
    }

    private companion object {
        const val MAX_UNDETECTABLE = 256
    }
}

private const val MAX_PENDING_REQUESTS = 16

/** Retire the cached plaintext and selected reply evidence before acknowledging an authoritative removal. */
internal fun ConversationTranslationSession.retireRemovals(
    messageIds: Set<String>,
    acknowledge: (Set<String>) -> Unit,
) {
    trackedSources.filter { it.messageId in messageIds }.forEach(::remove)
    replyLanguage.retireRemovals(messageIds, acknowledge)
}

/**
 * Whether these requests of the reader leave no room for a tap on [messageId]. They count by message, so a tap that
 * was accepted for one part of a message is accepted for all of them.
 */
private fun Set<TranslationSource>.refuseTapOn(messageId: String): Boolean {
    val messages = mapTo(HashSet()) { it.messageId }
    return messageId !in messages && messages.size >= MAX_PENDING_REQUESTS
}

/** A detector failure leaves the translated message usable without a language suggestion. */
private suspend fun identifyIncoming(
    text: String,
    detectIncoming: suspend (String) -> String?,
): String? =
    try {
        detectIncoming(text)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A missing suggestion must never replace a successful incoming translation with an error.
        null
    }

/** Retain one selected reply's language across viewport disposal, without retaining its text. */
internal class ReplyLanguageEvidence {
    private var replyId: String? = null
    private var revision: String? = null
    private var language: String? = null

    // The conversation's latest view of the selected reply; a disposed bubble cannot retain an older source.
    private var observedRevision: String? = null
    private var observedRemoved = false

    /** Retire evidence when the user leaves this reply. */
    fun select(messageId: String?) {
        if (messageId != replyId) {
            clear()
            replyId = messageId
            observedRevision = null
            observedRemoved = false
        }
    }

    /** Keep only the language and source revision when the selected reply leaves the window. */
    fun retain(
        source: TranslationSource,
        rendition: TranslationRendition,
    ) {
        if (source.messageId != replyId || source.incomingRecordedAt == null || rendition.sourceLanguage == null) return
        if (observedRemoved || (observedRevision != null && observedRevision != source.revision)) return
        revision = source.revision
        language = rendition.sourceLanguage
    }

    /** Invalidate retained evidence if a returning row was edited or deleted. */
    fun sourceChanged(
        messageId: String,
        source: TranslationSource?,
    ) {
        if (messageId == replyId && (source == null || source.revision != revision)) clear()
    }

    /** The conversation saw this message at [observed], or removed it when null; any other revision is stale. */
    fun revisionObserved(
        messageId: String,
        observed: String?,
    ) {
        if (messageId != replyId) return
        observedRevision = observed
        observedRemoved = observed == null
        if (observed != revision) clear()
    }

    /** An authoritative removal can name the selected reply after its bubble left composition; retire it first. */
    fun retireRemovals(
        messageIds: Set<String>,
        acknowledge: (Set<String>) -> Unit,
    ) {
        messageIds.forEach { revisionObserved(it, null) }
        acknowledge(messageIds)
    }

    /** Offer retained evidence only to the same selected reply. */
    fun forReply(messageId: String?): String? = language.takeIf { messageId == replyId }

    /** Drop the evidence while keeping the currently selected reply. */
    fun clear() {
        language = null
        revision = null
    }
}

/** A reply can name an older message, while chat-wide evidence must be live and recent. */
internal fun ConversationTranslationSession.suggestedTarget(
    replyId: String?,
    nowSeconds: ULong = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()).toULong(),
): String? {
    if (!isCurrent) return null
    val recent = (nowSeconds - minOf(nowSeconds, SUGGESTION_MAX_AGE_SECONDS))..nowSeconds
    val translatedIncoming = renditions.entries.filter { it.value.rowComposed && it.key.incomingRecordedAt != null }
    val replyLanguage =
        translatedIncoming
            .mapNotNull { (source, rendition) -> rendition.sourceLanguage.takeIf { source.messageId == replyId } }
            .distinct()
            .singleOrNull()
    val selectedLanguage = replyLanguage ?: this.replyLanguage.forReply(replyId)
    val recentLanguage =
        translatedIncoming
            .mapNotNull { (source, rendition) ->
                rendition.sourceLanguage.takeIf {
                    source.incomingRecordedAt != null &&
                        source.incomingRecordedAt in recent &&
                        source.messageId != replyId
                }
            }.distinct()
            .singleOrNull()
    return sequenceOf(selectedLanguage, recentLanguage)
        .filterNotNull()
        .firstOrNull(OfflineTranslatorLanguageCatalog::supportsTarget)
}

private const val SUGGESTION_MAX_AGE_SECONDS = 86_400uL
