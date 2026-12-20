package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Enforces the security boundaries for notification action PendingIntents, lock-screen and monotonic
 * App Lock enforcement on TTS playback and history paging, and multi-account/lock/task-removal teardown
 * of voice playback (#5051).
 */
class NotificationTtsVoiceBoundaryCoverageTest {
    @Test
    fun notificationActionsBindSignaturesAndRestrictMutabilityToSignedReply() {
        val factory =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/notifications/NotificationInteractionFactory.kt")
        val actionPending = factory.functionBody("actionPendingIntent")
        val reactionPending = factory.functionBody("reactionPendingIntent")

        assertTrue(
            "actionPendingIntent must sign actions with NotificationTapTokens",
            "tapTokens.actionSignatureFor(" in actionPending,
        )
        assertTrue(
            "Only signed REPLY actions may use PendingIntent.FLAG_MUTABLE",
            "kind == NotificationActionKind.REPLY && signature != null" in actionPending,
        )
        assertFalse(
            "REACT must never use PendingIntent.FLAG_MUTABLE",
            "NotificationActionKind.REACT" in actionPending,
        )
        assertTrue(
            "reactionPendingIntent must sign its action tuple",
            "tapTokens.actionSignatureFor(" in reactionPending,
        )
        assertTrue(
            "reactionPendingIntent must stay FLAG_IMMUTABLE",
            "PendingIntent.FLAG_IMMUTABLE" in reactionPending &&
                "PendingIntent.FLAG_MUTABLE" !in reactionPending,
        )
        val addActions = factory.functionBody("addMessageActions")
        assertFalse(
            "addMessageActions must not eagerly attach/sign PendingIntents outside the card lock",
            "attach()" in addActions,
        )
        val presenter =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/notifications/LocalNotificationPresenter.kt")
        assertTrue(
            "LocalNotificationPresenter must attach and sign message actions inside SHOW_NOTIFY lock",
            "messageActions?.refreshInLock?.invoke()" in presenter,
        )
    }

    @Test
    fun notificationActionReceiverVerifiesIntentBeforeGoAsyncAndRevokesTokens() {
        val receiver =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/notifications/NotificationActionReceiver.kt")
        val onReceive = receiver.functionBody("onReceive")
        val readableIdx = onReceive.indexOf("readableInboundIntent(intent)")
        val envelopeIdx = onReceive.indexOf("hasPlausibleNotificationActionEnvelope(safeIntent)")
        val goAsyncIdx = onReceive.indexOf("goAsync()")

        assertTrue(
            "onReceive must guard with readableInboundIntent first",
            readableIdx >= 0 && envelopeIdx > readableIdx,
        )
        assertTrue("onReceive must check action envelope before goAsync", goAsyncIdx > envelopeIdx)
        assertFalse(
            "onReceive must not open SharedPreferences token storage synchronously on Main",
            "NotificationTapTokens.create(" in onReceive,
        )
        val parseTrusted = receiver.functionBody("parseTrustedNotificationAction")
        assertTrue(
            "off-main parsing must verify live action signatures via NotificationTapTokens",
            "NotificationActions.parse(intent, tokens::isValidAction)" in parseTrusted,
        )

        val actionModel =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/notifications/NotificationAction.kt")
        val parseBody = actionModel.functionBody("parse")
        assertTrue(
            "parse must verify intent.data against expectedNotificationActionUri",
            "intent.data != expectedNotificationActionUri(" in parseBody,
        )
        assertTrue("parse must check isTrustedActionSignature", "!isTrustedActionSignature(" in parseBody)
        val parseHeader = actionModel.substringAfter("fun parse(").substringBefore("): NotificationAction?")
        assertTrue("parse must default to fail-closed signature rejection", "-> false" in parseHeader)

        val dismissal =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/notifications/NotificationGroupDismissal.kt")
        val residueCleanup =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AccountResidueCleanup.kt")
        val residueStores =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AccountResidueStores.kt")
        assertTrue("Dismissal must revoke card action tokens", "tapTokens.removeAction(" in dismissal)
        assertTrue("Plain sign-out must revoke account tokens", ".removeAccount(accountRef)" in residueCleanup)
        assertTrue("Wipe must revoke departing account tokens", ".removeAccounts(it)" in residueStores)
    }

    @Test
    fun ttsPlaybackServiceAndCallbackEnforceDeviceAndAppLock() {
        val service =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/tts/TtsPlaybackForegroundService.kt")
        val callback =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/tts/TtsPlaybackMediaSessionCallback.kt")
        val dispatchAction = service.functionBody("dispatchAction")
        val isAllowed = service.functionBody("isPlaybackControlAllowed")

        assertTrue(
            "ACTION_PLAY must be lock-gated",
            "ACTION_PLAY -> if (isPlaybackControlAllowed(host))" in dispatchAction,
        )
        assertTrue(
            "ACTION_NEXT_SENTENCE must be lock-gated",
            "ACTION_NEXT_SENTENCE -> if (isPlaybackControlAllowed(host))" in dispatchAction,
        )
        assertTrue(
            "ACTION_PREVIOUS_SENTENCE must be lock-gated",
            "ACTION_PREVIOUS_SENTENCE -> if (isPlaybackControlAllowed(host))" in dispatchAction,
        )
        assertTrue(
            "ACTION_PAUSE must stay available when locked",
            "ACTION_PAUSE -> host.controller.pause()" in dispatchAction,
        )
        assertTrue(
            "ACTION_STOP must stay available when locked",
            "ACTION_STOP, ACTION_DISMISS -> host.stopSessionByReader()" in dispatchAction,
        )
        assertTrue(
            "isPlaybackControlAllowed must re-evaluate App Lock and device lock",
            "host.enforceAppLockBoundary()" in isAllowed && "!isNotificationDeviceLocked(this)" in isAllowed,
        )
        assertTrue(
            "onPlay must be lock-gated",
            "if (canControlPlayback()) controller.resume()" in callback.functionBody("onPlay"),
        )
        assertTrue(
            "onSkipToNext must be lock-gated",
            "if (canControlPlayback()) host.nextSentence()" in callback.functionBody("onSkipToNext"),
        )
        assertTrue(
            "onSkipToPrevious must be lock-gated",
            "if (canControlPlayback()) host.previousSentence()" in callback.functionBody("onSkipToPrevious"),
        )
        assertTrue(
            "onFastForward must be lock-gated",
            "if (canControlPlayback() && host.supportsMessageNavigation()) host.nextMessage()" in
                callback.functionBody("onFastForward"),
        )
        assertTrue(
            "onRewind must be lock-gated",
            "if (canControlPlayback() && host.supportsMessageNavigation()) host.previousMessage()" in
                callback.functionBody("onRewind"),
        )
        assertFalse("onPause must remain ungated", "canControlPlayback" in callback.functionBody("onPause"))
        assertFalse("onStop must remain ungated", "canControlPlayback" in callback.functionBody("onStop"))
    }

    @Test
    fun ttsPlaybackNotificationRequiresAuthAndRechecksLockOnScreenWake() {
        val service =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/tts/TtsPlaybackForegroundService.kt")
        val buildNotification = service.functionBody("buildNotification")
        val actionBuilder = service.functionBody("action")
        val onCreate = service.functionBody("onCreate")

        assertTrue(
            "Previous action must require authentication",
            Regex("""ACTION_PREVIOUS_SENTENCE,\s*authenticationRequired = true""").containsMatchIn(buildNotification),
        )
        assertTrue(
            "Play action must require authentication",
            Regex("""ACTION_PLAY,\s*authenticationRequired = true""").containsMatchIn(buildNotification),
        )
        assertTrue(
            "Next action must require authentication",
            Regex("""ACTION_NEXT_SENTENCE,\s*authenticationRequired = true""").containsMatchIn(buildNotification),
        )
        assertTrue(
            "action helper must call setAuthenticationRequired(true)",
            "setAuthenticationRequired(true)" in actionBuilder,
        )
        assertTrue(
            "onCreate must listen for screen off/on",
            "Intent.ACTION_SCREEN_OFF" in onCreate && "Intent.ACTION_SCREEN_ON" in onCreate,
        )
        assertTrue(
            "bindCallback and hostResolver must wire App Lock and device lock checks",
            "appLock.enforceBackgroundAudioLockBoundary()" in service &&
                "TtsPlaybackMediaSessionCallback(host) { isNotificationDeviceLocked(this) }" in
                service.functionBody("bindCallback"),
        )
    }

    /** Background playback and history access must stop at the same monotonic boundary. */
    @Test
    fun appLockAndHistoryPagerEnforceMonotonicExpiry() {
        val audioBoundary =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppLockControllerBackgroundAudio.kt")
        val scheduleStop = audioBoundary.functionBody("scheduleTtsStopAtLockBoundary")
        val enforceBoundary = audioBoundary.functionBody("enforceBackgroundAudioLockBoundary")
        assertTrue(
            "scheduleTtsStopAtLockBoundary must use monotonic elapsedRealtime and stopPrivateAudio",
            "elapsedRealtime()" in scheduleStop && "stopPrivateAudio()" in scheduleStop,
        )
        assertTrue(
            "enforceBackgroundAudioLockBoundary must allow no-credential state and stop on expiry",
            "if (!required || !credentialAvailable) return true" in enforceBoundary &&
                "isNotificationActionsAllowedAt(nowElapsed)" in enforceBoundary &&
                "stopPrivateAudio()" in enforceBoundary,
        )

        val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
        val ttsVoiceMedia = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateTtsVoiceMedia.kt")
        val ttsHistoryPagerSlice =
            appState
                .substringAfter("internal fun ttsHistoryPagerFor(")
                .substringBefore("internal val ttsAutoReadPreferences")
        assertTrue(
            "ttsHistoryPagerFor must gate on canPageTtsHistory",
            "if (!canPageTtsHistory())" in ttsHistoryPagerSlice &&
                "::createGatedTtsHistoryPager" in ttsHistoryPagerSlice,
        )
        assertTrue(
            "canPageTtsHistory must re-check App Lock and device lock",
            "appLock.enforceBackgroundAudioLockBoundary()" in ttsVoiceMedia.functionBody("canPageTtsHistory") &&
                "!isNotificationDeviceLocked(appContext)" in ttsVoiceMedia.functionBody("canPageTtsHistory"),
        )
        assertTrue(
            "createGatedTtsHistoryPager must re-check canPageTtsHistory on reads",
            "if (canPageTtsHistory())" in ttsVoiceMedia.functionBody("createGatedTtsHistoryPager"),
        )
    }

    @Test
    fun voicePlaybackTeardownAndTransportEnforceAccountAndAppLockBoundaries() {
        val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
        val appLock = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppLockController.kt")
        val ttsVoiceMedia = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateTtsVoiceMedia.kt")
        val transportBar =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/PlaybackTransportBar.kt")
        val review =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/composer/VoiceRecordingReview.kt")

        val clearCaches = appState.functionBody("clearCrossAccountCaches")
        val clearSignedOut = appState.functionBody("clearSignedOutAccountMemory")
        val finishWipe = appState.functionBody("finishRevokedAccountWipe")
        val onTaskRemoved = appState.functionBody("onTaskRemoved")

        assertTrue(
            "clearCrossAccountCaches must stop voice playback and clear durationCache",
            "VoicePlaybackController.stop()" in clearCaches &&
                "VoicePlaybackController.clearDurationCache()" in clearCaches,
        )
        assertTrue(
            "Sign-out and wipe paths must stop removed-account voice playback",
            "stopRemovedAccountAudio(" in clearSignedOut && "stopRemovedAccountAudio(" in finishWipe,
        )
        assertTrue(
            "stopRemovedAccountAudio must delegate to VoicePlaybackController.stopForRemovedAccount",
            "VoicePlaybackController.stopForRemovedAccount(accountRef)" in
                ttsVoiceMedia.functionBody("stopRemovedAccountAudio"),
        )
        assertTrue(
            "onTaskRemoved must stop voice playback and clear durationCache",
            "VoicePlaybackController.stop()" in onTaskRemoved &&
                "VoicePlaybackController.clearDurationCache()" in onTaskRemoved,
        )
        val ttsDestination = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateTtsDestination.kt")
        val stopPrivateVoice = ttsDestination.functionBody("stopPrivateVoicePlayback")
        assertTrue(
            "stopPrivateVoicePlayback must stop voice playback and clear durationCache",
            "VoicePlaybackController.stop()" in stopPrivateVoice &&
                "VoicePlaybackController.clearDurationCache()" in stopPrivateVoice,
        )
        assertTrue(
            "AppLockController must invoke stopPrivateVoicePlayback in showScreen and at the lock boundary",
            "stopVoicePlayback = ::stopPrivateVoicePlayback" in appState &&
                "stopPrivateAudio()" in appLock.functionBody("showScreen") &&
                "stopVoicePlayback()" in appLock.functionBody("stopPrivateAudio"),
        )

        val transportBody = transportBar.functionBody("PlaybackTransportBar")
        assertTrue(
            "PlaybackTransportBar must scope voice controls to activeAccountRef and fail closed on null source",
            "source.accountRef == activeAccountRef" in transportBody && "} ?: false" in transportBody,
        )
        val nativeReviewPlay = review.substringAfter("internal object NativeVoiceReviewPlayback").functionBody("play")
        assertTrue(
            "Voice review drafts must bind VoicePlaybackSource to clip.accountRef",
            "clip.accountRef" in nativeReviewPlay && "VoicePlaybackSource(" in nativeReviewPlay,
        )
    }
}
