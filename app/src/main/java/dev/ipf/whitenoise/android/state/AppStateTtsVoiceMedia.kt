package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.tts.TtsEngineChoice
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryPager
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsStartFailure
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceKey
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.notifications.isNotificationDeviceLocked
import dev.ipf.whitenoise.android.ui.conversation.isCapturedTtsEntryCurrent
import dev.ipf.whitenoise.android.ui.settings.needsSpeechEngineChoice
import java.util.Locale

/** Returns the resolved platform engine list and default used by the settings surface. */
internal fun WhiteNoiseAppState.ttsEngineChoice(): TtsEngineChoice = readAloud.ttsEngineChoice()

/** Resolves the package currently selected by the user/default-engine policy. */
internal fun WhiteNoiseAppState.resolvedTtsEnginePackage(): String? = readAloud.resolvedTtsEnginePackage()

/** Enables the explicitly opted-in active-media mixing mode. */
internal fun WhiteNoiseAppState.setTtsMediaMixEnabled(enabled: Boolean) = readAloud.setTtsMediaMixEnabled(enabled)

/** Applies a bounded mix level at the next queued sentence boundary. */
internal fun WhiteNoiseAppState.setTtsMediaMixVolume(volume: TtsMediaMixVolume) = readAloud.setTtsMediaMixVolume(volume)

/**
 * Provides accessible copy for the latest read-aloud start refusal. A refusal for want of an engine, while engines
 * are installed and none resolves, asks the person to choose one, the same request the Read Aloud settings notice
 * makes. Every other refusal keeps the generic failure.
 */
@StringRes
internal fun WhiteNoiseAppState.ttsStartFailureMessage(): Int {
    val engineChoiceNeeded =
        ttsController.lastStartFailure == TtsStartFailure.EngineUnavailable &&
            needsSpeechEngineChoice(ttsEngineChoice(), resolvedTtsEnginePackage())
    return if (engineChoiceNeeded) R.string.speech_choose_engine else R.string.tts_bar_error
}

/**
 * The notice for the latest read-aloud start refusal: the engine's missing voice when that refused the start, named in
 * the device language, otherwise [ttsStartFailureMessage].
 */
internal fun WhiteNoiseAppState.ttsStartFailureText(): AppText =
    readAloud.ttsRefusedLanguageWithoutVoice?.let { language ->
        AppText.Resource(R.string.speech_engine_no_voice_for_language, listOf(language.displayLanguage))
    } ?: AppText.Resource(ttsStartFailureMessage())

/** Checks engine consent and the playback owner before any text can be sent in [locale]. */
internal suspend fun WhiteNoiseAppState.confirmTtsPlaybackTrust(
    locale: Locale,
    current: () -> Boolean,
): Boolean = readAloud.confirmTtsPlaybackTrust(locale, current)

/** Saves a voice for the active engine and safely swaps in a newly configured handle. */
internal fun WhiteNoiseAppState.selectTtsVoice(voice: TtsVoiceKey?) = readAloud.selectTtsVoice(voice)

/** Re-evaluates monotonic App Lock expiry (stopping audio if expired) and device lock before paging history. */
internal fun WhiteNoiseAppState.canPageTtsHistory(): Boolean {
    val appLockAllowed = appLock.enforceBackgroundAudioLockBoundary()
    return appLockAllowed && !isNotificationDeviceLocked(appContext)
}

/** Stops both TTS and voice playback (and evicts cached voice durations) for a removed or wiped account. */
internal fun WhiteNoiseAppState.stopRemovedAccountAudio(accountRef: String) {
    stopTtsForRemovedAccount(accountRef)
    VoicePlaybackController.stopForRemovedAccount(accountRef)
}

/** Builds a [TtsHistoryPager] that re-checks device lock and monotonic App Lock before every history read. */
internal fun WhiteNoiseAppState.createGatedTtsHistoryPager(controller: ConversationController): TtsHistoryPager =
    object : TtsHistoryPager {
        override val hasMoreBefore: Boolean get() = canPageTtsHistory() && controller.hasMoreBefore
        override val hasMoreAfter: Boolean get() = canPageTtsHistory() && controller.hasMoreAfterTimeline

        override fun timelineRecords(): List<AppMessageRecordFfi> =
            if (canPageTtsHistory()) {
                canonicalTimelineRecords(controller.timeline)
            } else {
                emptyList()
            }

        override suspend fun loadOlder(): Boolean = canPageTtsHistory() && controller.loadOlderTimelinePage()

        override suspend fun loadNewer(): Boolean = canPageTtsHistory() && controller.loadNewerTimelinePage()

        override suspend fun ensureLoaded(
            messageIdHex: String,
            timelineAt: ULong,
        ): Boolean = canPageTtsHistory() && controller.loadTimelineMessageAvailable(messageIdHex, timelineAt)

        override suspend fun projectSpeakable(record: AppMessageRecordFfi): TtsSpeakableEntry? {
            if (!canPageTtsHistory() || record.invalidated || controller.isMessageDeleted(record.messageIdHex)) {
                return null
            }
            val live = controller.timeline.firstOrNull { it.record.messageIdHex == record.messageIdHex }
            return if (live?.projected?.invalidationStatus != null) {
                null
            } else {
                projectTtsSpeakableEntry(
                    message = live?.record ?: record,
                    editedText = controller.editsByTarget[record.messageIdHex]?.latestText,
                    senderDisplayName = displayName(record.sender),
                    conversationMemberCount = controller.memberCount.takeIf { controller.membersLoaded },
                    parseMarkdown = { parseMarkdownOrEmpty(it) },
                    mentionDisplayName = ::mentionSpeechName,
                )
            }
        }

        override fun isEntryCurrent(entry: TtsSpeakableEntry): Boolean =
            canPageTtsHistory() &&
                controller.isCapturedTtsEntryCurrent(entry)
    }
