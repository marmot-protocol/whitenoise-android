package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ConversationActionFixtures
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.hydratedRecord
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Local hides change which message can answer the profile across the lifetime of the open sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ProfileGroupLastMessageLocalHideTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A profile opened during a pending hide returns to the newest message when the durable hide fails. */
    @Test
    fun aFailedLocalHideRestoresTheNewestMessageInTheOpenProfile() {
        val newest = hydratedRecord(MESSAGE_ID, 20uL, "newest message", TARGET_ID).copy(groupIdHex = GROUP_ID)
        val older = hydratedRecord("f0".repeat(32), 10uL, "older message", TARGET_ID).copy(groupIdHex = GROUP_ID)
        val reads = AtomicInteger()
        val appState =
            ConversationActionFixtures.appState(
                ConversationActionFixtures.native { name, _ ->
                    check(name == "timelineMessages") { "unexpected native call: $name" }
                    reads.incrementAndGet()
                    TimelinePageFfi(listOf(older, newest), hasMoreBefore = false, hasMoreAfter = false)
                },
                activeAccountRef = TARGET_REF,
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        val conversation = runBlocking { ConversationActionFixtures.controller(appState) }
        appState.attachConversationController(conversation)
        appState.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), TARGET_REF)
        val presentation = conversation.batchDeletePresentation
        presentation.pendingLocalHideIds.value = setOf(newest.messageIdHex)

        try {
            composeRule.setUiOtherContent {
                val controller =
                    rememberProfileGroupLastMessageController(
                        appState = appState,
                        context = ProfileGroupContext(TARGET_REF, GROUP_ID, TARGET_ID),
                        presentationId = 1L,
                        canApply = { true },
                    )
                ProfileGroupLastMessageRow(state = controller.state, onOpen = {}, onRetry = {})
            }
            awaitMessage("older message")

            // The batch settles the failed write by dropping its pending ID without storing a hide.
            composeRule.runOnIdle { presentation.finishLocalHide(newest.messageIdHex, succeeded = false) }

            awaitMessage("newest message")
            val readsBeforeRollback = reads.get()
            composeRule.runOnIdle {
                // The observer can see the rollback even if admission and failure share one snapshot.
                Snapshot.withMutableSnapshot {
                    presentation.pendingLocalHideIds.value = setOf(newest.messageIdHex)
                    presentation.finishLocalHide(newest.messageIdHex, succeeded = false)
                }
            }
            composeRule.waitUntil(5_000L) { reads.get() > readsBeforeRollback }
            awaitMessage("newest message")
        } finally {
            conversation.onCleared()
            appState.runtimeMirrors.blocks.stop()
            appState.mutationsScope.cancel()
        }
    }

    /** Waits for the visible row after the asynchronous timeline lookup settles. */
    private fun awaitMessage(preview: String) {
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText(preview, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
