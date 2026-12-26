package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationParkedAudio
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ParkedRecovery
import dev.ipf.whitenoise.android.audio.mentionUnseenRecovery
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue

/** The dictation that failed while nobody looked at the app. */
internal const val DICTATION_RETURN_SESSION = 7L

/** Keeps a recording of [groupIdHex] that nobody has heard about yet. */
internal fun ConversationDictationController.setAside(groupIdHex: String) {
    val target = dictationReturnTarget(groupIdHex)
    val reason = ConversationDictationFailure.NoMatch
    val failed = ConversationDictationState.Failed(DICTATION_RETURN_SESSION, target, reason)
    val audio =
        object : ConversationDictationParkedAudio {
            /** Nothing is retried here. */
            override fun restore(): Boolean = false

            /** Nothing was recorded. */
            override fun discard() = Unit
        }
    parkedRecoveries += ParkedRecovery(failed, audio, completion.parkDraftRecovery(), 0L, recognition.snapshot())
    unseenRecoverySessions += DICTATION_RETURN_SESSION
    mentionUnseenRecovery()
    assertTrue("nobody can read a notice behind another app", DICTATION_RETURN_SESSION in unseenRecoverySessions)
}

/** A dictation into the empty draft of [groupIdHex]. */
internal fun dictationReturnTarget(groupIdHex: String) =
    ConversationDictationTarget(
        accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
        groupIdHex = groupIdHex,
        capturedDraft = TextFieldValue(""),
        capturedDraftRevision = 0L,
        mode = ConversationDictationMode.InApp,
    )

/** Puts [appState] on its ready surface with a bootstrap in flight, so the Activity starts no native runtime. */
internal fun seedDictationReturn(
    appState: WhiteNoiseAppState,
    attempt: CompletableDeferred<Unit>,
) {
    WhiteNoiseAppState::class.java
        .getDeclaredMethod("setPhase", AppPhase::class.java)
        .apply { isAccessible = true }
        .invoke(appState, AppPhase.Ready)
    runBlocking { appState.accountSession.bootstrapAttempts.currentOrStart { attempt } }
}
