package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ConversationActionFixtures
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult
import dev.ipf.whitenoise.android.state.hydratedRecord
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The loaded preview respects its deadline and live chat changes while confirmation is pending. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ProfileGroupLastMessageLoadedExpiryTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val subscriptionMayOpen = CountDownLatch(1)

    /** Releases the held native subscribe call so its thread does not outlive the test. */
    @After
    fun releaseSubscription() = subscriptionMayOpen.countDown()

    /** The preview and its open action leave at the deadline although no read has started. */
    @Test
    fun anExpiredFirstFramePreviewLeavesWhileTheSubscriptionOpens() {
        var reads = 0
        val appState =
            ConversationActionFixtures.appState(
                ConversationActionFixtures.native { name, _ ->
                    if (name == "subscribeEvents") subscriptionMayOpen.await(HOLD_SECONDS, TimeUnit.SECONDS)
                    error("unexpected or released native call: $name")
                },
            )
        appState.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), TARGET_REF)
        val expiresAtMillis = System.currentTimeMillis() + LIFETIME_MILLIS
        composeRule.setUiOtherContent {
            val controller =
                rememberProfileGroupLastMessageController(
                    appState = appState,
                    context = ProfileGroupContext(TARGET_REF, GROUP_ID, TARGET_ID),
                    presentationId = 1L,
                    canApply = { true },
                    find = { _, _ ->
                        reads++
                        ProfileGroupLastMessageResult.Exhausted
                    },
                    loaded = { ProfileGroupLastMessageResult.Found("answer", 7uL, "soon gone", expiresAtMillis) },
                )
            ProfileGroupLastMessageRow(state = controller.state, onOpen = {}, onRetry = {})
        }
        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG).assertExists()

        composeRule.mainClock.advanceTimeBy(LIFETIME_MILLIS + 1L)
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG).assertDoesNotExist()
        composeRule.onNodeWithText("soon gone", substring = true).assertDoesNotExist()
        assertEquals(0, reads)
    }

    /** A deletion the open chat has applied removes the preview before the subscription or any read starts. */
    @Test
    fun aDeletedFirstFramePreviewLeavesWhileTheSubscriptionOpens() {
        var reads = 0
        val appState =
            ConversationActionFixtures.appState(
                ConversationActionFixtures.native { name, _ ->
                    if (name == "subscribeEvents") subscriptionMayOpen.await(HOLD_SECONDS, TimeUnit.SECONDS)
                    error("unexpected or released native call: $name")
                },
            )
        appState.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), TARGET_REF)
        val message = hydratedRecord(MESSAGE_ID, 7uL, "soon gone", TARGET_ID).copy(groupIdHex = GROUP_ID)
        val controller = runBlocking { ConversationActionFixtures.controller(appState) }

        fun publish(record: TimelineMessageRecordFfi) {
            val page = TimelinePageFfi(listOf(record), hasMoreBefore = false, hasMoreAfter = false)
            runBlocking { controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true) }
        }
        publish(message)
        controller.markAuthoritativeTimelinePublishedForTest()
        appState.attachConversationController(controller)
        composeRule.setUiOtherContent {
            val preview =
                rememberProfileGroupLastMessageController(
                    appState = appState,
                    context = ProfileGroupContext(TARGET_REF, GROUP_ID, TARGET_ID),
                    presentationId = 1L,
                    canApply = { true },
                    find = { _, _ ->
                        reads++
                        ProfileGroupLastMessageResult.Exhausted
                    },
                )
            ProfileGroupLastMessageRow(state = preview.state, onOpen = {}, onRetry = {})
        }
        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG).assertExists()

        composeRule.runOnIdle { publish(message.copy(deleted = true)) }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG).assertDoesNotExist()
        composeRule.onNodeWithText("soon gone", substring = true).assertDoesNotExist()
        assertEquals(0, reads)
        controller.onCleared()
    }

    /** A newer live preview replaces the held confirmation, even when that read returns its stale answer later. */
    @Test
    fun aStaleConfirmationCannotRestoreThePreviousLoadedMessage() {
        val older = ProfileGroupLastMessageResult.Found("older", 7uL, "original preview", null)
        val newer = ProfileGroupLastMessageResult.Found("newer", 8uL, "new live preview", null)
        val loaded = mutableStateOf(older)
        val firstReadStarted = CompletableDeferred<Unit>()
        val staleAnswer = CompletableDeferred<ProfileGroupLastMessageResult.Found>()
        val staleAnswerReturned = CompletableDeferred<Unit>()
        val appState =
            ConversationActionFixtures.appState(
                ConversationActionFixtures.native { name, _ ->
                    check(name == "subscribeEvents") { "unexpected call: $name" }
                    ConversationActionFixtures.quietEvents()
                },
            )
        appState.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), TARGET_REF)
        var reads = 0

        try {
            composeRule.setUiOtherContent {
                val preview =
                    rememberProfileGroupLastMessageController(
                        appState = appState,
                        context = ProfileGroupContext(TARGET_REF, GROUP_ID, TARGET_ID),
                        presentationId = 1L,
                        canApply = { true },
                        find = { _, _ ->
                            if (++reads == 1) {
                                withContext(NonCancellable) {
                                    firstReadStarted.complete(Unit)
                                    staleAnswer.await().also { staleAnswerReturned.complete(Unit) }
                                }
                            } else {
                                newer
                            }
                        },
                        loaded = { loaded.value },
                    )
                ProfileGroupLastMessageRow(state = preview.state, onOpen = {}, onRetry = {})
            }
            composeRule.waitUntil { firstReadStarted.isCompleted }
            composeRule.onNodeWithText("original preview", substring = true).assertExists()

            composeRule.runOnIdle { loaded.value = newer }
            composeRule.onNodeWithText("new live preview", substring = true).assertExists()
            composeRule.onNodeWithText("original preview", substring = true).assertDoesNotExist()

            composeRule.runOnIdle { staleAnswer.complete(older) }
            composeRule.waitUntil { staleAnswerReturned.isCompleted }
            composeRule.onNodeWithText("new live preview", substring = true).assertExists()
            composeRule.onNodeWithText("original preview", substring = true).assertDoesNotExist()
            assertEquals(2, reads)
        } finally {
            staleAnswer.complete(older)
        }
    }

    private companion object {
        const val LIFETIME_MILLIS = 60_000L
        const val HOLD_SECONDS = 30L
    }
}
