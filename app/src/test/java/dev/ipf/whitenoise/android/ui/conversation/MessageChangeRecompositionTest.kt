package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.ExperimentalComposeRuntimeApi
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.tooling.CompositionObserver
import androidx.compose.runtime.tooling.ObservableComposition
import androidx.compose.runtime.tooling.setObserver
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionEmojiFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_ACTION_MENU_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.messageAction
import dev.ipf.whitenoise.android.ui.conversation.reactions.REACTION_PILL_TEST_TAG
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap

/**
 * A reaction, edit or deletion redraws the message it changes and no other message on screen, through the live
 * conversation route. Every case first proves that the changed message shows its new state: a stalled state delivery
 * would otherwise also report that nothing else redrew.
 *
 * Polls are not covered here, and a poll bubble still redraws when any message in the chat is deleted, because its
 * action check reads the whole deletion set.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class MessageChangeRecompositionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var records =
        List(MESSAGE_COUNT) { index ->
            timelineRecord((index + 1).toString(16).padStart(64, '0'), (index + 1).toULong(), "Message $index")
                .withBody("Message $index")
        }
    private val changedId = records[CHANGED_INDEX].messageIdHex
    private lateinit var liveTimeline: ScriptedConversationTimelineSubscription
    private lateinit var controller: ConversationController
    private var rootComposition: Composition? = null
    private var sends = 0

    /** Removes the counting tracer and stops the conversation. */
    @After
    @OptIn(InternalComposeTracingApi::class)
    fun releaseFixture() {
        Composer.setTracer(null)
        if (::controller.isInitialized) controller.onCleared()
    }

    /** A new reaction shows on its message without redrawing the messages around it. */
    @Test
    fun aReactionRedrawsOnlyItsMessage() {
        mount()
        val pill = composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:0", useUnmergedTree = true)
        pill.assertDoesNotExist()
        val redrawn = bubblesRedrawnBy { publishChange { it.withReaction() } }
        pill.assertIsDisplayed()
        assertEquals("messages redrawn for one reaction", 1, redrawn)
    }

    /** An edited message shows its new text without redrawing the messages around it. */
    @Test
    fun anEditRedrawsOnlyItsMessage() {
        mount()
        val redrawn = bubblesRedrawnBy { publishChange { it.edited() } }
        assertNotNull(controller.editsByTarget[changedId])
        composeRule.onNodeWithText(EDITED_TEXT, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(CHANGED_TEXT, useUnmergedTree = true).assertDoesNotExist()
        assertEquals("messages redrawn for one edit", 1, redrawn)
    }

    /** A message removed on this phone turns into its placeholder without redrawing the messages around it. */
    @Test
    fun aDeletionRedrawsOnlyItsMessage() {
        mount()
        val redrawn = bubblesRedrawnBy { composeRule.runOnIdle { controller.deletedMessageIds = setOf(changedId) } }
        composeRule.onNodeWithText(CHANGED_TEXT, useUnmergedTree = true).assertDoesNotExist()
        composeRule
            .onNodeWithText(context.getString(R.string.message_deleted_by_you), useUnmergedTree = true)
            .assertIsDisplayed()
        assertEquals("messages redrawn for one deletion", 1, redrawn)
    }

    /** Undoing a failed deletion brings the message back with the text and reaction it had. */
    @Test
    fun aRevertedDeletionRestoresTheMessageAndItsReaction() {
        mount()
        publishChange { it.withReaction() }
        settle()
        composeRule.runOnIdle { controller.deletedMessageIds = setOf(changedId) }
        settle()
        composeRule.onNodeWithText(CHANGED_TEXT, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:0", useUnmergedTree = true).assertDoesNotExist()
        composeRule.runOnIdle { controller.deletedMessageIds = emptySet() }
        settle()
        composeRule.onNodeWithText(CHANGED_TEXT, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:0", useUnmergedTree = true).assertIsDisplayed()
    }

    /** Removing a message while its action menu is open closes the menu and leaves the placeholder. */
    @Test
    fun aDeletionClosesTheOpenMenuOfItsMessage() {
        mount()
        openMenu()
        composeRule.runOnIdle { controller.deletedMessageIds = setOf(changedId) }
        settle(draw = false)
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
        composeRule
            .onNodeWithText(context.getString(R.string.message_deleted_by_you), useUnmergedTree = true)
            .assertIsDisplayed()
    }

    /**
     * A selected message stays the only selected one while it is reacted to and edited, and its row names the new
     * text. Selection hides the bubble from accessibility, so the bubble itself is checked after leaving selection.
     */
    @Test
    fun aSelectedMessageKeepsItsMarkWhileItChanges() {
        mount()
        openMenu()
        // Select may sit behind More, which opens over frames of its own.
        composeRule.mainClock.autoAdvance = true
        composeRule.messageAction(context.getString(R.string.select)).performClick()
        composeRule.mainClock.autoAdvance = false
        settle(draw = false)
        val selected = composeRule.onNode(isSelected())
        selected.assertContentDescriptionContains(CHANGED_TEXT, substring = true)
        publishChange { it.withReaction() }
        publishChange { it.edited() }
        settle(draw = false)
        selected.assertContentDescriptionContains(EDITED_TEXT, substring = true)

        selected.performSemanticsAction(SemanticsActions.OnClick) { it() }
        settle(draw = false)
        selected.assertDoesNotExist()
        composeRule.onNodeWithText(EDITED_TEXT, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(CHANGED_TEXT, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("$REACTION_PILL_TEST_TAG:0", useUnmergedTree = true).assertIsDisplayed()
    }

    /** Opens the action menu of the message under test. */
    private fun openMenu() {
        composeRule.onNodeWithText(CHANGED_TEXT, useUnmergedTree = true).performTouchInput { longClick() }
        settle(draw = false)
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
    }

    /**
     * A reply that has not been confirmed yet reads its quote from the message it answers. That quote follows an edit
     * and then a deletion of the answered message although the reply itself did not change.
     */
    @Test
    fun theQuoteInAPendingReplyFollowsTheAnsweredMessage() {
        mount()
        composeRule.runOnIdle { controller.replyingTo = controller.timeline[CHANGED_INDEX].record }
        composeRule.onNode(hasSetTextAction()).performTextInput(REPLY_TEXT)
        settle()
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.send))
            .performSemanticsAction(SemanticsActions.OnClick) { it() }
        awaitConversationCondition { sends == 1 }
        settle()
        composeRule.onNodeWithText(REPLY_TEXT, useUnmergedTree = true).assertIsDisplayed()
        assertCount("the message and the quote", 2, CHANGED_TEXT)

        publishChange { it.edited() }
        settle()
        assertCount("the edited message and the quote", 2, EDITED_TEXT)
        assertCount("no text from before the edit", 0, CHANGED_TEXT)

        composeRule.runOnIdle { controller.deletedMessageIds = setOf(changedId) }
        publishChange { it.copy(deleted = true, plaintext = "", contentTokens = mdParagraphDoc()) }
        settle()
        assertCount("neither the message nor the quote", 0, EDITED_TEXT)
    }

    /** Asserts how many texts on screen read [text]. */
    private fun assertCount(
        what: String,
        expected: Int,
        text: String,
    ) = assertEquals(
        what,
        expected,
        composeRule
            .onAllNodesWithText(text, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .size,
    )

    /** Publishes a live window in which only the message under test differs, and waits until it is applied. */
    private fun publishChange(change: (TimelineMessageRecordFfi) -> TimelineMessageRecordFfi) {
        records = records.map { if (it.messageIdHex == changedId) change(it) else it }
        val expected = records[CHANGED_INDEX]
        liveTimeline.emitWindow(timelinePage(*records.toTypedArray()))
        awaitConversationCondition {
            // The controller collects windows for a few milliseconds of looper time before it applies the newest.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            composeRule.mainClock.advanceTimeByFrame()
            controller.retainedTimelineItem(changedId)?.projected?.let {
                it.reactions == expected.reactions && it.edit == expected.edit && it.deleted == expected.deleted
            } == true
        }
    }

    /** Runs [change] to its settled end and returns how many different message bubbles were redrawn for it. */
    @OptIn(InternalComposeTracingApi::class, ExperimentalComposeRuntimeApi::class)
    private fun bubblesRedrawnBy(change: () -> Unit): Int {
        val bubbles = RedrawnBubbles()
        val observer = checkNotNull(checkNotNull(rootComposition).setObserver(bubbles)) { "composition not observable" }
        Composer.setTracer(bubbles)
        try {
            change()
            settle()
        } finally {
            Composer.setTracer(null)
            observer.dispose()
        }
        return bubbles.count
    }

    /** Advances whole frames past the entrance and reaction animations, drawing each while no popup adds a root. */
    private fun settle(draw: Boolean = true) {
        repeat(SETTLE_FRAMES) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            if (draw) composeRule.drawFrame()
        }
    }

    /** Mounts the live route over a chat short enough to show every message, and settles it. */
    private fun mount() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        val group = conversationTimelineTestGroup()
        controller = createController()
        val latest = controller.timeline.last().record
        val projection =
            chatRow(group.groupIdHex).copy(
                groupName = group.name,
                lastMessage = null,
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = latest.messageIdHex,
                lastReadTimelineAt = latest.recordedAt,
            )
        composeRule.setContent {
            rootComposition = currentComposer.composition
            WhiteNoiseTheme {
                ConversationScreen(
                    appState = controller.appState,
                    chat =
                        ChatListItem(
                            group = group,
                            latest = null,
                            otherMemberAccount = null,
                            memberCount = 1,
                            memberSnapshot = conversationTimelineMemberSnapshot(),
                            projection = projection,
                        ),
                    controller = controller,
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        settle()
        records.forEach { composeRule.onNodeWithText(it.plaintext, useUnmergedTree = true).assertIsDisplayed() }
    }

    /** Builds a started controller over [records] whose publisher accepts sends without confirming them. */
    private fun createController(): ConversationController {
        val group = conversationTimelineTestGroup()
        liveTimeline = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        val subscriptions = ScriptedConversationLiveSubscriptions(listOf(liveTimeline), group)
        val created =
            ConversationController(
                appState = conversationTimelineTestAppState(subscriptions.subscriptions),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
                markdownParser = { text -> mdParagraphDoc(mdText(text)) },
                textPublisher = { _, _, _, _ ->
                    sends++
                    SendSummaryFfi(
                        published = 0u,
                        messageIds = listOf("c1".repeat(32)),
                        acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
                        maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                    )
                },
            )
        awaitConversationCondition { created.timeline.size == records.size && created.membersVerified }
        return created
    }

    private companion object {
        const val MESSAGE_COUNT = 6
        const val CHANGED_INDEX = 2
        const val CHANGED_TEXT = "Message $CHANGED_INDEX"
        const val EDITED_TEXT = "Corrected text"
        const val REPLY_TEXT = "On my way"
        const val SETTLE_FRAMES = 40
    }

    /** The same record saying [text], as the engine projects it. */
    private fun TimelineMessageRecordFfi.withBody(text: String) =
        copy(
            plaintext = text,
            contentTokens = mdParagraphDoc(mdText(text)),
        )

    /** The record after its first edit, with the new text as the engine projects it. */
    private fun TimelineMessageRecordFfi.edited() =
        copy(
            plaintext = EDITED_TEXT,
            contentTokens = mdParagraphDoc(mdText(EDITED_TEXT)),
            edit = TimelineEditSummaryFfi(1uL, "e1".repeat(32), timelineAt + 1uL),
        )

    /** The record with one reaction from its own sender. */
    private fun TimelineMessageRecordFfi.withReaction() =
        copy(
            reactions =
                TimelineReactionSummaryFfi(
                    byEmoji = listOf(TimelineReactionEmojiFfi("👍", 1u, listOf(sender))),
                    userReactions = emptyList(),
                ),
        )
}

/** Tells the message bubbles that ran apart by their recomposition scope, so one bubble running twice counts once. */
@OptIn(ExperimentalComposeRuntimeApi::class, InternalComposeTracingApi::class)
private class RedrawnBubbles :
    CompositionObserver,
    CompositionTracer {
    private val scopes: MutableSet<RecomposeScope> = Collections.newSetFromMap(IdentityHashMap())
    private var enteredScope: RecomposeScope? = null

    val count: Int get() = scopes.size

    /** Remembers the scope, so that the next traced body can be matched to it. */
    override fun onScopeEnter(scope: RecomposeScope) {
        enteredScope = scope
    }

    /** The first body traced after a scope is entered is the one that scope restarts. */
    override fun traceEventStart(
        key: Int,
        dirty1: Int,
        dirty2: Int,
        info: String,
    ) {
        val scope = enteredScope
        enteredScope = null
        if (info.substringBefore(" (") == MESSAGE_BUBBLE) scopes += checkNotNull(scope) { "unobserved bubble" }
    }

    /** Keeps tracing on, because Compose reports function bodies only while this is true. */
    override fun isTraceInProgress() = true

    /** Not needed: a bubble is counted when its body starts. */
    override fun traceEventEnd() = Unit

    override fun onBeginComposition(composition: ObservableComposition) = Unit

    /** Not needed: only bodies that ran are counted, not what they read. */
    override fun onReadInScope(
        scope: RecomposeScope,
        value: Any,
    ) = Unit

    /** Not needed: an invalidated bubble can still be skipped, so it is not counted here. */
    override fun onScopeInvalidated(
        scope: RecomposeScope,
        value: Any?,
    ) = Unit

    /** Not needed: the next scope to be entered replaces the remembered one. */
    override fun onScopeExit(scope: RecomposeScope) = Unit

    override fun onEndComposition(composition: ObservableComposition) = Unit

    override fun onScopeDisposed(scope: RecomposeScope) = Unit
}

/** The compiler's name for the message bubble body itself. */
private const val MESSAGE_BUBBLE = "dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubble"
