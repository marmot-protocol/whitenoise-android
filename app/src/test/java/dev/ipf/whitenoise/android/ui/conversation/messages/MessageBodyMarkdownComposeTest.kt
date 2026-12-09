package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageBodyMarkdownComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun missingConfirmedTokensAreParsedForTheDisplayedBody() {
        val raw = "# Release notes\n**Important** details"
        val parsed =
            document(
                MarkdownBlockFfi.Heading(1u, listOf(MarkdownInlineFfi.Text("Release notes"))),
                MarkdownBlockFfi.Paragraph(
                    listOf(
                        MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("Important"))),
                        MarkdownInlineFfi.Text(" details"),
                    ),
                ),
            )
        composeRule.setContent {
            val resolved =
                rememberMessageMarkdownDocumentForDisplayedBody(
                    messageIdHex = "confirmed-id",
                    bodyText = raw,
                    recordPlaintext = raw,
                    storedDocument = emptyDocument(),
                    overrideDocument = null,
                    deleted = false,
                    persistedFailure = false,
                    fallbackParsingEnabled = true,
                    parseMarkdown = { parsed },
                )
            WhiteNoiseTheme {
                if (resolved == null) Text(raw) else MarkdownMessageBody(document = resolved)
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Release notes").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Release notes").assertIsDisplayed()
        composeRule.onNodeWithText("Important details").assertIsDisplayed()
        composeRule.onNodeWithText(raw).assertDoesNotExist()
    }

    /** A partial AST never conceals the tail of the retained message body. */
    @Test
    fun truncatedTokensKeepTheCompleteSourceVisible() {
        val raw = "**Prefix**\nTail omitted by the parser"
        val partial =
            document(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Prefix")))).copy(truncated = true)
        composeRule.setContent {
            val resolved =
                rememberMessageMarkdownDocumentForDisplayedBody(
                    messageIdHex = "capped-id",
                    bodyText = raw,
                    recordPlaintext = raw,
                    storedDocument = partial,
                    overrideDocument = null,
                    deleted = false,
                    persistedFailure = false,
                    fallbackParsingEnabled = true,
                    parseMarkdown = { error("The same input already hit the MDK parser cap") },
                )
            WhiteNoiseTheme {
                if (resolved == null) Text(raw) else MarkdownMessageBody(document = resolved)
            }
        }
        composeRule.onNodeWithText(raw).assertIsDisplayed()
        composeRule.onNodeWithText("Prefix").assertDoesNotExist()
    }

    @Test
    fun nonMarkdownMessageKindsKeepTheSafePlainTextFallback() {
        val raw = "**literal system text**"
        var parseCalls = 0
        composeRule.setContent {
            val resolved =
                rememberMessageMarkdownDocumentForDisplayedBody(
                    messageIdHex = "system-id",
                    bodyText = raw,
                    recordPlaintext = raw,
                    storedDocument = emptyDocument(),
                    overrideDocument = null,
                    deleted = false,
                    persistedFailure = false,
                    fallbackParsingEnabled = false,
                    parseMarkdown = {
                        parseCalls += 1
                        document(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("literal system text"))))
                    },
                )
            WhiteNoiseTheme {
                if (resolved == null) Text(raw) else MarkdownMessageBody(document = resolved)
            }
        }
        composeRule.onNodeWithText(raw).assertIsDisplayed()
        composeRule.runOnIdle { org.junit.Assert.assertEquals(0, parseCalls) }
    }

    private fun document(vararg blocks: MarkdownBlockFfi) =
        MarkdownDocumentFfi(
            truncated = false,
            blocks = blocks.toList(),
            blankLinesBefore = byteArrayOf(),
        )

    private fun emptyDocument() = document()

    @Test
    fun revealedRowSurvivesEvictionAndRestorationButRejectsAChangedSourceOrSession() {
        val restoration = StateRestorationTester(composeRule)
        val mounted = mutableStateOf(true)
        val active = mutableStateOf(false)
        val source = mutableStateOf("First sentence. Later sentence.")
        val session = mutableStateOf<Long?>(0L)
        var expanded = false
        restoration.setContent {
            val holder = rememberSaveableStateHolder()
            if (mounted.value) {
                holder.SaveableStateProvider("message") {
                    expanded = rememberTtsMessageBodyExpanded("message", source.value, session.value, active.value)
                }
            }
        }
        composeRule.runOnIdle { assertFalse(expanded) }
        composeRule.runOnIdle { active.value = true }
        composeRule.runOnIdle { assertTrue(expanded) }
        composeRule.runOnIdle { active.value = false }
        composeRule.runOnIdle { mounted.value = false }
        composeRule.runOnIdle { mounted.value = true }
        composeRule.runOnIdle { assertTrue(expanded) }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle { assertTrue(expanded) }
        composeRule.runOnIdle { session.value = null }
        composeRule.runOnIdle { assertTrue(expanded) }
        composeRule.runOnIdle { session.value = 1L }
        composeRule.runOnIdle { assertFalse(expanded) }
        composeRule.runOnIdle { active.value = true }
        composeRule.runOnIdle { assertTrue(expanded) }
        composeRule.runOnIdle {
            active.value = false
            source.value = "Edited source."
        }
        composeRule.runOnIdle { assertFalse(expanded) }
    }
}
