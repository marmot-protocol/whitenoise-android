package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The production bubble menu offers Save only where saving can run, so a display-only seed row never shows it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SeedBubbleMenuSaveTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A live attachment row offers Save; the control for the seed case below. */
    @Test
    fun liveAttachmentBubbleMenuOffersSave() {
        renderAttachmentBubbleMenu(initialSeed = false)
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertExists()
        composeRule.onNodeWithText(saveLabel()).assertExists()
    }

    /** The same row painted as an initial seed opens its menu without Save. */
    @Test
    fun initialSeedBubbleMenuHidesSave() {
        renderAttachmentBubbleMenu(initialSeed = true)
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertExists()
        composeRule.onNodeWithText(saveLabel()).assertDoesNotExist()
    }

    /** Composes the real [MessageBubble] for an attachment row with its action menu open. */
    private fun renderAttachmentBubbleMenu(initialSeed: Boolean) {
        val fixture =
            swipeTestSurface(ApplicationProvider.getApplicationContext(), reacted = false, mine = false, media = true)
        val surface = fixture.copy(item = fixture.item.copy(isInitialSeed = initialSeed))
        composeRule.setContent { SwipeTestBubbleHost(surface = surface, isActionMenuOpen = true) }
        composeRule.waitForIdle()
    }

    /** The localized Save action label. */
    private fun saveLabel(): String =
        ApplicationProvider
            .getApplicationContext<Context>()
            .getString(R.string.save_attachments)
}
