package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.chats.ChatListRow
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedTextMessagePreview
import dev.ipf.whitenoise.android.ui.conversation.messages.focusedMessagePreviewText
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.replies.ReplyPreviewCard
import dev.ipf.whitenoise.android.ui.group.MEMBER_HEX
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPROFILE
import dev.ipf.whitenoise.android.ui.group.MEMBER_NPUB
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercises the actual Markdown composable's first-frame hydration subscription and profile tap. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ProfileReferenceComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A styled profile in the first block must not add a paragraph beyond the two authored separators. */
    @Test fun focusedProfilePreviewDoesNotInsertAnExtraVisualLine() {
        val reference =
            MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE))
        val document =
            MarkdownDocumentFfi(
                listOf(
                    MarkdownBlockFfi.Paragraph(listOf(reference)),
                    MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("second"))),
                ),
                false,
                byteArrayOf(),
            )
        val preview = focusedMessagePreviewText("", document, mentionDisplayName = { "Alice" })
        composeRule.setContent { WhiteNoiseTheme { Text(preview, modifier = Modifier.width(300.dp)) } }
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText("@Alice\n\nsecond").performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            it(layouts)
        }
        assertEquals(3, layouts.single().lineCount)
    }

    /** A received profile URI refreshes its name in place while retaining its canonical destination. */
    @Test fun receivedProfileUriRefreshesAndOpensTheSameProfile() {
        var name by mutableStateOf<String?>(null)
        var tapped: String? = null
        val document =
            MarkdownDocumentFfi(
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.NostrUri(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE),
                            ),
                        ),
                    ),
                ),
                false,
                byteArrayOf(),
            )
        composeRule.setUiOtherContent {
            MarkdownMessageBody(document = document, mentionDisplayName = { name }, onNostrProfileTap = { tapped = it })
        }
        composeRule.onNodeWithText("@" + shortenedBech32(MEMBER_NPROFILE)).assertIsDisplayed()
        composeRule.runOnIdle { name = "Alice" }
        composeRule.onNodeWithText("@Alice").assertIsDisplayed()
        composeRule.onNodeWithText("@Alice").performTouchInput { click() }
        composeRule.runOnIdle { assertEquals(MEMBER_NPROFILE, tapped) }
        composeRule.runOnIdle { name = "Alicia" }
        composeRule.onNodeWithText("@Alicia").assertIsDisplayed()
        composeRule.onNodeWithText("@Alice").assertDoesNotExist()
    }

    /** Shortcode mentions draw bundled artwork, reject adversarial received emoji, and route taps on the artwork. */
    @Test fun emojiMentionRendersBundledArtworkBlocksAdversarialReceivedEmojiAndRoutesTaps() {
        val tapped = mutableListOf<String>()
        val document =
            MarkdownDocumentFfi(
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.NostrMention(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB),
                            ),
                            MarkdownInlineFfi.Text(" "),
                            MarkdownInlineFfi.NostrUri(
                                MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, MEMBER_NPROFILE),
                            ),
                            MarkdownInlineFfi.Text(" :remote:"),
                        ),
                    ),
                ),
                false,
                byteArrayOf(),
            )
        val adversarialArt = EmojiArt.Bundled(R.drawable.ic_image)
        val received =
            ReceivedEmoji(
                art = mapOf(":remote:" to adversarialArt, identityEmojiInlineId(":remote:") to adversarialArt),
                attachmentIndexes = emptySet(),
            )
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalReceivedEmoji provides received) {
                MarkdownMessageBody(
                    document = document,
                    mentionDisplayName = { if (it == MEMBER_NPUB) ":marmot:" else ":remote:" },
                    onNostrProfileTap = { tapped += it },
                )
            }
        }
        val textNode = composeRule.onNodeWithText("@:marmot: @:remote: :remote:")
        val layouts = mutableListOf<TextLayoutResult>()
        textNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val placeholders = layouts.single().placeholderRects.filterNotNull()
        assertEquals("Only bundled @:marmot: and prose :remote: draw artwork", 2, placeholders.size)
        val mentionArtRect = placeholders.first()
        textNode.performTouchInput { click(mentionArtRect.center) }
        textNode.performTouchInput {
            click(Offset(mentionArtRect.left + mentionArtRect.width * 0.75f, mentionArtRect.center.y))
        }
        composeRule.runOnIdle { assertEquals(listOf(MEMBER_NPUB, MEMBER_NPUB), tapped) }
    }

    /** Reply and focused previews render bundled mention artwork while blocking quoted/message received emoji. */
    @Test fun replyAndFocusedPreviewsIsolateMentionArtworkFromReceivedEmoji() {
        val art = EmojiArt.Bundled(R.drawable.ic_image)
        val received = ReceivedEmoji(mapOf(":remote:" to art, identityEmojiInlineId(":remote:") to art), emptySet())
        val mention = MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, MEMBER_NPUB))
        val doc =
            MarkdownDocumentFfi(
                listOf(MarkdownBlockFfi.Paragraph(listOf(mention, MarkdownInlineFfi.Text(" :remote:")))),
                false,
                byteArrayOf(),
            )
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalReceivedEmoji provides received) {
                Column(Modifier.width(320.dp)) {
                    ReplyPreviewCard(
                        senderTitle = "Alice",
                        isOwn = false,
                        body = "@$MEMBER_NPUB :remote:",
                        mediaKind = dev.ipf.whitenoise.android.core.ReplyMediaKind.None,
                        onClick = null,
                        onDismiss = null,
                        receivedEmoji = received,
                        mentionDisplayName = { ":marmot: :remote:" },
                    )
                    FocusedTextMessagePreview(
                        presentation = messageBubblePresentation(deleted = false, mine = false),
                        mine = false,
                        text = "",
                        document = doc,
                        time = "12:00",
                        status = MessageStatus.Received,
                        showStatus = false,
                        mentionDisplayName = { ":marmot: :remote:" },
                    )
                }
            }
        }
        val replyLayouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNode(hasText("@:marmot: :remote: :remote:") and !hasTestTag("message-actions-excerpt"))
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(replyLayouts) }
        val replyRects = replyLayouts.single().placeholderRects
        assertEquals(2, replyRects.filterNotNull().size)

        val focusedLayouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithTag("message-actions-excerpt")
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(focusedLayouts) }
        val focusedRects = focusedLayouts.single().placeholderRects
        assertEquals(2, focusedRects.filterNotNull().size)
    }

    /** Real bubble and ChatListRow preview share the viewing account's private nickname and update live on edits. */
    @Test fun sentMentionBubbleAndChatRowPreviewSharePrivateNicknameAndRefresh() {
        val primaryRef = "primary"
        val appState = mentionComposeAppState(primaryRef)
        val doc = mentionDocument(MEMBER_NPUB)
        val row =
            chatListItemFromProjection(
                row = notificationChatListRow().copy(title = "Release group"),
                activeAccountIdHex = "11".repeat(32),
                previewTokens = doc,
            )
        var tapped: String? = null
        try {
            composeRule.setUiOtherContent {
                Column(Modifier.width(320.dp)) {
                    MarkdownMessageBody(
                        document = doc,
                        mentionDisplayName = appState::mentionDisplayName,
                        onNostrProfileTap = { tapped = it },
                    )
                    ChatListRow(
                        item = row,
                        appState = appState,
                        accountRef = primaryRef,
                        isMuted = false,
                        selectionMode = false,
                        selected = false,
                        onOpen = {},
                        onOpenProfile = {},
                        onOpenActions = {},
                        onDragSelectionStart = {},
                        onDragSelection = { false },
                        onDragSelectionEnd = {},
                        onDragSelectionCancel = {},
                        rangeDragActive = false,
                        onToggleSelection = {},
                    )
                }
            }
            val fallback = "@${shortenedBech32(MEMBER_NPUB)} check this"
            assertEquals(2, composeRule.onAllNodesWithText(fallback).fetchSemanticsNodes().size)

            composeRule.runOnIdle { appState.setContactNickname(MEMBER_HEX, "Build agent") }
            assertEquals(2, composeRule.onAllNodesWithText("@Build agent check this").fetchSemanticsNodes().size)
            composeRule
                .onAllNodesWithText("@Build agent check this")[0]
                .performTouchInput { click(Offset(20f, centerY)) }
            composeRule.runOnIdle { assertEquals(MEMBER_NPUB, tapped) }

            composeRule.runOnIdle { appState.setContactNickname(MEMBER_HEX, "CI bot") }
            assertEquals(2, composeRule.onAllNodesWithText("@CI bot check this").fetchSemanticsNodes().size)

            composeRule.runOnIdle { appState.setContactNickname(MEMBER_HEX, "") }
            assertEquals(2, composeRule.onAllNodesWithText(fallback).fetchSemanticsNodes().size)
        } finally {
            appState.setContactNickname(MEMBER_HEX, "")
        }
    }

    private fun mentionComposeAppState(primaryRef: String): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { bech32 -> MEMBER_HEX.takeIf { bech32 == MEMBER_NPUB } },
            accounts = listOf(stateBAccount(primaryRef, "11".repeat(32))),
            activeAccountRef = primaryRef,
            profileReader = { null },
            profileDisplayNameReader = { null },
        )
    }

    private fun mentionDocument(bech32: String): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, bech32)),
                            MarkdownInlineFfi.Text(" check this"),
                        ),
                    ),
                ),
            truncated = false,
            blankLinesBefore = byteArrayOf(),
        )
}
