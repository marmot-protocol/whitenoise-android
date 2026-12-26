package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftRecovery
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationParkedAudio
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ParkedRecovery
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A dictation recording that waits in a chat the person was removed from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class KeptDictationEvictionTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** Nothing else of the dictation is active any more, so the set-aside recording alone has to start the check. */
    @Test
    fun aConfirmedRemovalDestroysARecordingThatWasSetAside() =
        runBlocking {
            for (membership in listOf(SelfMembershipFfi.MEMBER, SelfMembershipFfi.REMOVED)) {
                val fixture =
                    fixture(
                        attachConversationController = false,
                        groupRecord = group().copy(selfMembership = membership),
                    )
                val appState = fixture.appState
                var discards = 0
                val recording =
                    object : ConversationDictationParkedAudio {
                        /** Nothing retries this recording. */
                        override fun restore() = false

                        /** Counts the removal that the test expects. */
                        override fun discard() {
                            discards += 1
                        }
                    }
                appState.conversationDictation.run {
                    parkedRecoveries +=
                        ParkedRecovery(
                            ConversationDictationState.Failed(1L, target, ConversationDictationFailure.NoMatch),
                            recording,
                            ConversationDictationDraftRecovery({ null }, { _, _, _ -> null }),
                            actionGeneration = 1L,
                            recognition.snapshot(),
                        )
                }

                val chat = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
                // While the voice drafts of an earlier process are still being listed, every chat counts as unsure.
                awaitMainLooper { !appState.voiceNotes.hasCaptureOrDraft(chat) }

                appState.reconcileCaptureEviction(chat, appState.marmot())

                val removed = membership == SelfMembershipFfi.REMOVED
                assertEquals(if (removed) 1 else 0, discards)
                assertEquals(if (removed) 0 else 1, appState.conversationDictation.parkedRecoveries.size)
            }
        }

    private val target =
        ConversationDictationTarget(
            accountRef = ACCOUNT_REF,
            groupIdHex = GROUP_ID,
            capturedDraft = TextFieldValue(""),
            capturedDraftRevision = 0L,
            mode = ConversationDictationMode.InApp,
        )
}
