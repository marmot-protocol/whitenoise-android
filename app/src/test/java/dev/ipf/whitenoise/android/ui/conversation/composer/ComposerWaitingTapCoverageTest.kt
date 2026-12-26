package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelSession
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.InMemoryDraftPersistence
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentMessageTargetPreferences
import dev.ipf.whitenoise.android.state.currentControllerTargetHex
import dev.ipf.whitenoise.android.state.retainedAgentRequestProgress
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import dev.ipf.whitenoise.android.ui.conversation.agent.captureTap
import dev.ipf.whitenoise.android.ui.conversation.agent.captureTargetLost
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentMessageTarget
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberComposerAgentChrome
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberComposerAgentRecipientPreviewSlot
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private typealias RecipientSlot = @Composable (String) -> ComposerAgentRecipientPreview?

/** A tap on an enabled Send counts even while the group's recipients are being read, and shows that it is working. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerWaitingTapCoverageTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val textState = ComposerTextState(TextFieldValue(CAPTION, TextRange(CAPTION.length)))
    private var settled by mutableStateOf(false)
    private var files by mutableStateOf(1)
    private var onSettledFrame: (() -> Unit)? = null
    private var targetLost by mutableStateOf(false)
    private var preparing by mutableStateOf(false)
    private var answerNow = true
    private var answer: ((Boolean) -> Unit)? = null
    private var refreshes = 0
    private var unresolved = 0
    private val sent = mutableListOf<String>()

    /** A tap on files made while the recipients are read goes out once, without a notice. */
    @Test
    fun attachmentTapIsSentOnceTheReadSettles() {
        show(attachments = true)
        tap()
        settle()
        assertEquals(listOf(CAPTION), sent)
        assertEquals("a delivered tap needs no notice", 0, unresolvedAfterTheLimit())
    }

    /** A tap on text alone waits for the recipients in the same way. */
    @Test
    fun textTapIsSentOnceTheReadSettles() {
        show(attachments = false)
        tap()
        settle()
        assertEquals(listOf(CAPTION), sent)
    }

    /** A person who sees nothing taps again. That must neither restart the read nor send twice. */
    @Test
    fun repeatedTapsShareOneReadAndOneSend() {
        show(attachments = true)
        repeat(3) { tap() }
        assertEquals(1, refreshes)
        settle()
        assertEquals(listOf(CAPTION), sent)
    }

    /** The wait has a limit: the person is told once, and a late answer sends nothing. */
    @Test
    fun aReadThatNeverSettlesIsReportedOnce() {
        show(attachments = true)
        tap()
        assertEquals(1, unresolvedAfterTheLimit())
        settle()
        assertEquals("a reported tap no longer sends", emptyList<String>(), sent)
        tap()
        assertEquals("the next tap works", listOf(CAPTION), sent)
    }

    /** The tap was for the text it saw, so other text is never sent by it. */
    @Test
    fun editingTheTextWithdrawsTheTap() {
        show(attachments = true)
        tap()
        composeRule.runOnIdle { textState.updateValue(TextFieldValue("Other")) }
        settle()
        assertEquals(emptyList<String>(), sent)
        assertEquals(0, unresolvedAfterTheLimit())
    }

    /** The tap was for the files it saw, so other files drop the tap and restore Send at once. */
    @Test
    fun changingTheFilesWithdrawsTheTap() {
        show(attachments = true)
        tap()
        waitForProgress()
        assertProgress(shown = true)
        composeRule.runOnIdle { files++ }
        composeRule.waitForIdle()
        assertProgress(shown = false)
        send().assertIsEnabled()
        settle()
        assertEquals(emptyList<String>(), sent)
    }

    /**
     * The old limit ends after a new tap took over but before the next frame. The new tap keeps waiting. The limit
     * starts one frame after the tap, and 3000 ms is not a whole number of 16 ms frames, so it ends between two frames.
     */
    @Test
    fun theOldLimitDoesNotEndANewerTap() {
        show(attachments = true)
        tapUntilJustBeforeTheLimit()
        files++
        // The ring has taken the place of the Send button, so the second Send comes from the keyboard.
        composeRule.onNode(hasSetTextAction()).performImeAction()
        assertEquals("the changed files start a wait of their own", 2, refreshes)
        composeRule.mainClock.advanceTimeBy(PAST_LIMIT_MS, ignoreFrameDuration = true)
        composeRule.mainClock.autoAdvance = true
        settle()
        assertEquals(listOf(CAPTION), sent)
        assertEquals(0, unresolved)
    }

    /** Keyboard Send while attachments are still preparing never starts a waiting tap or shows the ring. */
    @Test
    fun keyboardSendWhileAttachmentsArePreparingDoesNotStartAWait() {
        preparing = true
        show(attachments = true)
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.waitForIdle()
        waitForProgress()
        assertEquals(0, refreshes)
        assertProgress(shown = false)
        assertEquals(0, unresolvedAfterTheLimit())
    }

    /** An edit after the frame that settles the recipients, but before the waiting Send runs, is never sent. */
    @Test
    fun editingTheTextAsTheReadSettlesWithdrawsTheTap() {
        show(attachments = true)
        tap()
        onSettledFrame = { textState.updateValue(TextFieldValue("Other")) }
        settle()
        assertEquals(emptyList<String>(), sent)
        assertEquals("the edited text starts no wait of its own", 1, refreshes)
    }

    /** A second Send after the frame that settles the recipients, but before the waiting Send runs, is the only one. */
    @Test
    fun aSecondSendAsTheReadSettlesSendsOnce() {
        show(attachments = false, clearOnSend = false)
        tap()
        val sendAgain = sendAction()
        onSettledFrame = { sendAgain() }
        settle()
        assertEquals(listOf(CAPTION), sent)
    }

    /** The verified member list no longer has the saved agent: nothing is sent, and the person is told at once. */
    @Test
    fun aSavedAgentMissingFromTheVerifiedListIsReported() =
        assertMissingAgentIsReported(savedAfter = AGENT_B) { _, controller ->
            rememberComposerAgentRecipientPreviewSlot(controller, AGENT_B) { { true } }
        }

    /** The open chat also clears the saved agent in the frame that verifies the list: the person is still told. */
    @Test
    fun aSavedAgentClearedByTheOpenChatIsReported() =
        assertMissingAgentIsReported(savedAfter = null) { state, controller ->
            val target = rememberAgentMessageTarget(state, controller)
            rememberComposerAgentRecipientPreviewSlot(controller, target.pubkeyHex) { { true } }
        }

    /** The saved agent goes away just as the limit ends: the person is still told once. */
    @Test
    fun aSavedAgentLostAtTheLimitIsReportedOnce() {
        show(attachments = true)
        tapUntilJustBeforeTheLimit()
        targetLost = true
        composeRule.mainClock.advanceTimeBy(PAST_LIMIT_MS, ignoreFrameDuration = true)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(1, unresolved)
        assertEquals(emptyList<String>(), sent)
    }

    /** Changing the reply, edit or saved agent ends the captured tap. Only an agent lost to the roster is reported. */
    @Test
    fun captureTapDropsWhenReplyEditOrSavedTargetChanges() =
        withController { state, controller ->
            state.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, AGENT_A)
            assertEquals(AGENT_A, state.currentControllerTargetHex(controller))

            val replyTap = controller.captureTap { true }
            assertTrue(replyTap())
            controller.replyingTo = null
            assertFalse(replyTap())

            val editTap = controller.captureTap { true }
            assertTrue(editTap())
            controller.editingMessageId = "edit-1"
            assertFalse(editTap())
            controller.editingMessageId = null

            val chosenTap = controller.captureTap { true }
            val chosenLost = controller.captureTargetLost { true }
            assertTrue(chosenTap())
            state.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, null)
            assertFalse(chosenTap())
            assertFalse("the person removed the agent", chosenLost())

            state.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, AGENT_B)
            val rosterTap = controller.captureTap { true }
            val rosterLost = controller.captureTargetLost { true }
            assertTrue(rosterTap())
            assertFalse(rosterLost())
            controller.membersVerified = true
            assertFalse(rosterTap())
            assertTrue(rosterLost())
        }

    /** A saved agent that only becomes addressable during the wait ends the tap too, so that is also reported. */
    @Test
    fun aSavedAgentThatBecomesAddressableDuringTheWaitIsReported() =
        withController { state, controller ->
            state.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, AGENT_B)
            controller.membersVerified = true
            assertEquals(null, state.currentControllerTargetHex(controller))
            val tap = controller.captureTap { true }
            val targetChanged = controller.captureTargetLost { true }
            assertTrue(tap())
            assertFalse(targetChanged())
            controller.membersVerified = false
            assertEquals(AGENT_B, state.currentControllerTargetHex(controller))
            assertFalse(tap())
            assertTrue(targetChanged())
        }

    /**
     * A reply cleared without any visible change, as a location share does, still refreshes the recipients of a group
     * with a known agent. The next Send goes out at once instead of starting a new recipient read.
     */
    @Test
    fun aReplyClearedWithoutAVisibleChangeKeepsTheRecipientsCurrent() =
        withController { _, controller ->
            show(attachments = false, knownAgents = KnownAgentAccounts.of(listOf(AGENT_A))) { draft ->
                val read = rememberComposerAgentRecipientPreviewSlot(controller, null) { { true } }(draft)
                read?.copy(
                    refresh = {
                        refreshes++
                        read.refresh()
                    },
                )
            }
            composeRule.runOnIdle { controller.replyingTo = null }
            composeRule.waitForIdle()
            tap()
            assertEquals(listOf(CAPTION), sent)
            assertEquals("the tap needed no new recipient read", 0, refreshes)
        }

    /** Keyboard Send through the production chrome with recipients still unread waits for them, then sends once. */
    @Test
    fun keyboardSendThroughTheProductionChromeWaitsForUnreadRecipients() =
        withOpenModelChoice { _, _, verify ->
            keyboardSend()
            assertProgress(shown = true)
            verify()
            assertEquals(listOf(CAPTION), sent)
        }

    /** Use on another agent's choice while a keyboard Send waits ends that Send. A separate Send sends once. */
    @Test
    fun useWhileASendWaitsSendsNothingUntilANewSend() =
        withOpenModelChoice { progress, choice, verify ->
            keyboardSend()
            composeRule.runOnIdle { progress.useCurrentModel(choice, OTHER_AGENT_SESSION) }
            verify()
            assertEquals(emptyList<String>(), sent)
            tap()
            assertEquals(listOf(CAPTION), sent)
        }

    /** Dismiss while a keyboard Send waits ends that Send even when it removes the last choice. */
    @Test
    fun dismissWhileASendWaitsSendsNothingUntilANewSend() =
        withOpenModelChoice { progress, choice, verify ->
            keyboardSend()
            composeRule.runOnIdle { progress.dismissModelChange(choice) }
            verify()
            assertEquals(emptyList<String>(), sent)
            tap()
            assertEquals(listOf(CAPTION), sent)
        }

    /**
     * In a group whose only model choice belongs to an agent that is not a member, with no saved agent, Send has no
     * recipient preview and a keyboard Send waits only for the model check's read. Removing the files ends that wait at
     * once, through the production chrome.
     */
    @Test
    fun removingTheFilesEndsAWaitWithNoRecipientPreview() =
        withDepartedAgentChoice { removeFiles ->
            keyboardSend()
            assertProgress(shown = true)
            removeFiles()
            assertProgress(shown = false)
            unresolvedAfterTheLimit()
            assertEquals("nothing goes out", emptyList<String>(), sent)
        }

    /**
     * A keyboard Send that waits only for the model check's read, with no recipient preview, is for the files it saw.
     * Once they are removed, the read finishing does not send the caption on its own.
     */
    @Test
    fun aWaitWithNoRecipientPreviewDoesNotSendTheCaptionAloneAfterTheFilesGo() {
        var hasFiles by mutableStateOf(true)
        val gate: ComposerModelGate = { outgoing ->
            composerModelSendCheckFor(outgoing, emptySet<String>().takeIf { settled }, 0L, ::captureFiles) { true }
        }
        composeRule.setContent { WhiteNoiseTheme { Composer(hasFiles, clearOnSend = true, gate) { null } } }
        keyboardSend()
        assertProgress(shown = true)
        composeRule.runOnIdle {
            files++
            hasFiles = false
        }
        settle()
        assertEquals("the caption does not go out alone", emptyList<String>(), sent)
    }

    /** The ring appears after a short delay and leaves when the message goes out. */
    @Test
    fun aTapWaitingForItsRecipientsShowsProgress() {
        show(attachments = true)
        tap()
        assertProgress(shown = false)
        waitForProgress()
        assertProgress(shown = true)
        settle()
        assertProgress(shown = false)
        assertEquals(listOf(CAPTION), sent)
    }

    /** The ring also covers a slow send, and a refusal gives Send back. */
    @Test
    fun aSlowAttachmentSendShowsProgressUntilItIsAnswered() {
        settled = true
        answerNow = false
        show(attachments = true)
        tap()
        waitForProgress()
        assertProgress(shown = true)
        composeRule.runOnIdle { requireNotNull(answer)(false) }
        assertProgress(shown = false)
        send().assertIsEnabled()
    }

    /** A send that is answered at once never flashes the ring. */
    @Test
    fun aQuickSendShowsNoProgress() {
        settled = true
        show(attachments = true)
        tap()
        waitForProgress()
        assertProgress(shown = false)
    }

    private fun send() = composeRule.onNodeWithContentDescription(context.getString(R.string.send))

    /** Moves time past the delay before the ring appears. */
    private fun waitForProgress() {
        composeRule.mainClock.advanceTimeBy(COMPOSER_SEND_PROGRESS_DELAY_MS + 100)
        composeRule.waitForIdle()
    }

    /** Checks whether the ring takes the place of Send. */
    private fun assertProgress(shown: Boolean) =
        composeRule
            .onAllNodesWithContentDescription(context.getString(R.string.sending))
            .assertCountEquals(if (shown) 1 else 0)

    /** Taps Send, which must look enabled. */
    private fun tap() {
        send().assertIsEnabled().performClick()
        composeRule.waitForIdle()
    }

    /** Finishes the recipient read. */
    private fun settle() {
        composeRule.runOnIdle { settled = true }
        composeRule.waitForIdle()
    }

    /** Moves time past the limit of the wait and returns how often the person was told. */
    private fun unresolvedAfterTheLimit(): Int {
        composeRule.mainClock.advanceTimeBy(COMPOSER_WAITING_TAP_MS + 100)
        composeRule.waitForIdle()
        return unresolved
    }

    /** What a tap on Send runs, so that a test can run it at one exact point of a frame. */
    private fun sendAction(): () -> Unit {
        val action = requireNotNull(send().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        return { action() }
    }

    /** Taps Send and stops between the last frame before the limit of the wait and the limit itself. */
    private fun tapUntilJustBeforeTheLimit() {
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        sendAction()()
        // The stopped clock composes the tap, which starts its limit, only once the write is announced.
        composeRule.runOnIdle { Snapshot.sendApplyNotifications() }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(COMPOSER_WAITING_TAP_MS - PAST_LIMIT_MS)
        assertEquals(1, refreshes)
        assertEquals(0, unresolved)
    }

    /** Verifies the member list without the saved agent while a tap waits in a composer that uses [slot]. */
    private fun assertMissingAgentIsReported(
        savedAfter: String?,
        slot: @Composable (WhiteNoiseAppState, ConversationController) -> RecipientSlot,
    ) = withController { state, controller ->
        val preferences = state.agentMessageTargetPreferences
        preferences.updateTarget(ACCOUNT, GROUP, AGENT_B)
        show(attachments = false) { draft -> slot(state, controller)(draft) }
        tap()
        waitForProgress()
        assertProgress(shown = true)
        assertNull(state.toast)
        assertEquals(AGENT_B, preferences.targetPubkeyHex(ACCOUNT, GROUP))
        composeRule.runOnIdle { controller.membersVerified = true }
        composeRule.waitForIdle()
        assertEquals(savedAfter, preferences.targetPubkeyHex(ACCOUNT, GROUP))
        assertProgress(shown = false)
        assertEquals(emptyList<String>(), sent)
        assertEquals(AppText.Resource(R.string.toast_send_failed), state.toast?.title)
    }

    /** A group whose member list is not verified yet and holds [AGENT_A], but not [AGENT_B]. */
    private fun withController(block: (WhiteNoiseAppState, ConversationController) -> Unit) {
        val viewer = "01".repeat(32)
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(InMemoryDraftPersistence()),
                accountIdHexResolver = { viewer },
                accounts = listOf(StateRecords.accountSummary(label = ACCOUNT, accountIdHex = viewer)),
                activeAccountRef = ACCOUNT,
            )
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT)
        val members =
            listOf(
                AppGroupMemberRecordFfi(viewer, ACCOUNT, true),
                AppGroupMemberRecordFfi(AGENT_A, null, false),
                AppGroupMemberRecordFfi("cc".repeat(32), null, false),
            )
        val controller =
            ConversationController(
                appState = state,
                initialGroup = StateRecords.groupRecord(groupIdHex = GROUP, nostrGroupIdHex = "04".repeat(32)),
                initialMemberSnapshot = GroupMemberSnapshot(members),
            )
        try {
            block(state, controller)
        } finally {
            controller.onCleared()
        }
    }

    /**
     * Shows the production composer. By default the test controls the recipient preview, and [knownAgents] marks the
     * agent accounts a real preview finds in the member list.
     */
    private fun show(
        attachments: Boolean,
        clearOnSend: Boolean = true,
        knownAgents: KnownAgentAccounts = KnownAgentAccounts.None,
        recipients: @Composable (String) -> ComposerAgentRecipientPreview? = { draft -> preview(draft, settled) },
    ) = composeRule.setContent {
        WhiteNoiseTheme {
            CompositionLocalProvider(LocalKnownAgentAccounts provides knownAgents) {
                Composer(attachments, clearOnSend, null, recipients)
            }
        }
    }

    /**
     * Shows the composer with the production chrome's model gate and recipient preview, in a group whose member list
     * is not verified yet, with [AGENT_A] saved as the agent and an unconfirmed model choice open for [AGENT_B].
     * [block] gets the progress, that choice, and a call that verifies the member list so the recipients can be read.
     * The saved agent's display name is seeded without an `npub1` prefix: the prefixed text would need the native
     * Markdown parser, which the JVM harness does not load, so the recipient read would never settle.
     */
    private fun withOpenModelChoice(block: (AgentRequestProgress, AgentModelChange, () -> Unit) -> Unit) =
        withController { state, controller ->
            state.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, AGENT_A)
            state.profiles.npubs.put(AGENT_A, "agent-a")
            val progress = controller.retainedAgentRequestProgress()
            val requested = AgentModelChange(AgentRequestTarget("row", AGENT_B, isSession = true), "s", "new", "t")
            progress.beginModelChange(requested)
            progress.observeModelSession(requested, null, now = 0L)
            val choice = requireNotNull(progress.modelChange(AGENT_B))
            composeRule.setContent {
                WhiteNoiseTheme {
                    val chrome = rememberComposerAgentChrome(controller, null, textState, false, { { true } }) {}
                    Composer(attachments = false, clearOnSend = true, chrome.modelGate, chrome.recipientPreview)
                }
            }
            block(progress, choice) {
                composeRule.runOnIdle { controller.membersVerified = true }
                composeRule.waitForIdle()
            }
        }

    /**
     * Shows the composer with the production chrome in a group whose only model choice belongs to [AGENT_B], who is not
     * a member, and no saved agent, so Send has no recipient preview. The draft has files and a caption with `&`, which
     * starts the model check's read of the agents it addresses: the JVM harness loads no native Markdown parser, so
     * that read never finishes. [block] gets a call that removes the files.
     */
    private fun withDepartedAgentChoice(block: (removeFiles: () -> Unit) -> Unit) =
        withController { _, controller ->
            val progress = controller.retainedAgentRequestProgress()
            val requested = AgentModelChange(AgentRequestTarget("row", AGENT_B, isSession = true), "s", "new", "t")
            progress.beginModelChange(requested)
            progress.observeModelSession(requested, null, now = 0L)
            textState.valueState.value = TextFieldValue(READ_CAPTION, TextRange(READ_CAPTION.length))
            var hasFiles by mutableStateOf(true)
            composeRule.setContent {
                WhiteNoiseTheme {
                    val chrome = rememberComposerAgentChrome(controller, null, textState, hasFiles, ::captureFiles) {}
                    Composer(hasFiles, clearOnSend = true, chrome.modelGate, chrome.recipientPreview)
                }
            }
            block {
                composeRule.runOnIdle {
                    files++
                    hasFiles = false
                }
                composeRule.waitForIdle()
            }
        }

    /** The files at a Send, as the shelf captures them: the result turns false once they change. */
    private fun captureFiles(): () -> Boolean {
        val tapped = files
        return { tapped == files }
    }

    /**
     * Presses the keyboard's Send, lets the submit and the recipient reads it starts settle, then moves past the delay
     * before the waiting ring shows, so the ring's timer counts from the frame that records the waiting Send.
     */
    private fun keyboardSend() {
        composeRule.onNode(hasSetTextAction()).performImeAction()
        composeRule.waitForIdle()
        waitForProgress()
    }

    /** The production composer that [show] places, with the test's send callbacks and an optional model check. */
    @Composable
    private fun Composer(
        attachments: Boolean,
        clearOnSend: Boolean,
        modelGate: ComposerModelGate?,
        recipients: @Composable (String) -> ComposerAgentRecipientPreview?,
    ) {
        Surface(Modifier.width(360.dp)) {
            ComposerBar(
                replyingTo = null,
                messageTextCopy = MessageTextCopy.Default,
                onCancelReply = {},
                onSend = { text, onAccepted ->
                    sent += text
                    if (clearOnSend) onAccepted()
                },
                textState = textState,
                hasPendingAttachments = attachments,
                attachmentsPreparing = preparing,
                onSendAttachments = { prompt, onResult ->
                    sent += prompt.text
                    answer = onResult
                    if (answerNow) onResult(true)
                },
                agentModelGate = modelGate,
                agentRecipientPreview = recipients,
            )
            AfterComposer(settled)
        }
    }

    /** Runs [onSettledFrame] in the frame that shows the settled recipients, before effects launched there start. */
    @Composable
    private fun AfterComposer(known: Boolean) =
        SideEffect {
            if (known) onSettledFrame?.also { onSettledFrame = null }?.invoke()
        }

    /** The recipients of [draft] as the test sets them. */
    private fun preview(
        draft: String,
        known: Boolean,
    ) = ComposerAgentRecipientPreview(
        outgoing = draft,
        addressed = emptyList<String>().takeIf { known },
        refresh = { refreshes++ },
        captureTap = {
            val tapped = files
            { tapped == files && !targetLost }
        },
        captureTargetLost = { { targetLost } },
        onUnresolved = { unresolved++ },
        isCurrent = { known },
    )

    private companion object {
        const val CAPTION = "Caption"

        /** A caption whose `&` makes the model check read which agents it addresses. */
        const val READ_CAPTION = "Caption & notes"
        const val ACCOUNT = "alice"

        /** From the last frame before the limit of the wait to the limit: 3000 ms is 187 frames of 16 ms and 8 ms. */
        const val PAST_LIMIT_MS = COMPOSER_WAITING_TAP_MS % 16
        val GROUP = "b2".repeat(32)
        val AGENT_A = "aa".repeat(32)
        val AGENT_B = "bb".repeat(32)

        /** The session [AGENT_B] reports, whose model Use accepts. */
        val OTHER_AGENT_SESSION = AgentModelSession("row", "s", "current", false, null, 1L)
    }
}
