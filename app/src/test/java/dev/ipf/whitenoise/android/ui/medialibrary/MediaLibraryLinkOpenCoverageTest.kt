package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.ui.markdownSafeDisplayText
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Links tab opens only what the chat would open, and only after the chat's confirmation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MediaLibraryLinkOpenCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val launched = mutableListOf<String>()
    private lateinit var open: (String) -> Unit

    private fun setOpener() {
        composeRule.setContent {
            WhiteNoiseTheme { open = rememberLibraryLinkOpener { launched += it } }
        }
    }

    @Test
    fun linkTheChatRefusesIsNeverConfirmedOrLaunched() {
        val refused = "https://good.example@evil.example/path"
        assertNull(parsedOpenableMarkdownLink(refused))
        setOpener()
        composeRule.runOnIdle { open(refused) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Open").assertDoesNotExist()
        assertEquals(emptyList<String>(), launched)
    }

    @Test
    fun ordinaryLinkLaunchesOnlyAfterConfirmation() {
        val url = "https://example.com/page"
        setOpener()
        composeRule.runOnIdle { open(url) }
        composeRule.onNodeWithText("https://example.com").assertIsDisplayed()
        assertEquals(emptyList<String>(), launched)
        composeRule.onNodeWithText("Open").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(url), launched)
    }

    @Test
    fun internationalHostShowsConfirmationWithAsciiAuthorityAndMatchingRowTitle() {
        val url = "https://bücher.example/path"
        assertNotNull(parsedOpenableMarkdownLink(url))
        setOpener()
        composeRule.runOnIdle { open(url) }
        composeRule.onNodeWithText("https://xn--bcher-kva.example").assertIsDisplayed()
        assertEquals("xn--bcher-kva.example", libraryUrlTitle(url))
        assertEquals(emptyList<String>(), launched)
    }

    @Test
    fun refusedLinkTitleFallsBackToSanitizedRawText() {
        val refused = "https://good.example@evil.example/\u202Epath"
        assertEquals(markdownSafeDisplayText(refused), libraryUrlTitle(refused))
    }
}
