package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.CollectionAdmissionFence
import dev.ipf.whitenoise.android.state.CollectionRecoveryTarget
import dev.ipf.whitenoise.android.state.DetachedReplyRecovery
import dev.ipf.whitenoise.android.state.RetiredCollectionDictation
import dev.ipf.whitenoise.android.state.RetiredCollectionDictations
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.collectionLifecycleController
import dev.ipf.whitenoise.android.state.finishMediaFixture
import dev.ipf.whitenoise.android.state.mediaSendReconciliationAppState
import dev.ipf.whitenoise.android.ui.conversation.DetachedChatReads
import dev.ipf.whitenoise.android.ui.conversation.detachedStagedSends
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Covers the history-only composer, including the explicit confirmation needed to stop waiting. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class UpgradeComposerNoticeScreenshotTest : ShotsComposeTest() {
    /** Waiting for a welcome is silent apart from the read-only explanation. */
    @Test fun awaitingUpgrade() {
        render(ReInitSuccessorStatusFfi.AWAITING)
        capture("awaiting")
        composeRule.onNodeWithText("Stop waiting").assertDoesNotExist()
    }

    /** Only explicit confirmation may permanently abandon the missing successor. */
    @Test fun missingUpgrade() {
        var confirmed = 0
        render(ReInitSuccessorStatusFfi.NOT_RECEIVED, dark = true) { confirmed++ }
        capture("missing")
        composeRule.onNodeWithText("Stop waiting").performClick()
        composeRule.onNodeWithText("Stop waiting for this chat?").assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        composeRule.waitForIdle()
        assertEquals(0, confirmed)
        composeRule.onNodeWithText("Stop waiting").performClick()
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(1, confirmed)
    }

    /** Dismissal leaves the prior messages readable without offering the destructive action again. */
    @Test fun dismissedUpgrade() {
        render(ReInitSuccessorStatusFfi.DISMISSED)
        capture("dismissed")
        composeRule.onNodeWithText("Stop waiting").assertDoesNotExist()
    }

    /** A retired chat exposes the words without hiding the action for a missing successor. */
    @Test fun recoveredDictation() {
        val target = CollectionRecoveryTarget("account", "group", CollectionAdmissionFence(Any()))
        val notices = RetiredCollectionDictations(Any())
        val reply = DetachedReplyRecovery(notices, target, "unsent words")
        notices.defer(reply, "token")
        notices.retire(target.account, target.group)
        val entry = notices.words.value.single()
        var discarded: RetiredCollectionDictation? = null
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                Surface {
                    UpgradeComposerNotice(
                        status = ReInitSuccessorStatusFfi.NOT_RECEIVED,
                        busy = false,
                        recovery = { RetiredDictationActions(entry) { discarded = it } },
                        onConfirm = {},
                    )
                }
            }
        }
        capture("unsent_dictation")
        composeRule.onNodeWithText("Stop waiting").assertIsDisplayed()
        composeRule.onNodeWithText("Show text").performClick()
        composeRule.onNodeWithText(entry.text).assertIsDisplayed()
        composeRule
            .onNodeWithText("You can no longer write in its chat. Copy the text if you still need it.")
            .assertIsDisplayed()
        composeRule.onNodeWithText("Copy").performClick()
        composeRule.waitForIdle()
        assertEquals(null, discarded)
        composeRule.onNodeWithText("Discard").performClick()
        assertEquals(entry, discarded)
    }

    /** Opening only the new chat must still expose the old notice, including after locking the app. */
    @Test fun lateSuccessorNotice() {
        val app = mediaSendReconciliationAppState()
        val controller = collectionLifecycleController(app)
        try {
            val registry = app.attachmentCollections
            val account = requireNotNull(controller.boundAccountRef)
            val target = CollectionRecoveryTarget(account, "af".repeat(16), registry.admissions)
            registry.retiredDictations.recover(target, "old words", retiredInStorage = true)
            var reads = 0
            app.detachedStagedSends.reads =
                DetachedChatReads(
                    sender = { _, _ -> null },
                    group = { _, _ -> if (++reads == 1) null else controller.group },
                    reply = { _, _, _ -> null },
                )
            composeRule.setContent {
                ShotsTheme(darkTheme = false) { Surface { SuccessorDictationNotice(controller) } }
            }
            composeRule.mainClock.advanceTimeBy(1_000L)
            composeRule.onNodeWithText("Show text").assertIsDisplayed()
            assertEquals(2, reads)
            composeRule.onRoot().captureRoboImage("src/test/snapshots/composer_upgrade_successor_dictation.png")
            composeRule.onNodeWithText("Show text").performClick()
            composeRule.onNodeWithText("old words").assertIsDisplayed()
            composeRule.runOnIdle { app.setAppLockScreenVisibleForTest(true) }
            composeRule.onNodeWithText("old words").assertDoesNotExist()
            composeRule.onNodeWithText("Show text").assertDoesNotExist()
            composeRule.runOnIdle { app.setAppLockScreenVisibleForTest(false) }
            composeRule.onNodeWithText("Discard").performClick()
            composeRule.onNodeWithText("Show text").assertDoesNotExist()
        } finally {
            runBlocking { finishMediaFixture(controller, app) }
        }
    }

    /** Renders the real composer notice with the current upgrade status from MDK. */
    private fun render(
        status: ReInitSuccessorStatusFfi,
        dark: Boolean = false,
        confirm: () -> Unit = {},
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark) {
                Surface { UpgradeComposerNotice(status, busy = false, onConfirm = confirm) }
            }
        }
    }

    /** Capture just the composer panel, independent of the host activity’s status and navigation bars. */
    private fun capture(name: String) {
        composeRule
            .onNodeWithTag("conversation.upgrade_notice")
            .captureRoboImage("src/test/snapshots/composer_upgrade_$name.png")
    }
}
