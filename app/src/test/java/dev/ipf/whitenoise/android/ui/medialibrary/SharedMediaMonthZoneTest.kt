package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.GROUP
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.SHARED_ATTACHMENT_CATEGORIES
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared media follows the phone's time zone while a tab stays open, with one zone for its month headings, its rows and
 * its calendar (#6257). One item is sent at 02:00 UTC on 1 February, which is still 31 January in New York.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SharedMediaMonthZoneTest {
    @get:Rule val pushTokenKey = PushTokenKeyRule()

    @get:Rule val composeRule = createComposeRule()

    private lateinit var savedZone: TimeZone
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val linkReads = AtomicInteger()

    /** Opens a chat in New York whose history holds the boundary item and an older one of every kind. */
    @Before
    fun setUp() {
        savedZone = TimeZone.getDefault()
        TimeZone.setDefault(NEW_YORK)
        fixture = MediaDownloadIntegrationFixture()
        fixture.runtimeEvents = Channel()
        fixture.historyEntries =
            SHARED_KINDS.flatMapIndexed { kind, (category, mediaType) ->
                listOf(sharedEntry(kind * 2, BOUNDARY, category, mediaType)) +
                    sharedEntry(kind * 2 + 1, JANUARY_10, category, mediaType)
            }
        fixture.onTimelineMessages = {
            linkReads.incrementAndGet()
            TimelinePageFfi(listOf(link("01", JANUARY_10), link("02", BOUNDARY)), false, false)
        }
        val group = conversationTimelineTestGroup().copy(groupIdHex = GROUP)
        controller = ConversationController(fixture.state, group, startOnConstruction = false)
    }

    /** Puts the process time zone back for the next test. */
    @After
    fun tearDown() {
        controller.onCleared()
        fixture.close()
        TimeZone.setDefault(savedZone)
    }

    /** Photos, links, documents and voice notes move to the month of their date in the new zone, and back again. */
    @Test
    fun everyOpenTabFollowsTheZone() {
        openSharedMedia()
        for (tab in SharedContentCategory.entries) {
            openTab(tab)
            awaitMonths(tab.name, "January 2024")
            moveTo(BERLIN)
            awaitMonths(tab.name, "February 2024", "January 2024")
            if (tab != SharedContentCategory.Media) assertRowDates("Feb 1, 2024", "Jan 10, 2024")
            moveTo(NEW_YORK)
            awaitMonths(tab.name, "January 2024")
            if (tab != SharedContentCategory.Media) assertRowDates("Jan 31, 2024", "Jan 10, 2024")
        }
    }

    /** Links move to their new month from the rows already read, for a new zone and for a new day. */
    @Test
    fun linkHistoryIsNotReadAgain() {
        openSharedMedia()
        openTab(SharedContentCategory.Links)
        awaitMonths("Links", "January 2024")
        await("the full history read") { composeRule.onAllNodesWithText(LOADING).fetchSemanticsNodes().isEmpty() }
        val reads = linkReads.get()
        assertEquals("the probe and the full history", 2, reads)
        moveTo(BERLIN)
        awaitMonths("Links", "February 2024", "January 2024")
        moveTo(BERLIN)
        awaitMonths("Links", "February 2024", "January 2024")
        assertEquals(reads, linkReads.get())
    }

    /** An open calendar swaps to the new zone's days, and a chosen day scrolls to its first photo. */
    @Test
    fun openCalendarFollowsTheZoneAndJumpsToTheDay() {
        val photos = List(30) { entry(it, FEBRUARY_10) } + entry(30, BOUNDARY) + List(30) { entry(it + 31, JANUARY_10) }
        lateinit var grid: LazyGridState
        composeRule.setUiOtherContent {
            grid = DateJumpHarness(GroupAttachmentState(photos, loading = false, initialized = true))
        }
        composeRule.onNodeWithTag("shared.date.jump").performClick()
        composeRule.onNode(hasText(FEBRUARY_1, substring = true)).assertIsNotEnabled()
        moveTo(BERLIN)
        await("the new day") {
            composeRule.onNode(hasText(FEBRUARY_1, substring = true)).fetchSemanticsNode().config.run {
                SemanticsProperties.Disabled !in this
            }
        }
        composeRule.onNode(hasText(FEBRUARY_1, substring = true)).assertIsEnabled().performClick()
        composeRule.onNodeWithTag("shared.date.show").performClick()
        composeRule.waitForIdle()
        assertInTopRow(grid, 31)
    }

    /** The loaded messages' months follow the zone without a loading state, which would empty an open viewer. */
    @Test
    fun loadedMessagesFollowTheZoneWithoutReloading() {
        controller.timeline = listOf(loadedPhoto(JANUARY_10), loadedPhoto(BOUNDARY))
        val shown = mutableListOf<SharedMediaTiles>()
        composeRule.setUiOtherContent {
            // Read here, since a read inside the effect alone would not recompose for new tiles.
            val tiles = rememberSharedMediaTilesState(controller, fixture.state).value
            SideEffect { shown += tiles }
        }
        await("the loaded month") { shown.last().imageSections.map { it.monthKey } == listOf(JANUARY_KEY) }
        val settled = shown.size
        moveTo(BERLIN)
        await("the new month") { shown.last().imageSections.map { it.monthKey } == listOf(FEBRUARY_KEY, JANUARY_KEY) }
        assertTrue(shown.drop(settled).none { it.isLoading })
    }

    /** While the entries are grouped for Berlin, headings, rows and calendar days all stay in New York. */
    @Test
    fun headingsRowsAndDaysKeepOneZoneDuringAGrouping() {
        val voice = showVoiceWithBerlinHeld()
        assertEquals(listOf("January 2024"), monthHeadings())
        assertRowDates("Jan 31, 2024", "Jan 10, 2024")
        assertEquals(setOf(JANUARY_31, JANUARY_10_DAY), voice.calendarDays())
        voice.releaseBerlin.complete(Unit)
        awaitMonths("Voice", "February 2024", "January 2024")
        assertRowDates("Feb 1, 2024", "Jan 10, 2024")
        assertEquals(setOf(FEBRUARY_1_DAY, JANUARY_10_DAY), voice.calendarDays())
    }

    /** A grouping for Berlin that finishes after the phone is back in New York never shows. */
    @Test
    fun aGroupingForAnEarlierZoneIsDropped() {
        val voice = showVoiceWithBerlinHeld()
        moveTo(NEW_YORK)
        voice.releaseBerlin.complete(Unit)
        composeRule.waitForIdle()
        assertEquals(listOf("January 2024"), monthHeadings())
        assertTrue(voice.shown.flatMap { it.voiceSections }.none { it.zone == BERLIN.toZoneId() })
    }

    /** A new day in the same zone groups nothing again and leaves the headings and the scroll position alone. */
    @Test
    fun aNewDayInTheSameZoneLeavesTheGridAlone() {
        val photos = List(30) { entry(it, FEBRUARY_10) } + List(30) { entry(it + 30, JANUARY_10) }
        val groupings = AtomicInteger()
        lateinit var grid: LazyGridState
        composeRule.setUiOtherContent {
            val state = GroupAttachmentState(photos, loading = false, initialized = true)
            grid =
                DateJumpHarness(state, project = { entries, account, zone ->
                    groupings.incrementAndGet()
                    attachmentLibraryTiles(entries, account, zone)
                })
        }
        composeRule.runOnIdle { runBlocking { grid.scrollToItem(SCROLLED_INDEX, SCROLLED_OFFSET) } }
        val scrolledTo = { composeRule.runOnIdle { grid.firstVisibleItemIndex to grid.firstVisibleItemScrollOffset } }
        val position = scrolledTo()
        assertTrue("scrolled to $position", position.first > 0 && position.second > 0)
        val headings = monthHeadings()
        moveTo(NEW_YORK)
        assertEquals(headings, monthHeadings())
        assertEquals(position, scrolledTo())
        assertEquals(1, groupings.get())
    }

    /** The tiles composed so far, and the gate that holds back the Berlin grouping. */
    private class HeldVoiceTab {
        val shown = mutableListOf<SharedMediaTiles>()
        val berlinStarted = CompletableDeferred<Unit>()
        val releaseBerlin = CompletableDeferred<Unit>()

        /** The days that the calendar offers for the tiles composed last. */
        fun calendarDays() = shown.last().run { visualSections.mediaDays() }
    }

    /** Shows the Voice tab in New York and moves to Berlin, whose grouping has started and waits for its release. */
    private fun showVoiceWithBerlinHeld(): HeldVoiceTab {
        val held = HeldVoiceTab()
        val state = GroupAttachmentState(fixture.historyEntries, loading = false, initialized = true)
        composeRule.setUiOtherContent {
            val projection by rememberGroupAttachmentTiles(state, null) { entries, account, zone ->
                if (zone == BERLIN.toZoneId()) {
                    held.berlinStarted.complete(Unit)
                    held.releaseBerlin.await()
                }
                attachmentLibraryTiles(entries, account, zone)
            }
            val tiles = projection.tiles
            SideEffect { held.shown += tiles }
            VoiceLibraryTab(tiles, rememberLazyListState(), controller, fixture.state) {}
        }
        awaitMonths("Voice", "January 2024")
        moveTo(BERLIN)
        await("the Berlin grouping") { held.berlinStarted.isCompleted }
        return held
    }

    /** Mounts Chat Details with the production history owners and opens Shared in chat. */
    private fun openSharedMedia() {
        composeRule.setUiOtherContent {
            SharedLinksTestRoute(controller, fixture.state, SHARED_ATTACHMENT_CATEGORIES) {}
        }
        await("Shared in chat") { composeRule.onAllNodesWithText(SHARED).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithText(SHARED).performClick()
    }

    /** Opens [tab] once it exists; attachments offer Shared before the links have been read. */
    private fun openTab(tab: SharedContentCategory) {
        val tag = "shared.category.${tab.name}"
        await(tag) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag(tag).performClick()
    }

    /** Moves the phone to [zone] and reports it as the system broadcast does, which the same zone does at midnight. */
    private fun moveTo(zone: TimeZone) {
        composeRule.runOnIdle {
            TimeZone.setDefault(zone)
            DateTimeFormatState.notifyWallClockJump()
        }
        composeRule.waitForIdle()
    }

    /** Waits until exactly [months] head the open [tab], newest first. */
    private fun awaitMonths(
        tab: String,
        vararg months: String,
    ) = await("$tab under ${months.toList()}, was ${monthHeadings()}") { monthHeadings() == months.toList() }

    /** The month headings on screen, from top to bottom. */
    private fun monthHeadings(): List<String> =
        composeRule
            .onAllNodes(isHeading())
            .fetchSemanticsNodes()
            .sortedBy { it.positionInRoot.y }
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            .map { it.text }
            .filter { MONTH.matches(it) }

    /** Asserts the date that ends each row's time line, from top to bottom. */
    private fun assertRowDates(vararg dates: String) {
        val shown =
            composeRule
                .onAllNodes(hasText(", 2024", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .sortedBy { it.positionInRoot.y }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .map { it.text.substringAfterLast(" · ") }
        assertEquals(dates.toList(), shown)
    }

    /** Lets work from background threads reach the composition until [condition] holds. */
    private fun await(
        what: String,
        condition: () -> Boolean,
    ) = composeRule.waitUntil(what, WAIT_MS) {
        composeRule.waitForIdle()
        condition()
    }

    /** A shared attachment of one kind, sent at [at]. */
    private fun sharedEntry(
        id: Int,
        at: ULong,
        category: AttachmentCategoryFfi,
        mediaType: String,
    ): AttachmentEntryFfi {
        val file = reference(id).copy(mediaType = mediaType, fileName = "shared-$id")
        return historyEntry(id, category = category).copy(
            messageIdHex = request(id).messageIdHex,
            timelineAt = at,
            attachment = MediaAttachmentOutcomeFfi.Accepted(0u, file),
        )
    }

    /** A stored message holding one link, sent at [at]. */
    private fun link(
        id: String,
        at: ULong,
    ) = record(GROUP, id, at).copy(contentTokens = mdParagraphDoc(mdAutolink("https://link-$id.example/page")))

    /** A loaded message holding one photo. */
    private fun loadedPhoto(at: ULong): TimelineMessage {
        val message = projectedTimelineMessage(timelineAppMessage("zone-$at", at))
        val media = MessageAttachments.acceptedOutcomes(listOf(reference(1)))
        return message.copy(projected = requireNotNull(message.projected).copy(media = media))
    }

    private companion object {
        val NEW_YORK: TimeZone = TimeZone.getTimeZone("America/New_York")
        val BERLIN: TimeZone = TimeZone.getTimeZone("Europe/Berlin")
        val BOUNDARY = at("2024-02-01T02:00:00Z")
        val FEBRUARY_10 = at("2024-02-10T12:00:00Z")
        val JANUARY_10 = at("2024-01-10T12:00:00Z")
        val MONTH = Regex("[A-Z][a-z]+ 2024")
        val SHARED_KINDS =
            listOf(
                AttachmentCategoryFfi.IMAGE to "image/png",
                AttachmentCategoryFfi.FILE to "application/pdf",
                AttachmentCategoryFfi.AUDIO to "audio/ogg",
            )
        const val FEBRUARY_1 = "February 1, 2024"
        val JANUARY_31: LocalDate = LocalDate.of(2024, 1, 31)
        val JANUARY_10_DAY: LocalDate = LocalDate.of(2024, 1, 10)
        val FEBRUARY_1_DAY: LocalDate = LocalDate.of(2024, 2, 1)
        const val SCROLLED_INDEX = 28
        const val SCROLLED_OFFSET = 20
        const val JANUARY_KEY = 202400
        const val FEBRUARY_KEY = 202401
        const val SHARED = "Shared in chat"
        const val LOADING = "Loading shared content…"
        const val WAIT_MS = 10_000L

        /** Epoch seconds of an ISO instant, as messages carry them. */
        fun at(instant: String): ULong = Instant.parse(instant).epochSecond.toULong()
    }
}
