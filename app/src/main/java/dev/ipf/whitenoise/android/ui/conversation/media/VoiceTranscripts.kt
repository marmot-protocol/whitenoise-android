@file:Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.audio.AttachmentSpeechFailure
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.PlaybackAttachmentOwner
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.endsVoiceTranscription
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.preferredSpeechWordCandidates
import dev.ipf.whitenoise.android.ui.rememberOfflineSpeechReady
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Received voice-message transcripts for this process. Results are derived on this device, never enter the
 * message store. The foreground cache retains completed transcripts and failures while rows scroll.
 * Entries are scoped by account and chat and evicted oldest first past [capacity].
 * The speech provider refuses received audio during in-app dictation, so automatic requests wait while the
 * snapshot-backed [dictating] is true.
 */
@Stable
// Cohesive transcript cache, visibility-override store, and active-recognition cancellation owner.
@Suppress("TooManyFunctions")
internal class ReceivedVoiceTranscripts(
    private val capacity: Int = DEFAULT_CAPACITY,
    val dictating: () -> Boolean = { false },
) {
    private val results = mutableStateMapOf<String, AudioTranscriptUi>()
    private val recognitionLock = Any()
    private val recognitions = HashMap<Job, PlaybackAttachmentOwner>()
    private val owners = HashMap<String, PlaybackAttachmentOwner>()
    private val resultOrder = ArrayDeque<String>()
    private val shown = mutableStateMapOf<String, Boolean>()
    private val shownOrder = ArrayDeque<String>()
    private val accountEpochs = mutableStateMapOf<String, Int>()
    private val groupEpochs = mutableStateMapOf<String, Int>()
    private val departedGroups = mutableSetOf<String>()
    var generation by mutableIntStateOf(0)
        private set

    /** One recognition at a time: OSTT runs a single model, and automatic mode may queue a whole screen of clips. */
    val gate = Mutex()
    private val manualRequests = MutableStateFlow(0)

    /** Registers manual priority before an audio copy is prepared and releases it even on cancellation. */
    suspend fun <T> prioritizeRecognition(
        manual: Boolean,
        block: suspend () -> T,
    ): T {
        if (!manual) return block()
        manualRequests.update { it + 1 }
        try {
            return block()
        } finally {
            manualRequests.update { it - 1 }
        }
    }

    /**
     * Runs [block] once the recognizer is its own. A queued automatic request yields it to a waiting manual request and
     * to dictation. [block] prepares its audio copy itself, so no decrypted copy exists during the wait, and asks its
     * argument just before it recognizes. After a true answer it gives the copy back and runs again at its next turn.
     */
    suspend fun <T> withRecognition(
        manual: Boolean,
        block: suspend (yields: () -> Boolean) -> T,
    ): T {
        if (manual) return gate.withLock { block { false } }
        while (true) {
            manualRequests.first { it == 0 }
            awaitDictationEnd()
            gate.withLock {
                var yielded = automaticYields()
                if (!yielded) {
                    val result = block { automaticYields().also { yielded = it } }
                    if (!yielded) return result
                }
            }
        }
    }

    /** Whether a manual request or dictation goes before every automatic request now. */
    private fun automaticYields(): Boolean = manualRequests.value > 0 || dictating()

    /** Returns once no in-app dictation is active, whether it delivered, failed or was cancelled. */
    private suspend fun awaitDictationEnd() {
        snapshotFlow(dictating).first { !it }
    }

    fun result(key: String): AudioTranscriptUi? = synchronized(recognitionLock) { results[key] }

    /** The finished transcript kept for one recording of [account]'s chat, whether its message shows or hides it. */
    fun finishedText(
        account: String,
        group: String,
        attachmentKey: String,
    ): String? =
        result(voiceTranscriptKey(account, group, attachmentKey))
            ?.takeIf { it.phase == AudioTranscriptPhase.COMPLETE }
            ?.text

    fun storeResult(
        key: String,
        value: AudioTranscriptUi,
    ) = synchronized(recognitionLock) {
        putVoiceTranscriptEntry(results, resultOrder, key, value, capacity)
    }

    /** Drops a failure so its recording may run again. A completed transcript stays. */
    fun forgetFailure(key: String) =
        synchronized(recognitionLock) {
            if (results[key]?.phase == AudioTranscriptPhase.FAILED) {
                results.remove(key)
                resultOrder.remove(key)
            }
        }

    /** Atomically verifies [isActive], ensures provenance is registered, and stores [value] under [recognitionLock]. */
    fun storeResultIfActive(
        attachmentKey: String,
        messageKey: String,
        defaultOwner: PlaybackAttachmentOwner?,
        value: AudioTranscriptUi,
        isActive: () -> Boolean,
    ) = synchronized(recognitionLock) {
        if (!isActive()) return@synchronized
        if (attachmentKey !in owners && defaultOwner != null) {
            owners[attachmentKey] = defaultOwner
            owners[messageKey] = defaultOwner
        }
        putVoiceTranscriptEntry(results, resultOrder, attachmentKey, value, capacity)
    }

    /** Records process-only provenance for transcript results and visibility choices. */
    fun registerOwner(
        key: String,
        owner: PlaybackAttachmentOwner,
    ) = synchronized(recognitionLock) {
        owners[key] = owner
    }

    /** Atomically checks [isActive], records provenance, and binds an active recognition job under one lock. */
    fun registerAndBeginRecognition(
        attachmentKey: String,
        messageKey: String,
        owner: PlaybackAttachmentOwner,
        job: Job?,
        isActive: () -> Boolean = { true },
    ): Boolean =
        synchronized(recognitionLock) {
            if (!isActive()) return@synchronized false
            owners[attachmentKey] = owner
            owners[messageKey] = owner
            if (job != null) recognitions[job] = owner
            true
        }

    /** Atomically checks whether a scope's foreground, account, and group epochs are all still current. */
    fun isScopeCurrent(
        expectedGeneration: Int,
        account: String,
        expectedAccountEpoch: Int,
        group: String,
        expectedGroupEpoch: Int,
    ): Boolean =
        synchronized(recognitionLock) {
            generation == expectedGeneration &&
                (accountEpochs[account] ?: 0) == expectedAccountEpoch &&
                (groupEpochs["$account|$group|"] ?: 0) == expectedGroupEpoch
        }

    /** Reports whether [key] already has process-only provenance registered. */
    fun hasOwner(key: String): Boolean = synchronized(recognitionLock) { key in owners }

    /** Removes every epoch and alias of one source slot without revoking unrelated cached transcripts. */
    fun forgetAttachment(
        account: String,
        group: String,
        aliases: Set<String>,
        index: Int,
    ) {
        val retired =
            synchronized(recognitionLock) {
                val keys = owners.filterValues { it.matches(account, group, aliases, index) }.keys.toSet()
                keys.forEach {
                    owners.remove(it)
                    results.remove(it)
                    shown.remove(it)
                }
                resultOrder.removeAll(keys)
                shownOrder.removeAll(keys)
                extractRetiredRecognitionsLocked { it.matches(account, group, aliases, index) }
            }
        retired.forEach { it.cancel() }
    }

    /** Associates pending recognition with the same source identity as its cached result. */
    fun beginRecognition(
        key: String,
        job: Job,
    ) = synchronized(recognitionLock) {
        owners[key]?.let { recognitions[job] = it }
        Unit
    }

    /** Drops finished recognition ownership without retaining its coroutine. */
    fun endRecognition(job: Job) =
        synchronized(recognitionLock) {
            recognitions.remove(job)
            Unit
        }

    /** Removes and returns matched active jobs; caller must cancel outside [recognitionLock]. */
    private fun extractRetiredRecognitionsLocked(matches: (PlaybackAttachmentOwner) -> Boolean): List<Job> =
        recognitions.filterValues(matches).keys.toList().also { matched ->
            matched.forEach(recognitions::remove)
        }

    /** The person's explicit show or hide for one message, or null to follow the automatic setting. */
    fun shownOverride(key: String): Boolean? = synchronized(recognitionLock) { shown[key] }

    fun setShown(
        key: String,
        value: Boolean,
    ) = synchronized(recognitionLock) {
        putVoiceTranscriptEntry(shown, shownOrder, key, value, capacity)
    }

    /** The account epoch invalidates scopes made before this account's cache was cleared. */
    fun accountEpoch(account: String): Int = synchronized(recognitionLock) { accountEpochs[account] ?: 0 }

    /** The group epoch invalidates scopes made before this account's chat was removed. */
    fun groupEpoch(
        account: String,
        group: String,
    ): Int = synchronized(recognitionLock) { groupEpochs["$account|$group|"] ?: 0 }

    /** Clears this account's results and visibility choices while leaving other accounts' scopes valid. */
    fun forgetAccount(account: String) {
        val retired =
            synchronized(recognitionLock) {
                val jobs = extractRetiredRecognitionsLocked { it.account == account }
                accountEpochs[account] = (accountEpochs[account] ?: 0) + 1
                val prefix = "$account|"
                groupEpochs.keys.removeAll { it.startsWith(prefix) }
                departedGroups.removeAll { it.startsWith(prefix) }
                forgetPrefixLocked(prefix)
                jobs
            }
        retired.forEach { it.cancel() }
    }

    /** Authoritative departures revoke scopes once until a later membership update rejoins the group. */
    fun updateGroupMembership(
        account: String,
        group: String,
        departed: Boolean,
    ) {
        val key = "$account|$group|"
        val shouldForget =
            synchronized(recognitionLock) {
                if (departed) {
                    departedGroups.add(key)
                } else {
                    departedGroups.remove(key)
                    false
                }
            }
        if (shouldForget) forgetGroup(account, group)
    }

    /** Revokes this chat's active scopes and removes its results and visibility choices. */
    fun forgetGroup(
        account: String,
        group: String,
    ) {
        val retired =
            synchronized(recognitionLock) {
                val jobs =
                    extractRetiredRecognitionsLocked {
                        it.account == account && it.groupIdHex.equals(group, true)
                    }
                val prefix = "$account|$group|"
                groupEpochs[prefix] = (groupEpochs[prefix] ?: 0) + 1
                forgetPrefixLocked(prefix)
                jobs
            }
        retired.forEach { it.cancel() }
    }

    /** Revokes every scope and clears received transcripts when the app leaves the foreground. */
    fun clear() {
        val retired =
            synchronized(recognitionLock) {
                val jobs = extractRetiredRecognitionsLocked { true }
                generation++
                groupEpochs.clear()
                departedGroups.clear()
                results.clear()
                resultOrder.clear()
                shown.clear()
                shownOrder.clear()
                owners.clear()
                jobs
            }
        retired.forEach { it.cancel() }
    }

    private fun forgetPrefixLocked(prefix: String) {
        results.keys.removeAll { it.startsWith(prefix) }
        resultOrder.removeAll { it.startsWith(prefix) }
        shown.keys.removeAll { it.startsWith(prefix) }
        shownOrder.removeAll { it.startsWith(prefix) }
        owners.keys.removeAll { it.startsWith(prefix) }
    }

    private companion object {
        const val DEFAULT_CAPACITY = 256
    }
}

/** Scopes one recording's cached result to its account and chat. */
private fun voiceTranscriptKey(
    account: String,
    group: String,
    attachmentKey: String,
) = "$account|$group|a|$attachmentKey"

private fun <T> putVoiceTranscriptEntry(
    map: MutableMap<String, T>,
    order: ArrayDeque<String>,
    key: String,
    value: T,
    capacity: Int,
) {
    order.remove(key)
    order.addLast(key)
    map[key] = value
    while (order.size > capacity) map.remove(order.removeFirst())
}

/**
 * One conversation's view of [ReceivedVoiceTranscripts], scoped to its account, chat and foreground generation.
 * [automatic] mirrors the Dictation setting.
 */
@Stable
// Cohesive conversation-scoped transcript reader, writer, and body-fenced recognition boundary.
@Suppress("TooManyFunctions")
internal class VoiceTranscriptionScope(
    val transcripts: ReceivedVoiceTranscripts,
    private val account: String,
    val automatic: Boolean,
    private val group: String = "",
    /** Cached names that may help spell a transcript, read when a request is sent and never stored with it. */
    val preferredWords: () -> Sequence<String> = { emptySequence() },
    private val recognitionAllowed: () -> Boolean = { true },
) {
    private val accountEpoch = transcripts.accountEpoch(account)
    private val generation = transcripts.generation
    private val groupEpoch = transcripts.groupEpoch(account, group)
    private val keyPrefix = "$account|$group|"

    val active: Boolean
        get() =
            transcripts.isScopeCurrent(generation, account, accountEpoch, group, groupEpoch) &&
                recognitionAllowed()

    /** Resolves the user's visibility choice or uses the automatic preference while the scope is active. */
    fun shown(messageIdHex: String): Boolean {
        if (!active) return false
        return transcripts.shownOverride(messageKey(messageIdHex)) ?: automatic
    }

    /** True only when the person asked for this message's transcript, rather than the automatic setting. */
    fun requestedExplicitly(messageIdHex: String): Boolean {
        if (!active) return false
        return transcripts.shownOverride(messageKey(messageIdHex)) == true
    }

    /** Updates visibility only within the captured account, chat and foreground generation. */
    fun setShown(
        messageIdHex: String,
        value: Boolean,
    ) {
        if (active) {
            transcripts.setShown(messageKey(messageIdHex), value)
        }
    }

    /** Reads a cached result only while this scope still owns the attachment. */
    fun result(attachmentKey: String): AudioTranscriptUi? {
        if (!active) return null
        return transcripts.result(attachmentKey(attachmentKey))
    }

    /**
     * Whether in-app dictation holds back an automatic [attempt] whose recognition has not started. A recording that
     * is not [ready] has no attempt yet. It gets one when it has downloaded, automatic unless [explicit].
     */
    fun holdsBack(
        attempt: AudioTranscriptUi?,
        ready: Boolean,
        explicit: Boolean,
    ): Boolean {
        val unstarted = attempt?.queued ?: (!ready && !explicit)
        return unstarted && transcripts.dictating()
    }

    /** Lets a failed recording run again, for a new request or a new audio copy. */
    fun forgetFailure(attachmentKey: String) {
        if (active) transcripts.forgetFailure(attachmentKey(attachmentKey))
    }

    /** Drops late recognition results when this scope has been revoked, atomically with owner registration. */
    fun storeResult(
        attachmentKey: String,
        value: AudioTranscriptUi,
    ) {
        val parts = attachmentKey.split('#').takeIf { it.size >= 2 } ?: attachmentKey.split(':')
        val message = parts.first()
        val defaultOwner =
            parts.getOrNull(1)?.toIntOrNull()?.let { index ->
                PlaybackAttachmentOwner(account, group, message, message, index)
            }
        transcripts.storeResultIfActive(
            attachmentKey = attachmentKey(attachmentKey),
            messageKey = messageKey(message),
            defaultOwner = defaultOwner,
            value = value,
            isActive = ::active,
        )
    }

    /** Tracks recognition so exact-slot eviction can cancel an active provider request. */
    fun beginRecognition(
        key: String,
        job: Job,
    ) = transcripts.beginRecognition(attachmentKey(key), job)

    /** Releases recognition ownership once its lease has closed. */
    fun endRecognition(job: Job) = transcripts.endRecognition(job)

    /** Captures admission before recognition or a local audio lease is acquired. */
    fun captureBodyToken(): AttachmentBodyFence.Token? = AttachmentBodyFence.capture(account)

    /** Publishes recognition output atomically with account-body retirement without blocking on disk I/O. */
    fun publishBody(
        token: AttachmentBodyFence.Token,
        publish: () -> Unit,
    ): Boolean = AttachmentBodyFence.publishMemory(token) { if (active) publish() }

    /** Links visibility and result keys to an exact source slot, including source aliases when available. */
    fun registerAttachment(
        key: String,
        owner: PlaybackAttachmentOwner? = null,
    ) {
        val parts = key.split('#').takeIf { it.size >= 2 } ?: key.split(':')
        val index = parts.getOrNull(1)?.toIntOrNull() ?: return
        val message = parts.first()
        val identity = owner ?: PlaybackAttachmentOwner(account, group, message, message, index)
        transcripts.registerOwner(attachmentKey(key), identity)
        transcripts.registerOwner(messageKey(message), identity)
    }

    /** Atomically verifies [bodyToken] and [active], registers provenance, and tracks [job]. */
    fun beginFencedRecognition(
        key: String,
        owner: PlaybackAttachmentOwner?,
        job: Job?,
        bodyToken: AttachmentBodyFence.Token,
    ): Boolean {
        val parts = key.split('#').takeIf { it.size >= 2 } ?: key.split(':')
        val index = parts.getOrNull(1)?.toIntOrNull() ?: -1
        val message = parts.first()
        val identity = owner ?: PlaybackAttachmentOwner(account, group, message, message, index)
        var admitted = false
        AttachmentBodyFence.publishMemoryFor(bodyToken, account) {
            admitted =
                transcripts.registerAndBeginRecognition(
                    attachmentKey = attachmentKey(key),
                    messageKey = messageKey(message),
                    owner = identity,
                    job = job,
                    isActive = ::active,
                )
        }
        return admitted
    }

    private fun messageKey(messageIdHex: String) = "${keyPrefix}m|$messageIdHex"

    /** The cache key of one recording in this account's chat. */
    private fun attachmentKey(key: String) = voiceTranscriptKey(account, group, key)
}

/**
 * Captures the body fence, tracks the active recognition job atomically, and publishes only if still current.
 * Returns the failure, or null for a transcript, a fenced result or an attempt that never started.
 * A busy provider did no work, so its refusal of an automatic attempt goes to [onPending] instead of the cache,
 * and the row tries again when it returns. Every other failure is cached until the person asks again.
 * An automatic attempt counts as queued until [load] calls back that its recognition starts.
 */
@Suppress("SuspendFunSwallowedCancellation") // Clears WORKING state before immediately rethrowing cancellation.
internal suspend fun runRecognizedTranscriptEffect(
    file: java.io.File?,
    attachmentKey: String,
    scope: VoiceTranscriptionScope,
    onPending: (AudioTranscriptUi?) -> Unit,
    explicit: Boolean = true,
    load: suspend (onRecognizing: () -> Unit) -> AudioTranscriptUi?,
): AudioTranscriptUi? {
    val bodyToken = scope.captureBodyToken() ?: return null
    val owner = file?.let(dev.ipf.whitenoise.android.media.EphemeralPlaybackStore::attachmentOwner)
    val recognitionJob = kotlin.coroutines.coroutineContext[Job]
    if (!scope.beginFencedRecognition(attachmentKey, owner, recognitionJob, bodyToken)) return null
    val recognizing = AudioTranscriptUi(AudioTranscriptPhase.WORKING)
    onPending(recognizing.copy(queued = !explicit))
    val result =
        try {
            recognitionJob?.ensureActive()
            load { onPending(recognizing) }.also { recognitionJob?.ensureActive() }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            onPending(null)
            throw cancelled
        } finally {
            if (recognitionJob != null) scope.endRecognition(recognitionJob)
        }
    var failure: AudioTranscriptUi? = null
    scope.publishBody(bodyToken) {
        failure = result?.takeIf { it.phase == AudioTranscriptPhase.FAILED }
        val refused = !explicit && failure?.failure == AttachmentSpeechFailure.PROVIDER_BUSY
        when {
            refused -> onPending(failure)
            result != null -> scope.storeResult(attachmentKey, result)
        }
    }
    return failure
}

/** Null outside a conversation; transcription then falls back to the per-message toggle's own scope. */
internal val LocalVoiceTranscription = compositionLocalOf<VoiceTranscriptionScope?> { null }

/**
 * The conversation's transcription scope. Automatic transcription follows the user's choice, or, until they make one,
 * whether verified Offline Speech to Text is ready, which counts as not ready while that is still unknown.
 */
@Composable
internal fun rememberVoiceTranscription(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): VoiceTranscriptionScope {
    val preferences by appState.conversationDictationPreferences.state.collectAsState()
    val account = controller.boundAccountRef.orEmpty()
    val automatic = (preferences.transcribeVoiceMessages ?: rememberOfflineSpeechReady()) == true
    val group = controller.group.groupIdHex
    val transcripts = appState.receivedVoiceTranscripts
    val generation = transcripts.generation
    val accountEpoch = transcripts.accountEpoch(account)
    val groupEpoch = transcripts.groupEpoch(account, group)
    return remember(transcripts, controller, account, group, automatic, generation, accountEpoch, groupEpoch) {
        val names = { appState.preferredSpeechWordCandidates(account, group) }
        VoiceTranscriptionScope(transcripts, account, automatic, group, names) {
            val foreground = appState.appInForeground && !appState.appLock.screenVisible
            val groupRecord = appState.boundChats(account)?.groupRecordsById?.get(group)
            foreground &&
                controller.isSelfMember &&
                !controller.group.isRetired &&
                controller.acceptsConversationActionOwner(account, group) &&
                controller.latestChatListRow?.endsVoiceTranscription() != true &&
                groupRecord?.endsVoiceTranscription() != true
        }
    }
}
