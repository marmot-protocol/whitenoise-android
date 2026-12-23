package dev.ipf.whitenoise.android.ui.navigation

import android.app.NotificationManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.composer.APP_DICTATION_CONTROL_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationDictationPersistentControl
import dev.ipf.whitenoise.android.ui.conversation.composer.DICTATION_CONTINUE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.DICTATION_LISTENING_INDICATOR_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.DictationControlFacts
import dev.ipf.whitenoise.android.ui.setFeatureScaledContent
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
internal class DictationFollowUpScreenshotTest : DictationNavigationRenderFixture() {
    @Test fun followUpLight() = capture(dark = false)

    @Test fun followUpAmoledLargeRtl() = capture(dark = true)

    @Test fun pasteKeepsActionsFixedWithMotion() = assertStableHandoff(transcriptPasteLabel, motion = true)

    @Test fun sendKeepsActionsFixedWithMotion() = assertStableHandoff("Send", motion = true)

    @Test fun pasteKeepsActionsFixedWithoutMotion() = assertStableHandoff(transcriptPasteLabel, motion = false)

    @Test fun sendKeepsActionsFixedWithoutMotion() = assertStableHandoff("Send", motion = false)

    /** The notification notice must leave space for dictation actions even at double font size. */
    @Test fun shortWindowKeepsControlsAboveNotificationRecovery() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        shadowOf(manager).setNotificationsEnabled(false)
        val fixture = Fixture()
        val controller = fixture.controller
        controller.requestStart(
            DictationNavigationFixtureValues.ACCOUNT,
            DictationNavigationFixtureValues.GROUP,
            fixture.draft,
        )
        fixture.platform.listener.onReady()
        composeRule.setFeatureScaledContent(fontScale = 2f, rtl = true) {
            Surface(Modifier.size(320.dp, 180.dp)) {
                DictationNoticeRegion(showNotice = true) {
                    Box(Modifier.padding(12.dp), contentAlignment = Alignment.BottomCenter) {
                        ConversationDictationPersistentControl(controller.state, controller)
                    }
                }
            }
        }
        composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/dictation_short_notice_large_rtl.png")
    }

    private fun assertStableHandoff(
        action: String,
        motion: Boolean,
    ) {
        val fixture =
            Fixture().apply {
                platform.callerAudio = true
                platform.deferCaptureClose = true
            }
        val controller = fixture.controller
        controller.requestStart(
            DictationNavigationFixtureValues.ACCOUNT,
            DictationNavigationFixtureValues.GROUP,
            fixture.draft,
        )
        fixture.platform.listener.onReady()
        composeRule.setFeatureShotContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides motion) {
                ConversationDictationPersistentControl(controller.state, controller)
            }
        }

        val capsule = composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG)
        val labels = listOf("Cancel", transcriptPasteLabel, "Send")
        val measured = listOf(capsule) + labels.map { composeRule.onNodeWithContentDescription(it) }
        val originalBounds = measured.map { it.getUnclippedBoundsInRoot() }
        val resume = composeRule.onNodeWithTag(DICTATION_CONTINUE_TAG, useUnmergedTree = true)
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithContentDescription(action).performClick()

        // The recorder has not acknowledged closure. No leading command can take over yet.
        composeRule.mainClock.advanceTimeBy(256)
        resume.assertDoesNotExist()
        assertEquals(originalBounds, measured.map { it.getUnclippedBoundsInRoot() })
        composeRule.runOnIdle { checkNotNull(fixture.platform.closeCapture).invoke() }
        repeat(16) {
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals(originalBounds, measured.map { it.getUnclippedBoundsInRoot() })
        }
        resume.assertIsDisplayed().performClick()
        repeat(16) {
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals(originalBounds, measured.map { it.getUnclippedBoundsInRoot() })
        }
        resume.assertDoesNotExist()
        composeRule.onNodeWithTag(DICTATION_LISTENING_INDICATOR_TAG, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun capture(dark: Boolean) {
        val fixture = Fixture()
        val controller = fixture.controller
        controller.requestStart(
            DictationNavigationFixtureValues.ACCOUNT,
            DictationNavigationFixtureValues.GROUP,
            fixture.draft,
        )
        val state = ConversationDictationState.Processing(1L, requireNotNull(controller.state.target))
        val processing =
            DictationControlFacts(
                captureInProgress = false,
                deliveryInProgress = false,
                completionActionsEnabled = false,
                processingDeliveryMode = ConversationDictationDeliveryMode.PasteIntoDraft,
                recoveryHandedToComposer = false,
                continueAvailable = true,
                keepsLeadingSlot = true,
            )
        val closing = processing.copy(continueAvailable = false)
        composeRule.setFeatureScaledContent(
            darkTheme = dark,
            amoled = dark,
            fontScale = if (dark) 2f else 1f,
            rtl = dark,
        ) {
            Surface {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ConversationDictationPersistentControl(state, controller, facts = closing)
                    ConversationDictationPersistentControl(state, controller, facts = processing)
                    ConversationDictationPersistentControl(
                        state,
                        controller,
                        facts =
                            processing.copy(
                                processingDeliveryMode = ConversationDictationDeliveryMode.SendOnFinish,
                            ),
                    )
                    ConversationDictationPersistentControl(
                        state,
                        controller,
                        facts =
                            processing.copy(
                                captureInProgress = true,
                                completionActionsEnabled = true,
                                processingDeliveryMode = null,
                                continueAvailable = false,
                                previousPending = true,
                            ),
                    )
                }
            }
        }
        val variant = if (dark) "amoled_large_rtl" else "light"
        composeRule.onRoot().captureRoboImage("src/test/snapshots/dictation_follow_up_$variant.png")
    }
}
