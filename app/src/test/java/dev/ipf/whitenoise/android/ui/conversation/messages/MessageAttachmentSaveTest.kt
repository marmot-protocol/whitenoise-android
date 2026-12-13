package dev.ipf.whitenoise.android.ui.conversation.messages

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentDestinationCancelledException
import dev.ipf.whitenoise.android.ui.conversation.media.rethrowParentCancellation
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageAttachmentSaveTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun saveActionIsShownForAttachmentAndInvokesCallback() {
        var saveClicks = 0
        renderActionMenu(canSave = true, onSave = { saveClicks++ })
        composeRule.onNodeWithText(string(R.string.save_attachments)).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, saveClicks)
    }

    @Test
    fun saveActionIsHiddenWithoutAttachment() {
        renderActionMenu(canSave = false)
        composeRule.onNodeWithText(string(R.string.save_attachments)).assertDoesNotExist()
    }

    @Test
    fun pickerDismissalDoesNotCancelAttachmentBatch() {
        DocumentDestinationCancelledException().rethrowParentCancellation()
    }

    /** A cancelled parent scope still cancels the batch instead of reading as a dismissed picker. */
    @Test(expected = CancellationException::class)
    fun parentCancellationStillEscapesAttachmentBatch() {
        CancellationException("parent cancelled").rethrowParentCancellation()
    }

    /**
     * Saving attachments needs a live, authoritative message, outlives navigation and ignores a second launch while one
     * runs.
     */
    @Test
    fun saveSurvivesNavigationAndRejectsConcurrentLaunches() {
        val saveBody =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubble.kt")
                .functionBody("saveAttachments")

        assertTrue(
            "attachment saves must require a live message, survive navigation, and reject concurrent launches",
            "val unavailable = deleted || item.isInitialSeed || mediaReferences.isEmpty()" in saveBody &&
                "if (unavailable || surfaces.attachmentSaveInFlight) return" in saveBody &&
                "surfaces.attachmentSaveInFlight = true" in saveBody &&
                "appState.launchMutation" in saveBody &&
                Regex("finally\\s*\\{\\s*surfaces\\.attachmentSaveInFlight = false").containsMatchIn(saveBody),
        )
    }

    /** The production bubble's open menu offers Save for a live attachment row; the control for the seed case below. */
    @Test
    fun liveAttachmentBubbleMenuOffersSave() {
        renderAttachmentBubbleMenu(initialSeed = false)
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertExists()
        composeRule.onNodeWithText(string(R.string.save_attachments)).assertExists()
    }

    /** The menu offers Save only where [saveAttachments] can run, so a display-only seed never shows an inert Save. */
    @Test
    fun initialSeedBubbleMenuHidesSave() {
        renderAttachmentBubbleMenu(initialSeed = true)
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertExists()
        composeRule.onNodeWithText(string(R.string.save_attachments)).assertDoesNotExist()
    }

    /** Composes the real [MessageBubble] for an attachment row with its action menu open. */
    private fun renderAttachmentBubbleMenu(initialSeed: Boolean) {
        val fixture =
            swipeTestSurface(ApplicationProvider.getApplicationContext(), reacted = false, mine = false, media = true)
        val surface = fixture.copy(item = fixture.item.copy(isInitialSeed = initialSeed))
        composeRule.setContent { SwipeTestBubbleHost(surface = surface, isActionMenuOpen = true) }
        composeRule.waitForIdle()
    }

    @Test
    fun saveOutcomeDistinguishesCompletePartialAndFailedAlbums() {
        assertEquals(
            MessageAttachmentSaveOutcome.Complete,
            MessageAttachmentSaveOutcome.from(savedCount = 2, totalCount = 2),
        )
        assertEquals(
            MessageAttachmentSaveOutcome.Partial,
            MessageAttachmentSaveOutcome.from(savedCount = 1, totalCount = 2),
        )
        assertEquals(
            MessageAttachmentSaveOutcome.Failed,
            MessageAttachmentSaveOutcome.from(savedCount = 0, totalCount = 2),
        )
    }

    private fun renderActionMenu(
        canSave: Boolean,
        onSave: () -> Unit = {},
    ) {
        composeRule.setThemed {
            MessageActionMenu(
                expanded = true,
                anchorBoundsInWindow = null,
                anchorWindowYPx = 0f,
                canReply = false,
                canReact = false,
                canDelete = false,
                canEdit = false,
                canForward = false,
                canSelect = false,
                canCopyText = false,
                canSpeak = false,
                canSelectText = false,
                canSave = canSave,
                quickReactionEmojis = emptyList(),
                onDismissRequest = {},
                onReact = {},
                onOpenEmojiPicker = {},
                onReply = {},
                onEdit = {},
                onForward = {},
                onSelect = {},
                onSelectText = {},
                onCopyText = {},
                onSpeak = {},
                onSave = onSave,
                onInfo = {},
                onDelete = {},
            )
        }
        composeRule.waitForIdle()
    }

    private fun string(resId: Int): String = ApplicationProvider.getApplicationContext<Application>().getString(resId)
}
