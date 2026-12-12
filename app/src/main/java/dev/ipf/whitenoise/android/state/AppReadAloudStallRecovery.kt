package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.AttachmentSpeechDestination
import dev.ipf.whitenoise.android.audio.tts.TtsConversationSource
import dev.ipf.whitenoise.android.audio.tts.TtsQueuedMessage
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsSpeechEngine
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedRenderedHit
import kotlinx.coroutines.launch
import java.util.Locale

/** Starts a background-prepared auto-read session with start-scoped live-tail capture. */
@Suppress("LongParameterList")
internal suspend fun WhiteNoiseAppState.speakAloudAutoRead(
    groupIdHex: String,
    entries: List<TtsSpeakableEntry>,
    locale: Locale,
    startSentenceIndex: Int = 0,
    startRenderedHit: PreparedRenderedHit? = null,
    backgroundPreparation: Boolean,
    capturedLiveTailId: String?,
    canCommit: () -> Boolean = { true },
): Boolean =
    readAloud.speakAloudAutoRead(
        groupIdHex = groupIdHex,
        entries = entries,
        locale = locale,
        startSentenceIndex = startSentenceIndex,
        startRenderedHit = startRenderedHit,
        backgroundPreparation = backgroundPreparation,
        canCommit = canCommit,
        capturedLiveTailId = capturedLiveTailId,
    )

private data class StalledPlaybackSnapshot(
    val pausedSessionId: Long,
    val stalledEngine: TtsSpeechEngine,
    val locale: Locale,
    val entries: List<TtsSpeakableEntry>,
    val startSentenceIndex: Int,
    val ownerAccount: String?,
    val ownerGeneration: Long,
    val recoveryGeneration: Long,
    val conversationSource: TtsConversationSource?,
    val autoReadEnabledAtCapture: Boolean,
    val capturedLiveTailId: String?,
    val attachmentDestination: AttachmentSpeechDestination?,
)

/** Triggers async fresh-connection recovery when the user retries a quarantined stalled engine. */
internal fun AppReadAloud.requestStalledPlaybackRecovery(): Boolean {
    val snapshot =
        if (stalledRecoveryInFlight || host.appLockScreenVisible) {
            null
        } else {
            captureStalledPlaybackSnapshot()?.takeIf(::hasRecoveryAuthority)
        }
    if (snapshot == null) return false
    stalledRecoveryInFlight = true
    host.mutationsScope.launch {
        try {
            recoverStalledPlayback(snapshot)
        } finally {
            stalledRecoveryInFlight = false
        }
    }
    return true
}

private fun AppReadAloud.hasRecoveryAuthority(snapshot: StalledPlaybackSnapshot): Boolean {
    val source = snapshot.conversationSource ?: return true
    return host.historyPager(source.accountRef, source.groupIdHex) != null
}

private suspend fun AppReadAloud.recoverStalledPlayback(snapshot: StalledPlaybackSnapshot) {
    var published = false
    refreshTtsAvailability(
        canPublish = {
            canPublishStalledReplacement(snapshot).also { allowed -> if (allowed) published = true }
        },
    )
    val readyIdleSessionId = if (published) (ttsController.state.value as? TtsState.Idle)?.sessionId else null
    if (readyIdleSessionId == null) return
    val preClaimValid = {
        isStalledRecoveryStillValid(snapshot, readyIdleSessionId, allowClaimedPreparing = false)
    }
    val authorized = preClaimValid() && confirmTtsPlaybackTrust(snapshot.locale, preClaimValid) && preClaimValid()
    val validEntries = if (authorized) revalidateRecoveredEntries(snapshot) else emptyList()
    if (validEntries.isNotEmpty()) {
        // Separate pre-claim Idle check from claimed Preparing ticket ownership so speakAsync never rejects itself.
        val canCommit = {
            isStalledRecoveryStillValid(snapshot, readyIdleSessionId, allowClaimedPreparing = true) &&
                areRecoveredEntriesCurrent(snapshot, validEntries)
        }
        val source = snapshot.conversationSource
        if (source != null) {
            speakAloudAutoRead(
                groupIdHex = source.groupIdHex,
                entries = validEntries,
                locale = snapshot.locale,
                startSentenceIndex = snapshot.startSentenceIndex,
                backgroundPreparation = true,
                canCommit = canCommit,
                capturedLiveTailId = snapshot.capturedLiveTailId,
            )
        } else {
            val started =
                speakAloudPrepared(
                    entries = validEntries,
                    locale = snapshot.locale,
                    startSentenceIndex = snapshot.startSentenceIndex,
                    isCurrent = canCommit,
                )
            if (started && snapshot.attachmentDestination != null) {
                attachmentSpeechDestination.value = snapshot.attachmentDestination
            }
        }
    }
}

private fun AppReadAloud.captureStalledPlaybackSnapshot(): StalledPlaybackSnapshot? {
    val paused = ttsController.state.value as? TtsState.Paused
    val stalledEngine = ttsController.currentEngine?.takeIf(TtsSpeechEngine::isQuarantined)
    val locale = ttsController.effectiveSpeechLocale
    val queued = if (paused != null) ttsController.queuedMessagesSnapshot() else emptyList()
    val entries =
        if (paused != null) queued.drop(paused.messageIndex).map { it.toRecoverySpeakableEntry() } else emptyList()
    val source =
        ttsHistorySession.conversationSource.value?.takeIf { candidate ->
            ttsAutoReadSessionKey == ttsAutoReadKey(candidate.accountRef, candidate.groupIdHex)
        }
    val liveTailId =
        if (source != null && ttsHistorySession.liveTailAttached) {
            queued.lastOrNull()?.messageIdHex?.takeIf(String::isNotEmpty)
        } else {
            null
        }
    val ready = paused != null && stalledEngine != null && locale != null
    return if (ready && entries.isNotEmpty()) {
        StalledPlaybackSnapshot(
            pausedSessionId = requireNotNull(paused).sessionId,
            stalledEngine = requireNotNull(stalledEngine),
            locale = requireNotNull(locale),
            entries = entries,
            startSentenceIndex = requireNotNull(paused).sentenceIndexWithinMessage,
            ownerAccount = source?.accountRef ?: ttsSpeechAccountRef,
            ownerGeneration = host.accountSwitchHandoff.capture(),
            recoveryGeneration = stalledRecoveryGuard.capture(),
            conversationSource = source,
            autoReadEnabledAtCapture = source != null && conversationAutoReadFor(source.accountRef, source.groupIdHex),
            capturedLiveTailId = liveTailId,
            attachmentDestination = attachmentSpeechDestination.value,
        )
    } else {
        null
    }
}

private fun AppReadAloud.isStalledRecoveryStillValid(
    snapshot: StalledPlaybackSnapshot,
    readyIdleSessionId: Long,
    allowClaimedPreparing: Boolean,
): Boolean {
    val freshEngine = ttsController.currentEngine
    val usableEngine = freshEngine != null && freshEngine !== snapshot.stalledEngine && !freshEngine.isQuarantined
    val allowedState =
        when (val state = ttsController.state.value) {
            is TtsState.Idle -> state.sessionId == readyIdleSessionId
            is TtsState.Preparing -> allowClaimedPreparing && state.sessionId == readyIdleSessionId + 1L
            else -> false
        }
    return isStalledRecoveryOwnerValid(snapshot) && allowedState && usableEngine
}

private fun AppReadAloud.canPublishStalledReplacement(snapshot: StalledPlaybackSnapshot): Boolean {
    val paused = ttsController.state.value as? TtsState.Paused
    val sameSession = paused != null && paused.sessionId == snapshot.pausedSessionId
    val stillStalled = ttsController.currentEngine === snapshot.stalledEngine
    return sameSession && stillStalled && hasRecoveryAuthority(snapshot) && isStalledRecoveryOwnerValid(snapshot)
}

private fun AppReadAloud.isStalledRecoveryOwnerValid(snapshot: StalledPlaybackSnapshot): Boolean {
    val sameOwner = snapshot.ownerAccount == null || host.activeAccountRef == snapshot.ownerAccount
    val activeOwner =
        !host.appLockScreenVisible &&
            host.accountSwitchHandoff.isCurrent(snapshot.ownerGeneration) &&
            stalledRecoveryGuard.isCurrent(snapshot.recoveryGeneration)
    val source = snapshot.conversationSource
    val autoReadAllowed =
        !snapshot.autoReadEnabledAtCapture ||
            (source != null && conversationAutoReadFor(source.accountRef, source.groupIdHex))
    return activeOwner && sameOwner && autoReadAllowed
}

private fun AppReadAloud.revalidateRecoveredEntries(snapshot: StalledPlaybackSnapshot): List<TtsSpeakableEntry> =
    snapshot.conversationSource?.let { source ->
        // Fail closed when conversation authority/pager is unavailable.
        host.historyPager(source.accountRef, source.groupIdHex)?.let { pager ->
            if (pager.isEntryCurrent(snapshot.entries.first())) {
                snapshot.entries.filter(pager::isEntryCurrent)
            } else {
                emptyList()
            }
        } ?: emptyList()
    } ?: snapshot.entries

private fun AppReadAloud.areRecoveredEntriesCurrent(
    snapshot: StalledPlaybackSnapshot,
    entries: List<TtsSpeakableEntry>,
): Boolean =
    snapshot.conversationSource?.let { source ->
        host.historyPager(source.accountRef, source.groupIdHex)?.let { pager ->
            entries.all(pager::isEntryCurrent)
        } ?: false
    } ?: true

private fun TtsQueuedMessage.toRecoverySpeakableEntry(): TtsSpeakableEntry =
    presentationEntry ?: TtsSpeakableEntry(
        senderKey = senderKey,
        senderDisplayName = senderDisplayName,
        text = chunks.joinToString(" ") { it.text },
        messageIdHex = messageIdHex,
        timelineAt = timelineAt,
        projectionId = projectionId,
        attachmentDisplayName = attachmentDisplayName,
        conversationMemberCount = conversationMemberCount,
    )
