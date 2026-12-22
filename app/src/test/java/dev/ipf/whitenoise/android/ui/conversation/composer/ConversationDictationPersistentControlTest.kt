package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.speech.SpeechRecognizer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.audio.fail
import dev.ipf.whitenoise.android.audio.toConversationDictationFailure
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.NoticeOwner
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.TransientNotices
import dev.ipf.whitenoise.android.ui.common.GLOBAL_TRANSIENT_NOTICE_TAG
import dev.ipf.whitenoise.android.ui.common.TopNoticeRegion
import dev.ipf.whitenoise.android.ui.common.rememberTopNoticeSlot
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w320dp-h640dp-mdpi")
class ConversationDictationPersistentControlTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Provider segment processing stays visibly in dictation until a completion action is requested. */
    @Test
    fun listeningAndProcessingExposeCancelPasteAndSendActions() {
        val fixture = fixture(TextFieldValue("Draft", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        render(fixture)
        composeRule.onNodeWithTag(DICTATION_LISTENING_INDICATOR_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(DICTATION_PROGRESS_TAG).assertDoesNotExist()
        fixture.platform.listener.onReady()

        composeRule
            .onNodeWithTag(APP_DICTATION_CONTROL_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Dictating…"))
        val actions =
            listOf("Cancel", transcriptPasteLabel, "Send").map { label ->
                composeRule.onNodeWithContentDescription(label).assertIsDisplayed()
            }
        val centers = actions.map { it.getUnclippedBoundsInRoot().let { bounds -> (bounds.left + bounds.right) / 2 } }
        centers.zipWithNext().forEach { (first, second) -> assertEquals(48.dp, second - first) }
        actions.forEach { action ->
            val touch = action.fetchSemanticsNode().touchBoundsInRoot
            assertTrue("nominal touch width", touch.width >= with(composeRule.density) { 48.dp.toPx() })
            val bounds = action.getUnclippedBoundsInRoot()
            assertTrue(bounds.right - bounds.left >= 48.dp)
            assertTrue(bounds.bottom - bounds.top >= 48.dp)
        }
        composeRule.onNodeWithContentDescription("Record voice message").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Pause").assertDoesNotExist()
        composeRule.onNodeWithTag(DICTATION_LISTENING_INDICATOR_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(DICTATION_PROGRESS_TAG).assertDoesNotExist()

        fixture.platform.listener.onEndOfSpeech()

        composeRule
            .onNodeWithTag(APP_DICTATION_CONTROL_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Dictating…"))
        listOf("Cancel", transcriptPasteLabel, "Send").forEach { label ->
            composeRule.onNodeWithContentDescription(label).assertIsDisplayed()
        }
        composeRule.onNodeWithTag(DICTATION_LISTENING_INDICATOR_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(DICTATION_PROGRESS_TAG).assertDoesNotExist()

        composeRule.onNodeWithContentDescription("Send").performClick()

        composeRule.onNodeWithTag(DICTATION_LISTENING_INDICATOR_TAG).assertDoesNotExist()
        composeRule
            .onNodeWithContentDescription("Send")
            .assertIsDisplayed()
            .assertHasClickAction()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ProgressBarRangeInfo,
                    ProgressBarRangeInfo.Indeterminate,
                ),
            )
    }

    /** The selected completion action owns the only processing animation. */
    @Test
    fun tappedSendReplacesItsOwnIconWithTheProcessingIndicator() {
        val fixture = fixture(TextFieldValue("Draft", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        render(fixture)

        composeRule.onNodeWithContentDescription("Send").performClick()

        assertTrue(fixture.controller.state is ConversationDictationState.Processing)
        composeRule.onNodeWithTag(DICTATION_LISTENING_INDICATOR_TAG).assertDoesNotExist()
        val send = composeRule.onNodeWithContentDescription("Send").getUnclippedBoundsInRoot()
        val progress =
            composeRule
                .onNodeWithTag(DICTATION_PROGRESS_TAG, useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(progress.left >= send.left && progress.right <= send.right)
        assertTrue(progress.top >= send.top && progress.bottom <= send.bottom)
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Pause").assertDoesNotExist()
    }

    /** Pending processing advertises its selected action while both choices stay usable. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun processingChoiceCanSwitchWithSelectedAccessibleState() {
        val fixture = fixture(TextFieldValue("Draft", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        render(fixture, darkTheme = true, amoled = true)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/dictation_listening_floating_spacing.png")
        assertFloatingControlsHaveHorizontalInset()
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).assertIsEnabled()
        composeRule
            .onNodeWithContentDescription("Send")
            .assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        assertProcessingActionsAccessible("Send")
        composeRule.onRoot().captureRoboImage("src/test/snapshots/dictation_processing_send_editable.png")
        assertFloatingControlsHaveHorizontalInset()
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).performClick()
        composeRule.onNodeWithContentDescription("Send").assertIsEnabled()
        composeRule
            .onNodeWithContentDescription(transcriptPasteLabel)
            .assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        assertProcessingActionsAccessible(transcriptPasteLabel)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/dictation_processing_paste_editable.png")
        assertFloatingControlsHaveHorizontalInset()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun processingSendPlainDarkKeepsBothChoicesUsable() {
        val fixture = fixture(TextFieldValue("Draft", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        render(fixture, darkTheme = true, amoled = false)
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).assertIsEnabled()
        composeRule
            .onNodeWithContentDescription("Send")
            .assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        assertProcessingActionsAccessible("Send")
        composeRule.onRoot().captureRoboImage("src/test/snapshots/dictation_processing_send_editable_dark.png")
        assertFloatingControlsHaveHorizontalInset()
    }

    /** Pending processing advertises its selected action while both choices stay usable. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun processingChoiceLightLargeRtlKeepsBothChoicesUsable() {
        val fixture = fixture(TextFieldValue("Draft", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        render(fixture, fontScale = 2f, rtl = true, darkTheme = false)
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).assertIsEnabled()
        composeRule
            .onNodeWithContentDescription("Send")
            .assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        assertProcessingActionsAccessible("Send")
        composeRule
            .onRoot()
            .captureRoboImage("src/test/snapshots/dictation_processing_send_editable_light_large_rtl.png")
        assertFloatingControlsHaveHorizontalInset()
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).performClick()
        composeRule.onNodeWithContentDescription("Send").assertIsEnabled()
        composeRule
            .onNodeWithContentDescription(transcriptPasteLabel)
            .assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        assertProcessingActionsAccessible(transcriptPasteLabel)
        composeRule
            .onRoot()
            .captureRoboImage("src/test/snapshots/dictation_processing_paste_editable_light_large_rtl.png")
        assertFloatingControlsHaveHorizontalInset()
    }

    /** A draft conflict is resolved automatically and never exposes a second edit action. */
    @Test
    fun ambiguousMergeAppendsToLatestDraftWithoutAnEditAction() {
        val fixture = fixture(TextFieldValue("Original anchor", TextRange(8)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        fixture.platform.listener.onReady()
        fixture.platform.listener.onResult("dictated words")
        fixture.edit(TextFieldValue("Rewritten draft", TextRange(15)))
        fixture.controller.stop()
        render(fixture)

        assertEquals("Rewritten draft dictated words", fixture.draft.text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG).assertDoesNotExist()
    }

    /** Verifies navigation-owned listening remains visible and can still be cancelled. */
    @Test
    fun rootBarKeepsListeningSessionVisibleAndCancellable() {
        val fixture = fixture(TextFieldValue("Draft", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        fixture.platform.listener.onReady()
        render(fixture)

        composeRule
            .onNodeWithTag(APP_DICTATION_CONTROL_TAG)
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Dictating…",
                ),
            ).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Cancel").performClick()

        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** The first rendered uncertain-delivery state exposes recovered text without a second recovery action. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun uncertainDeliveryShowsStatusWithoutAnEditOrRetryAction() =
        runTest {
            var dispatches = 0
            val fixture =
                fixture(
                    TextFieldValue("Draft"),
                    deliveryScope = this,
                    send = { request ->
                        if (request.beginDispatch()) dispatches += 1
                        throw IllegalStateException("result unavailable")
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated words")
            runCurrent()
            render(fixture)

            assertEquals("dictated words Draft", fixture.draft.text)
            assertEquals(1, dispatches)
            val failed = fixture.controller.state as ConversationDictationState.Failed
            assertEquals(ConversationDictationFailure.DeliveryUnknown, failed.reason)
            assertEquals("dictated words", failed.retainedTranscript)
            composeRule
                .onNodeWithTag(APP_DICTATION_CONTROL_TAG)
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.StateDescription,
                        "Delivery not confirmed",
                    ),
                )
            composeRule.onNodeWithContentDescription("Retry").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Review dictated text").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Dismiss").performClick()
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** A definitely-unsent saved result releases the persistent failure control. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun blockedSendRecoversDraftAndReleasesPersistentControls() =
        runTest {
            var accepted = false
            val sent = mutableListOf<String>()
            val fixture =
                fixture(
                    TextFieldValue("Draft", TextRange(5)),
                    deliveryScope = this,
                    send = { request ->
                        if (accepted && request.beginDispatch()) {
                            sent += request.payload
                            true
                        } else {
                            false
                        }
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
            fixture.controller.send()
            fixture.platform.listener.onResult("dictated")
            runCurrent()
            render(fixture)
            assertEquals("Draft dictated", fixture.draft.text)
            composeRule.onNodeWithContentDescription(transcriptPasteLabel).assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Retry send").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Dismiss").assertDoesNotExist()
            composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG).assertDoesNotExist()
            assertTrue(sent.isEmpty())
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
        }

    /** A blocked send uses one live region while retaining accessible recovery commands. */
    @Test
    fun blockedSendAnnouncesThroughPillWhileRecoveryStaysAccessible() {
        val notices = TransientNotices { NoticeOwner(ACCOUNT, 1) }
        val floating = mutableStateOf(true)
        val fixture =
            fixture(
                TextFieldValue("Draft", TextRange(5)),
                draftWritesAvailable = false,
                onSendBlocked = { cause ->
                    assertEquals(null, cause)
                    notices.publish(
                        AppText.Resource(R.string.dictation_send_blocked),
                        null,
                        TransientNoticeKind.Information,
                    )
                },
            )
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        composeRule.setContent {
            WhiteNoiseTheme {
                Column {
                    TopNoticeRegion(rememberTopNoticeSlot(overlayInformation = true), notice = notices.transient)
                    val state = fixture.controller.state
                    if (floating.value) {
                        ConversationDictationPersistentControl(state, fixture.controller)
                    } else {
                        ConversationDictationCompactActions(state, fixture.controller)
                    }
                }
            }
        }
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.runOnIdle { fixture.platform.listener.onResult("dictated words") }
        assertEquals("Draft", fixture.draft.text)
        val failure = fixture.controller.state as ConversationDictationState.Failed
        assertEquals("dictated words", failure.retainedTranscript)

        val liveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        val blocked = ApplicationProvider.getApplicationContext<Context>().getString(R.string.dictation_send_blocked)
        composeRule.onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).assert(liveRegion)
        composeRule.onAllNodes(liveRegion, useUnmergedTree = true).assertCountEquals(1)
        composeRule.assertAccessibleRecovery(APP_DICTATION_CONTROL_TAG, blocked)

        composeRule.runOnIdle { floating.value = false }
        composeRule.onAllNodes(liveRegion, useUnmergedTree = true).assertCountEquals(1)
        composeRule.assertAccessibleRecovery(COMPOSER_DICTATION_COMPACT_ACTIONS_TAG, blocked)
        composeRule.runOnIdle { notices.dismiss(notices.transient) }
        composeRule.onAllNodes(liveRegion, useUnmergedTree = true).assertCountEquals(0)
        composeRule.assertAccessibleRecovery(COMPOSER_DICTATION_COMPACT_ACTIONS_TAG, blocked)
    }

    /** The app's sole live notice includes the retained Send failure's cause. */
    @Test
    fun blockedSendLiveNoticeAnnouncesOutcomeAndCause() = composeRule.assertBlockedSendLiveNoticeIncludesCause()

    /** Recognized text is recovered automatically without sending another writer's edits. */
    @Test
    fun blockedSendAutomaticallyRecoversIntoChangedDraftWithoutSending() {
        val fixture = fixture(TextFieldValue("Draft", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        fixture.controller.send()
        fixture.edit(TextFieldValue("Updated", TextRange(7)))
        fixture.platform.listener.onResult("dictated")
        render(fixture)
        assertEquals("Updated dictated", fixture.draft.text)
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Retry send").assertDoesNotExist()
        composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG).assertDoesNotExist()
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Edited or deleted saved text stays under ordinary composer ownership. */
    @Test
    fun editedSavedTranscriptKeepsNormalComposerWithoutFailureControls() {
        val fixture = fixture(TextFieldValue("Draft", TextRange(5)))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        fixture.controller.send()
        fixture.platform.listener.onResult("dictated")
        fixture.edit(TextFieldValue(""))
        fixture.controller.onAppForegrounded()
        render(fixture)
        composeRule.onNodeWithContentDescription("Retry send").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Dismiss").assertDoesNotExist()
        composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG).assertDoesNotExist()
        assertEquals("", fixture.draft.text)
        assertTrue(fixture.controller.state is ConversationDictationState.Idle)
    }

    /** Verifies provider-readiness feedback and cancellation fit at large font in RTL. */
    @Test
    fun readinessFeedbackFitsTheRootBarAtLargeFontRtl() {
        val fixture = fixture(TextFieldValue("Keep"), deferActivityReadiness = true)
        fixture.controller.requestProviderActivityStart(ACCOUNT, GROUP, fixture.draft)
        render(fixture, fontScale = 2f, rtl = true)

        val root = composeRule.onNodeWithTag(ROOT_TAG).getUnclippedBoundsInRoot()
        val control = composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG).getUnclippedBoundsInRoot()
        assertTrue(control.left >= root.left && control.right <= root.right)
        composeRule.onNodeWithContentDescription("Checking speech service…").assertIsDisplayed()
        val cancel =
            composeRule
                .onNodeWithContentDescription("Cancel dictation")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(cancel.left >= root.left && cancel.right <= root.right)
        assertTrue(cancel.right - cancel.left >= 36.dp)
    }

    /** Verifies the recovery and dismiss actions stay visible and touch-accessible in compact RTL. */
    @Test
    fun compactLargeFontRtlBarDoesNotClipItsActions() {
        val fixture = fixture(TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        render(fixture, fontScale = 2f, rtl = true)

        val root = composeRule.onNodeWithTag(ROOT_TAG).getUnclippedBoundsInRoot()
        listOf("Open the speech service", "Dismiss").forEach { label ->
            val action = composeRule.onNodeWithContentDescription(label).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(action.left >= root.left && action.right <= root.right)
            assertTrue(action.top >= root.top && action.bottom <= root.bottom)
            assertTrue(action.right - action.left >= 36.dp)
            assertTrue(action.bottom - action.top >= 48.dp)
        }
    }

    /** ERROR_SERVER after acceptance names the provider, not a connection it never attempted. */
    @Test
    fun serverFailureNamesTheProviderInsteadOfClaimingAConnectionFailure() {
        val fixture = fixture(TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        fixture.platform.listener.onError(SpeechRecognizer.ERROR_SERVER.toConversationDictationFailure())
        render(fixture)

        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG).assertIsDisplayed().assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                context.getString(R.string.dictation_provider_missing),
            ),
        )
        composeRule.onNodeWithText(context.getString(R.string.dictation_provider_missing)).assertIsDisplayed()
        composeRule.onAllNodesWithText(context.getString(R.string.dictation_network_error)).assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Open the speech service").assertIsDisplayed()
    }

    /** The embedded shell hides its retained label while the visible capsule keeps a text target. */
    @Test
    fun embeddedFailureDoesNotExposeItsHiddenRecoveryLabel() {
        val fixture = fixture(TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        fixture.platform.listener.onError(ConversationDictationFailure.ProviderUnavailable)
        render(fixture, embedded = true)

        val status =
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.dictation_provider_missing)
        composeRule.onAllNodesWithText(status, useUnmergedTree = true).assertCountEquals(0)
        composeRule.onNodeWithTag("composer-dictation-shell-control").assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status),
        )
        composeRule.onNodeWithContentDescription("Open the speech service").assertIsDisplayed()
    }

    /** Recognition failure keeps the unsent outcome explicit without a manual text-recovery action. */
    @Test
    fun partialSendFailureNamesBothUnsentOutcomeAndCause() =
        assertIncompleteSendFailureControls(ConversationDictationFailure.Network, R.string.dictation_network_error)

    /** Unsaved text remains protected, but recovery never asks to send an incomplete prefix. */
    @Test
    fun unsavedIncompleteSendFailureHasNoPartialSendConfirmation() =
        assertIncompleteSendFailureControls(ConversationDictationFailure.NoMatch, R.string.dictation_no_speech)

    /** A failure without a notice exposes both its status and the cause on the recovery control. */
    private fun assertIncompleteSendFailureControls(
        cause: ConversationDictationFailure,
        causeRes: Int,
    ) {
        val fixture = fixture(TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        val initial = fixture.controller.state
        render(
            fixture,
            fontScale = 2f,
            rtl = true,
            displayedState =
                ConversationDictationState.Failed(
                    requireNotNull(initial.sessionId),
                    requireNotNull(initial.target),
                    ConversationDictationFailure.SendBlocked,
                    "Recognized prefix",
                    cause = cause,
                    recognitionIncomplete = true,
                ),
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        val status =
            context.getString(R.string.dictation_send_blocked) + " · " +
                context.getString(causeRes)
        composeRule
            .onNodeWithTag(APP_DICTATION_CONTROL_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Retry send").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Dismiss").assertIsDisplayed()
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).performClick()
        composeRule.onNodeWithText("Incomplete dictation").assertDoesNotExist()
        composeRule.onNodeWithText("Send recognized text").assertDoesNotExist()
    }

    /** Error controls retain audio Retry and Dismiss without a manual text-recovery action. */
    @Test
    fun failedAudioPrefixOffersRetryAndDismissAtLargeRtl() {
        val fixture = fixture(TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        val initial = fixture.controller.state
        render(
            fixture,
            fontScale = 2f,
            rtl = true,
            displayedState =
                ConversationDictationState.Failed(
                    requireNotNull(initial.sessionId),
                    requireNotNull(initial.target),
                    ConversationDictationFailure.NoSpeech,
                    "Recognized prefix",
                    recognitionIncomplete = true,
                ),
        )
        listOf("Retry", "Dismiss").forEach { label ->
            val bounds = composeRule.onNodeWithContentDescription(label).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(bounds.right - bounds.left >= 36.dp)
            assertTrue(bounds.bottom - bounds.top >= 48.dp)
        }
    }

    /** Provider failure recovery never turns local draft recovery into a partial-send dialog. */
    @Test
    fun partialProviderFailureOffersLocalPasteWithoutConfirmation() {
        val fixture = fixture(TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        val initial = fixture.controller.state
        render(
            fixture,
            displayedState =
                ConversationDictationState.Failed(
                    requireNotNull(initial.sessionId),
                    requireNotNull(initial.target),
                    ConversationDictationFailure.SendBlocked,
                    "Recognized prefix",
                    cause = ConversationDictationFailure.ProviderUnavailable,
                    recognitionIncomplete = true,
                ),
        )
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).performClick()
        composeRule.onNodeWithTag("dictation-partial-send-dialog").assertDoesNotExist()
    }

    /** Completed recognition that failed validation must not be described as interrupted speech. */
    @Test
    fun completedSendValidationDoesNotShowIncompleteDictation() {
        val fixture = fixture(TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        val initial = fixture.controller.state
        render(
            fixture,
            displayedState =
                ConversationDictationState.Failed(
                    requireNotNull(initial.sessionId),
                    requireNotNull(initial.target),
                    ConversationDictationFailure.SendBlocked,
                    "Completed transcript",
                    cause = ConversationDictationFailure.Unknown,
                ),
        )
        composeRule.onNodeWithContentDescription("Retry send").performClick()
        composeRule.onAllNodesWithText("Incomplete dictation").assertCountEquals(0)
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).assertDoesNotExist()
    }

    /** Unknown recognition failures never offer an implicit or confirmed partial-prefix send. */
    @Test
    fun unknownRecognitionFailureHasNoPartialSendConfirmation() {
        val fixture = fixture(TextFieldValue(""))
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        val initial = fixture.controller.state
        render(
            fixture,
            displayedState =
                ConversationDictationState.Failed(
                    requireNotNull(initial.sessionId),
                    requireNotNull(initial.target),
                    ConversationDictationFailure.SendBlocked,
                    "Recognized prefix",
                    cause = ConversationDictationFailure.Unknown,
                    recognitionIncomplete = true,
                ),
        )
        composeRule.onNodeWithContentDescription(transcriptPasteLabel).performClick()
        composeRule.onNodeWithText("Incomplete dictation").assertDoesNotExist()
        composeRule.onNodeWithText("Send recognized text").assertDoesNotExist()
    }

    /** Edited saved text without retained audio has no confirmation action to offer. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun supersededTextOnlyFailureCannotOpenAnEmptyRetryDialog() =
        runTest {
            val fixture = fixture(TextFieldValue("Draft"), deliveryScope = this)
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
            fixture.controller.send()
            fixture.platform.listener.onResult("recognized")
            runCurrent()
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            fixture.edit(TextFieldValue("Edited"))
            render(fixture)
            composeRule.onNodeWithContentDescription("Retry send").assertDoesNotExist()
            composeRule.onNodeWithTag("dictation-partial-send-dialog").assertDoesNotExist()
            assertEquals("Edited", fixture.draft.text)
        }

    /** Read outages after a verified handoff cannot restore old dictation controls or transport. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun unreadableDraftAfterHandoffCannotRestoreMountedRetryAction() =
        runTest {
            var readUnavailable = false
            var sends = 0
            val fixture =
                fixture(
                    TextFieldValue("Draft", TextRange(5)),
                    deliveryScope = this,
                    onDraftRead = { check(!readUnavailable) },
                    send = {
                        sends++
                        false
                    },
                )
            fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
            fixture.controller.send()
            fixture.platform.listener.onResult("recognized")
            runCurrent()
            fixture.edit(TextFieldValue("Edited saved text"))
            render(fixture)
            composeRule.onNodeWithContentDescription("Retry send").assertDoesNotExist()
            composeRule.runOnIdle {
                readUnavailable = true
                fixture.controller.retry()
            }
            composeRule.onNodeWithContentDescription("Retry send").assertDoesNotExist()
            composeRule.runOnIdle {
                readUnavailable = false
                fixture.controller.onAppForegrounded()
            }
            composeRule.onNodeWithContentDescription("Retry send").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("Dismiss").assertDoesNotExist()
            assertTrue(fixture.controller.state is ConversationDictationState.Idle)
            assertEquals(1, sends)
            assertEquals("Edited saved text", fixture.draft.text)
        }

    /** The composed editor exposes both intended paste actions without giving them the same accessible name. */
    @Test
    fun clipboardAndTranscriptPasteHaveDistinctLocalizedNamesTogether() {
        val fixture = fixture(TextFieldValue())
        fixture.controller.requestStart(ACCOUNT, GROUP, fixture.draft)
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
            WhiteNoiseTheme {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = dev.ipf.whitenoise.android.core.MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> },
                    textState = rememberComposerTextState(draftKey = ACCOUNT to GROUP, initialDraft = TextFieldValue()),
                    draftKey = ACCOUNT to GROUP,
                    draftAccountRef = ACCOUNT,
                    draftGroupIdHex = GROUP,
                    dictationController = fixture.controller,
                    dictationAccountRef = ACCOUNT,
                    dictationGroupIdHex = GROUP,
                )
            }
        }
        composeRule
            .onAllNodesWithContentDescription(context.getString(R.string.paste_from_clipboard))
            .assertCountEquals(1)
        composeRule
            .onAllNodesWithContentDescription(context.getString(R.string.paste_dictation_transcript))
            .assertCountEquals(1)
        composeRule.onNodeWithTag("composer.paste").assertIsDisplayed()
    }
}

/** Floating chrome reserves breathing room without shrinking expanded touch targets. */
private fun ConversationDictationPersistentControlTest.assertFloatingControlsHaveHorizontalInset() {
    val capsule = composeRule.onNodeWithTag(APP_DICTATION_CONTROL_TAG).getUnclippedBoundsInRoot()
    val compact = composeRule.onNodeWithTag(COMPOSER_DICTATION_COMPACT_ACTIONS_TAG).getUnclippedBoundsInRoot()
    val labels = listOf("Cancel", transcriptPasteLabel, "Send")
    val controls = labels.associateWith { composeRule.onNodeWithContentDescription(it).getUnclippedBoundsInRoot() }
    val touches =
        labels.associateWith { composeRule.onNodeWithContentDescription(it).fetchSemanticsNode().touchBoundsInRoot }
    val details = "capsule=$capsule compact=$compact controls=$controls touch=$touches"
    assertTrue(details, compact.left >= capsule.left + 8.dp && compact.right <= capsule.right - 8.dp)
    controls.values.forEach { bounds ->
        assertTrue(details, bounds.left >= capsule.left && bounds.right <= capsule.right)
        assertTrue(details, bounds.top >= capsule.top && bounds.bottom <= capsule.bottom)
    }
    touches.values.forEach { bounds ->
        with(composeRule.density) {
            assertTrue(details, bounds.width >= 48.dp.toPx() && bounds.height >= 48.dp.toPx())
            assertTrue(details, bounds.left >= capsule.left.toPx() && bounds.right <= capsule.right.toPx())
        }
    }
}

/** Each completion choice is one compact labelled action; progress belongs to that action. */
private fun ConversationDictationPersistentControlTest.assertProcessingActionsAccessible(selectedLabel: String) {
    listOf("Send", transcriptPasteLabel).forEach { label ->
        composeRule.onAllNodesWithContentDescription(label).assertCountEquals(1)
        val action = composeRule.onNodeWithContentDescription(label)
        action.assertIsEnabled().assertHasClickAction()
        action.assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, label == selectedLabel))
        val bounds = action.getUnclippedBoundsInRoot()
        assertTrue(bounds.right - bounds.left >= 36.dp)
        assertTrue(bounds.bottom - bounds.top >= 48.dp)
    }
    composeRule.onNodeWithContentDescription(selectedLabel).assert(
        SemanticsMatcher.expectValue(
            SemanticsProperties.ProgressBarRangeInfo,
            ProgressBarRangeInfo.Indeterminate,
        ),
    )
}

private fun ConversationDictationPersistentControlTest.render(
    fixture: Fixture,
    fontScale: Float = 1f,
    rtl: Boolean = false,
    displayedState: ConversationDictationState? = null,
    darkTheme: Boolean? = null,
    amoled: Boolean = false,
    embedded: Boolean = false,
) {
    composeRule.setContent {
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density.density, fontScale),
            LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            WhiteNoiseTheme(
                darkTheme = darkTheme ?: androidx.compose.foundation.isSystemInDarkTheme(),
                amoled = amoled,
            ) {
                Box(Modifier.width(268.dp).testTag(ROOT_TAG)) {
                    ConversationDictationPersistentControl(
                        state = displayedState ?: fixture.controller.state,
                        controller = fixture.controller,
                        embedded = embedded,
                    )
                }
            }
        }
    }
}

/** Checks that the controls remain understandable and actionable after a notice. */
private fun ComposeContentTestRule.assertAccessibleRecovery(
    tag: String,
    status: String,
) {
    onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status))
    onNodeWithContentDescription("Retry send").assertHasClickAction().assertIsEnabled()
    onNodeWithContentDescription("Dismiss").assertHasClickAction().assertIsEnabled()
}

/** Supplies a real dictation controller with fake capture, transport and draft storage. */
private fun fixture(
    initial: TextFieldValue,
    deferActivityReadiness: Boolean = false,
    deliveryScope: CoroutineScope? = null,
    send: suspend (ConversationDictationSendRequest) -> Boolean = { false },
    onDraftRead: () -> Unit = {},
    draftWritesAvailable: Boolean = true,
    onSendBlocked: ((ConversationDictationFailure?) -> Unit)? = null,
): Fixture {
    val platform = FakePlatform(deferActivityReadiness)
    var draft = initial
    var revision = 0L
    val controller =
        ConversationDictationController(
            platform = platform,
            readDraft = { _, _ ->
                onDraftRead()
                ConversationDictationDraftSnapshot(draft, revision)
            },
            writeDraft = { _, _, expected, value ->
                if (!draftWritesAvailable || expected != revision) {
                    null
                } else {
                    draft = value
                    revision += 1L
                    revision
                }
            },
            providerDisclosureAccepted = { true },
            markProviderDisclosureAccepted = {},
            targetValidationScope = deliveryScope,
            sendTranscriptIfOriginUnchanged = send,
            onSendBlocked = onSendBlocked,
            scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
        )
    return Fixture(
        controller = controller,
        platform = platform,
        readDraft = { draft },
        editDraft = { value ->
            draft = value
            revision += 1L
        },
    )
}

/** Exercises the app state callback and both visible notice presentations with the same retained Send. */
private fun ComposeContentTestRule.assertBlockedSendLiveNoticeIncludesCause() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val draft = TextFieldValue("Draft", TextRange(5))
    val store = DraftStore(NoOpDraftPersistence).apply { set(ACCOUNT, GROUP, draft) }
    val accountId = "01".repeat(32)
    val appState =
        ShotsFixtures.appState(
            accounts = listOf(ShotsFixtures.account(ACCOUNT, accountId)),
            activeAccountRef = ACCOUNT,
            context = context,
            accountIdHexResolver = { accountId },
            draftStore = store,
        )
    val controller = appState.conversationDictation
    val renderPill = mutableStateOf(true)
    val target = ConversationDictationTarget(ACCOUNT, GROUP, draft, 0L, ConversationDictationMode.InApp)
    setContent {
        WhiteNoiseTheme {
            Column {
                TopNoticeRegion(
                    rememberTopNoticeSlot(overlayInformation = renderPill.value),
                    notice = appState.transientNotice,
                )
                ConversationDictationPersistentControl(controller.state, controller)
            }
        }
    }
    runOnIdle {
        controller.state = ConversationDictationState.Processing(1L, target)
        controller.completion.intent.choose(ConversationDictationDeliveryMode.SendOnFinish)
        controller.fail(
            1L,
            target,
            ConversationDictationFailure.Network,
            retainedTranscript = "dictated words",
            attemptRecovery = false,
        )
    }
    val failure = controller.state as ConversationDictationState.Failed
    assertEquals(ConversationDictationFailure.SendBlocked, failure.reason)
    assertEquals(ConversationDictationFailure.Network, failure.cause)
    assertEquals("dictated words", failure.retainedTranscript)
    assertEquals(draft, store.getDraft(ACCOUNT, GROUP)?.textFieldValue)

    val blocked = context.getString(R.string.dictation_send_blocked)
    val cause = context.getString(R.string.dictation_network_error)
    val liveRegion = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
    val pill = onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG)
    pill.assert(liveRegion).assertTextContains(blocked, substring = true)
    onAllNodes(liveRegion, useUnmergedTree = true).assertCountEquals(1)
    assertAccessibleRecovery(APP_DICTATION_CONTROL_TAG, "$blocked · $cause")
    pill.assert(hasText(cause, substring = true) or hasContentDescription(cause, substring = true))
    pill.assertTextEquals("$blocked · $cause")

    runOnIdle { renderPill.value = false }
    onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).assert(liveRegion).assertTextEquals("$blocked · $cause")
    onAllNodes(liveRegion, useUnmergedTree = true).assertCountEquals(1)

    runOnIdle { appState.clearTransientNotice() }
    onAllNodes(liveRegion, useUnmergedTree = true).assertCountEquals(0)
    assertAccessibleRecovery(APP_DICTATION_CONTROL_TAG, "$blocked · $cause")
}

private data class Fixture(
    val controller: ConversationDictationController,
    val platform: FakePlatform,
    private val readDraft: () -> TextFieldValue,
    private val editDraft: (TextFieldValue) -> Unit,
) {
    val draft: TextFieldValue
        get() = readDraft()

    fun edit(value: TextFieldValue) = editDraft(value)
}

@Suppress("MaxLineLength")
private class FakePlatform(
    private val deferActivityReadiness: Boolean,
) : ConversationDictationPlatform {
    lateinit var listener: ConversationDictationRecognitionListener

    override fun hasRecordAudioPermission() = true

    override fun recognitionAvailable() = true

    override fun checkRecognitionActivity(callback: (Boolean) -> Unit): ConversationDictationTimeoutHandle {
        if (!deferActivityReadiness) callback(true)
        return ConversationDictationTimeoutHandle {}
    }

    override fun createSession(
        // Keep provider completion controllable through the original callback receiver.
        listener: ConversationDictationRecognitionListener,
    ): ConversationDictationRecognitionSession {
        this.listener = listener
        return object : ConversationDictationRecognitionSession {
            override fun start() = Unit

            override fun stop() = Unit

            override fun cancel() = Unit

            override fun destroy() = Unit
        }
    }
}

private val transcriptPasteLabel: String
    get() = ApplicationProvider.getApplicationContext<Context>().getString(R.string.paste_dictation_transcript)

private const val ACCOUNT = "account"
private const val GROUP = "group"
private const val ROOT_TAG = "dictation-strip-test-root"
