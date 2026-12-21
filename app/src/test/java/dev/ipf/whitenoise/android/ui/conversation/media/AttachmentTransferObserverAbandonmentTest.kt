package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.ui.conversation.messages.SWIPE_TEST_MESSAGE_ID
import dev.ipf.whitenoise.android.ui.conversation.messages.swipeTestSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies attachment transfer observers release cleanly on abandoned compositions and committed disposal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentTransferObserverAbandonmentTest {
    @get:Rule val composeRule = createComposeRule()

    /** An abandoned composition never runs DisposableEffect, so abandonment cleanup must release the observer count. */
    @Test
    fun abandonedCompositionReleasesTransferObserverSoNextAcquireSeedsFreshly() {
        val surface = swipeTestSurface(ApplicationProvider.getApplicationContext(), false, false, true)
        var abandoned = false
        try {
            composeRule.setContent {
                rememberAttachmentTransferStateFlow(
                    controller = surface.controller,
                    messageIdHex = SWIPE_TEST_MESSAGE_ID,
                    attachmentIndex = 0,
                    initiallyAvailable = true,
                )
                error("Abandon composition before commit")
            }
        } catch (_: IllegalStateException) {
            abandoned = true
        }
        assertTrue(abandoned)
        val fresh = surface.controller.attachmentTransferState(SWIPE_TEST_MESSAGE_ID, 0, initiallyAvailable = false)
        try {
            assertEquals(AttachmentTransferState.Resolving, fresh.value)
        } finally {
            surface.controller.releaseAttachmentTransferState(SWIPE_TEST_MESSAGE_ID, 0)
        }
    }

    /** Two committed observers share one slot until the last observer disposes, then the slot retires cleanly. */
    @Test
    fun sharedCommittedObserversRetainStateUntilLastObserverDisposes() {
        val surface = swipeTestSurface(ApplicationProvider.getApplicationContext(), false, false, true)
        val showFirst = mutableStateOf(true)
        val showSecond = mutableStateOf(true)
        composeRule.setContent {
            if (showFirst.value) {
                rememberAttachmentTransferStateFlow(
                    controller = surface.controller,
                    messageIdHex = SWIPE_TEST_MESSAGE_ID,
                    attachmentIndex = 0,
                    initiallyAvailable = true,
                )
            }
            if (showSecond.value) {
                rememberAttachmentTransferStateFlow(
                    controller = surface.controller,
                    messageIdHex = SWIPE_TEST_MESSAGE_ID,
                    attachmentIndex = 0,
                    initiallyAvailable = false,
                )
            }
        }
        composeRule.runOnIdle { showFirst.value = false }
        composeRule.waitForIdle()
        val whileShared =
            surface.controller.attachmentTransferState(SWIPE_TEST_MESSAGE_ID, 0, initiallyAvailable = false)
        try {
            assertEquals(AttachmentTransferState.Available, whileShared.value)
        } finally {
            surface.controller.releaseAttachmentTransferState(SWIPE_TEST_MESSAGE_ID, 0)
        }

        composeRule.runOnIdle { showSecond.value = false }
        composeRule.waitForIdle()
        val afterLast =
            surface.controller.attachmentTransferState(SWIPE_TEST_MESSAGE_ID, 0, initiallyAvailable = false)
        try {
            assertEquals(AttachmentTransferState.Resolving, afterLast.value)
        } finally {
            surface.controller.releaseAttachmentTransferState(SWIPE_TEST_MESSAGE_ID, 0)
        }
    }
}
