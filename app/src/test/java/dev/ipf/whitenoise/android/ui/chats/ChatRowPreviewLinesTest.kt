package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListDraftPreviewFfi
import dev.ipf.marmotkit.SelectedChatPreviewFfi
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The chat row's preview is one line, and the row is 72 dp because of it. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatRowPreviewLinesTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The row renders a neutral placeholder while unresolved, never `@npub1`, then updates when the name arrives. */
    @Test fun draftMentionRefreshesWhenTheProfileArrives() {
        val state = ChatRowPortFixtures.draftMentionState(context)
        val draft = "Hi @${ChatRowPortFixtures.DRAFT_MENTION_NPUB}!"
        val item =
            ChatRowPortFixtures.item().copy(
                selectedPreview = SelectedChatPreviewFfi.Draft(ChatListDraftPreviewFfi(draft, false, 0uL, null)),
            )
        composeRule.setUiOtherContent { ChatRow(item, state, onClick = {}, onOpenProfile = {}) }

        composeRule.waitUntil(5_000) { hasRenderedPreview("Draft: Hi @\u2026!") }
        composeRule.onNodeWithText("Draft: Hi @npub1", substring = true).assertDoesNotExist()
        composeRule.runOnIdle {
            state.profiles.applyAccountSwitchProfileSeed(
                AccountSwitchProfileSeed(ChatRowPortFixtures.DRAFT_MENTION_ACCOUNT_HEX, null, "Morgan", null),
            )
        }
        composeRule.waitUntil(5_000) { hasRenderedPreview("Draft: Hi @Morgan!") }
        composeRule.onNodeWithText("Draft: Hi @Morgan!").assertExists()
    }

    /** Account rebinding changes only the visible name, while opening the row returns the canonical draft. */
    @Test fun draftPreviewUsesTheBoundAccountAndKeepsTheReopenedDraft() {
        val otherAccount = UiOtherFixtures.account("other-row-owner", "b".repeat(64))
        val state = ChatRowPortFixtures.draftMentionState(context, otherAccount)
        val contact = ChatRowPortFixtures.DRAFT_MENTION_ACCOUNT_HEX
        val item = ChatRowPortFixtures.item()
        val group = item.group.groupIdHex
        val draft = "Hi @${ChatRowPortFixtures.DRAFT_MENTION_NPUB}!"
        val fields = TextFieldValue(draft)
        state.setDraft(ChatRowPortFixtures.ACCOUNT_REF, group, fields)
        state.setDraft(otherAccount.label, group, fields)
        state.setContactNickname(contact, "Mo")
        state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(contact, null, "Morgan", null))

        val account = mutableStateOf(ChatRowPortFixtures.ACCOUNT_REF)
        var reopened: TextFieldValue? = null
        composeRule.setUiOtherContent {
            ChatRow(
                item = item,
                appState = state,
                accountRef = account.value,
                onClick = { reopened = state.draftSnapshotFor(account.value, group)?.textFieldValue },
                onOpenProfile = {},
            )
        }
        composeRule.waitUntil(5_000) { hasRenderedPreview("Draft: Hi @Mo!") }
        composeRule.onNodeWithText(ChatRowPortFixtures.TITLE).performClick()
        assertEquals(fields, reopened)

        composeRule.runOnIdle { account.value = otherAccount.label }
        composeRule.waitUntil(5_000) { hasRenderedPreview("Draft: Hi @Morgan!") }
        composeRule.onNodeWithText("Draft: Hi @Mo!").assertDoesNotExist()
    }

    /** A non-word-boundary `@npub1` string stays verbatim on the very first frame without placeholder flicker. */
    @Test fun nonWordBoundaryAtNpubInDraftRendersVerbatim() {
        val state = ChatRowPortFixtures.draftMentionState(context)
        val draft = "email@npub1qqqq"
        val item =
            ChatRowPortFixtures.item().copy(
                selectedPreview = SelectedChatPreviewFfi.Draft(ChatListDraftPreviewFfi(draft, false, 0uL, null)),
            )
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.setUiOtherContent { ChatRow(item, state, onClick = {}, onOpenProfile = {}) }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onNodeWithText("Draft: email@npub1qqqq").assertExists()
            composeRule.onNodeWithText("Draft: email@npub1\u2026").assertDoesNotExist()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    private fun hasRenderedPreview(expected: String): Boolean {
        val nodes = composeRule.onAllNodes(hasText(expected))
        return nodes.fetchSemanticsNodes().isNotEmpty()
    }

    /** A preview far longer than the row is ellipsised on one line rather than wrapping onto a second. */
    @Test fun aLongPreviewStaysOnOneLine() {
        render(LONG_PREVIEW)
        val results = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(LONG_PREVIEW.take(24), substring = true)
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsActions.GetTextLayoutResult)
            ?.action
            ?.invoke(results)
        assertTrue("no text layout was reported for the preview", results.isNotEmpty())
        results.forEach { assertEquals("the preview must stay on one line", 1, it.lineCount) }
    }

    /**
     * The row is no taller than Material's list-item floor of 88 dp, and a one-line preview no longer
     * pushes it past that.
     *
     * The prototype's row is 68-72 dp, and the pre-port list reached it with a plain Row carrying
     * `heightIn(min = 72.dp)`. The port moved the row onto `ListItem`, whose own minimum is what sets the
     * height now — `ChatRowMinimumHeight` bounds the text column inside it, not the row. Reaching 72 dp
     * means taking the row off `ListItem`, which is more than #2599 scopes.
     */
    @Test fun oneLinePreviewDoesNotPushTheRowPastTheListItemFloor() {
        render(LONG_PREVIEW)
        val bounds = composeRule.onRoot().getUnclippedBoundsInRoot()
        val rowHeight = bounds.bottom.value - bounds.top.value
        assertTrue("the row grew to $rowHeight dp, past the list-item floor", rowHeight <= 88f)
    }

    private fun render(preview: String) {
        val state = ChatRowPortFixtures.state(context)
        composeRule.setUiOtherContent {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Box(Modifier.width(360.dp)) {
                    ChatRow(
                        item = ChatRowPortFixtures.item(preview = preview),
                        appState = state,
                        onClick = {},
                        onOpenProfile = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val LONG_PREVIEW =
            "A local message preview long enough to span two lines at the narrow screen width used here"
    }
}
