package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupSyncIndicator
import dev.ipf.whitenoise.android.ui.chats.ChatRowLayout
import dev.ipf.whitenoise.android.ui.chats.ChatRowSyncStatus
import dev.ipf.whitenoise.android.ui.chats.message
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Per-chat sync state: the conversation's sync line for each state, then chat rows with the matching glyph beside the
 * title, across light, dark, AMOLED and large RTL text.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupSyncStatusScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Every sync line and row glyph in the light theme. */
    @Test
    fun syncStatesLight() = capture(Theme.LIGHT)

    /** Glyphs and the line's surface stay distinct on the dark theme. */
    @Test
    fun syncStatesDark() = capture(Theme.DARK)

    /** AMOLED outlines the line so it separates from black. */
    @Test
    fun syncStatesAmoled() = capture(Theme.AMOLED)

    /** At 200% RTL text the sentences wrap, glyphs mirror to the start, and Details stays reachable. */
    @Test
    @Config(qualifiers = "en-w600dp-h1600dp-mdpi")
    fun syncStatesLargeRtl() = capture(Theme.LARGE_RTL)

    /** Row glyphs are announced with their sentence, and Details opens the recovery card. */
    @Test
    fun rowGlyphsAreDescribedAndDetailsOpens() {
        var details = 0
        // The catching-up ring never idles, so frames advance by hand.
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    GroupSyncIndicator.entries.forEach { ChatRowSyncStatus(it) }
                    ConversationSyncStrip(PARKED, onDetails = { details++ })
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        GroupSyncIndicator.entries.forEach { indicator ->
            composeRule.onNodeWithTag("chat.row.sync.${indicator.name}").assertIsDisplayed()
            composeRule.onNodeWithContentDescription(text(indicator.message)).assertIsDisplayed()
        }
        composeRule.onNodeWithTag("conversation.sync.details").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(1, details)
    }

    /** A line without Details shows no button. */
    @Test
    fun activityLineHasNoDetails() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ConversationSyncStrip(
                    ConversationSyncNotice(GroupSyncIndicator.Delayed.message, GroupSyncIndicator.Delayed),
                    onDetails = {},
                )
            }
        }

        composeRule.onNodeWithText(text(R.string.group_sync_delayed)).assertIsDisplayed()
        composeRule.onAllNodesWithTag("conversation.sync.details").assertCountEquals(0)
    }

    private fun capture(theme: Theme) {
        val largeRtl = theme == Theme.LARGE_RTL
        // The ring is indeterminate; a fixed point in its cycle keeps the frame stable and the arc visible.
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme(
                darkTheme = theme != Theme.LIGHT,
                amoled = theme == Theme.AMOLED,
                fontScale = if (largeRtl) 2f else 1f,
            ) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.fillMaxWidth().testTag(TAG)) {
                            STRIPS.forEach { ConversationSyncStrip(it, onDetails = {}) }
                            ROWS.forEach { (title, indicator) -> SyncRow(title, indicator) }
                        }
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(RING_FRAME_MS)
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/group_sync_status_${theme.slug}.png")
    }

    private fun text(id: Int) =
        ApplicationProvider.getApplicationContext<Context>().getString(id)

    private enum class Theme(
        val slug: String,
    ) {
        LIGHT("light"),
        DARK("dark"),
        AMOLED("amoled"),
        LARGE_RTL("large_rtl"),
    }

    private companion object {
        const val TAG = "group-sync-status"
        const val RING_FRAME_MS = 400L
        val PARKED =
            ConversationSyncNotice(
                R.string.group_convergence_parked,
                GroupSyncIndicator.MayBeMissing,
                details = true,
            )
        val STRIPS =
            listOf(
                ConversationSyncNotice(GroupSyncIndicator.CatchingUp.message, GroupSyncIndicator.CatchingUp),
                ConversationSyncNotice(GroupSyncIndicator.Delayed.message, GroupSyncIndicator.Delayed),
                ConversationSyncNotice(GroupSyncIndicator.Stalled.message, GroupSyncIndicator.Stalled),
                ConversationSyncNotice(
                    GroupSyncIndicator.MayBeMissing.message,
                    GroupSyncIndicator.MayBeMissing,
                    details = true,
                ),
                PARKED,
            )
        val ROWS =
            listOf(
                "Weekend hike" to GroupSyncIndicator.CatchingUp,
                "Neighbourhood watch" to GroupSyncIndicator.Delayed,
                "Conference 2026" to GroupSyncIndicator.Stalled,
                "Book club" to GroupSyncIndicator.MayBeMissing,
                "Family" to null,
            )
    }
}

/** A chat row with only a title, a preview and the sync glyph, so the glyph's place beside the title is visible. */
@Suppress("FunctionNaming")
@Composable
private fun SyncRow(
    title: String,
    indicator: GroupSyncIndicator?,
) {
    val timestampAt = remember { (System.currentTimeMillis() / 1_000L).toULong() }
    ChatRowLayout(
        title = title,
        timestampAt = timestampAt,
        rowHasUnread = false,
        selectionMode = false,
        selected = false,
        leadingContent = {
            Box(Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer))
        },
        supportingContent = { Text("Latest message preview", maxLines = 1) },
        supportingMetadata = null,
        titleMetadata = { ChatRowSyncStatus(indicator) },
    )
}
