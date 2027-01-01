package dev.ipf.whitenoise.android.state

import android.content.Context
import android.hardware.biometrics.BiometricManager
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager

/** The saved words must already exist before a mounted send can outlive dictation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class MountedDictationRecoveryTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** A local refusal leaves the merged source in the originating chat, even for a translated send. */
    @Test
    fun refusalKeepsOriginalTextBeforeAndAfterHandover() =
        runWithMainLoop {
            val context = ApplicationProvider.getApplicationContext<Context>()
            Shadow
                .extract<ShadowBiometricManager>(context.getSystemService(BiometricManager::class.java))
                .setCanAuthenticate(true)
            for (translated in listOf(false, true)) {
                val drafts =
                    MessageDraftRepository(
                        InMemoryMessageDraftGateway(),
                        EditorSessionStore(LifecycleEditorStrings),
                        Dispatchers.Unconfined,
                    )
                val fixture =
                    fixture(
                        drafts = drafts,
                        sendResult = { throw MarmotKitException.Publish("rejected") },
                    )
                val state = fixture.appState
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
                fixture.calls.selectedDraft = SelectedMessageDraftContentFfi(GROUP_ID, "typed spoken", null, emptyList(), 1L, 1L)
                var atHandover: String? = null
                val original =
                    dictationRequest(state, "typed").copy(
                        reserveMountedText = {
                            state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed spoken"))
                            true
                        },
                        onPendingShown = {
                            if (translated) state.appLock.updateRequired(true)
                            atHandover = runBlocking { drafts.draft(ACCOUNT_REF, GROUP_ID).getOrThrow()?.content }
                        },
                    )
                val request = if (translated) original.translated("translation") else original
                assertFalse(state.sendDictationTranscriptIfOriginUnchanged(request))
                assertEquals("typed spoken", atHandover)
                if (translated) {
                    assertTrue(state.appLock.screenVisible)
                    assertEquals("typed spoken", drafts.draft(ACCOUNT_REF, GROUP_ID).getOrThrow()?.content)
                    state.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
                }
                assertEquals("typed spoken", state.draftFor(ACCOUNT_REF, GROUP_ID))
                assertEquals("typed spoken", drafts.draft(ACCOUNT_REF, GROUP_ID).getOrThrow()?.content)
                assertNull(drafts.draft("other", GROUP_ID).getOrThrow())
                assertNull(drafts.draft(ACCOUNT_REF, "elsewhere").getOrThrow())
            }
        }

    /** A later edit has its own save and must survive rejection of the earlier dictation. */
    @Test
    fun newerEditSurvivesALateRefusal() =
        runWithMainLoop {
            val drafts =
                MessageDraftRepository(
                    InMemoryMessageDraftGateway(),
                    EditorSessionStore(LifecycleEditorStrings),
                    Dispatchers.Unconfined,
                )
            val fixture = fixture(drafts = drafts, sendResult = { throw MarmotKitException.Publish("rejected") })
            val state = fixture.appState
            state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            val request =
                dictationRequest(state, "typed").copy(
                    reserveMountedText = {
                        state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed spoken"))
                        true
                    },
                    onPendingShown = { state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("new edit")) },
                )
            assertFalse(state.sendDictationTranscriptIfOriginUnchanged(request))
            state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals("new edit", state.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals("new edit", drafts.draft(ACCOUNT_REF, GROUP_ID).getOrThrow()?.content)
        }
}
