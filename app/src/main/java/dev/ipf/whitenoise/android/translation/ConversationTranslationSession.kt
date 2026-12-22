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

internal data class TranslationSource(
    val messageId: String,
    val text: String,
    val target: String,
    val revision: String = "",
    val incomingRecordedAt: ULong? = null,
)

/** Names a message, its revision and the target without its text, so it may be remembered after the message expires. */
private data class TranslationAttempt(
    val messageId: String,
    val revision: String,
    val target: String,
) {
    constructor(source: TranslationSource) : this(source.messageId, source.revision, source.target)
}

internal data class TranslationRendition(
    val text: String,
    val showTranslation: Boolean = true,
    val sourceLanguage: String? = null,
)

internal val LocalConversationTranslation = staticCompositionLocalOf<ConversationTranslationSession?> { null }

/** This object belongs to one mounted account/group/runtime route, never an application singleton. */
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
    private val slots = Semaphore(2)
    var epoch by mutableStateOf(0L)
        private set
    var capacityRevision by mutableStateOf(0L)
        private set
    private val renditionOrder = LinkedHashSet<TranslationSource>()
    val replyLanguage = ReplyLanguageEvidence()

    /** Translates [source] unless it is pending, done or over the limits; a tap also claims work already pending. */
    fun request(
        source: TranslationSource,
        from: String = "",
        automatic: Boolean = false,
    ) {
        // Automatic window work leaves one bounded queue entry for an explicit user action.
        val pendingLimit = if (automatic) MAX_PENDING_REQUESTS - 1 else MAX_PENDING_REQUESTS
        val occupied = source in pending || source in renditions || pending.size >= pendingLimit
        // Automatic work also stops while the translator is failing, and never repeats an undetectable message.
        val translatorFailed = failure != null && failure != TranslationFailure.DETECTION
        val declined = automatic && (translatorFailed || TranslationAttempt(source) in undetectable)
        val admitted = ownerCurrent() && !occupied && !declined
        if (!automatic && (admitted || source in pending)) explicit += source
        if (!admitted) return
        val requestGeneration = epoch
        val job = scope.launch(start = CoroutineStart.LAZY) { performRequest(source, from, requestGeneration) }
        pending[source] = job
        job.start()
    }

    private suspend fun currentRequest(
        source: TranslationSource,
        generation: Long,
    ): Boolean = generation == epoch && ownerCurrent() && pending[source] === currentCoroutineContext().job

    /** Insert the current result within the same bounded window as the visible translations. */
    private suspend fun publishRendition(
        source: TranslationSource,
        generation: Long,
        rendition: TranslationRendition,
    ) {
        if (!currentRequest(source, generation)) return
        if (renditions.size >= MAX_RENDITIONS) {
            renditionOrder.firstOrNull()?.let { oldest ->
                renditionOrder.remove(oldest)
                renditions.remove(oldest)?.let { replyLanguage.retain(oldest, it) }
            }
        }
        renditions[source] = rendition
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
                capacityRevision += 1L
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

    fun isCurrent(): Boolean = ownerCurrent()

    fun isPending(source: TranslationSource): Boolean = source in pending

    /** Drops the work and result of a message that left the screen, but not that its language is undetectable. */
    fun remove(source: TranslationSource) {
        pending.remove(source)?.cancel()
        explicit.remove(source)
        renditions.remove(source)?.let { replyLanguage.retain(source, it) }
        renditionOrder.remove(source)
        capacityRevision += 1L
    }

    fun toggle(source: TranslationSource) {
        renditions[source]?.let { renditions[source] = it.copy(showTranslation = !it.showTranslation) }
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
        renditions.clear()
        renditionOrder.clear()
        replyLanguage.clear()
        failure = null
    }

    private companion object {
        const val MAX_PENDING_REQUESTS = 16
        const val MAX_RENDITIONS = 64
        const val MAX_UNDETECTABLE = 256
    }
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
    if (!isCurrent()) return null
    val recent = (nowSeconds - minOf(nowSeconds, SUGGESTION_MAX_AGE_SECONDS))..nowSeconds
    val translatedIncoming = renditions.entries.filter { it.key.incomingRecordedAt != null }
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
