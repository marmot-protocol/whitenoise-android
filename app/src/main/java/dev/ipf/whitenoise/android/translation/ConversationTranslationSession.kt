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
) {
    /** Use the manual action's configured target or the device language when none is supported. */
    fun manualRequestSource(): TranslationSource =
        if (OfflineTranslatorLanguageCatalog.supportsTarget(target)) {
            this
        } else {
            copy(target = OfflineTranslatorLanguageCatalog.systemTarget())
        }
}

internal data class TranslationRendition(
    val text: String,
    val showTranslation: Boolean = true,
    val sourceLanguage: String? = null,
    val rowComposed: Boolean = true,
)

internal val LocalConversationTranslation = staticCompositionLocalOf<ConversationTranslationSession?> { null }

/** Owns translation requests, the bounded rendition cache and invalidation for one mounted account/group/runtime. */
@Suppress("TooManyFunctions")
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
    private val slots = Semaphore(2)
    var epoch by mutableStateOf(0L)
        private set
    var capacityRevision by mutableStateOf(0L)
        private set
    private val renditionOrder = LinkedHashSet<TranslationSource>()
    val replyLanguage = ReplyLanguageEvidence()

    fun request(
        source: TranslationSource,
        from: String = "",
        automatic: Boolean = false,
    ) {
        if (!canRequest(source, automatic)) return
        val requestGeneration = epoch
        val job = scope.launch(start = CoroutineStart.LAZY) { performRequest(source, from, requestGeneration) }
        pending[source] = job
        job.start()
    }

    private fun canRequest(
        source: TranslationSource,
        automatic: Boolean,
    ): Boolean {
        // Automatic window work leaves one bounded queue entry for an explicit user action.
        val pendingLimit = if (automatic) MAX_PENDING_REQUESTS - 1 else MAX_PENDING_REQUESTS
        val occupied = source in pending || source in renditions || pending.size >= pendingLimit
        val paused = automatic && failure != null
        return ownerCurrent() && !occupied && !paused
    }

    private suspend fun currentRequest(
        source: TranslationSource,
        generation: Long,
    ): Boolean = generation == epoch && ownerCurrent() && pending[source] === currentCoroutineContext().job

    /** Keep completed results in the bounded conversation cache. */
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
            if (currentRequest(source, requestGeneration)) failure = error.failure
        } catch (_: Exception) {
            if (currentRequest(source, requestGeneration)) failure = TranslationFailure.CONNECTION
        } finally {
            if (pending[source] === currentCoroutineContext().job) {
                pending.remove(source)
                capacityRevision += 1L
            }
        }
    }

    fun isCurrent(): Boolean = ownerCurrent()

    fun isPending(source: TranslationSource): Boolean = source in pending

    /** Sources that still have unfinished work or cached text. */
    fun trackedSources(): Set<TranslationSource> = pending.keys + renditions.keys

    /** Restore the visible row's eligibility to contribute a composer language suggestion. */
    fun rowEntered(source: TranslationSource) {
        renditions[source]?.takeUnless { it.rowComposed }?.let {
            renditions[source] = it.copy(rowComposed = true)
        }
    }

    /** Scrolling cancels unfinished work and keeps the finished result and toggle choice. */
    fun rowExited(source: TranslationSource) {
        cancelPending(source)
        renditions[source]?.let {
            replyLanguage.retain(source, it)
            renditions[source] = it.copy(rowComposed = false)
        }
    }

    /** Discard all work and cached text for an invalidated source. */
    fun remove(source: TranslationSource) {
        cancelPending(source)
        renditions.remove(source)
        renditionOrder.remove(source)
    }

    /** Free a pending slot and wake visible rows waiting for capacity. */
    private fun cancelPending(source: TranslationSource) {
        pending.remove(source)?.let { job ->
            job.cancel()
            capacityRevision += 1L
        }
    }

    /** Retire the cached plaintext and selected reply evidence before acknowledging an authoritative removal. */
    fun retireRemovals(
        messageIds: Set<String>,
        acknowledge: (Set<String>) -> Unit,
    ) {
        trackedSources().filter { it.messageId in messageIds }.forEach(::remove)
        replyLanguage.retireRemovals(messageIds, acknowledge)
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
        renditions.clear()
        renditionOrder.clear()
        replyLanguage.clear()
        failure = null
    }

    private companion object {
        const val MAX_PENDING_REQUESTS = 16
        const val MAX_RENDITIONS = 64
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
