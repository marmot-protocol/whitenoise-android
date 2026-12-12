package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.AttachmentSpeechDestination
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
    val stalledEngine: TtsSpeechEngine,
    val locale: Locale,
    val entries: List<TtsSpeakableEntry>,
    val startSentenceIndex: Int,
    val ownerAccount: String?,
    val ownerGeneration: Long,
    val groupIdHex: String?,
    val capturedLiveTailId: String?,
    val attachmentDestination: AttachmentSpeechDestination?,
)

/** Triggers async fresh-connection recovery when the user retries a quarantined stalled engine. */
internal fun AppReadAloud.requestStalledPlaybackRecovery(): Boolean {
    if (stalledRecoveryInFlight || host.appLockScreenVisible) return false
    stalledRecoveryInFlight = true
    host.mutationsScope.launch {
        try {
            recoverStalledPlayback()
        } finally {
            stalledRecoveryInFlight = false
        }
    }
    return true
}

private suspend fun AppReadAloud.recoverStalledPlayback() {
    val snapshot = captureStalledPlaybackSnapshot() ?: return
    refreshTtsAvailability()
    val stillCurrent = { isStalledRecoveryStillValid(snapshot) }
    val authorized = stillCurrent() && confirmTtsPlaybackTrust(snapshot.locale, stillCurrent) && stillCurrent()
    val validEntries = if (authorized) revalidateRecoveredEntries(snapshot) else emptyList()
    if (validEntries.isEmpty()) return
    if (snapshot.groupIdHex != null && snapshot.ownerAccount != null) {
        speakAloudAutoRead(
            groupIdHex = snapshot.groupIdHex,
            entries = validEntries,
            locale = snapshot.locale,
            startSentenceIndex = snapshot.startSentenceIndex,
            backgroundPreparation = true,
            canCommit = stillCurrent,
            capturedLiveTailId = snapshot.capturedLiveTailId,
        )
    } else {
        val started =
            speakAloudPrepared(
                entries = validEntries,
                locale = snapshot.locale,
                startSentenceIndex = snapshot.startSentenceIndex,
                isCurrent = stillCurrent,
            )
        if (started && snapshot.attachmentDestination != null) {
            attachmentSpeechDestination.value = snapshot.attachmentDestination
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
    val groupIdHex =
        ttsAutoReadSessionKey
            ?.substringAfter(":", missingDelimiterValue = "")
            ?.takeIf(String::isNotEmpty)
    val ready = paused != null && stalledEngine != null && locale != null
    return if (ready && entries.isNotEmpty()) {
        StalledPlaybackSnapshot(
            stalledEngine = requireNotNull(stalledEngine),
            locale = requireNotNull(locale),
            entries = entries,
            startSentenceIndex = requireNotNull(paused).sentenceIndexWithinMessage,
            ownerAccount = ttsSpeechAccountRef,
            ownerGeneration = host.accountSwitchHandoff.capture(),
            groupIdHex = groupIdHex,
            capturedLiveTailId = queued.lastOrNull()?.messageIdHex?.takeIf(String::isNotEmpty),
            attachmentDestination = attachmentSpeechDestination.value,
        )
    } else {
        null
    }
}

private fun AppReadAloud.isStalledRecoveryStillValid(snapshot: StalledPlaybackSnapshot): Boolean {
    val freshEngine = ttsController.currentEngine
    val sameOwner = snapshot.ownerAccount == null || host.activeAccountRef == snapshot.ownerAccount
    val ownerActive =
        !host.appLockScreenVisible &&
            host.accountSwitchHandoff.isCurrent(snapshot.ownerGeneration) &&
            sameOwner
    val usableEngine = freshEngine != null && freshEngine !== snapshot.stalledEngine && !freshEngine.isQuarantined
    return ownerActive && ttsController.state.value is TtsState.Idle && usableEngine
}

private fun AppReadAloud.revalidateRecoveredEntries(snapshot: StalledPlaybackSnapshot): List<TtsSpeakableEntry> {
    val pager = snapshot.groupIdHex?.let { host.historyPager(snapshot.ownerAccount, it) }
    return when {
        pager == null -> snapshot.entries
        !pager.isEntryCurrent(snapshot.entries.first()) -> emptyList()
        else -> snapshot.entries.filter(pager::isEntryCurrent)
    }
}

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
