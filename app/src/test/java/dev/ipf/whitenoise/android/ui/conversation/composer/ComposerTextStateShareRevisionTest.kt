package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerTextStateShareRevisionTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Reentering the edit must preserve both immediate keystrokes and the original draft selection. */
    @Test
    fun tapPrefillsBeforeCompositionAndFallbackPreservesTypingAndOriginalDraft() {
        val original = TextFieldValue("old draft", TextRange(1, 4))
        val state = ComposerTextState(original)
        state.beginEdit("one", "first")
        assertEquals(TextFieldValue("first", TextRange(5)), state.valueState.value)
        val edited = TextFieldValue("first!", TextRange(6))
        state.updateValueFromUser(edited)
        state.beginEdit("one", "first")
        assertEquals(edited, state.valueState.value)
        state.beginEdit("two", "other")
        assertEquals(TextFieldValue("other", TextRange(5)), state.valueState.value)
        state.finishEdit()
        assertEquals(original, state.valueState.value)
        assertEquals(null, state.editOwnerId)
    }

    @Test
    fun externalShareRevisionRehydratesMountedComposerFromMergedDraft() {
        var persistedDraft by mutableStateOf(TextFieldValue("existing", TextRange(8)))
        var externalShareRevision by mutableIntStateOf(0)
        lateinit var composerState: ComposerTextState

        composeRule.setContent {
            composerState =
                rememberComposerTextState(
                    draftKey = "group-1",
                    initialDraft = persistedDraft,
                    externalRevision = externalShareRevision,
                )
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            composerState.valueState.value = TextFieldValue("existing", TextRange(3))
            persistedDraft = TextFieldValue("existing\nshared", TextRange(15))
            externalShareRevision += 1
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertEquals(
                TextFieldValue("existing\nshared", TextRange(15)),
                composerState.valueState.value,
            )
        }
    }

    @Test
    fun inboundShareRevisionWaitsForEditCompletionBeforeRehydratingComposerText() {
        var persistedDraft by mutableStateOf(TextFieldValue("existing", TextRange(8)))
        var externalShareRevision by mutableIntStateOf(0)
        var editingMessageId by mutableStateOf<String?>("msg-edit-1")
        lateinit var composerState: ComposerTextState

        composeRule.setContent {
            val appliedShareRevision =
                rememberComposerShareRevision(
                    externalRevision = externalShareRevision,
                    editingMessageId = { editingMessageId },
                )
            composerState =
                rememberComposerTextState(
                    draftKey = "group-1",
                    initialDraft = persistedDraft,
                    externalRevision = appliedShareRevision,
                )
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            persistedDraft = TextFieldValue("shared inbound", TextRange(15))
            externalShareRevision += 1
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertEquals("msg-edit-1", editingMessageId)
            assertEquals(
                TextFieldValue("existing", TextRange(8)),
                composerState.valueState.value,
            )
            editingMessageId = null
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertEquals(
                TextFieldValue("shared inbound", TextRange(15)),
                composerState.valueState.value,
            )
        }
    }

    @Test
    fun independentExternalRevisionsCannotAliasWhenTheirSumMatches() {
        var persistedDraft by mutableStateOf(TextFieldValue("dictated", TextRange(8)))
        var shareRevision by mutableIntStateOf(0)
        var dictationRevision by mutableIntStateOf(1)
        lateinit var composerState: ComposerTextState

        composeRule.setContent {
            composerState =
                rememberComposerTextState(
                    draftKey = "group-1",
                    initialDraft = persistedDraft,
                    externalRevision = shareRevision to dictationRevision,
                )
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            persistedDraft = TextFieldValue("shared", TextRange(6))
            shareRevision = 1
            dictationRevision = 0
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertEquals(
                TextFieldValue("shared", TextRange(6)),
                composerState.valueState.value,
            )
        }
    }

    /** Content ABA invalidates a prior token even when the visible string returns to its old value. */
    @Test
    fun acceptanceTokenTracksContentGenerationRatherThanOnlyTextEquality() {
        val state = ComposerTextState(TextFieldValue("draft", TextRange(5)))
        val token = state.acceptanceToken()

        state.updateValue(TextFieldValue("interim", TextRange(7)))
        state.updateValue(TextFieldValue("draft", TextRange(5)))

        assertFalse(state.clearAccepted(token))
        assertEquals("draft", state.valueState.value.text)
    }

    /** Selection-only changes preserve the acceptance generation because content is unchanged. */
    @Test
    fun selectionOnlyChangeDoesNotInvalidateAcceptedContent() {
        val state = ComposerTextState(TextFieldValue("draft", TextRange(5)))
        val token = state.acceptanceToken()

        state.updateValue(TextFieldValue("draft", TextRange(2)))

        assertTrue(state.clearAccepted(token))
        assertEquals("", state.valueState.value.text)
    }

    /** The send-collapse flag lives from the accepted clear until the pill applies it or the text changes. */
    @Test
    fun acceptedClearMarksTheCollapseUntilItIsAppliedOrTheTextChanges() {
        val state = ComposerTextState(TextFieldValue("three lines of draft", TextRange(20)))
        val token = state.acceptanceToken()
        assertFalse(state.collapsedBySend)

        assertTrue(state.clearAccepted(token))
        assertTrue("an accepted send that empties the field collapses it in the same frame", state.collapsedBySend)

        state.updateValue(TextFieldValue("", TextRange(0)))
        assertTrue("a selection-only change keeps the collapse", state.collapsedBySend)

        state.consumeSendCollapse()
        assertFalse(
            "once the pill has snapped, a dismiss or refocus of the empty field tweens again",
            state.collapsedBySend,
        )

        state.updateValue(TextFieldValue("n", TextRange(1)))
        assertFalse("typing never re-arms a consumed collapse", state.collapsedBySend)
    }

    @Test
    fun typingBeforeTheCollapseIsAppliedReleasesIt() {
        val state = ComposerTextState(TextFieldValue("draft", TextRange(5)))
        assertTrue(state.clearAccepted(state.acceptanceToken()))

        state.updateValue(TextFieldValue("n", TextRange(1)))
        assertFalse("typing again restores the tweened geometry", state.collapsedBySend)
    }

    /** A rejected token changes neither the text nor the collapse flag. */
    @Test
    fun rejectedAcceptanceLeavesTheCollapseFlagAlone() {
        val state = ComposerTextState(TextFieldValue("draft", TextRange(5)))
        val token = state.acceptanceToken()
        state.updateValue(TextFieldValue("draft edited", TextRange(12)))

        assertFalse(state.clearAccepted(token))
        assertFalse(state.collapsedBySend)
    }

    /** A media callback's old token cannot clear an identical new state created by external rehydration. */
    @Test
    fun mediaAcceptanceTokenCannotClearAnIdenticalReplacementState() {
        val previousState = ComposerTextState(TextFieldValue("draft", TextRange(5)))
        val transportedToken = previousState.acceptanceToken()
        val replacementState = ComposerTextState(TextFieldValue("draft", TextRange(5)))

        assertFalse(replacementState.clearAccepted(transportedToken))
        assertEquals("draft", replacementState.valueState.value.text)
    }
}
