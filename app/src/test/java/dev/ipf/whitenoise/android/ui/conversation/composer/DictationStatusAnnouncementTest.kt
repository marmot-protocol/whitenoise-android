package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.fail
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.GLOBAL_TRANSIENT_NOTICE_TAG
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.common.TopNoticeSlot
import dev.ipf.whitenoise.android.ui.conversation.ConversationTransientNoticeLayout
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A screen reader hears each dictation status from exactly one polite live region. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w320dp-h640dp-mdpi")
class DictationStatusAnnouncementTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val draft = TextFieldValue("Draft", TextRange(5))
    private val target = ConversationDictationTarget(ACCOUNT, GROUP, draft, 0L, ConversationDictationMode.InApp)
    private val politeRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    /** Without the pill, the floating recovery control announces the failure once and keeps its actions. */
    @Test
    fun recoveryWithoutThePillAnnouncesOnce() {
        val controller = appState().conversationDictation
        controller.state =
            ConversationDictationState.Failed(
                1L,
                target,
                ConversationDictationFailure.SendBlocked,
                "dictated words",
            )
        composeRule.setContent {
            WhiteNoiseTheme { ConversationDictationPersistentControl(controller.state, controller) }
        }

        composeRule.onAllNodes(politeRegion, useUnmergedTree = true).assertCountEquals(1)
        assertRecoveryStaysUsable()
    }

    /** Moving from Chats into the conversation hands over the one announcement and keeps the draft and transcript. */
    @Test
    fun blockedSendAnnouncesOnceAcrossChatsAndConversation() {
        val appState = appState()
        val controller = appState.conversationDictation
        val host = TopNoticeHost(SnackbarHostState(), notice = { appState.transientNotice })
        var inConversation by mutableStateOf(false)
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalTopNoticeHost provides host) {
                    Column {
                        TopNoticeSlot(overlayInformation = true)
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            if (inConversation) {
                                ConversationTransientNoticeLayout(appState.transientNotice, ACCOUNT, GROUP) {}
                            }
                        }
                        ConversationDictationPersistentControl(controller.state, controller)
                    }
                }
            }
        }
        composeRule.runOnIdle {
            controller.state = ConversationDictationState.Processing(1L, target)
            controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
            controller.fail(
                1L,
                target,
                ConversationDictationFailure.SendBlocked,
                retainedTranscript = "dictated words",
                attemptRecovery = false,
            )
        }

        listOf(false, true, false).forEach { conversation ->
            composeRule.runOnIdle { inConversation = conversation }
            composeRule.onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).assertIsDisplayed().assert(politeRegion)
            composeRule.onAllNodes(politeRegion, useUnmergedTree = true).assertCountEquals(1)
            assertRecoveryStaysUsable()
        }
        val failure = controller.state as ConversationDictationState.Failed
        assertEquals("dictated words", failure.retainedTranscript)
        val kept = appState.draftStore.getDraft(ACCOUNT, GROUP)
        assertEquals("Draft", kept?.textFieldValue?.text)
    }

    /** The control still reports the failure on focus and offers both recovery actions. */
    private fun assertRecoveryStaysUsable() {
        val status = context.getString(R.string.dictation_send_blocked)
        composeRule
            .onNodeWithTag(APP_DICTATION_CONTROL_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status))
        listOf(R.string.dictation_retry_send, R.string.dismiss).forEach { label ->
            composeRule
                .onNodeWithContentDescription(context.getString(label))
                .assertHasClickAction()
                .assertIsEnabled()
        }
    }

    /** Real app state over one account whose conversation already holds a draft. */
    private fun appState(): WhiteNoiseAppState {
        val accountId = "01".repeat(32)
        return ShotsFixtures.appState(
            accounts = listOf(ShotsFixtures.account(ACCOUNT, accountId)),
            activeAccountRef = ACCOUNT,
            context = context,
            accountIdHexResolver = { accountId },
            draftStore = DraftStore(NoOpDraftPersistence).apply { set(ACCOUNT, GROUP, draft) },
        )
    }

    private companion object {
        const val ACCOUNT = "account-a"
        const val GROUP = "group-a"
    }
}
