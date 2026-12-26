package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderWorkerBudget
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** Regression tests for head-vs-follower deadlock, pre-permit stampede, atomic WorkerPermit, and saturation UX. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationProviderStallRound4Test {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** A delayed head item (e.g. slow MIME or GIF fallback) never deadlocks when followers fill the byte budget. */
    @Test
    fun delayedHeadNeverDeadlocksWhenFollowersFillPendingCommitBudget() =
        withHarness { app, _ ->
            val tracker = DraftPreparationTracker(app, {}, maxPendingCommitBytes = 1_000L)
            val headResume = CompletableDeferred<Unit>()
            val followersFinishedReading = AtomicInteger(0)
            val commits = mutableListOf<Int>()

            tracker.launch("slot-0", isDocument = false) { prep ->
                // Simulate delayed safeGetType or NotEditable GIF fallback before entering withBoundedRead.
                headResume.await()
                var held: CommitByteReservation? = null
                try {
                    prep.withBoundedRead { reservation -> held = reservation }
                    held?.update(600L)
                    prep.awaitCommitTurn()
                    commits += 0
                } finally {
                    held?.release()
                }
            }
            for (index in 1..3) {
                tracker.launch("slot-$index", isDocument = false) { prep ->
                    var held: CommitByteReservation? = null
                    try {
                        prep.withBoundedRead { reservation ->
                            held = reservation
                            followersFinishedReading.incrementAndGet()
                        }
                        held?.update(600L)
                        prep.awaitCommitTurn()
                        commits += index
                    } finally {
                        held?.release()
                    }
                }
            }

            testScheduler.runCurrent()
            assertEquals("followers must saturate the budget while head is delayed", 2, followersFinishedReading.get())

            headResume.complete(Unit)
            app.awaitMutations()
            assertEquals("head and followers must commit in order without deadlock", listOf(0, 1, 2, 3), commits)
        }

    /** Simultaneous followers behind a stalled head cannot stampede past [PendingCommitByteBudget] via read permits. */
    @Test
    fun followerReadsDoNotStampedePastByteBudgetWhenReadPermitsContend() =
        withHarness { app, _ ->
            val tracker = DraftPreparationTracker(app, {}, maxPendingCommitBytes = 1_000L)
            val headEntered = CompletableDeferred<Unit>()
            val releaseHead = CompletableDeferred<Unit>()
            val followerReadsStarted = AtomicInteger(0)
            val commits = mutableListOf<Int>()

            tracker.launch("doc-0", isDocument = true) { prep ->
                var held: CommitByteReservation? = null
                try {
                    prep.withBoundedRead { reservation ->
                        held = reservation
                        headEntered.complete(Unit)
                        releaseHead.await()
                    }
                    prep.awaitCommitTurn()
                    commits += 0
                } finally {
                    held?.release()
                }
            }
            headEntered.await()

            for (index in 1..6) {
                tracker.launch("doc-$index", isDocument = true) { prep ->
                    var held: CommitByteReservation? = null
                    try {
                        prep.withBoundedRead { reservation ->
                            held = reservation
                            followerReadsStarted.incrementAndGet()
                        }
                        held?.update(500L)
                        prep.awaitCommitTurn()
                        commits += index
                    } finally {
                        held?.release()
                    }
                }
            }
            testScheduler.runCurrent()
            assertEquals(
                "conservative follower estimates must cap concurrent unread followers to 2",
                2,
                followerReadsStarted.get(),
            )

            releaseHead.complete(Unit)
            app.awaitMutations()
            assertEquals(listOf(0, 1, 2, 3, 4, 5, 6), commits)
        }

    /** Interleaving `markAbandoned(permit)` and `release(permit)` in either order never leaks abandoned counts. */
    @Test
    fun workerPermitMarkAbandonedAndReleaseNeverLeakInEitherOrder() =
        runTest(timeout = HARNESS_TIMEOUT_SECONDS.seconds) {
            val scheduler = Executors.newSingleThreadScheduledExecutor()
            val authority = "permit-order-${System.nanoTime()}.test"
            try {
                // Keep one live permit so the AuthorityBudget map entry stays alive across all interleavings.
                val keeper = requireNotNull(ProviderWorkerBudget.acquire(authority, 500L, scheduler))
                try {
                    repeat(6) { round ->
                        val permit = requireNotNull(ProviderWorkerBudget.acquire(authority, 500L, scheduler))
                        if (round % 2 == 0) {
                            // Release BEFORE late markAbandoned (the exact race that previously leaked +1).
                            ProviderWorkerBudget.release(permit)
                            ProviderWorkerBudget.markAbandoned(permit)
                        } else {
                            // Normal order: markAbandoned BEFORE release (and repeated calls stay idempotent).
                            ProviderWorkerBudget.markAbandoned(permit)
                            ProviderWorkerBudget.markAbandoned(permit)
                            ProviderWorkerBudget.release(permit)
                            ProviderWorkerBudget.release(permit)
                        }
                    }
                    val fresh = ProviderWorkerBudget.acquire(authority, 500L, scheduler)
                    assertNotNull("authority must not be bricked by abandoned-count leaks", fresh)
                    fresh?.let(ProviderWorkerBudget::release)
                } finally {
                    ProviderWorkerBudget.release(keeper)
                }
            } finally {
                scheduler.shutdownNow()
            }
        }

    /** A saturated single-document send surfaces unreadable-file feedback instead of failing silently. */
    @Test
    fun singleDocumentSaturationSurfacesUnreadableNoticeInsteadOfSilentDrop() =
        withHarness { app, controller ->
            val wedgedAuth = "single-sat-${System.nanoTime()}.test"
            val release = CountDownLatch(1)
            val abandoned =
                List(4) {
                    async {
                        runBoundedProviderRead(timeoutMs = PATIENT_TIMEOUT_MS, authority = wedgedAuth) {
                            release.awaitUninterruptibly(HARNESS_TIMEOUT_SECONDS)
                            Unit
                        }
                    }
                }.awaitAll()
            assertTrue(abandoned.all { it == ProviderReadResult.TimedOut })

            val sender =
                ConversationMediaSender(
                    app,
                    controller,
                    context,
                    fileBackedLimits = { null },
                    providerReadTimeoutMs = 300L,
                ) {}
            val rejected = AtomicBoolean(false)
            try {
                sender.sendStagedAttachments(
                    imageSlots = emptyList(),
                    documentUris = listOf(Uri.parse("content://$wedgedAuth/report.txt")),
                    caption = "hi",
                    onRejected = { rejected.set(true) },
                )
                app.awaitMutations()
                assertTrue("saturated single-document send must reject", rejected.get())
                assertEquals(
                    "saturated single-document send must present user feedback",
                    AppText.Resource(R.string.media_file_unreadable),
                    app.toast?.title,
                )
            } finally {
                release.countDown()
            }
        }

    /** Builds one isolated app and controller with a deterministic main dispatcher. */
    private fun withHarness(block: suspend TestScope.(WhiteNoiseAppState, ConversationController) -> Unit) =
        runTest(timeout = HARNESS_TIMEOUT_SECONDS.seconds) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val gateway = InMemoryMessageDraftGateway()
            val repository = MessageDraftRepository(gateway, EditorSessionStore(NoOpEditorStringStore), dispatcher)
            val app =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(NoOpDraftPersistence),
                    accountIdHexResolver = { null },
                    accounts = emptyList(),
                    activeAccountRef = ACCOUNT,
                    messageDraftRepository = repository,
                )
            val group = conversationTimelineTestGroup().copy(groupIdHex = "f".repeat(64))
            val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
            try {
                block(app, controller)
            } finally {
                controller.onCleared()
                withContext(NonCancellable) { app.mutationsScope.coroutineContext[Job]?.cancelAndJoin() }
                Dispatchers.resetMain()
            }
        }

    /** Joins every currently active app mutation job. */
    private suspend fun WhiteNoiseAppState.awaitMutations() {
        requireNotNull(mutationsScope.coroutineContext[Job]).children.toList().joinAll()
    }

    private companion object {
        const val ACCOUNT = "account"
        const val HARNESS_TIMEOUT_SECONDS = 20L
    }
}
