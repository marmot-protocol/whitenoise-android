package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.EditVersion
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.ui.conversation.TimelineRowMessageBubble
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * A message row is one screen-reader stop outside batch and text selection (#3603). Android offers only
 * the merging node's own actions, so the row must carry every action its nested controls and text leaves
 * had, while the sender, quote, edited label and reaction pills stop being separate focus targets.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScreenReaderMessageRowStopCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var surface: SwipeTestSurface? = null

    /** Ends any read-aloud a test started, so its auto-read continuation closes with the scripted feed. */
    @After
    fun stopReadingAloud() {
        surface?.appState?.stopSpeaking()
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val engine = FakeSessionEngine()

    /** The row offers its available actions in menu order, then the actions its text forwards. */
    @Test
    fun rowActionsKeepMenuOrderDropUnavailableEntriesAndEndWithForwardedTextActions() {
        val performed = mutableListOf<String>()
        val forwarded = CustomAccessibilityAction("Read aloud from here") { true }
        val actions =
            messageRowCustomActions(
                listOf(
                    MessageRowAction("Reply", available = true) { performed += "reply" },
                    MessageRowAction("React", available = false) { performed += "react" },
                    MessageRowAction("Info", available = true) { performed += "info" },
                ),
                listOf(forwarded).keyedByLabel(),
                leading = emptySet(),
            )

        assertEquals(listOf("Reply", "Info", "Read aloud from here"), actions.map { it.label })
        assertTrue(actions[1].action?.invoke() == true)
        assertEquals(listOf("info"), performed)
    }

    /**
     * A long message forwards one read-aloud action per paragraph. The row keeps its own actions first, offers
     * one entry per distinct label, and stays below Compose's limit of 32 custom actions, which throws while an
     * accessibility service such as TalkBack reads the row.
     */
    @Test
    fun longMessageRowStaysBelowTheCustomActionLimit() {
        val own = (1..8).map { MessageRowAction("Action $it", available = true) {} }
        val sentences = List(40) { CustomAccessibilityAction("Choose sentence to read") { true } }
        val links = (1..40).map { CustomAccessibilityAction("Copy link: https://example.com/$it") { true } }

        val actions = messageRowCustomActions(own, (sentences + links).keyedByLabel(), setOf("Choose sentence to read"))

        assertTrue("got ${actions.size} actions", actions.size <= MAX_ROW_CUSTOM_ACTIONS)
        assertTrue(MAX_ROW_CUSTOM_ACTIONS < 32)
        assertEquals(own.map { it.label }, actions.take(own.size).map { it.label })
        assertEquals(1, actions.count { it.label == "Choose sentence to read" })
        assertEquals(actions.size, actions.map { it.label }.distinct().size)
    }

    /**
     * The message's read-aloud chooser registers after other paragraphs' links when its paragraph has none,
     * so the row ranks it right after its own actions and the cap cannot cut it.
     */
    @Test
    fun readAloudChooserSurvivesLinksThatRegisteredFirst() {
        val own = (1..10).map { MessageRowAction("Action $it", available = true) {} }
        val links = (1..30).map { CustomAccessibilityAction("Copy link: https://example.com/$it") { true } }
        val chooser = CustomAccessibilityAction("Choose sentence to read") { true }

        val actions = messageRowCustomActions(own, (links + chooser).keyedByLabel(), setOf(chooser.label))

        assertEquals(MAX_ROW_CUSTOM_ACTIONS, actions.size)
        assertEquals(chooser.label, actions[own.size].label)
    }

    /**
     * Paragraphs number repeated copy-link labels only among themselves, so two paragraphs can each forward the
     * same label for different addresses. The row keeps both, numbering the second, instead of dropping one.
     */
    @Test
    fun copyLinkLabelsRepeatedAcrossParagraphsStayReachable() {
        val copied = mutableListOf<String>()
        val first =
            CustomAccessibilityAction("Copy link: shared") {
                copied += "first"
                true
            }
        val second =
            CustomAccessibilityAction("Copy link: shared") {
                copied += "second"
                true
            }
        val numbered =
            CustomAccessibilityAction("Copy link: shared (2)") {
                copied += "numbered"
                true
            }

        val actions =
            messageRowCustomActions(
                emptyList(),
                listOf(
                    ForwardedTextAction(first, "copy-link:https://a.example"),
                    ForwardedTextAction(numbered, "copy-link:https://b.example"),
                    ForwardedTextAction(second, "copy-link:https://c.example"),
                ),
                leading = emptySet(),
            )

        assertEquals(
            listOf("Copy link: shared", "Copy link: shared (2)", "Copy link: shared (3)"),
            actions.map { it.label },
        )
        actions.forEach { it.action?.invoke() }
        assertEquals(listOf("first", "numbered", "second"), copied)
    }

    /**
     * The same address linked from two paragraphs is one copy action on the row, not a numbered duplicate, and the
     * registry keeps each label's key so the row can tell repeated addresses from different ones.
     */
    @Test
    fun oneAddressLinkedFromTwoParagraphsKeepsOneCopyAction() {
        val copied = mutableListOf<String>()
        val registry = MessageRowTextActions()
        val label = "Copy link: https://example.com"
        val key = "copy-link:https://example.com"
        registry.update(Any(), listOf(label), listOf(key)) {
            copied += "first"
            true
        }
        registry.update(Any(), listOf(label), listOf(key)) {
            copied += "second"
            true
        }

        val actions = messageRowCustomActions(emptyList(), registry.forwarded, leading = emptySet())

        assertEquals(listOf(key, key), registry.forwarded.map { it.key })
        assertEquals(listOf(label), actions.map { it.label })
        actions.single().action?.invoke()
        assertEquals(listOf("first"), copied)
    }

    @Test
    fun textLeavesRegisterByIdentityAndLeaveWhenRemoved() {
        val registry = MessageRowTextActions()
        val first = Any()
        val second = Any()
        val ran = mutableListOf<String>()

        registry.update(first, emptyList()) { false }
        assertTrue(registry.actions.isEmpty())

        registry.update(first, listOf("Read aloud from here")) { index ->
            ran += "first:$index"
            true
        }
        // Two paragraphs may offer the same label; each keeps its own entry.
        registry.update(second, listOf("Read aloud from here", "Copy link")) { index ->
            ran += "second:$index"
            true
        }
        assertEquals(
            listOf("Read aloud from here", "Read aloud from here", "Copy link"),
            registry.actions.map { it.label },
        )

        registry.actions[2].action?.invoke()
        assertEquals(listOf("second:1"), ran)

        registry.update(first, listOf("Read aloud from here", "Copy link")) { true }
        assertEquals(4, registry.actions.size)
        registry.remove(first)
        assertEquals(listOf("Read aloud from here", "Copy link"), registry.actions.map { it.label })
    }

    @Test
    fun mergedRowIsOneStopThatSpeaksItsChromeAndOffersEveryAction() {
        var spoke = false
        var openedProfile = false
        val bodyShown = mutableStateOf(true)
        val registry = MessageRowTextActions()

        setMergedRow(registry, bodyShown, onSpeak = { spoke = true }, onOpenProfile = { openedProfile = true })
        composeRule.waitForIdle()

        // Nothing inside the row is its own focus stop any more.
        assertEquals(0, composeRule.onAllNodes(hasClickAction()).fetchSemanticsNodes().size)
        assertTrue(
            composeRule
                .onNodeWithTag(ROW)
                .fetchSemanticsNode()
                .children
                .isEmpty(),
        )

        val row = composeRule.onNodeWithTag(ROW).fetchSemanticsNode().config
        // Chrome reads as text in place, so the row speaks in rendered order.
        val spoken = row.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        assertEquals(listOf("Alice", "Replying to Bob: lunch?", "Sure, noon works", "Edited"), spoken)
        assertFalse(row.contains(SemanticsProperties.ContentDescription))
        assertFalse(row.contains(SemanticsActions.OnClick))

        val labels = row[SemanticsActions.CustomActions].map { it.label }
        assertEquals(listOf("Open profile", "Read aloud from here"), labels)
        row[SemanticsActions.CustomActions][1].action?.invoke()
        assertTrue(spoke)
        row[SemanticsActions.CustomActions][0].action?.invoke()
        assertTrue(openedProfile)

        // A text leaf that leaves the row takes its forwarded actions with it.
        bodyShown.value = false
        composeRule.waitForIdle()
        assertEquals(
            listOf("Open profile"),
            composeRule
                .onNodeWithTag(ROW)
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .map { it.label },
        )
    }

    /**
     * The quote card, the sender name's spoken label and the GIPHY bubble's edited label yield to the row. No
     * production-row test renders a reply quote, a named sender or an edited GIPHY bubble, so this reads them;
     * `productionRowReadsItsChromeAsTextAndOffersItsActions` owns the avatar, the sender's focus stop, the reaction
     * summary and the text edited label.
     */
    @Test
    fun quoteAndGiphyEditedLabelYieldToTheRow() {
        val bubble = appModuleSource("$MESSAGES/MessageBubble.kt")
        assertTrue(bubble.contains("replyQuoteAccessibilityText(preview, appState)"))
        // The production row test has no sender name to read, so the label argument stays checked here.
        assertTrue(bubble.contains(".messageRowChrome(rowMerged, appState.displayName(record.sender))"))
        val giphy = appModuleSource("$CONVERSATION/media/RemoteGiphyMediaBubble.kt")
        assertTrue(giphy.contains("editedLabelTarget(label, footer.onEditedClick)"))
    }

    /**
     * The plain-text renderer forwards its read-aloud actions, links forward one key per address, and the row ranks
     * the read-aloud labels ahead of the cap. No production-row test reaches these, so this reads them;
     * `productionMarkdownRowForwardsReadAloudAndLinkActions` owns the registry and the Markdown forwarding.
     */
    @Test
    fun plainTextLinkKeysAndReadAloudRankingReachTheRow() {
        val compactMarkdown =
            appModuleSource("$UI/MarkdownRenderer.kt").replace(Regex("""\s+"""), "")
        assertTrue(compactMarkdown.contains("destinations.take(linkActions.size).map{\"\$COPY_LINK_KEY_PREFIX\$it\"}"))
        // Without the keys argument the row falls back to labels, which one link per paragraph cannot show.
        assertTrue(
            compactMarkdown.contains(
                "ForwardTextActionsToMessageRow(speech.row+linkActions," +
                    "rowActionKeys(speech.row,linkDestinations,linkActions))",
            ),
        )
        val compactBubble = appModuleSource("$MESSAGES/MessageBubble.kt").replace(Regex("""\s+"""), "")
        assertTrue(compactBubble.contains("rowTextActions?.forwarded.orEmpty(),readAloudLabels,"))
        val plain = appModuleSource("$MESSAGES/BubbleContentBlocks.kt")
        assertTrue(plain.contains("ForwardTextActionsToMessageRow(sentenceActions)"))
    }

    /**
     * On the production row the avatar, sender name and edited label add no focus stop of their own: the row reads
     * the edited label and the reaction summary as its text and offers Open profile, View who reacted and Edit history.
     */
    @Test
    fun productionRowReadsItsChromeAsTextAndOffersItsActions() {
        val surface = productionSurface(edited = true)
        renderProductionRow(surface, plainDocument())

        val tag = messageBubbleRowTestTag(SWIPE_TEST_MESSAGE_ID)
        val merged = composeRule.onNodeWithTag(tag).fetchSemanticsNode().config
        val spoken = merged.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        val described = merged.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        assertTrue("edited label missing from $spoken", string(R.string.edited) in spoken)
        assertTrue("reaction summary missing from $described", described.any { "1 reaction" in it })
        val labels = merged[SemanticsActions.CustomActions].map { it.label }
        val expected = listOf(R.string.chat_list_search_open_profile, R.string.view_reactors, R.string.edit_history)
        assertTrue("missing actions in $labels", labels.containsAll(expected.map(::string)))
        val ownStops =
            composeRule
                .onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .filterNot {
                    it.config
                        .getOrNull(SemanticsProperties.TestTag)
                        .orEmpty()
                        .startsWith(REACTION_PILL_TAG)
                }
        assertEquals("nested stops: ${ownStops.map { it.config }}", 0, ownStops.size)
    }

    /**
     * While a two-paragraph message is read aloud, its Markdown paragraphs forward the row-wide sentence chooser, not
     * each paragraph's own read-from-here action, and the link's copy action.
     */
    @Test
    fun productionMarkdownRowForwardsReadAloudAndLinkActions() {
        val surface = productionSurface(edited = false)
        renderProductionRow(surface, linkDocument())
        startReadingAloud(surface, linkDocument())

        val labels = productionRowActions()
        assertTrue("missing sentence chooser in $labels", string(R.string.tts_choose_sentence) in labels)
        assertTrue("missing link in $labels", labels.any { LINK in it })
    }

    /** A received, reacted message on a live, read-aloud-capable conversation, optionally edited. */
    private fun productionSurface(edited: Boolean): SwipeTestSurface {
        val surface = swipeTestSurface(context, reacted = true, mine = false, media = false)
        this.surface = surface
        surface.appState.forceUsableTtsResolutionForTests()
        // Auto-read follows the conversation's live feed; a healthy scripted feed keeps the session running.
        surface.appState.liveSubscriptionOverrides.conversation =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(snapshotPage = null)),
                group = surface.controller.group,
            ).subscriptions
        surface.appState.ttsController.attachEngine(engine)
        if (edited) {
            val version = EditVersion(SWIPE_TEST_MESSAGE_ID, EDITED_BODY, recordedAt = 2uL)
            surface.controller.editsByTarget =
                mapOf(SWIPE_TEST_MESSAGE_ID to EditState(EDITED_BODY, count = 1, versions = listOf(version)))
        }
        return surface
    }

    /** Composes the production timeline row, which owns the row's text-action registry, parsing to [document]. */
    private fun renderProductionRow(
        surface: SwipeTestSurface,
        document: MarkdownDocumentFfi,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                TimelineRowMessageBubble(
                    messageIdHex = SWIPE_TEST_MESSAGE_ID,
                    item = surface.item,
                    controller = surface.controller,
                    appState = surface.appState,
                    highlighted = false,
                    selectionMode = false,
                    textSelectionMode = false,
                    onTextSelectionModeChange = {},
                    onTextSelectionBoundsChange = {},
                    batchSelectable = true,
                    selected = false,
                    onToggleSelection = {},
                    rangeDragActive = false,
                    onDragSelectionStart = {},
                    onDragSelection = { false },
                    onDragSelectionEnd = {},
                    onDragSelectionCancel = {},
                    quickReactionEmojis = emptyList(),
                    recentEmojis = emptyList(),
                    onEmojiUsed = {},
                    isActionMenuOpen = false,
                    onActionMenuOpenChange = {},
                    onQuickReactionsSave = {},
                    onReplyPreviewClick = {},
                    showSenderName = true,
                    showSenderAvatar = true,
                    collapseLongMessages = false,
                    readOnly = false,
                    parseMarkdown = { document },
                )
            }
        }
        composeRule.waitForIdle()
    }

    /** Starts reading the row's message aloud as this conversation's session, then waits for its first utterance. */
    private fun startReadingAloud(
        surface: SwipeTestSurface,
        document: MarkdownDocumentFfi,
    ) {
        val started =
            runBlocking {
                val entry =
                    projectTtsSpeakableEntry(
                        message = surface.item.record,
                        editedText = null,
                        senderDisplayName = "Sender",
                        parseMarkdown = { document },
                    )
                surface.appState.speakAloudAutoRead(
                    SWIPE_TEST_GROUP_ID,
                    listOfNotNull(entry),
                    Locale.US,
                    backgroundPreparation = true,
                )
            }
        assertTrue("read-aloud did not start", started)
        composeRule.waitUntil(WAIT_MILLIS) {
            shadowOf(Looper.getMainLooper()).idle()
            engine.spoken.isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    /** The custom action labels the production row offers. */
    private fun productionRowActions(): List<String> =
        composeRule
            .onNodeWithTag(messageBubbleRowTestTag(SWIPE_TEST_MESSAGE_ID), useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.CustomActions]
            .map { it.label }

    /** The message body as one plain paragraph. */
    private fun plainDocument(text: String = SWIPE_TEST_MESSAGE_BODY) =
        MarkdownDocumentFfi(
            truncated = false,
            blankLinesBefore = byteArrayOf(),
            blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text)))),
        )

    /** The message body as a sentence that links to [LINK], then a second paragraph. */
    private fun linkDocument() =
        MarkdownDocumentFfi(
            truncated = false,
            blankLinesBefore = byteArrayOf(),
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("$SWIPE_TEST_MESSAGE_BODY "),
                            MarkdownInlineFfi.Link(
                                LINK,
                                null,
                                listOf(MarkdownInlineFfi.Text("docs")),
                                MarkdownLinkDestinationKindFfi.WEB,
                            ),
                        ),
                    ),
                    MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("A second paragraph."))),
                ),
        )

    private fun string(resId: Int): String = context.getString(resId)

    /** Forwards each action keyed by its own label, as a renderer does for actions that are not links. */
    private fun List<CustomAccessibilityAction>.keyedByLabel() = map { ForwardedTextAction(it, it.label) }

    /** A merged row shaped like a message bubble: sender, quote, body text and edited label. */
    private fun setMergedRow(
        registry: MessageRowTextActions,
        bodyShown: MutableState<Boolean>,
        onSpeak: () -> Unit,
        onOpenProfile: () -> Unit,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(LocalMessageRowTextActions provides registry) {
                Column(
                    Modifier.testTag(ROW).semantics(mergeDescendants = true) {
                        customActions =
                            messageRowCustomActions(
                                listOf(MessageRowAction("Open profile", true, onOpenProfile)),
                                registry.forwarded,
                                leading = emptySet(),
                            )
                    },
                ) {
                    Text(
                        "Alice",
                        Modifier
                            .messageRowChrome(rowOwnsSemantics = true, label = "Alice")
                            .clickable(onClick = onOpenProfile),
                    )
                    Box(
                        Modifier
                            .size(24.dp)
                            .messageRowChrome(rowOwnsSemantics = true, label = "Replying to Bob: lunch?")
                            .clickable {},
                    )
                    if (bodyShown.value) {
                        ForwardTextActionsToMessageRow(
                            listOf(
                                CustomAccessibilityAction("Read aloud from here") {
                                    onSpeak()
                                    true
                                },
                            ),
                        )
                        Text("Sure, noon works")
                    }
                    Text("Edited", Modifier.editedLabelTarget("Edited") {})
                }
            }
        }
    }

    private companion object {
        const val ROW = "row"
        const val WAIT_MILLIS = 5_000L
        const val REACTION_PILL_TAG = "conversation.reaction.pill"
        const val EDITED_BODY = "Edited body."
        const val LINK = "https://example.com/docs"
        const val UI = "src/main/java/dev/ipf/whitenoise/android/ui"
        const val CONVERSATION = "$UI/conversation"
        const val MESSAGES = "$CONVERSATION/messages"
    }
}
