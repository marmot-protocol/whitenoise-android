package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.PollOptionResultFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.whitenoise.android.state.POLL_FIVE_MINUTES_SECONDS
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class PollScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    /** The open card keeps the tally and both available actions together at normal text size. */
    @Test fun openPollLight() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(Modifier.width(360.dp).testTag("poll-card")) {
                    PollVotingCard(
                        poll(),
                        "account" to "received-poll",
                        canVote = true,
                        submitVote = { _, _ -> },
                        onViewVotes = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("poll-card").captureRoboImage("src/test/snapshots/poll_card_open_light.png")
    }

    /** An RTL closed poll keeps its tally readable without active voting controls. */
    @Test fun closedPollDarkRtl() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(Modifier.width(360.dp).testTag("poll-card")) {
                        PollCard(poll().copy(open = false), canVote = false, onVote = {})
                    }
                }
            }
        }
        composeRule.onNodeWithTag("poll-card").captureRoboImage("src/test/snapshots/poll_card_closed_dark_rtl.png")
    }

    /** A selected received poll stays clearly outlined against the AMOLED black surface. */
    @Test fun selectedPollAmoled() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Surface(Modifier.width(360.dp).testTag("poll-card")) {
                    PollCard(poll(), canVote = true, onVote = {})
                }
            }
        }
        composeRule.onNodeWithTag("poll-card").captureRoboImage("src/test/snapshots/poll_card_selected_amoled.png")
    }

    /** A voter can read the withdrawal action on a narrow dark card at double font scale in RTL. */
    @Test
    fun withdrawVoteDarkRtlLargeFont() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, 2f),
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                ) {
                    Surface(Modifier.width(320.dp).testTag("poll-card")) {
                        PollVotingCard(
                            poll(),
                            "account" to "received-poll",
                            canVote = true,
                            submitVote = { _, _ -> },
                            onViewVotes = {},
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithText("Withdraw vote").assertIsDisplayed()
        composeRule.onNodeWithTag("poll-card").captureRoboImage("src/test/snapshots/poll_card_withdraw_dark_rtl.png")
    }

    /** The disabled withdrawal action remains visible with its spinner while the vote clears. */
    @Test fun pendingWithdrawalAmoled() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Surface(Modifier.width(360.dp).testTag("poll-card")) {
                    val projection = poll()
                    PollCard(
                        optimisticPollProjection(projection, emptyList()),
                        canVote = false,
                        onVote = {},
                        onViewVotes = {},
                        onWithdraw = {},
                        pendingOptions = projection.localSelection.toSet(),
                        withdrawalPending = true,
                    )
                }
            }
        }
        composeRule.onNodeWithTag("poll-card").captureRoboImage("src/test/snapshots/poll_card_pending_amoled.png")
    }

    /** Failed votes keep an inline explanation and allow tapping an option to try again. */
    @Test fun failedPollAmoled() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Surface(Modifier.width(360.dp).testTag("poll-card")) {
                    PollCard(
                        poll().copy(localSelection = emptyList()),
                        canVote = true,
                        onVote = {},
                        status = PollVoteStatus.FAILED,
                    )
                }
            }
        }
        composeRule.onNodeWithTag("poll-card").captureRoboImage("src/test/snapshots/poll_card_failed_amoled.png")
    }

    /** An ambiguous native completion must not look like a confirmed publication. */
    @Test fun unconfirmedPollAmoled() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Surface(Modifier.width(360.dp).testTag("poll-card")) {
                    PollCard(poll(), canVote = true, onVote = {}, status = PollVoteStatus.UNCONFIRMED)
                }
            }
        }
        composeRule.onNodeWithTag("poll-card").captureRoboImage("src/test/snapshots/poll_card_unconfirmed_amoled.png")
    }

    /** The group composer offers question, options and choice type before publishing. */
    @Test fun createFormLight() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(Modifier.width(320.dp).testTag("poll-create-form")) {
                    PollCreateForm(
                        question = TextFieldState("Where should we meet?"),
                        options = listOf("Coffee shop", "Library").map { TextFieldState(it) },
                        multiple = false,
                        deadlineSelection = PollDeadlineSelection(presetSeconds = POLL_FIVE_MINUTES_SECONDS),
                        enabled = true,
                        onRemoveOption = {},
                        onAddOption = {},
                        onMultipleChange = {},
                        onDeadlineChange = {},
                    )
                }
            }
        }
        val form = composeRule.onNodeWithTag("poll.create.form").fetchSemanticsNode()
        assertTrue(form.boundsInRoot.height > 400f)
        assertEquals(0f, form.config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
        composeRule.onNodeWithTag("poll-create-form").captureRoboImage("src/test/snapshots/poll_create_form_light.png")
    }

    /** Uses the available tall-window height for poll creation. */
    @Test
    @Config(qualifiers = "en-w360dp-h1000dp-mdpi")
    fun tallCreateDialogUsesAvailableHeight() {
        composeRule.setContent {
            WhiteNoiseTheme { PollCreateDialog({}, { _, _, _, _, _ -> }) }
        }
        val form = composeRule.onNodeWithTag("poll.create.form").fetchSemanticsNode()
        assertTrue(form.boundsInRoot.height > 400f)
        assertEquals(0f, form.config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/poll_create_dialog_tall_light.png")
    }

    /** Keeps poll actions visible while a compact window scrolls its fields. */
    @Test
    @Config(qualifiers = "en-w360dp-h320dp-mdpi")
    fun compactCreateDialogScrollsWithVisibleActions() {
        composeRule.setContent {
            WhiteNoiseTheme { PollCreateDialog({}, { _, _, _, _, _ -> }) }
        }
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
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(fontScale = if (largeRtl) 2f else 1f) {
                    PollCreateDialog(
                        onDismiss = { dismissed = true },
                        onSubmit = { _, _, _, _, _ -> error("No poll should be posted") },
                        viewportInsets = WindowInsets(bottom = 300.dp),
                    )
                }
            }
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
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(Modifier.width(320.dp).testTag("poll-create-form")) {
                    PollCreateForm(
                        question = TextFieldState("Where should we meet?"),
                        options = listOf("Cafe", "café").map { TextFieldState(it) },
                        multiple = false,
                        deadlineSelection = PollDeadlineSelection(),
                        enabled = true,
                        issue = PollDraftIssue.DUPLICATE_OPTION,
                        onRemoveOption = {},
                        onAddOption = {},
                        onMultipleChange = {},
                        onDeadlineChange = {},
                    )
                }
            }
        }
        composeRule
            .onNodeWithTag("poll-create-form")
            .captureRoboImage("src/test/snapshots/poll_create_form_duplicate_error.png")
    }

    /** Large text and RTL keep both choice controls reachable on a narrow window. */
    @Test fun createFormLargeRtl() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    LocalDensity provides Density(1f, 2f),
                ) {
                    Surface(Modifier.width(320.dp).testTag("poll-create-form")) {
                        PollCreateForm(
                            question = TextFieldState("Where should we meet?"),
                            options = listOf("Coffee shop", "Library").map { TextFieldState(it) },
                            multiple = true,
                            deadlineSelection = PollDeadlineSelection(),
                            enabled = true,
                            onRemoveOption = {},
                            onAddOption = {},
                            onMultipleChange = {},
                            onDeadlineChange = {},
                        )
                    }
                }
            }
        }
        composeRule
            .onNodeWithTag("poll-create-form")
            .captureRoboImage("src/test/snapshots/poll_create_form_large_rtl.png")
        composeRule.onNodeWithText("30 days").performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithTag("poll-create-form")
            .captureRoboImage("src/test/snapshots/poll_create_form_large_rtl_choices.png")
    }

    /** A custom duration and normalized preview remain readable in the compact dialog. */
    @Test fun createFormCustomTime() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(Modifier.width(320.dp).testTag("poll-create-form")) {
                    PollCreateForm(
                        question = TextFieldState("Where should we meet?"),
                        options = listOf("Coffee shop", "Library").map { TextFieldState(it) },
                        multiple = false,
                        deadlineSelection =
                            PollDeadlineSelection(
                                customSelected = true,
                                customValue = "25",
                                customUnit = PollDurationUnit.HOURS,
                            ),
                        enabled = true,
                        onRemoveOption = {},
                        onAddOption = {},
                        onMultipleChange = {},
                        onDeadlineChange = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("Use previous deadline").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("poll-create-form").captureRoboImage("src/test/snapshots/poll_create_custom_time.png")
    }

    /** Invalid custom input shows inline feedback without hiding the unit choice. */
    @Test fun createFormCustomTimeErrorAmoledLargeRtl() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    LocalDensity provides Density(1f, 2f),
                ) {
                    Surface(Modifier.width(320.dp).testTag("poll-create-form")) {
                        PollCreateForm(
                            question = TextFieldState("Where should we meet?"),
                            options = listOf("Coffee shop", "Library").map { TextFieldState(it) },
                            multiple = false,
                            deadlineSelection =
                                PollDeadlineSelection(
                                    customSelected = true,
                                    customValue = "31",
                                    customUnit = PollDurationUnit.DAYS,
                                ),
                            enabled = true,
                            deadlineIssue = PollDeadlineIssue.TOO_LONG,
                            onRemoveOption = {},
                            onAddOption = {},
                            onMultipleChange = {},
                            onDeadlineChange = {},
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithText("Use previous deadline").performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithTag("poll-create-form")
            .captureRoboImage("src/test/snapshots/poll_create_custom_time_error_amoled_large_rtl.png")
    }

    /** Shared native projection fixture with two options and a selected vote. */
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
}
