package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import dev.ipf.whitenoise.android.state.HistoryBackupAction
import dev.ipf.whitenoise.android.state.HistoryBackupStatus
import dev.ipf.whitenoise.android.state.HistoryBackupsState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Invariant gate: the Restore history button submits a current 24-word or legacy 12-word phrase exactly as typed,
 * once per tap, and stays disabled for every other word count and while another action runs. MarmotKit splits on
 * whitespace, ignores case and validates the words.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h800dp-mdpi")
class HistoryRestoreSubmissionTest {
    @get:Rule val compose = createComposeRule()

    private val submitted = mutableListOf<String>()
    private val state = mutableStateOf(HistoryBackupsState(status = HistoryBackupStatus.Off))

    @Before fun openRestoreForm() {
        compose.setContent {
            WhiteNoiseTheme {
                HistoryBackupsContent(
                    state.value,
                    HistoryBackupsActions(onRestore = { submitted += it }),
                    onBack = {},
                )
            }
        }
        list().performScrollToNode(hasTestTag("history_backups.open_restore"))
        compose.onNodeWithTag("history_backups.open_restore").performClick()
        list().performScrollToNode(hasTestTag("history_backups.restore"))
    }

    @Test fun currentAndLegacyPhrasesSubmitOnceAsTyped() {
        for (phrase in listOf(phrase(24), messyPhrase(24), phrase(12), messyPhrase(12))) {
            enter(phrase)
            restore().assertIsEnabled().performClick()
            assertEquals(listOf(phrase), submitted)
            submitted.clear()
        }
    }

    @Test fun otherWordCountsKeepRestoreDisabled() {
        restore().assertIsNotEnabled()
        for (count in listOf(1, 11, 13, 18, 23, 25)) {
            enter(messyPhrase(count))
            restore().assertIsNotEnabled()
        }
        enter(" \n\t ")
        restore().assertIsNotEnabled()
    }

    @Test fun busyFormKeepsRestoreDisabled() {
        enter(phrase(24))
        restore().assertIsEnabled()
        for (action in HistoryBackupAction.entries) {
            compose.runOnIdle { state.value = state.value.copy(running = action) }
            restore().assertIsNotEnabled()
        }
        compose.runOnIdle { state.value = state.value.copy(running = null) }
        restore().assertIsEnabled()
    }

    private fun list(): SemanticsNodeInteraction = compose.onNodeWithTag("history_backups.list")

    private fun restore(): SemanticsNodeInteraction = compose.onNodeWithTag("history_backups.restore")

    private fun enter(text: String) {
        val field = compose.onNodeWithTag("history_backups.restore_words")
        field.performTextClearance()
        field.performTextInput(text)
    }

    private fun phrase(count: Int): String = WORDS.take(count).joinToString(" ")

    /** Pasted or hand-typed entry: surrounding blanks, repeated spaces, line breaks, tabs and capitals. */
    private fun messyPhrase(count: Int): String =
        WORDS
            .take(count)
            .mapIndexed { index, word -> if (index % 5 == 0) word.uppercase() else word }
            .withIndex()
            .joinToString("", prefix = "  ", postfix = " \n") { (index, word) ->
                if (index == 0) word else SEPARATORS[index % SEPARATORS.size] + word
            }

    private companion object {
        /** Synthetic words; none is a real backup phrase. */
        val WORDS =
            (
                "orbit maple canyon velvet harbor linen ember quartz tulip anchor pearl cedar " +
                    "meadow lantern ripple saddle thunder pencil cobalt willow garnet falcon prism juniper basalt"
            ).split(" ")
        val SEPARATORS = listOf(" ", "  ", "\n", "\t", " \n ")
    }
}
