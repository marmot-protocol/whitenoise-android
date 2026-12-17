package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendStatusFfi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises cancellation while the controller is waiting to submit a newer revision to MDK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
internal class OptimisticEditRollbackTest : ConversationSendRetryIntegrationFixture() {
    /** The first admission has returned, but its publication can finish while a newer edit is queued. */
    @Test
    fun cancellingReplacementResumesTrackingAnAdmittedEdit() = checkRestoredPublication("replacement")

    /** Submitting the same text reuses the token that the restored edit needs for its status check. */
    @Test
    fun cancellingSameTextReplacementResumesTrackingAfterTokenRelease() = checkRestoredPublication("first")

    /** Publish the earlier edit while its replacement waits, then verify the original token is checked. */
    private fun checkRestoredPublication(replacementText: String) =
        runMainFixtureTest { fixture ->
            var published = false
            val reads = mutableListOf<String>()
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, _, _ -> pendingLocalSend(listOf("edit-id")) },
                        statusReader = { _, _, token ->
                            reads += token
                            if (published) publishedNativeEditStatus("edit-id") else queuedNativeStatus()
                        },
                    ),
                )
            val target = controller.sendAndBeginEdit()
            controller.send("first")
            runCurrent()
            val admitted = requireNotNull(controller.optimisticEdits[target])
            assertEquals(MessageStatus.Pending, admitted.status)
            val token = requireNotNull(admitted.durableIntent).editClientToken
            assertEquals(token, reads.last())
            reads.clear()

            controller.pendingEditAdmissionMutex.withLock {
                val replacement =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        controller.admitPendingEdit(target, target, replacementText)
                    }
                val queued = requireNotNull(controller.optimisticEdits[target])
                assertNotEquals(admitted.attemptId, queued.attemptId)
                assertEquals(replacementText, queued.text)
                assertEquals(replacementText == "first", queued.durableIntent == admitted.durableIntent)
                published = true
                replacement.cancelAndJoin()
            }
            runCurrent()

            assertEquals("first", controller.optimisticEdits[target]?.text)
            assertEquals(listOf(token), reads)
            assertEquals(MessageStatus.Sent, controller.optimisticEdits[target]?.status)
        }

    /** Cancelling the older waiter first must preserve the failed revision and its retry action. */
    @Test
    fun cancellingBothWaitersOldestFirstRestoresFailedEditForRetry() =
        runMainFixtureTest { fixture ->
            val submissions = mutableListOf<String>()
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, text, _ ->
                            submissions += text
                            pendingLocalSend()
                        },
                        statusReader = { _, _, _ -> LocalSendStatusFfi.Rejected },
                    ),
                )
            val target = controller.sendAndBeginEdit()
            controller.send("first")
            runCurrent()
            val failed = requireNotNull(controller.optimisticEdits[target])
            assertEquals(MessageStatus.Failed, failed.status)

            controller.pendingEditAdmissionMutex.withLock {
                val retry = launch(start = CoroutineStart.UNDISPATCHED) { controller.retryFailedEdit(target, failed) }
                assertEquals(MessageStatus.Pending, controller.optimisticEdits[target]?.status)
                val replacement =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        controller.admitPendingEdit(target, target, "replacement")
                    }
                retry.cancelAndJoin()
                assertEquals("replacement", controller.optimisticEdits[target]?.text)
                replacement.cancelAndJoin()
            }

            assertEquals(failed, controller.optimisticEdits[target])
            settleNativePresentation()
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
            controller.retryFailedSend(controller.timeline.single())
            assertEquals(listOf("first", "first"), submissions)
        }
}
