package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.formatExactTimestamp
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneId
import java.util.Locale

/** The visible contract of the group-context latest-message row (#4892). */
@RunWith(RobolectricTestRunner::class)
class ProfileGroupLastMessageRowTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Checks the visible preview, spoken timestamp and exact message ID sent to navigation. */
    @Test fun foundRowShowsThePreviewAndOpensThatMessage() {
        var opened: String? = null
        val twoHoursAgoSeconds = (System.currentTimeMillis() / 1_000L - 7_200L).toULong()
        setRow(
            ProfileGroupLastMessageUiState.Found(MESSAGE_ID, "See you at eight", twoHoursAgoSeconds),
            onOpen = { opened = it },
        )

        composeRule.onNodeWithText(string(R.string.profile_last_message_section)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.profile_last_message)).assertIsDisplayed()
        // The preview shares one supporting-text node with the relative date above it; the
        // screenshot golden proves both lines render, so assert the merged text contains them.
        composeRule.onNodeWithText("See you at eight", substring = true).assertExists()
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule
            .onNodeWithText(
                context.resources.getQuantityString(R.plurals.relative_time_hours, 2, 2),
                substring = true,
            ).assertExists()
        // TalkBack gets the exact timestamp with the preview, and the merged node stays clickable.
        val exact = formatExactTimestamp(twoHoursAgoSeconds, ZoneId.systemDefault(), Locale.getDefault())
        val semanticsNode = composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG).fetchSemanticsNode()
        assertEquals(
            context.getString(R.string.profile_last_message_description, exact, "See you at eight"),
            semanticsNode.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(),
        )
        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG).performClick()

        assertEquals(MESSAGE_ID, opened)
    }

    /** Checks the localized attachment label when the preview returned by lookup is blank. */
    @Test fun attachmentOnlyMessageUsesTheFallbackLabel() {
        var opened: String? = null
        setRow(ProfileGroupLastMessageUiState.Found(MESSAGE_ID, "", TIMELINE_AT_SECONDS), onOpen = { opened = it })

        composeRule
            .onNodeWithText(string(R.string.profile_last_message_attachment), substring = true)
            .assertExists()
        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG).performClick()

        assertEquals(MESSAGE_ID, opened)
    }

    /** Keeps the row visible while disabling taps until there is an answer. */
    @Test fun loadingRowExplainsTheReadWithoutOfferingAnAction() {
        setRow(ProfileGroupLastMessageUiState.Loading)

        composeRule.onNodeWithText(string(R.string.profile_last_message_loading)).assertIsDisplayed()
        composeRule
            .onAllNodesWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG, useUnmergedTree = true)
            .assertCountEquals(0)
        composeRule
            .onAllNodesWithTag(PROFILE_GROUP_LAST_MESSAGE_RETRY_TAG, useUnmergedTree = true)
            .assertCountEquals(0)
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true)
            .assertCountEquals(1)
    }

    /** Checks that the empty result describes this group and device. */
    @Test fun exhaustedRowDoesNotClaimThePersonNeverPosted() {
        setRow(ProfileGroupLastMessageUiState.Exhausted)

        composeRule.onNodeWithText(string(R.string.profile_last_message_none)).assertIsDisplayed()
        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_RETRY_TAG).assertDoesNotExist()
    }

    /** Routes an unavailable-row tap to Retry without opening a conversation. */
    @Test fun unavailableRowOffersRetryAndRetriesTheLookup() {
        var retries = 0
        setRow(ProfileGroupLastMessageUiState.Unavailable, onRetry = { retries++ })

        composeRule.onNodeWithText(string(R.string.profile_last_message_unavailable)).assertIsDisplayed()
        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_RETRY_TAG).performClick()

        assertEquals(1, retries)
    }

    /** The rows below must not move when the answer replaces the loading text (#6403). */
    @Test
    @Config(qualifiers = "w360dp-h780dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun everyRowIsEquallyTall() = assertEveryStateIsEquallyTall(widthDp = 360, fontScale = 1f)

    /** Large text wraps the status lines past two on a phone, and every state still reserves the same height. */
    @Test
    @Config(qualifiers = "w320dp-h780dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun everyRowIsEquallyTallAtLargeText() = assertEveryStateIsEquallyTall(widthDp = 320, fontScale = 2f)

    /** A long shipped translation wraps differently from English and must not move the rows below either. */
    @Test
    @Config(qualifiers = "ru-w320dp-h780dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun everyRowIsEquallyTallInRussianAtLargeText() = assertEveryStateIsEquallyTall(widthDp = 320, fontScale = 2f)

    /** Cycles one row through every state and requires the loading height each time. */
    private fun assertEveryStateIsEquallyTall(
        widthDp: Int,
        fontScale: Float,
    ) {
        var state by mutableStateOf<ProfileGroupLastMessageUiState>(ProfileGroupLastMessageUiState.Loading)
        composeRule.setUiOtherContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                Box(Modifier.width(widthDp.dp).testTag("row")) {
                    ProfileGroupLastMessageRow(state = state, onOpen = {}, onRetry = {})
                }
            }
        }
        val loading = rowHeight()
        composeRule.runOnIdle {
            state = ProfileGroupLastMessageUiState.Found(MESSAGE_ID, "See you at eight", TIMELINE_AT_SECONDS)
        }
        assertEquals(loading, rowHeight())
        composeRule.runOnIdle { state = ProfileGroupLastMessageUiState.Exhausted }
        assertEquals(loading, rowHeight())
        composeRule.runOnIdle { state = ProfileGroupLastMessageUiState.Unavailable }
        assertEquals(loading, rowHeight())
    }

    private fun rowHeight(): Int =
        composeRule
            .onNodeWithTag("row")
            .fetchSemanticsNode()
            .size.height

    private fun setRow(
        state: ProfileGroupLastMessageUiState,
        onOpen: (String) -> Unit = {},
        onRetry: () -> Unit = {},
    ) {
        composeRule.setUiOtherContent {
            Box(Modifier.width(360.dp)) {
                ProfileGroupLastMessageRow(state = state, onOpen = onOpen, onRetry = onRetry)
            }
        }
    }

    private fun string(resId: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(resId)

    private companion object {
        const val MESSAGE_ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val TIMELINE_AT_SECONDS = 1_700_000_000uL
    }
}
