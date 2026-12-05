package dev.ipf.whitenoise.android.ui.settings

import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.whitenoise.android.state.HistoryBackupStatus
import dev.ipf.whitenoise.android.state.HistoryBackupsState
import dev.ipf.whitenoise.android.state.RecoveryWordsSetup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Revealed and typed recovery words stay readable to TalkBack but hidden from other services and autofill. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w400dp-h800dp-mdpi")
class HistoryBackupsRecoveryWordsSemanticsTest {
    @get:Rule val compose = createComposeRule()

    private val words =
        "orbit maple canyon velvet harbor linen ember quartz tulip anchor pearl cedar".split(" ")

    private fun show(state: HistoryBackupsState): () -> View {
        lateinit var host: View
        compose.setContent {
            host = LocalView.current
            WhiteNoiseTheme { HistoryBackupsContent(state, HistoryBackupsActions(), onBack = {}) }
        }
        return { host }
    }

    @Test fun revealedWordsStayInTheSemanticsTreeUnderASensitiveHost() {
        val setup = RecoveryWordsSetup(words, listOf(2, 7))
        val host = show(HistoryBackupsState(status = HistoryBackupStatus.Off, setup = setup))
        compose.onNodeWithTag("history_backups.reveal_words").performClick()
        compose.onNodeWithText("orbit").assertExists()
        assertSensitive(host())
    }

    @Test fun restoreFieldIsAPasswordFieldUnderASensitiveHost() {
        val host = show(HistoryBackupsState(status = HistoryBackupStatus.Off))
        compose.onNodeWithTag("history_backups.list").performScrollToNode(hasTestTag("history_backups.open_restore"))
        compose.onNodeWithTag("history_backups.open_restore").performClick()
        compose.onNodeWithTag("history_backups.list").performScrollToNode(hasTestTag("history_backups.restore_words"))
        val config = compose.onNodeWithTag("history_backups.restore_words").fetchSemanticsNode().config
        assertTrue(SemanticsProperties.Password in config)
        assertSensitive(host())
    }

    @Test @Config(sdk = [33])
    fun olderVersionsOnlyOptOutOfAutofill() {
        val host = show(HistoryBackupsState(status = HistoryBackupStatus.Off))
        compose.waitForIdle()
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, host().importantForAutofill)
    }

    private fun assertSensitive(view: View) {
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, view.importantForAutofill)
        assertEquals(View.ACCESSIBILITY_DATA_SENSITIVE_YES, view.accessibilityDataSensitivity)
    }
}
