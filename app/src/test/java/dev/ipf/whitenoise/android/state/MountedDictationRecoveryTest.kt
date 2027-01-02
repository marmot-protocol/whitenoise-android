package dev.ipf.whitenoise.android.state

import android.content.Context
import android.hardware.biometrics.BiometricManager
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
                val fixture = mountedFixture(sendResult = { throw MarmotKitException.Publish("rejected") })
                val drafts = fixture.appState.messageDraftRepository
                val state = fixture.appState
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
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
                assertNull(state.draftFor("other", GROUP_ID))
                assertNull(drafts.draft(ACCOUNT_REF, "elsewhere").getOrThrow())
            }
        }

    /** A later edit has its own save and must survive rejection of the earlier dictation. */
    @Test
    fun newerEditSurvivesALateRefusal() =
        runWithMainLoop {
            val fixture = mountedFixture(sendResult = { throw MarmotKitException.Publish("rejected") })
            val drafts = fixture.appState.messageDraftRepository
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

    /** The original send cannot be handed over if the gateway refused the source save. */
    @Test
    fun failedSaveNeverPublishes() =
        runWithMainLoop {
            val gateway = InMemoryMessageDraftGateway().apply { failSave = true }
            val fixture = mountedFixture(gateway = gateway)
            val state = fixture.appState
            val request =
                dictationRequest(state).copy(
                    reserveMountedText = {
                        state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("spoken"))
                        true
                    },
                )
            assertFalse(state.sendDictationTranscriptIfOriginUnchanged(request))
            assertEquals(0, fixture.calls.tokenSend.get())
        }

    /** A user retry may send the translation, but only acceptance retires the original source. */
    @Test
    fun retryAfterRefusalClearsOnlyTheAcceptedSource() =
        runWithMainLoop {
            var refuse = true
            val fixture =
                mountedFixture(sendResult = {
                    if (refuse) throw MarmotKitException.Publish("not accepted")
                    successfulSendSummary()
                })
            val state = fixture.appState
            val drafts = state.messageDraftRepository
            val source = "typed spoken"
            state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed"))
            for (expected in listOf("typed", source)) {
                val request =
                    dictationRequest(state, expected).copy(
                        payload = source,
                        reserveMountedText = {
                            state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(source))
                            true
                        },
                    )
                val accepted = state.sendDictationTranscriptIfOriginUnchanged(request.translated("translation"))
                assertEquals(!refuse, accepted)
                if (refuse) assertEquals(source, state.draftFor(ACCOUNT_REF, GROUP_ID))
                refuse = false
            }
            withTimeout(15_000L) {
                while (true) {
                    val saved = drafts.draft(ACCOUNT_REF, GROUP_ID).getOrThrow()
                    if (saved?.content.isNullOrEmpty()) break
                    delay(1L)
                }
            }
            assertTrue(state.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            assertEquals(2, fixture.calls.tokenSend.get())
        }
}
