package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.state.ConversationActionFixtures
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageHidePreferences
import dev.ipf.whitenoise.android.state.MessageHideSecureStore
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.deleteMessageResult
import dev.ipf.whitenoise.android.state.hiddenMessageIdsState
import dev.ipf.whitenoise.android.state.hydratedRecord
import dev.ipf.whitenoise.android.state.submitBatchDelete
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteAttempt
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationKind
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageActionItem
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.SecretKey
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** An open profile updates when a real message removal is rolled back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ProfileGroupLastMessageLocalHideTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val newest = hydratedRecord(MESSAGE_ID, 20uL, "newest message", TARGET_ID).copy(groupIdHex = GROUP_ID)
    private val older = hydratedRecord("f0".repeat(32), 10uL, "older message", TARGET_ID).copy(groupIdHex = GROUP_ID)
    private val newestAction = TimelineProjector.toAppMessageRecord(newest)
    private val reads = AtomicInteger()

    /** A failed secure write restores the message excluded while Delete for me was pending. */
    @Test
    fun aFailedLocalHideRestoresTheNewestMessageInTheOpenProfile() = checkLocalHideRollback(cancelDuringWrite = false)

    /** An interrupted batch still releases unfinished hides when the admitted write fails to persist. */
    @Test
    fun cancellingAFailedLocalHideRestoresTheNewestMessage() = checkLocalHideRollback(cancelDuringWrite = true)

    /** A rejected batch delete restores the message excluded by the batch's pending ID. */
    @Test
    fun aFailedBatchDeleteForEveryoneRestoresTheNewestMessage() = checkRemoteDeleteRollback(batch = true)

    /** A rejected single delete restores the message excluded by its optimistic tombstone. */
    @Test
    fun aFailedSingleDeleteForEveryoneRestoresTheNewestMessage() = checkRemoteDeleteRollback(batch = false)

    /** A failed single delete triggers a new read even if the tombstone never reaches a rendered frame. */
    @Test
    fun sameSnapshotDeleteFailureRefreshesTheOpenProfile() =
        withConversation { appState, conversation ->
            openProfile(appState)
            awaitMessage("newest message")
            val initialReads = reads.get()
            composeRule.runOnIdle {
                Snapshot.withMutableSnapshot {
                    val outcome = runBlocking { conversation.deleteMessageResult(newestAction, presentFailure = false) }
                    assertTrue(outcome.isFailure)
                }
            }
            composeRule.waitUntil(5_000L) { reads.get() > initialReads }
            awaitMessage("newest message")
        }

    /** Holds encryption in the real hide store until the profile displays what the batch excludes. */
    private fun checkLocalHideRollback(cancelDuringWrite: Boolean) {
        val writeStarted = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        MessageHideSecureStore.installKeyProvider(
            object : SecureStoreKeyProvider {
                override fun secretKey(): SecretKey {
                    writeStarted.countDown()
                    check(releaseWrite.await(20, TimeUnit.SECONDS)) { "test did not release secure hide write" }
                    throw ProviderException("secure write failed")
                }
            },
        )
        try {
            withConversation { appState, conversation ->
                // The profile can use its already-known hide list while the new secure write holds the store.
                val key = checkNotNull(MessageHidePreferences.preferenceKey(TARGET_REF, GROUP_ID))
                appState.hiddenMessageIdsByAccountGroup.getOrPut(key) { hiddenMessageIdsState(emptySet()) }
                composeRule.runOnIdle {
                    conversation.submitBatchDelete(listOf(attempt(BatchDeleteOperationKind.HideLocally)), null) {}
                }
                composeRule.waitUntil(5_000L) { writeStarted.count == 0L }
                openProfile(appState)
                awaitMessage("older message")
                if (cancelDuringWrite) {
                    composeRule.runOnIdle { appState.mutationsScope.coroutineContext.cancelChildren() }
                }
                releaseWrite.countDown()

                awaitMessage("newest message")
                composeRule.runOnIdle {
                    val presentation = conversation.batchDeletePresentation
                    assertTrue(presentation.pendingIds.value.isEmpty())
                    assertTrue(presentation.pendingLocalHideIds.value.isEmpty())
                    assertEquals(cancelDuringWrite, presentation.retryState.value == null)
                }
            }
        } finally {
            releaseWrite.countDown()
            installLocalStoreTestKeys()
        }
    }

    /** Holds the actual single or batch MDK delete while the profile searches the stored history. */
    @Suppress("UNCHECKED_CAST") // Native suspend calls carry their continuation in the test proxy's last argument.
    private fun checkRemoteDeleteRollback(batch: Boolean) {
        val deleteReply = AtomicReference<Continuation<Unit>?>(null)
        try {
            withConversation(nativeDelete = { args ->
                check(deleteReply.compareAndSet(null, args.last() as Continuation<Unit>))
                COROUTINE_SUSPENDED
            }) { appState, conversation ->
                composeRule.runOnIdle {
                    if (batch) {
                        val attempts = listOf(attempt(BatchDeleteOperationKind.DeleteForEveryone))
                        conversation.submitBatchDelete(attempts, null) {}
                    } else {
                        appState.launchMutation {
                            conversation.deleteMessageResult(newestAction, presentFailure = false)
                        }
                    }
                }
                composeRule.waitUntil(5_000L) { deleteReply.get() != null }
                openProfile(appState)
                awaitMessage("older message")
                checkNotNull(deleteReply.getAndSet(null)).resumeWithException(IOException("native delete failed"))
                awaitMessage("newest message")
            }
        } finally {
            deleteReply.getAndSet(null)?.resumeWithException(IOException("test ended"))
        }
    }

    /** A real newest-message selection handed to the ordinary batch confirmation callback. */
    private fun attempt(operation: BatchDeleteOperationKind) =
        BatchDeleteAttempt(
            selection =
                BatchMessageSelection(
                    action =
                        BatchMessageActionItem(
                            messageId = MESSAGE_ID,
                            senderId = TARGET_ID,
                            senderDisplayName = "Member",
                            copyableText = null,
                            forwardableText = null,
                            canDeleteForEveryone = true,
                        ),
                    record = newestAction,
                    status = MessageStatus.Sent,
                    timelineOrder = newest.timelineAt,
                ),
            operation = operation,
        )

    /** Opens the real profile with the scripted history and releases the conversation after the scenario. */
    private fun withConversation(
        nativeDelete: (Array<out Any?>) -> Any? = { throw IOException("native delete failed") },
        run: (WhiteNoiseAppState, ConversationController) -> Unit,
    ) {
        val appState =
            ConversationActionFixtures.appState(
                ConversationActionFixtures.native { name, args ->
                    when (name) {
                        "subscribeEvents" -> ConversationActionFixtures.quietEvents()
                        "timelineMessages" -> {
                            reads.incrementAndGet()
                            TimelinePageFfi(listOf(older, newest), hasMoreBefore = false, hasMoreAfter = false)
                        }
                        "deleteMessage" -> nativeDelete(args)
                        else -> error("unexpected native call: $name")
                    }
                },
                activeAccountRef = TARGET_REF,
                marmotIoDispatcher = Dispatchers.Unconfined,
            )
        val conversation = runBlocking { ConversationActionFixtures.controller(appState) }
        appState.attachConversationController(conversation)
        appState.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), TARGET_REF)
        try {
            run(appState, conversation)
        } finally {
            conversation.onCleared()
            appState.runtimeMirrors.blocks.stop()
            appState.mutationsScope.cancel()
        }
    }

    /** Renders the last-message row wired to the actual profile reader and its refresh observers. */
    private fun openProfile(appState: WhiteNoiseAppState) {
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
    }

    /** Waits for the visible row after the asynchronous timeline lookup settles. */
    private fun awaitMessage(preview: String) {
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithText(preview, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
