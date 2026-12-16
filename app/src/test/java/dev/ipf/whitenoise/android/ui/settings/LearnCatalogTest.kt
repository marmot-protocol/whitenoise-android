package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The tour's order is its table of contents: fourteen screens from the welcome to Keep exploring. */
class LearnCatalogTest {
    /** Next follows the accepted tour order, including separate language and agent lessons. */
    @Test
    fun theTourHasFourteenScreensInReadingOrder() {
        assertEquals(
            listOf(
                LearnScreen.Welcome,
                LearnScreen.People,
                LearnScreen.Groups,
                LearnScreen.Reply,
                LearnScreen.Send,
                LearnScreen.Listen,
                LearnScreen.Language,
                LearnScreen.Organized,
                LearnScreen.Privacy,
                LearnScreen.Account,
                LearnScreen.Yours,
                LearnScreen.Agents,
                LearnScreen.BuiltOnMarmot,
                LearnScreen.Explore,
            ),
            LearnScreen.entries,
        )
    }

    /** The welcome has introductory copy, and the rest of the tour teaches through feature rows. */
    @Test
    fun onlyTheWelcomeHasALeadAndEveryOtherScreenHasRows() {
        assertEquals(R.string.learn_screen_welcome_lead, LearnScreen.Welcome.lead)
        assertTrue(LearnScreen.Welcome.rows.isEmpty())
        (LearnScreen.entries - LearnScreen.Welcome).forEach { screen ->
            assertEquals(null, screen.lead)
            assertTrue(screen.name, screen.rows.isNotEmpty())
        }
    }

    /** The two gesture lessons open one local practice chat. */
    @Test
    fun onlyTheReplyScreenOpensThePracticeChatFromItsSwipeAndHoldRows() {
        val practiceRows = LearnScreen.entries.flatMap { screen -> screen.rows.filter { it.practice } }
        assertEquals(
            listOf(R.string.learn_screen_reply_swipe, R.string.learn_screen_reply_react),
            practiceRows.map { it.text },
        )
        assertEquals(practiceRows, LearnScreen.Reply.rows.filter { it.practice })
        val swipeRows = LearnScreen.entries.flatMap { screen -> screen.rows.filter { it.swipeToReply } }
        assertEquals(listOf(R.string.learn_screen_reply_swipe), swipeRows.map { it.text })
        assertTrue(swipeRows.all { it.practice })
    }

    /** Each row has a single action. */
    @Test
    fun everyRowOpensAtMostOneDestination() {
        LearnScreen.entries.flatMap { it.rows }.forEach { row ->
            assertTrue(listOfNotNull(row.setting, row.url, row.takeIf { it.practice }).size <= 1)
        }
    }

    /** The topic list has distinct icons, with the app mark reserved for the opening and closing artwork. */
    @Test
    fun everyScreenHasItsOwnListIconAndOnlyTheEndsUseTheMark() {
        val icons = LearnScreen.entries.map { it.icon }
        assertEquals(icons, icons.distinct())
        assertEquals(
            listOf(LearnScreen.Welcome, LearnScreen.Explore),
            LearnScreen.entries.filter { it.mark },
        )
    }

    /** Every destination has a separate title in the topic list. */
    @Test
    fun screenTitlesAreDistinct() {
        val titles = LearnScreen.entries.map { it.title }
        assertEquals(titles, titles.distinct())
    }
}
