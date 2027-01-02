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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
    /** Use the manual action's configured catalog target or the device language when none is set. */
    fun manualRequestSource(fallback: String = OfflineTranslatorLanguageCatalog.systemTarget()): TranslationSource =
        if (OfflineTranslatorLanguageCatalog.supportsTarget(target)) {
            this
        } else {
            copy(target = fallback)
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

/**
 * Owns the translation requests, the results and the reply language of one mounted account, group and runtime.
 *
 * 1. At most [MAX_RENDITIONS] results stay. Those off screen make room first, of other messages before the same one.
 *    Only a result that the reader asked for may replace one on screen, and never one of its own message.
 * 2. Automatic work starts a message only when there is room for all its parts.
 * 3. Translation or original is chosen for a whole message, for as long as one of its results stays. Translate chooses
 *    the translation and makes the message's results the newest.
 * 4. Leaving the screen cancels unfinished work and keeps results. Paging keeps a translated transcript and a caption
 *    beside it. An edit, a removal, a deadline and a deleted transcript end what they concern, wherever it is.
 * 5. A reply suggests the language that all its translated parts share, on screen or not, also those that only made
 *    room or were paged out. When they differ, or nothing can be translated into the one they share, it suggests none.
 *    Only a reply without any known language takes that of the chat's recent messages. A part says nothing while it is
 *    not translated, when its language was not recognized, and once rule 4 ended it.
 */
internal class ConversationTranslationSession(
    private val scope: CoroutineScope,
    private val engine: suspend () -> TranslationEngine,
    private val ownerCurrent: () -> Boolean,
    private val detectIncoming: suspend (String) -> String? = { null },
    private val incomingChoice: () -> TranslationChoice = { TranslationChoice(enabled = false, target = null) },
    val implicitTarget: () -> String = { OfflineTranslatorLanguageCatalog.systemTarget() },
    private val perfectDeadline: () -> PerfectTranslationDeadline? = { null },
) {
    /** Two requests can fail with the same cause before the route recomposes. */
    class FailureNotice(
        val cause: TranslationFailure,
    )

    /** This chat's effective automatic translation choice; reading it in composition follows its changes. */
    val incoming: TranslationChoice get() = incomingChoice()

    val cache = RenditionCache()
    val renditions get() = cache.renditions
    var failureNotice by mutableStateOf<FailureNotice?>(null)
        private set
    val failure: TranslationFailure? get() = failureNotice?.cause
    private val pending = mutableStateMapOf<TranslationSource, Job>()

    // Requests the reader asked for, including a tap on automatic work that is already pending.
    private val explicit = mutableSetOf<TranslationSource>()

    // Message-specific failures are remembered so these rows do not retry automatically.
    private val untranslatable = LinkedHashMap<TranslationAttempt, TranslationFailure>()
    private val room = AutomaticTranslationRoom()
    private val slots = Semaphore(2)
    var epoch by mutableStateOf(0L)
        private set
    val capacityRevision: Long get() = room.revision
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
        // Automatic work also stops while the translator is failing, and never repeats an untranslatable message.
        val declined = automatic && (translatorFailed || TranslationAttempt(source) in untranslatable)
        val admitted = ownerCurrent() && !occupied && !declined
        if (!automatic && (admitted || source in pending)) explicit += source
        if (!admitted) return
        val requestGeneration = epoch
        val deadline = perfectDeadline()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                performRequest(source, from, requestGeneration, deadline)
            }
        pending[source] = job
        job.start()
    }

    private val translatorFailed: Boolean
        get() = failure?.affectsOneMessage == false

    /**
     * Translates the [parts] of a message on screen without being asked, once the cache has [room] to keep all of
     * them beside what is on screen. Until then the whole message stays original and asks again when room is freed.
     */
    fun requestAutomatic(parts: List<TranslationSource>) {
        val wanted = parts.filter { it !in renditions && it !in pending && TranslationAttempt(it) !in untranslatable }
        if (wanted.isEmpty() || translatorFailed || !ownerCurrent()) return
        val onScreen = renditions.values.count { it.rowComposed }
        if (room.admit(wanted.toSet(), onScreen, pending.keys)) wanted.forEach { request(it, automatic = true) }
    }

    /** Keep the admitted job as owner while the deadline creates a child coroutine for the translation. */
    private suspend fun performRequest(
        source: TranslationSource,
        from: String,
        requestGeneration: Long,
        deadline: PerfectTranslationDeadline?,
    ) {
        val requestJob = currentCoroutineContext().job
        val current = {
            requestJob.isActive && requestGeneration == epoch && ownerCurrent() && pending[source] === requestJob
        }
        val translate: suspend () -> Unit = { translateAndCache(source, from, current) }
        try {
            if (deadline == null) translate() else deadline.within(translate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: TranslationException) {
            if (current()) recordFailure(source, error.failure)
        } catch (_: Exception) {
            if (current()) recordFailure(source, TranslationFailure.CONNECTION)
        } finally {
            if (pending[source] === requestJob) {
                pending.remove(source)
                explicit.remove(source)
                room.requestEnded(source)
            }
        }
    }

    /** Detect source language locally only after a successful translation, then publish to the current owner. */
    private suspend fun translateAndCache(
        source: TranslationSource,
        from: String,
        current: () -> Boolean,
    ) {
        slots.withPermit {
            if (!current()) return@withPermit
            if (source.target == incoming.unavailableProviderTarget) {
                throw TranslationException(TranslationFailure.UNSUPPORTED_LANGUAGE)
            }
            val translated = translateSource(source, from, current)
            if (!current()) return@withPermit
            val language = source.incomingRecordedAt?.let { identifyIncoming(source.text, detectIncoming) }
            currentCoroutineContext().ensureActive()
            if (!current()) return@withPermit
            // Read the choice before adding a part can evict the only cached part that records it.
            val showTranslation = messageShowsTranslation(source)
            val rendition =
                TranslationRendition(translated, showTranslation = showTranslation, sourceLanguage = language)
            cache.add(source, rendition, asked = source in explicit, givenUp = replyLanguage::retain)
        }
    }

    /** Give visible automatic work one delayed retry when the provider is temporarily busy. */
    private suspend fun translateSource(
        source: TranslationSource,
        from: String,
        current: () -> Boolean,
    ): String {
        val translator = engine()
        return try {
            translateWithPrivacyGate(translator, source.text, from, source.target)
        } catch (error: TranslationException) {
            if (error.failure != TranslationFailure.ENGINE_BUSY || source in explicit) throw error
            delay(ENGINE_BUSY_RETRY_MS)
            if (!current()) throw CancellationException("Translation request retired")
            translateWithPrivacyGate(translator, source.text, from, source.target)
        }
    }

    /** Keep other messages moving after a per-message failure. Report it when the reader explicitly asked. */
    private fun recordFailure(
        source: TranslationSource,
        cause: TranslationFailure,
    ) {
        if (!cause.affectsOneMessage) {
            if (failure != cause || source in explicit) failureNotice = FailureNotice(cause)
            return
        }
        untranslatable[TranslationAttempt(source)] = cause
        if (untranslatable.size > MAX_UNTRANSLATABLE) untranslatable.remove(untranslatable.keys.first())
        if (source in explicit && !translatorFailed) failureNotice = FailureNotice(cause)
    }

    /** Per-message failures preserve the rest of the automatic translation window. */
    private val TranslationFailure.affectsOneMessage: Boolean
        get() =
            this == TranslationFailure.DETECTION ||
                this == TranslationFailure.INPUT_TOO_LONG ||
                this == TranslationFailure.UNSUPPORTED_MESSAGE_LANGUAGE ||
                this == TranslationFailure.UNSUPPORTED_REQUEST_LANGUAGE ||
                this == TranslationFailure.ENGINE_BUSY ||
                this == TranslationFailure.REQUEST_DEADLINE

    val isCurrent: Boolean get() = ownerCurrent()

    val pendingSources: Set<TranslationSource> get() = pending.keys

    /** Sources that still have unfinished work or cached text. */
    val trackedSources: Set<TranslationSource> get() = pending.keys + renditions.keys

    /** Scrolling cancels unfinished work and keeps the finished result and toggle choice. */
    fun rowExited(source: TranslationSource) {
        cancelPending(source)
        val attempt = TranslationAttempt(source)
        when (untranslatable[attempt]) {
            TranslationFailure.ENGINE_BUSY, TranslationFailure.REQUEST_DEADLINE -> untranslatable.remove(attempt)
            else -> Unit
        }
        renditions[source]?.let { renditions[source] = it.copy(rowComposed = false) }
        room.left(source)
    }

    /** Discard all work and cached text for an invalidated source. */
    fun remove(source: TranslationSource) {
        cancelPending(source)
        cache.remove(source)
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
        failureNotice = null
    }

    /** Drop all plaintext and suggestions when the route owner changes or resets. */
    fun clear() {
        epoch += 1
        pending.values.toList().forEach(Job::cancel)
        pending.clear()
        explicit.clear()
        untranslatable.clear()
        room.clear()
        cache.clear()
        replyLanguage.clear()
        failureNotice = null
    }

    private companion object {
        const val MAX_UNTRANSLATABLE = 256
        const val ENGINE_BUSY_RETRY_MS = 500L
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

/** What several translated texts say about the language to answer in. */
internal sealed interface SharedLanguage {
    /** Every text whose language is known is written in [code], also when nothing can be translated into it. */
    data class One(
        val code: String,
    ) : SharedLanguage

    /** The texts are written in different languages, so none of them speaks for all. */
    data object Conflicting : SharedLanguage

    /** No text has a known language. */
    data object Unknown : SharedLanguage

    companion object {
        /** Compares the known [languages] of the texts. */
        fun of(languages: Collection<String>): SharedLanguage {
            val different = languages.toSet()
            return when (different.size) {
                0 -> Unknown
                1 -> One(different.single())
                else -> Conflicting
            }
        }
    }
}

/** The languages of one selected reply's parts, kept without their text for the parts that are no longer cached. */
internal class ReplyLanguageEvidence {
    private var replyId: String? = null
    private var revision: String? = null

    // By recording, with null for the typed text, so parts that differ still differ once they are given up.
    private val languages = mutableStateMapOf<String?, String>()

    // The conversation's latest view of the selected reply, a result of an older revision says nothing about it.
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

    /** Keep only the language of a part of the selected reply when its result is given up. */
    fun retain(
        source: TranslationSource,
        rendition: TranslationRendition,
    ) {
        if (source.messageId != replyId || !counts(source) || rendition.sourceLanguage == null) return
        if (source.revision != revision) clear()
        revision = source.revision
        languages[source.recording] = rendition.sourceLanguage
    }

    /** The recordings whose language is only known here, because their translation was given up. */
    val recordings: Set<String> get() = languages.keys.filterNotNullTo(HashSet())

    /** Drop the languages of [recordings] whose transcripts were deleted. */
    fun forget(recordings: Set<String>) {
        recordings.forEach(languages::remove)
    }

    /** Whether the received [source] is not known to be from before an edit or a removal of the selected reply. */
    private fun counts(source: TranslationSource): Boolean {
        val stale = observedRemoved || (observedRevision != null && observedRevision != source.revision)
        return source.incomingRecordedAt != null && !(source.messageId == replyId && stale)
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

    /** The language of the parts of [messageId], retained or still [cached]. */
    fun forReply(
        messageId: String?,
        cached: Map<TranslationSource, TranslationRendition> = emptyMap(),
    ): SharedLanguage {
        val known = if (messageId == replyId) languages.toMutableMap() else mutableMapOf()
        cached.forEach { (source, rendition) ->
            val language = rendition.sourceLanguage
            if (source.messageId == messageId && counts(source) && language != null) known[source.recording] = language
        }
        return SharedLanguage.of(known.values)
    }

    /** Drop the evidence while keeping the currently selected reply. */
    fun clear() {
        languages.clear()
        revision = null
    }
}

/**
 * The language to offer for the reader's own text, or null to let them choose if [provider] cannot use it.
 * The selected reply decides whenever its language is known, including when it offers no usable language.
 * Otherwise the recent messages of the chat decide.
 */
internal fun ConversationTranslationSession.suggestedTarget(
    replyId: String?,
    nowSeconds: ULong = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()).toULong(),
    provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR,
): String? {
    if (!isCurrent) return null
    val language =
        when (val reply = replyLanguage.forReply(replyId, renditions)) {
            is SharedLanguage.One, SharedLanguage.Conflicting -> reply
            SharedLanguage.Unknown -> recentLanguage(replyId, nowSeconds)
        }
    return (language as? SharedLanguage.One)?.code?.takeIf {
        OfflineTranslatorLanguageCatalog.supportsTarget(it) && provider.showsLanguage(it)
    }
}

/** A reply can name an older message, while the evidence of the chat's other messages must be live and recent. */
private fun ConversationTranslationSession.recentLanguage(
    replyId: String?,
    nowSeconds: ULong,
): SharedLanguage {
    val recent = (nowSeconds - minOf(nowSeconds, SUGGESTION_MAX_AGE_SECONDS))..nowSeconds
    return SharedLanguage.of(
        renditions.entries
            .filter { it.value.rowComposed }
            .mapNotNull { (source, rendition) ->
                rendition.sourceLanguage.takeIf {
                    source.incomingRecordedAt != null &&
                        source.incomingRecordedAt in recent &&
                        source.messageId != replyId
                }
            },
    )
}

private const val SUGGESTION_MAX_AGE_SECONDS = 86_400uL
