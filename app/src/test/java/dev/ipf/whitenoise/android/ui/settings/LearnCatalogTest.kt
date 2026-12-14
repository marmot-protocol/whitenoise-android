package dev.ipf.whitenoise.android.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The tour's order is its table of contents, so chapters must read as unbroken runs. */
class LearnCatalogTest {
    @Test
    fun everyChapterIsOneUnbrokenRunInChapterOrder() {
        for (firstRun in listOf(true, false)) {
            val topics = learnTopics(firstRun)
            val runs =
                topics.map { it.chapter }.fold(listOf<LearnChapter>()) { acc, chapter ->
                    if (acc.lastOrNull() == chapter) acc else acc + chapter
                }
            assertEquals(LearnChapter.entries, runs)
        }
    }

    @Test
    fun onlyTheFirstRunTourStartsWithTheWelcome() {
        assertEquals(LearnTopic.Welcome, learnTopics(firstRun = true).first())
        assertFalse(LearnTopic.Welcome in learnTopics(firstRun = false))
        assertTrue(learnTopics(firstRun = false).containsAll(LearnTopic.entries - LearnTopic.Welcome))
    }

    @Test
    fun theBasicsStayShortAndLeadTheTour() {
        val basics = learnTopics(firstRun = false).takeWhile { it.chapter == LearnChapter.Basics }
        assertEquals(
            listOf(LearnTopic.Invite, LearnTopic.Connect, LearnTopic.Groups, LearnTopic.Actions),
            basics,
        )
    }
}
