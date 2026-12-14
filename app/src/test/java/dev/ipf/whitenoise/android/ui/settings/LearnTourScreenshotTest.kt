package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The full tour: one path through every topic, a topic list to jump anywhere and a way out from every page. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class LearnTourScreenshotTest : ShotsComposeTest() {
    private var closed = 0
    private val opened = mutableListOf<SettingsDetail>()

    private fun showTour(
        signedIn: Boolean = true,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, rtl = rtl, fontScale = fontScale) {
                LearnWhiteNoiseScreen(
                    onBack = { closed++ },
                    onShareProfile = if (signedIn) ({}) else null,
                    openSetting = { detail -> { opened += detail } },
                )
            }
        }
    }

    private fun openTopics() {
        composeRule.onNodeWithTag(LEARN_TOPICS_BUTTON_TAG).performClick()
        composeRule.mainClock.advanceTimeBy(600)
    }

    private fun jumpTo(topic: LearnTopic) {
        openTopics()
        composeRule.onNodeWithTag(LEARN_TOPICS_LIST_TAG).performScrollToNode(hasTestTag(learnTopicRowTag(topic)))
        composeRule.onNodeWithTag(learnTopicRowTag(topic)).performClick()
        composeRule.mainClock.advanceTimeBy(600)
    }

    @Test
    fun topicListOpensAtTheCurrentChapterAndJumps() {
        showTour()
        jumpTo(LearnTopic.Dictation)
        composeRule.onNodeWithText("Speak instead of typing").assertIsDisplayed()
        openTopics()
        composeRule.onNodeWithTag(learnTopicRowTag(LearnTopic.Dictation)).assertIsDisplayed().assertIsSelected()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_topics_amoled.png")
        composeRule.onNodeWithTag(learnTopicRowTag(LearnTopic.Translate)).performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Translate messages").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_translate_amoled.png")
        // Next continues in order from wherever the reader jumped.
        composeRule.onNodeWithText("Next").performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Write in your language").assertIsDisplayed()
    }

    @Test
    fun topicOpensItsSettingsPage() {
        showTour()
        jumpTo(LearnTopic.Translate)
        composeRule.onNodeWithTag(LEARN_OPEN_SETTING_TAG).performClick()
        assertEquals(listOf(SettingsDetail.Translation), opened)
    }

    @Test
    fun chapterEndNamesTheNextChapter() {
        showTour()
        jumpTo(LearnTopic.Language)
        composeRule.onNodeWithText("Voice & language · 7 of 7").assertIsDisplayed()
        composeRule.onNodeWithText("Next: Organize your chats").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_chapter_end_amoled.png")
        composeRule.onNodeWithText("Next: Organize your chats").performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Sort chats into folders").assertIsDisplayed()
    }

    @Test
    fun closeLeavesFromAnyTopic() {
        showTour()
        jumpTo(LearnTopic.KeyBackup)
        composeRule.onNodeWithTag(LEARN_CLOSE_BUTTON_TAG).performClick()
        assertEquals(1, closed)
    }

    @Test
    fun everyTopicIsReachableWithNext() {
        showTour(signedIn = false)
        val topics = learnTopics(firstRun = true)
        // The practice page stops swipes, so walk with the button the reader uses.
        repeat(topics.lastIndex) {
            composeRule.onNodeWithTag(LEARN_TOPICS_BUTTON_TAG).assertIsDisplayed()
            composeRule.onNode(hasTestTag(LEARN_NEXT_BUTTON_TAG)).performClick()
            composeRule.mainClock.advanceTimeBy(600)
        }
        composeRule.onNodeWithText("Done").assertIsDisplayed().performClick()
        assertEquals(1, closed)
    }

    @Test
    fun catalogTopicRtlLargeFont() {
        showTour(rtl = true, fontScale = 2f)
        jumpTo(LearnTopic.KeyBackup)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_key_backup_rtl_large_font.png")
    }

    @Test
    fun catalogTopicLight() {
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                LearnWhiteNoiseScreen(onBack = {}, onShareProfile = {}, openSetting = { { } })
            }
        }
        jumpTo(LearnTopic.VoiceMessages)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_voice_light.png")
    }
}
