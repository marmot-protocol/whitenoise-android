package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The tour's order is its table of contents: twelve screens from the welcome to Keep exploring. */
class LearnCatalogTest {
    @Test
    fun theTourHasTwelveScreensInReadingOrder() {
        assertEquals(
            listOf(
                LearnScreen.Welcome,
                LearnScreen.People,
                LearnScreen.Groups,
                LearnScreen.Reply,
                LearnScreen.Send,
                LearnScreen.Voice,
                LearnScreen.Organized,
                LearnScreen.Privacy,
                LearnScreen.Account,
                LearnScreen.Yours,
                LearnScreen.BuiltOnMarmot,
                LearnScreen.Explore,
            ),
            LearnScreen.entries,
        )
    }

    @Test
    fun onlyTheWelcomeHasALeadAndEveryOtherScreenHasRows() {
        assertEquals(R.string.learn_screen_welcome_lead, LearnScreen.Welcome.lead)
        assertTrue(LearnScreen.Welcome.rows.isEmpty())
        (LearnScreen.entries - LearnScreen.Welcome).forEach { screen ->
            assertEquals(null, screen.lead)
            assertTrue(screen.name, screen.rows.isNotEmpty())
        }
    }

    @Test
    fun onlyThePracticeScreenHasNoArtworkAndOwnsTheSwipeRow() {
        assertEquals(listOf(LearnScreen.Reply), LearnScreen.entries.filter { it.artwork == null })
        val swipeRows = LearnScreen.entries.flatMap { screen -> screen.rows.filter { it.swipeToReply } }
        assertEquals(listOf(R.string.learn_screen_reply_swipe), swipeRows.map { it.text })
    }

    @Test
    fun everyRowOpensAtMostOneDestination() {
        LearnScreen.entries.flatMap { it.rows }.forEach { row ->
            assertTrue(row.setting == null || row.url == null)
        }
    }

    @Test
    fun screenTitlesAreDistinct() {
        val titles = LearnScreen.entries.map { it.title }
        assertEquals(titles, titles.distinct())
    }
}
