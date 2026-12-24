package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.PollOptionResultFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.whitenoise.android.state.POLL_FIVE_MINUTES_SECONDS
import dev.ipf.whitenoise.android.state.PollVoteQueue
import dev.ipf.whitenoise.android.state.PollVoteStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PollScreenshotTest : ShotsComposeTest() {
    /** The open card keeps the tally and both available actions together at normal text size. */
    @Test fun openPollLight() {
        setPollCard {
            PollVotingCard(poll(), "account" to "received-poll", canVote = true, onVote = {}, onViewVotes = {})
        }
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/poll_card_open_light.png")
    }

    /** An RTL closed poll keeps its tally readable without active voting controls. */
    @Test fun closedPollDarkRtl() {
        setPollCard(darkTheme = true, rtl = true) {
            PollCard(poll().copy(open = false), canVote = false, onVote = {})
        }
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/poll_card_closed_dark_rtl.png")
    }

    /** A selected received poll stays clearly outlined against the AMOLED black surface. */
    @Test fun selectedPollAmoled() {
        setPollCard(darkTheme = true, amoled = true) {
            PollCard(poll(), canVote = true, onVote = {})
        }
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/poll_card_selected_amoled.png")
    }

    /** A voter can read the withdrawal action on a narrow dark card at double font scale in RTL. */
    @Test fun withdrawVoteDarkRtlLargeFont() {
        setPollCard(darkTheme = true, scaledLargeRtl = true, width = 320.dp) {
            PollVotingCard(poll(), "account" to "received-poll", canVote = true, onVote = {}, onViewVotes = {})
        }
        composeRule.onNodeWithText("Withdraw vote").assertIsDisplayed()
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/poll_card_withdraw_dark_rtl.png")
    }

    /** A pending withdrawal keeps its spinner while the options remain actionable. */
    @Test fun pendingWithdrawalAmoled() {
        val projection = poll()
        val queue = PollVoteQueue()
        queue.offer(emptyList(), projection.localSelection)
        setPollCard(darkTheme = true, amoled = true) {
            PollVotingCard(
                projection,
                "account" to "received-poll",
                canVote = true,
                onVote = {},
                onViewVotes = {},
                queue = queue,
            )
        }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(350L)
        composeRule.onNodeWithText("Coffee shop").assertIsEnabled()
        composeRule.onNodeWithText("Withdraw vote").assertIsNotEnabled()
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/poll_card_pending_amoled.png")
    }

    /** Failed votes keep an inline explanation and allow tapping an option to try again. */
    @Test fun failedPollAmoled() {
        setPollCard(darkTheme = true, amoled = true) {
            PollCard(
                poll().copy(localSelection = emptyList()),
                canVote = true,
                onVote = {},
                status = PollVoteStatus.FAILED,
            )
        }
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/poll_card_failed_amoled.png")
    }

    /** An ambiguous native completion must not look like a confirmed publication. */
    @Test fun unconfirmedPollAmoled() {
        setPollCard(darkTheme = true, amoled = true) {
            PollCard(poll(), canVote = true, onVote = {}, status = PollVoteStatus.UNCONFIRMED)
        }
        composeRule.onNodeWithTag(CARD_TAG).captureRoboImage("src/test/snapshots/poll_card_unconfirmed_amoled.png")
    }

    /** The group composer offers question, options and choice type before publishing. */
    @Test fun createFormLight() {
        setCreateForm(deadlineSelection = PollDeadlineSelection(presetSeconds = POLL_FIVE_MINUTES_SECONDS))
        val form = composeRule.onNodeWithTag("poll.create.form").fetchSemanticsNode()
        assertTrue(form.boundsInRoot.height > 400f)
        assertEquals(0f, form.config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
        composeRule.onNodeWithTag(FORM_TAG).captureRoboImage("src/test/snapshots/poll_create_form_light.png")
    }

    @Test
    @Config(qualifiers = "en-w360dp-h1000dp-mdpi")
    fun tallCreateDialogUsesAvailableHeight() {
        composeRule.setFeatureShotContent { PollCreateDialog({}, { _, _, _, _, _ -> }) }
        val form = composeRule.onNodeWithTag("poll.create.form").fetchSemanticsNode()
        assertTrue(form.boundsInRoot.height > 400f)
        assertEquals(0f, form.config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/poll_create_dialog_tall_light.png")
    }

    /** Keeps poll actions visible while a compact window scrolls its fields. */
    @Test
    @Config(qualifiers = "en-w360dp-h320dp-mdpi")
    fun compactCreateDialogScrollsWithVisibleActions() {
        composeRule.setFeatureShotContent { PollCreateDialog({}, { _, _, _, _, _ -> }) }
        val form = composeRule.onNodeWithTag("poll.create.form").fetchSemanticsNode()
        assertTrue(form.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f)
        composeRule.onNodeWithText("Cancel").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/poll_create_dialog_compact_light.png")
    }

    /** The footer must stay above the keyboard, rather than merely exist behind it. */
    @Test fun keyboardCreateDialogKeepsActionsVisible() = captureKeyboardCreateDialog("light")

    @Test fun keyboardCreateDialogLargeRtl() = captureKeyboardCreateDialog("large_rtl", largeRtl = true)

    private fun captureKeyboardCreateDialog(
        name: String,
        largeRtl: Boolean = false,
    ) {
        var dismissed = false
        composeRule.setFeatureShotContent(fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
            PollCreateDialog(
                onDismiss = { dismissed = true },
                onSubmit = { _, _, _, _, _ -> error("No poll should be posted") },
                viewportInsets = WindowInsets(bottom = 300.dp),
            )
        }
        val dialogRoot = composeRule.onNode(isRoot() and hasAnyDescendant(hasText("Create poll")))
        val root = dialogRoot.fetchSemanticsNode().boundsInRoot
        val keyboardHeight = with(composeRule.density) { 300.dp.toPx() }
        assertEquals(with(composeRule.density) { 780.dp.toPx() }, root.height, 1f)
        val cancel = composeRule.onNodeWithText("Cancel").assertIsDisplayed()
        val submit = composeRule.onNodeWithText("Post poll").assertIsDisplayed()
        assertTrue(cancel.fetchSemanticsNode().boundsInRoot.bottom <= root.bottom - keyboardHeight)
        assertTrue(submit.fetchSemanticsNode().boundsInRoot.bottom <= root.bottom - keyboardHeight)
        val form = composeRule.onNodeWithTag("poll.create.form").fetchSemanticsNode()
        assertTrue(form.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f)
        dialogRoot.captureRoboImage("src/test/snapshots/poll_create_dialog_ime_$name.png")
        cancel.performClick()
        composeRule.waitForIdle()
        assertTrue(dismissed)
    }

    /** A rejected duplicate option shows the reason without hiding the form controls. */
    @Test fun createFormDuplicateOptionError() {
        setCreateForm(options = listOf("Cafe", "café"), issue = PollDraftIssue.DUPLICATE_OPTION)
        composeRule.onNodeWithTag(FORM_TAG).captureRoboImage("src/test/snapshots/poll_create_form_duplicate_error.png")
    }

    /** A private key in an option is explained beneath the options, with the draft still there to correct. */
    @Test fun createFormPrivateKeyError() {
        setCreateForm(
            options = listOf("Coffee shop", "nsec1" + "q".repeat(58)),
            issue = PollDraftIssue.OPTION_HAS_PRIVATE_KEY,
        )
        composeRule.onNodeWithTag(FORM_TAG).captureRoboImage("src/test/snapshots/poll_create_form_private_key.png")
    }

    /** Large text and RTL keep both choice controls reachable on a narrow window. */
    @Test fun createFormLargeRtl() {
        setCreateForm(darkTheme = true, scaledLargeRtl = true, multiple = true)
        composeRule.onNodeWithTag(FORM_TAG).captureRoboImage("src/test/snapshots/poll_create_form_large_rtl.png")
        composeRule.onNodeWithText("30 days").performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithTag(FORM_TAG)
            .captureRoboImage("src/test/snapshots/poll_create_form_large_rtl_choices.png")
    }

    /** A custom duration and normalized preview remain readable in the compact dialog. */
    @Test fun createFormCustomTime() {
        setCreateForm(
            deadlineSelection =
                PollDeadlineSelection(customSelected = true, customValue = "25", customUnit = PollDurationUnit.HOURS),
        )
        composeRule.onNodeWithText("Use previous deadline").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(FORM_TAG).captureRoboImage("src/test/snapshots/poll_create_custom_time.png")
    }

    /** Invalid custom input shows inline feedback without hiding the unit choice. */
    @Test fun createFormCustomTimeErrorAmoledLargeRtl() {
        setCreateForm(
            darkTheme = true,
            amoled = true,
            scaledLargeRtl = true,
            deadlineSelection =
                PollDeadlineSelection(customSelected = true, customValue = "31", customUnit = PollDurationUnit.DAYS),
            deadlineIssue = PollDeadlineIssue.TOO_LONG,
        )
        composeRule.onNodeWithText("Use previous deadline").performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithTag(FORM_TAG)
            .captureRoboImage("src/test/snapshots/poll_create_custom_time_error_amoled_large_rtl.png")
    }

    private fun setPollCard(
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean? = null,
        scaledLargeRtl: Boolean = false,
        width: Dp = 360.dp,
        tag: String = CARD_TAG,
        content: @Composable () -> Unit,
    ) {
        val surfaceModifier = Modifier.width(width).testTag(tag)
        if (scaledLargeRtl) {
            composeRule.setContent {
                ShotsScaledTheme(
                    darkTheme = darkTheme,
                    amoled = amoled,
                    fontScale = 2f,
                    layoutDirection = LayoutDirection.Rtl,
                ) {
                    Surface(surfaceModifier, content = content)
                }
            }
        } else {
            composeRule.setFeatureShotSurface(
                darkTheme = darkTheme,
                amoled = amoled,
                rtl = rtl,
                modifier = surfaceModifier,
                content = content,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun setCreateForm(
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        scaledLargeRtl: Boolean = false,
        options: List<String> = listOf("Coffee shop", "Library"),
        multiple: Boolean = false,
        deadlineSelection: PollDeadlineSelection = PollDeadlineSelection(),
        issue: PollDraftIssue? = null,
        deadlineIssue: PollDeadlineIssue? = null,
    ) {
        setPollCard(
            darkTheme = darkTheme,
            amoled = amoled,
            scaledLargeRtl = scaledLargeRtl,
            width = 320.dp,
            tag = FORM_TAG,
        ) {
            PollCreateForm(
                question = TextFieldState("Where should we meet?"),
                options = options.map(::TextFieldState),
                multiple = multiple,
                deadlineSelection = deadlineSelection,
                customDuration = TextFieldState(deadlineSelection.customValue),
                enabled = true,
                issue = issue,
                deadlineIssue = deadlineIssue,
                onRemoveOption = {},
                onAddOption = {},
                onMultipleChange = {},
                onDeadlineChange = {},
            )
        }
    }

    private fun poll() =
        PollProjectionFfi(
            question = "Where should we meet?",
            options =
                listOf(
                    PollOptionResultFfi("a", "Coffee shop", 3uL),
                    PollOptionResultFfi("b", "Library", 1uL),
                ),
            pollType = PollTypeFfi.SINGLE_CHOICE,
            participants = 4uL,
            localSelection = listOf("a"),
            creator = "creator",
            endsAt = null,
            open = true,
        )

    private companion object {
        const val CARD_TAG = "poll-card"
        const val FORM_TAG = "poll-create-form"
    }
}
