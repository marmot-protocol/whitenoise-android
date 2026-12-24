package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.media.MediaInventory
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.rememberDocumentSaveFallback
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
import java.util.Locale
import java.util.TimeZone

/**
 * The time on the production file, voice and link rows follows the current day and time zone while the rows stay on
 * screen (#6198). The zone moves here instead of the clock: the same moment has a different hour, or falls on another
 * day, in the next zone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SharedMediaRowTimeTest {
    @get:Rule val pushTokenKey = PushTokenKeyRule()

    @get:Rule val composeRule = createComposeRule()

    private val now = Instant.now()
    private val sentAt = now.minusSeconds(3 * SECONDS_PER_HOUR)
    private lateinit var savedZone: TimeZone
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    /** Opens a chat with real rows and transfers that never start on their own. */
    @Before
    fun setUp() {
        savedZone = TimeZone.getDefault()
        fixture = MediaDownloadIntegrationFixture()
        controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
            )
    }

    /** Puts the process time zone back for the next test. */
    @After
    fun tearDown() {
        fixture.close()
        TimeZone.setDefault(savedZone)
    }

    /** Rows sent this evening show their time, and their date once the next day has begun. */
    @Test
    fun rowsShowTheDateAfterMidnight() {
        val evening = zoneWhereTheHourIs(22)
        showRowsIn(evening)
        assertRowsShow(clock(evening), count = 3)
        moveTo(zoneWhereTheHourIs(2))
        assertRowsShow(date(evening), count = 3)
        assertRowsShow(clock(evening), count = 0)
    }

    /** Rows that are still from today show the time in the new zone. */
    @Test
    fun rowsShowTheTimeOfANewZone() {
        val afternoon = zoneWhereTheHourIs(15)
        val evening = zoneWhereTheHourIs(20)
        showRowsIn(afternoon)
        assertRowsShow(clock(afternoon), count = 3)
        moveTo(evening)
        assertRowsShow(clock(evening), count = 3)
        assertRowsShow(clock(afternoon), count = 0)
    }

    /** Mounts one file, one voice and one link row, all sent at [sentAt], with the phone in [zone]. */
    private fun showRowsIn(zone: ZoneId) {
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        val link = MediaInventory.UrlEntry("link", "alice", sentAt.epochSecond.toULong(), "https://example.org/article")
        val links = buildVisibleSharedMediaTiles(emptyList(), null, emptySet(), emptySet(), 100uL)
        val linkSections = listOf(MediaMonthSection(monthKey = 0, items = listOf(IndexedValue(0, link))))
        composeRule.setUiOtherContent {
            val scope = rememberCoroutineScope()
            val shares = remember { LibraryFileShares(scope) {} }
            val fallback = rememberDocumentSaveFallback(fixture.state, MediaDownloadIntegrationFixture.GROUP)
            Column {
                FileLibraryRow(row(0, "application/pdf", "report.pdf"), controller, fixture.state, fallback, shares)
                VoiceLibraryRow(row(1, "audio/ogg", "note.ogg"), controller, fixture.state, onJumpToMessage = {})
                UrlLibraryTab(
                    links.copy(urls = listOf(link), urlSections = linkSections),
                    rememberLazyListState(),
                    fixture.state,
                    onJumpToMessage = {},
                )
            }
        }
    }

    /** Moves the phone to [zone] and reports it as the system broadcast does. */
    private fun moveTo(zone: ZoneId) {
        composeRule.runOnIdle {
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            DateTimeFormatState.notifyWallClockJump()
        }
        composeRule.waitForIdle()
    }

    /** Asserts that [count] rows end their time line with [label]. */
    private fun assertRowsShow(
        label: Regex,
        count: Int,
    ) {
        val line = Regex("(.* · )?${label.pattern}")
        val matcher =
            SemanticsMatcher("shows $line") { node ->
                node.config
                    .getOrNull(SemanticsProperties.Text)
                    .orEmpty()
                    .any { line.matches(it.text) }
            }
        composeRule.onAllNodes(matcher, useUnmergedTree = true).assertCountEquals(count)
    }

    /** The 12-hour time of [sentAt] in [zone]; newer Java versions put a narrow no-break space before AM and PM. */
    private fun clock(zone: ZoneId) = Regex(format("h:mm", zone) + "\\h[AP]M")

    /** The date of [sentAt] in [zone], with a year when the new day also starts a new one. */
    private fun date(zone: ZoneId) = Regex(format("MMM d", zone) + "(, \\d{4})?")

    /** Formats [sentAt] in [zone] with [pattern]. */
    private fun format(
        pattern: String,
        zone: ZoneId,
    ): String = DateTimeFormatter.ofPattern(pattern, Locale.US).format(sentAt.atZone(zone))

    /** The fixed-offset zone in which [now] falls within the given local [hour]. */
    private fun zoneWhereTheHourIs(hour: Int): ZoneId {
        val utcHour = now.atOffset(ZoneOffset.UTC).hour
        return ZoneId.ofOffset("GMT", ZoneOffset.ofHours(Math.floorMod(hour - utcHour + 12, 24) - 12))
    }

    /** A received attachment of the given type, sent at [sentAt]. */
    private fun row(
        index: Int,
        mediaType: String,
        fileName: String,
    ) = SharedMediaRow(
        messageIdHex = request(index).messageIdHex,
        attachmentIndex = 0,
        reference = reference(index).copy(mediaType = mediaType, fileName = fileName),
        mine = false,
        recordedAt = sentAt.epochSecond.toULong(),
        sender = "sender",
    )

    private companion object {
        const val SECONDS_PER_HOUR = 3_600L
    }
}
