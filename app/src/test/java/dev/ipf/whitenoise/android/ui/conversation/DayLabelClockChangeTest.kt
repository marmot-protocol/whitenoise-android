package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.core.GlobalAttachmentItem
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.chats.GlobalAttachmentBrowser
import dev.ipf.whitenoise.android.ui.chats.GlobalAttachmentCardActions
import dev.ipf.whitenoise.android.ui.medialibrary.rememberRelativeTimestamp
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import java.util.TimeZone

/**
 * Day headings that stay on screen follow the current day (#6198). The day changes here through the time zone: the
 * same moment is 22:00 in the first zone and 02:00 in the second, which passes midnight without a fake clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class DayLabelClockChangeTest {
    @get:Rule val composeRule = createComposeRule()

    private val now = Instant.now()
    private val evening = zoneWhereTheHourIs(22)
    private val nextMorning = zoneWhereTheHourIs(2)
    private lateinit var savedZone: TimeZone

    /** Starts every test late in the evening. */
    @Before
    fun startInTheEvening() {
        savedZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(evening))
    }

    /** Puts the process time zone back for the next test. */
    @After
    fun restoreZone() {
        TimeZone.setDefault(savedZone)
    }

    /**
     * The heading above a row changes once its day is a week old. The week boundary is used because both of its labels
     * come from java.time, while Android's own Today and Yesterday text may keep the first zone under Robolectric.
     */
    @Test
    fun headingAboveARowFollowsTheDay() {
        val recordedAt = hoursAgo(SIX_DAYS_AND_SIX_HOURS)
        composeRule.setUiOtherContent {
            Text(rememberDaySeparatorLabel(olderRecordedAt = null, recordedAt, Locale.US).orEmpty())
        }
        composeRule.onNodeWithText(weekday(recordedAt)).assertIsDisplayed()
        passMidnight()
        composeRule.onNodeWithText(messageDayLabel(recordedAt, Locale.US)).assertIsDisplayed()
        composeRule.onNodeWithText(weekday(recordedAt)).assertDoesNotExist()
    }

    /** Two rows from one evening get a heading between them when the new time zone puts midnight there. */
    @Test
    fun separatorsMoveToTheNewMidnight() {
        composeRule.setUiOtherContent {
            val label = rememberDaySeparatorLabel(hoursAgo(3), hoursAgo(1), Locale.US)
            Text(if (label == null) "same day" else "new day")
        }
        composeRule.onNodeWithText("same day").assertIsDisplayed()
        passMidnight()
        composeRule.onNodeWithText("new day").assertIsDisplayed()
    }

    /** The date pinned while scrolling follows the day without a scroll. */
    @Test
    fun pinnedDateFollowsTheDay() {
        val recordedAt = hoursAgo(SIX_DAYS_AND_SIX_HOURS)
        val timeline = listOf(message(recordedAt))
        composeRule.setUiOtherContent {
            val listState = rememberLazyListState()
            val pinned by rememberStickyDayLabelState(listState, timeline, Locale.US, trailingRowCount = 0)
            Column {
                Text("pinned $pinned")
                LazyColumn(state = listState) { items(timeline) { Text(it.id) } }
            }
        }
        composeRule.onNodeWithText("pinned ${weekday(recordedAt)}").assertIsDisplayed()
        passMidnight()
        composeRule.onNodeWithText("pinned ${messageDayLabel(recordedAt, Locale.US)}").assertIsDisplayed()
        composeRule.onNodeWithText("pinned ${weekday(recordedAt)}").assertDoesNotExist()
    }

    /** The files and media library moves an item from Today to Yesterday while it stays open. */
    @Test
    fun libraryHeadingsFollowTheDay() {
        val items = listOf(attachment(hoursAgo(6)))
        composeRule.setUiOtherContent {
            GlobalAttachmentBrowser(
                items = items,
                kinds = setOf(GlobalSearchContentKind.FILES_DOCUMENTS),
                loading = false,
                bottomPadding = 0.dp,
                actions = GlobalAttachmentCardActions(timeLabel = { "time" }),
            )
        }
        composeRule.onNodeWithText("Today").assertIsDisplayed()
        passMidnight()
        composeRule.onNodeWithText("Yesterday").assertIsDisplayed()
        composeRule.onNodeWithText("Today").assertDoesNotExist()
    }

    /** The time on a shared file, link or voice row becomes a date once its day is over. */
    @Test
    fun sharedMediaTimeFollowsTheDay() {
        val recordedAt = hoursAgo(3)
        composeRule.setUiOtherContent { Text("sent ${rememberRelativeTimestamp(recordedAt)}") }
        val clockTime = DateTimeFormatter.ofPattern("h:mm", Locale.US).format(eveningTime(recordedAt))
        val date = DateTimeFormatter.ofPattern("MMM d", Locale.US).format(eveningTime(recordedAt))
        composeRule.onNodeWithText("sent $clockTime", substring = true).assertIsDisplayed()
        passMidnight()
        composeRule.onNodeWithText("sent $date", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("sent $clockTime", substring = true).assertDoesNotExist()
    }

    /** Moves to the zone where the next day has begun and reports it as the system broadcast does. */
    private fun passMidnight() {
        composeRule.runOnIdle {
            TimeZone.setDefault(TimeZone.getTimeZone(nextMorning))
            DateTimeFormatState.notifyWallClockJump()
        }
        composeRule.waitForIdle()
    }

    /** The fixed-offset zone in which [now] falls within the given local [hour]. */
    private fun zoneWhereTheHourIs(hour: Int): ZoneId {
        val utcHour = now.atOffset(ZoneOffset.UTC).hour
        return ZoneId.ofOffset("GMT", ZoneOffset.ofHours(Math.floorMod(hour - utcHour + 12, 24) - 12))
    }

    /** The stamp [hours] before the start of the test, in the seconds that messages carry. */
    private fun hoursAgo(hours: Long): ULong = now.minusSeconds(hours * 3_600).epochSecond.toULong()

    /** The local date and time of [recordedAt] in the evening zone. */
    private fun eveningTime(recordedAt: ULong) = Instant.ofEpochSecond(recordedAt.toLong()).atZone(evening)

    /** The weekday name of [recordedAt] in the evening zone. */
    private fun weekday(recordedAt: ULong): String =
        eveningTime(recordedAt)
            .dayOfWeek
            .getDisplayName(TextStyle.FULL, Locale.US)

    /** A received message stamped [recordedAt]. */
    private fun message(recordedAt: ULong) =
        TimelineMessage(
            id = "row",
            record = StateRecords.messageRecord(messageIdHex = "row", recordedAt = recordedAt),
            status = MessageStatus.Received,
        )

    /** A document sent at [timelineAt]. */
    private fun attachment(timelineAt: ULong) =
        GlobalAttachmentItem(
            groupIdHex = "family",
            chatTitle = "Family",
            messageIdHex = "m0",
            attachmentIndex = 0,
            mediaType = "application/pdf",
            label = "plan.pdf",
            timelineAt = timelineAt,
            sender = "bea",
        )

    private companion object {
        /** Six calendar days back at 22:00 and seven at 02:00 the next morning. */
        const val SIX_DAYS_AND_SIX_HOURS = 6 * 24L + 6
    }
}
