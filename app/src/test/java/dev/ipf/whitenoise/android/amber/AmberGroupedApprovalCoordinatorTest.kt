package dev.ipf.whitenoise.android.amber

import android.content.Intent
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Grouped (batched) Amber approval sessions: admission, correlation, cancellation and timeouts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // Grouped prompt lifecycle scenarios share one process-wide coordinator fixture.
class AmberGroupedApprovalCoordinatorTest : AmberCoordinatorTestBase() {
    @Before
    fun pinGroupedSignerForSession() {
        pinGroupedAmber(
            accounts =
                arrayOf(
                    "account-a",
                    "account-b",
                    "cold-account",
                    "short-grace-account",
                    "slow-launch-account",
                    "rate-budget-account",
                    "unavailable-budget-account",
                    "private-account-marker",
                    "locked-account",
                    "race-account",
                ),
        )
    }

    /** A simultaneous cold burst opens Amber once, then merges every remaining request exactly once. */
    @Test
    fun groupedBurstWaitsForColdSignerBeforeMergingEveryRequestExactlyOnce() {
        AmberActivityCoordinator.detach(coordinatorLauncher)
        val signer = LifecycleCountingLauncher()
        coordinatorLauncher = signer
        AmberActivityCoordinator.attach(context, coordinatorLauncher)

        val requestIds = List(7) { index -> "cold-burst-$index" }
        val outcomes = requestIds.associateWith { AtomicReference<AmberActivityCoordinator.Outcome>() }
        val ready = CountDownLatch(requestIds.size)
        val start = CountDownLatch(1)
        val done = CountDownLatch(requestIds.size)
        requestIds.forEach { requestId ->
            Thread {
                ready.countDown()
                start.await()
                outcomes.getValue(requestId).set(
                    AmberActivityCoordinator.awaitApproval(
                        groupedCryptoIntent(requestId, currentUser = "cold-account"),
                        timeoutMs = 5_000,
                        requestId = requestId,
                        allowGrouping = true,
                    ),
                )
                done.countDown()
            }.start()
        }

        assertTrue(ready.await(2, TimeUnit.SECONDS))
        start.countDown()
        val admissionDeadline = System.currentTimeMillis() + 2_000
        while (
            AmberActivityCoordinator.groupedPendingCountForTest() < requestIds.size &&
            System.currentTimeMillis() < admissionDeadline
        ) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }

        assertEquals(requestIds.size, AmberActivityCoordinator.groupedPendingCountForTest())
        assertEquals(1, awaitLaunchCount(1, signer.launched).size)
        assertEquals("only the bootstrap request may open a cold signer screen", 1, signer.onCreateCount)

        signer.activityReady = true
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(AmberActivityCoordinator.GROUPED_SESSION_BOOTSTRAP_MS + 1),
        )
        // Pending admission precedes session registration on each worker.
        // Drain late registration posts before asserting the complete warm burst.
        awaitLaunchCount(requestIds.size, signer.launched)
        assertEquals(1, signer.onCreateCount)
        assertEquals(requestIds.size - 1, signer.onNewIntentCount)
        assertEquals(requestIds.size, signer.launched.size)

        deliverGroupedResults(requestIds)

        assertTrue(done.await(2, TimeUnit.SECONDS))
        requestIds.forEach { requestId ->
            val outcome = outcomes.getValue(requestId).get() as AmberActivityCoordinator.Outcome.Completed
            assertTrue(outcome.resultOk)
            assertEquals("value-$requestId", outcome.data?.getStringExtra(Nip55.EXTRA_RESULT))
        }
    }

    /** Completes a grouped approval with one correlated result for every [requestIds] entry. */
    private fun deliverGroupedResults(requestIds: List<String>) {
        val aggregate =
            JSONArray().apply {
                requestIds.forEach { requestId ->
                    put(JSONObject().put("id", requestId).put("result", "value-$requestId"))
                }
            }
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_RESULTS, aggregate.toString()),
        )
    }

    @Test
    fun waiterThatExpiresBeforeMergeIsUnavailableAndNeverLaunched() {
        val bootstrap = AtomicReference<AmberActivityCoordinator.Outcome>()
        val waiter = AtomicReference<AmberActivityCoordinator.Outcome>()
        val bootstrapDone = CountDownLatch(1)
        val waiterDone = CountDownLatch(1)

        Thread {
            bootstrap.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("short-grace-bootstrap", currentUser = "short-grace-account"),
                    timeoutMs = 5_000,
                    requestId = "short-grace-bootstrap",
                    allowGrouping = true,
                ),
            )
            bootstrapDone.countDown()
        }.start()
        awaitLaunchCount(1)

        Thread {
            waiter.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("short-grace-waiter", currentUser = "short-grace-account"),
                    timeoutMs = 100,
                    requestId = "short-grace-waiter",
                    allowGrouping = true,
                ),
            )
            waiterDone.countDown()
        }.start()

        assertTrue(waiterDone.await(2, TimeUnit.SECONDS))
        assertEquals(AmberActivityCoordinator.Outcome.AdmissionUnavailable, waiter.get())
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(AmberActivityCoordinator.GROUPED_SESSION_BOOTSTRAP_MS + 1),
        )
        assertEquals(1, launches.size)

        AmberActivityCoordinator.deliverResult(resultOk = false, data = null)
        assertTrue(bootstrapDone.await(2, TimeUnit.SECONDS))
        assertFalse((bootstrap.get() as AmberActivityCoordinator.Outcome.Completed).resultOk)
    }

    @Test
    fun timeoutDuringLaunchIsAmbiguousAndCannotBecomeRetryable() {
        AmberActivityCoordinator.detach(coordinatorLauncher)
        lateinit var worker: Thread
        val slowLauncher =
            SlowLauncher {
                // Timeout normalization must wait for the launch monitor held by this callback.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (worker.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.sleep(1)
                }
                assertEquals(Thread.State.BLOCKED, worker.state)
            }
        coordinatorLauncher = slowLauncher
        AmberActivityCoordinator.attach(context, coordinatorLauncher)
        val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)

        worker =
            Thread {
                outcome.set(
                    AmberActivityCoordinator.awaitApproval(
                        groupedCryptoIntent("slow-launch", currentUser = "slow-launch-account"),
                        // The coordinator's deadline is real time; this only has to outlast posting the launch.
                        timeoutMs = SLOW_LAUNCH_TIMEOUT_MS,
                        requestId = "slow-launch",
                        allowGrouping = true,
                    ),
                )
                done.countDown()
            }
        worker.start()

        val launchDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (slowLauncher.launched.isEmpty() && System.nanoTime() < launchDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(1, slowLauncher.launched.size)
        assertEquals(AmberActivityCoordinator.Outcome.TimedOut, outcome.get())
    }

    @Test
    fun sixthSequentialGroupedSessionWaitsInsteadOfOpeningAnotherSignerScreen() {
        val currentUser = "rate-budget-account"
        val diagnostics = ConcurrentLinkedQueue<AmberApprovalDiagnostic>()
        AmberApprovalDiagnostics.observeForTest(diagnostics::add)
        repeat(AmberActivityCoordinator.MAX_GROUPED_SCREEN_STARTS) { index ->
            val requestId = "rate-budget-$index"
            val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
            val done = CountDownLatch(1)
            Thread {
                outcome.set(
                    AmberActivityCoordinator.awaitApproval(
                        groupedCryptoIntent(requestId, currentUser),
                        timeoutMs = 5_000,
                        requestId = requestId,
                        allowGrouping = true,
                    ),
                )
                done.countDown()
            }.start()
            awaitLaunchCount(index + 1)
            AmberActivityCoordinator.deliverResult(
                resultOk = true,
                data = Intent().putExtra(Nip55.EXTRA_ID, requestId).putExtra(Nip55.EXTRA_RESULT, "value-$index"),
            )
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertTrue((outcome.get() as AmberActivityCoordinator.Outcome.Completed).resultOk)
        }

        val blocked = AtomicReference<AmberActivityCoordinator.Outcome>()
        val blockedDone = CountDownLatch(1)
        Thread {
            blocked.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("rate-budget-blocked", currentUser),
                    timeoutMs = 250,
                    requestId = "rate-budget-blocked",
                    allowGrouping = true,
                ),
            )
            blockedDone.countDown()
        }.start()

        assertTrue(blockedDone.await(2, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(AmberActivityCoordinator.MAX_GROUPED_SCREEN_STARTS, launches.size)
        assertEquals(AmberActivityCoordinator.Outcome.AdmissionUnavailable, blocked.get())
        assertTrue(
            diagnostics.any {
                it.sessionState == AmberGroupedSessionState.ADMISSION_WAIT &&
                    it.terminal == AmberApprovalTerminal.UNAVAILABLE
            },
        )
    }

    @Test
    fun unavailableLauncherDoesNotConsumeTheScreenStartBudget() {
        AmberActivityCoordinator.detach(coordinatorLauncher)
        repeat(AmberActivityCoordinator.MAX_GROUPED_SCREEN_STARTS) { index ->
            assertEquals(
                AmberActivityCoordinator.Outcome.NoForegroundActivity,
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("unavailable-budget-$index", currentUser = "unavailable-budget-account"),
                    timeoutMs = 200,
                    requestId = "unavailable-budget-$index",
                    allowGrouping = true,
                ),
            )
        }

        AmberActivityCoordinator.attach(context, coordinatorLauncher)
        val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        Thread {
            outcome.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("unavailable-budget-real", currentUser = "unavailable-budget-account"),
                    timeoutMs = 5_000,
                    requestId = "unavailable-budget-real",
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()

        awaitLaunchCount(1)
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data =
                Intent()
                    .putExtra(Nip55.EXTRA_ID, "unavailable-budget-real")
                    .putExtra(Nip55.EXTRA_RESULT, "value"),
        )
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue((outcome.get() as AmberActivityCoordinator.Outcome.Completed).resultOk)
    }

    @Test
    fun groupedApprovalDiagnosticsContainOnlyCategoricalSessionState() {
        val diagnostics = ConcurrentLinkedQueue<AmberApprovalDiagnostic>()
        AmberApprovalDiagnostics.observeForTest(diagnostics::add)
        val requestId = "private-request-marker"
        val currentUser = "private-account-marker"
        val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        Thread {
            outcome.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent(requestId, currentUser),
                    timeoutMs = 5_000,
                    requestId = requestId,
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()

        awaitLaunchCount(1)
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_ID, requestId).putExtra(Nip55.EXTRA_RESULT, "private-result-marker"),
        )
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue((outcome.get() as AmberActivityCoordinator.Outcome.Completed).resultOk)

        assertTrue(diagnostics.isNotEmpty())
        assertTrue(diagnostics.all { it.operationType == SignerOp.Nip44Encrypt.intentType })
        assertTrue(diagnostics.any { it.launchCount == 1 && it.terminal == AmberApprovalTerminal.COMPLETED })
        val rendered = diagnostics.joinToString()
        assertFalse(rendered.contains(requestId))
        assertFalse(rendered.contains(currentUser))
        assertFalse(rendered.contains("private-result-marker"))
        assertFalse(rendered.contains(Nip55.AMBER_PACKAGE))
    }

    @Test
    fun groupedResultsAreCorrelatedByIdAcrossReorderingAndMixedDecisions() {
        val approvedId = "grouped-approved"
        val rejectedId = "grouped-rejected"
        val packageName = Nip55.AMBER_PACKAGE
        val approved = AtomicReference<AmberActivityCoordinator.Outcome>()
        val rejected = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(2)

        fun launchRequest(
            id: String,
            destination: AtomicReference<AmberActivityCoordinator.Outcome>,
        ) = Thread {
            destination.set(
                AmberActivityCoordinator.awaitApproval(
                    Nip55.buildCryptoIntent(
                        SignerOp.Nip44Encrypt,
                        packageName,
                        content = "content-$id",
                        counterparty = "counterparty",
                        currentUser = "account-a",
                        id = id,
                    ),
                    timeoutMs = 5_000,
                    requestId = id,
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.apply(Thread::start)

        launchRequest(approvedId, approved)
        launchRequest(rejectedId, rejected)
        val directLaunches = awaitLaunchCount(2)
        assertTrue(directLaunches.all { it.`package` == packageName })
        assertTrue(directLaunches.none { it.component?.className == AmberSignerRelayActivity::class.java.name })

        val aggregate =
            JSONArray()
                .put(JSONObject().put("id", rejectedId).put("rejected", true))
                .put(JSONObject().put("id", approvedId).put("result", "ciphertext"))
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_RESULTS, aggregate.toString()),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        val approvedOutcome = approved.get() as AmberActivityCoordinator.Outcome.Completed
        val rejectedOutcome = rejected.get() as AmberActivityCoordinator.Outcome.Completed
        assertEquals("ciphertext", approvedOutcome.data?.getStringExtra(Nip55.EXTRA_RESULT))
        assertFalse(readRejectedIntentExtra(approvedOutcome.data))
        assertTrue(readRejectedIntentExtra(rejectedOutcome.data))
        assertEquals(
            packageName,
            approvedOutcome.data?.getStringExtra(AmberSignerRelay.EXTRA_HANDLED_SIGNER_PACKAGE),
        )
    }

    @Test
    fun groupedApprovalConcurrencyIsBoundedAndCancellationCompletesTheVisibleSession() {
        val outcomes = List(Nip55.MAX_GROUPED_APPROVALS + 1) { AtomicReference<AmberActivityCoordinator.Outcome>() }
        val done = CountDownLatch(outcomes.size)

        fun startRequest(
            index: Int,
            timeoutMs: Long,
        ) {
            val destination = outcomes[index]
            Thread {
                destination.set(
                    AmberActivityCoordinator.awaitApproval(
                        Nip55.buildCryptoIntent(
                            SignerOp.Nip44Encrypt,
                            Nip55.AMBER_PACKAGE,
                            content = "content-$index",
                            counterparty = "counterparty",
                            currentUser = "account-a",
                            id = "bounded-$index",
                        ),
                        timeoutMs = timeoutMs,
                        requestId = "bounded-$index",
                        allowGrouping = true,
                    ),
                )
                done.countDown()
            }.start()
        }

        repeat(Nip55.MAX_GROUPED_APPROVALS) { index -> startRequest(index, timeoutMs = 5_000) }

        awaitLaunchCount(Nip55.MAX_GROUPED_APPROVALS)
        startRequest(Nip55.MAX_GROUPED_APPROVALS, timeoutMs = 250)
        assertEquals(
            AmberActivityCoordinator.Outcome.AdmissionUnavailable,
            awaitOutcome(outcomes.last()),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Nip55.MAX_GROUPED_APPROVALS, launches.size)

        AmberActivityCoordinator.deliverResult(resultOk = false, data = null)

        assertTrue(done.await(2, TimeUnit.SECONDS))
        outcomes.dropLast(1).forEach { outcome ->
            val completed = outcome.get() as AmberActivityCoordinator.Outcome.Completed
            assertFalse(completed.resultOk)
        }
    }

    /** Legacy Amber rejection without an ID cancels the visible group; an unknown explicit ID remains inert. */
    @Test
    fun unaddressedRejectionCompletesVisibleGroupButUnknownIdDoesNot() {
        val outcomes = List(2) { AtomicReference<AmberActivityCoordinator.Outcome>() }
        val done = CountDownLatch(2)
        outcomes.forEachIndexed { index, outcome ->
            Thread {
                val id = "legacy-rejection-$index"
                outcome.set(
                    AmberActivityCoordinator.awaitApproval(
                        groupedCryptoIntent(id, currentUser = "account-a"),
                        timeoutMs = 5_000,
                        requestId = id,
                        allowGrouping = true,
                    ),
                )
                done.countDown()
            }.start()
        }
        awaitLaunchCount(2)
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_ID, "unknown").putExtra(Nip55.EXTRA_REJECTED, true),
        )
        assertEquals("an unknown id completes nothing", 2, AmberActivityCoordinator.groupedPendingCountForTest())
        outcomes.forEach { assertNull(it.get()) }

        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_REJECTED, true),
        )
        assertTrue(done.await(2, TimeUnit.SECONDS))
        outcomes.forEach { outcome ->
            assertFalse((outcome.get() as AmberActivityCoordinator.Outcome.Completed).resultOk)
        }
    }

    @Test
    fun cancellationAfterOneTimeoutRejectsTheRemainingVisibleGroupedSession() {
        val staleId = "stale-grouped"
        val currentId = "current-grouped"
        val stale = AtomicReference<AmberActivityCoordinator.Outcome>()
        val current = AtomicReference<AmberActivityCoordinator.Outcome>()
        val staleDone = CountDownLatch(1)
        val currentDone = CountDownLatch(1)

        Thread {
            stale.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent(staleId, currentUser = "account-a"),
                    timeoutMs = 100,
                    requestId = staleId,
                    allowGrouping = true,
                ),
            )
            staleDone.countDown()
        }.start()
        awaitLaunchCount(1)
        assertTrue(staleDone.await(2, TimeUnit.SECONDS))
        assertEquals(AmberActivityCoordinator.Outcome.TimedOut, stale.get())

        Thread {
            current.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent(currentId, currentUser = "account-a"),
                    timeoutMs = 5_000,
                    requestId = currentId,
                    allowGrouping = true,
                ),
            )
            currentDone.countDown()
        }.start()
        awaitLaunchCount(2)

        AmberActivityCoordinator.deliverResult(resultOk = false, data = null)
        assertTrue(currentDone.await(2, TimeUnit.SECONDS))
        assertFalse((current.get() as AmberActivityCoordinator.Outcome.Completed).resultOk)
    }

    @Test
    fun staleRelayCancellationAfterTimeoutDoesNotCancelAGroupedRequest() {
        val staleId = "stale-serialized"
        val currentId = "current-grouped"
        val stale = AtomicReference<AmberActivityCoordinator.Outcome>()
        val current = AtomicReference<AmberActivityCoordinator.Outcome>()
        val staleDone = CountDownLatch(1)
        val currentDone = CountDownLatch(1)

        Thread {
            stale.set(
                AmberActivityCoordinator.awaitApproval(
                    Nip55.buildGetPublicKeyIntent(staleId),
                    timeoutMs = 100,
                    requestId = staleId,
                ),
            )
            staleDone.countDown()
        }.start()
        awaitRelayLaunch()
        assertTrue(staleDone.await(2, TimeUnit.SECONDS))
        assertEquals(AmberActivityCoordinator.Outcome.TimedOut, stale.get())

        Thread {
            current.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent(currentId, currentUser = "account-a"),
                    timeoutMs = 5_000,
                    requestId = currentId,
                    allowGrouping = true,
                ),
            )
            currentDone.countDown()
        }.start()
        awaitLaunchCount(2)

        AmberActivityCoordinator.deliverResult(
            resultOk = false,
            data = AmberSignerRelay.buildResultIntent(staleId, signerData = null),
        )
        assertEquals("a stale relay id completes nothing", 1, AmberActivityCoordinator.groupedPendingCountForTest())

        AmberActivityCoordinator.deliverResult(resultOk = false, data = null)
        assertTrue(currentDone.await(2, TimeUnit.SECONDS))
        assertFalse((current.get() as AmberActivityCoordinator.Outcome.Completed).resultOk)
    }

    @Test
    fun expiredRequestsAreRemovedBeforeTheirQueuedLaunchRuns() {
        val serialized = AtomicReference<AmberActivityCoordinator.Outcome>()
        val serializedDone = CountDownLatch(1)
        Thread {
            serialized.set(
                AmberActivityCoordinator.awaitApproval(
                    Nip55.buildGetPublicKeyIntent("expired-serialized"),
                    timeoutMs = 50,
                    requestId = "expired-serialized",
                ),
            )
            serializedDone.countDown()
        }.start()

        assertTrue(serializedDone.await(2, TimeUnit.SECONDS))
        assertEquals(AmberActivityCoordinator.Outcome.TimedOut, serialized.get())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(launches.isEmpty())

        val grouped = AtomicReference<AmberActivityCoordinator.Outcome>()
        val groupedDone = CountDownLatch(1)
        Thread {
            grouped.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("expired-grouped", currentUser = "account-a"),
                    timeoutMs = 50,
                    requestId = "expired-grouped",
                    allowGrouping = true,
                ),
            )
            groupedDone.countDown()
        }.start()

        assertTrue(groupedDone.await(2, TimeUnit.SECONDS))
        assertEquals(AmberActivityCoordinator.Outcome.AdmissionUnavailable, grouped.get())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(launches.isEmpty())
    }

    @Test
    fun groupedRequestsFromDifferentAccountsCannotShareAnApprovalSession() {
        val first = AtomicReference<AmberActivityCoordinator.Outcome>()
        val second = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(2)

        Thread {
            first.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("account-a-request", currentUser = "account-a"),
                    timeoutMs = 5_000,
                    requestId = "account-a-request",
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()
        awaitLaunchCount(1)

        Thread {
            second.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("account-b-request", currentUser = "account-b"),
                    timeoutMs = 250,
                    requestId = "account-b-request",
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()

        assertEquals(AmberActivityCoordinator.Outcome.AdmissionUnavailable, awaitOutcome(second))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, launches.size)
        AmberActivityCoordinator.deliverResult(resultOk = false, data = null)
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertFalse((first.get() as AmberActivityCoordinator.Outcome.Completed).resultOk)
    }

    @Test
    fun concurrentGroupedPublicKeyRequestsCannotShareAnApprovalSession() {
        val firstId = "grouped-login-first"
        val secondId = "grouped-login-second"
        val first = AtomicReference<AmberActivityCoordinator.Outcome>()
        val second = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(2)

        fun launchLogin(
            id: String,
            destination: AtomicReference<AmberActivityCoordinator.Outcome>,
        ) = Thread {
            destination.set(
                AmberActivityCoordinator.awaitApproval(
                    Nip55.buildGetPublicKeyIntent(id).setPackage(Nip55.AMBER_PACKAGE),
                    timeoutMs = 5_000,
                    requestId = id,
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.apply(Thread::start)

        launchLogin(firstId, first)
        awaitLaunchCount(1)
        launchLogin(secondId, second)
        val admissionDeadline = System.currentTimeMillis() + 250
        while (System.currentTimeMillis() < admissionDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals("a second login must wait for the first session", 1, launches.size)

        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_ID, firstId).putExtra(Nip55.EXTRA_RESULT, "first-pubkey"),
        )
        awaitLaunchCount(2)
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_ID, secondId).putExtra(Nip55.EXTRA_RESULT, "second-pubkey"),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(
            "first-pubkey",
            (first.get() as AmberActivityCoordinator.Outcome.Completed).data?.getStringExtra(Nip55.EXTRA_RESULT),
        )
        assertEquals(
            "second-pubkey",
            (second.get() as AmberActivityCoordinator.Outcome.Completed).data?.getStringExtra(Nip55.EXTRA_RESULT),
        )
    }

    @Test
    fun groupedResultSurvivesForegroundLauncherRecreation() {
        val requestId = "grouped-recreated-launcher"
        val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        Thread {
            outcome.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent(requestId, currentUser = "account-a"),
                    timeoutMs = 5_000,
                    requestId = requestId,
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()
        awaitLaunchCount(1)

        val replaced = coordinatorLauncher
        coordinatorLauncher = CapturingLauncher()
        AmberActivityCoordinator.attach(context, coordinatorLauncher)
        AmberActivityCoordinator.detach(replaced)
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_ID, requestId).putExtra(Nip55.EXTRA_RESULT, "recreated-value"),
        )

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(
            "recreated-value",
            (outcome.get() as AmberActivityCoordinator.Outcome.Completed).data?.getStringExtra(Nip55.EXTRA_RESULT),
        )
    }

    /** Direct grouped launch must recheck the pinned signer certificate before launching the Activity. */
    @Test
    fun groupedLaunchRefusesWhenPinnedSignerCertificateChanges() {
        installAmber("6.4.0", certificate = byteArrayOf(9, 9, 9))
        val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        Thread {
            outcome.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("resigned-grouped-req", currentUser = "account-a"),
                    timeoutMs = 5_000,
                    requestId = "resigned-grouped-req",
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()

        assertEquals(AmberActivityCoordinator.Outcome.NoForegroundActivity, awaitOutcome(outcome))
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue("re-signed signer must never be launched directly", launches.isEmpty())
    }

    /** Clearing the saved signer binding before launch must fail the grouped slot without launching. */
    @Test
    fun groupedLaunchRefusesWhenPinnedSignerBindingWasCleared() {
        Nip55.clearSignerPackage(context, "account-a")
        val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        Thread {
            outcome.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("cleared-grouped-req", currentUser = "account-a"),
                    timeoutMs = 5_000,
                    requestId = "cleared-grouped-req",
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()

        assertEquals(AmberActivityCoordinator.Outcome.NoForegroundActivity, awaitOutcome(outcome))
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue("unpinned signer must never be launched directly", launches.isEmpty())
    }

    /** A waiting grouped request must not merge-launch if the signer certificate changed during bootstrap. */
    @Test
    fun groupedMergeWaiterRefusesToLaunchWhenSignerCertificateChangesMidSession() {
        val bootstrap = AtomicReference<AmberActivityCoordinator.Outcome>()
        val waiter = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(2)
        Thread {
            bootstrap.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("bootstrap-before-swap", currentUser = "account-a"),
                    timeoutMs = 5_000,
                    requestId = "bootstrap-before-swap",
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()
        assertEquals(1, awaitLaunchCount(1).size)

        Thread {
            waiter.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("waiter-after-swap", currentUser = "account-a"),
                    timeoutMs = 5_000,
                    requestId = "waiter-after-swap",
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()
        val admissionDeadline = System.currentTimeMillis() + 2_000
        while (
            AmberActivityCoordinator.groupedPendingCountForTest() < 2 &&
            System.currentTimeMillis() < admissionDeadline
        ) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals(2, AmberActivityCoordinator.groupedPendingCountForTest())

        // Swap the signer certificate before the merge window opens.
        installAmber("6.4.0", certificate = byteArrayOf(8, 8, 8))
        shadowOf(Looper.getMainLooper()).idleFor(
            Duration.ofMillis(AmberActivityCoordinator.GROUPED_SESSION_BOOTSTRAP_MS + 1),
        )

        assertEquals(AmberActivityCoordinator.Outcome.NoForegroundActivity, awaitOutcome(waiter))
        assertEquals(AmberActivityCoordinator.Outcome.NoForegroundActivity, awaitOutcome(bootstrap))
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals("waiter must not launch after signer certificate changed", 1, launches.size)
    }

    @Test
    fun interactiveGateRefusesSerializedAndGroupedLaunchesWhenLockedOrBackgrounded() {
        val interactiveAllowed = AtomicBoolean(false)
        AmberActivityCoordinator.attach(context, coordinatorLauncher) { interactiveAllowed.get() }
        repeat(AmberActivityCoordinator.MAX_GROUPED_SCREEN_STARTS) { index ->
            assertEquals(
                AmberActivityCoordinator.Outcome.NoForegroundActivity,
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("locked-grouped-$index", currentUser = "locked-account"),
                    timeoutMs = 200,
                    requestId = "locked-grouped-$index",
                    allowGrouping = true,
                ),
            )
        }
        assertEquals(
            AmberActivityCoordinator.Outcome.NoForegroundActivity,
            AmberActivityCoordinator.awaitApproval(
                Nip55.buildGetPublicKeyIntent("locked-serialized"),
                timeoutMs = 200,
                requestId = "locked-serialized",
                allowGrouping = false,
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("locked/background gate must prevent any launcher invocation", launches.isEmpty())

        // Once unlocked and in foreground, the screen-start budget was not consumed and launches succeed.
        interactiveAllowed.set(true)
        val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val done = CountDownLatch(1)
        Thread {
            outcome.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("unlocked-grouped", currentUser = "locked-account"),
                    timeoutMs = 5_000,
                    requestId = "unlocked-grouped",
                    allowGrouping = true,
                ),
            )
            done.countDown()
        }.start()
        awaitLaunchCount(1)
        AmberActivityCoordinator.deliverResult(
            resultOk = true,
            data = Intent().putExtra(Nip55.EXTRA_ID, "unlocked-grouped").putExtra(Nip55.EXTRA_RESULT, "ok"),
        )
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue((outcome.get() as AmberActivityCoordinator.Outcome.Completed).resultOk)
    }

    /** Closing the interactive gate after a worker posts its main-thread launch aborts it without launching. */
    @Test
    fun interactiveGateClosingBeforeMainThreadLaunchAbortsSerializedAndGroupedRequests() {
        for (allowGrouping in listOf(false, true)) {
            launches.clear()
            // Drain earlier work so a non-idle main looper below can only mean this worker's launch post.
            shadowOf(Looper.getMainLooper()).idle()
            val interactiveAllowed = AtomicBoolean(true)
            AmberActivityCoordinator.attach(context, coordinatorLauncher) { interactiveAllowed.get() }
            val outcome = AtomicReference<AmberActivityCoordinator.Outcome>()
            val done = CountDownLatch(1)
            val requestId = if (allowGrouping) "race-grouped" else "race-serialized"
            val intent =
                if (allowGrouping) {
                    groupedCryptoIntent(requestId, currentUser = "race-account")
                } else {
                    Nip55.buildGetPublicKeyIntent(requestId)
                }
            Thread {
                outcome.set(
                    AmberActivityCoordinator.awaitApproval(
                        intent,
                        timeoutMs = 5_000,
                        requestId = requestId,
                        allowGrouping = allowGrouping,
                    ),
                )
                done.countDown()
            }.start()

            // Wait until the worker has posted its main-thread launch task, then lock before draining main looper.
            awaitMainLooperTaskPosted()
            interactiveAllowed.set(false)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals(AmberActivityCoordinator.Outcome.NoForegroundActivity, outcome.get())
            assertTrue("closing gate before main launch must not invoke launcher", launches.isEmpty())
        }
    }

    /**
     * When the host is backgrounded or locked while a serialized prompt is outstanding, new background requests
     * must return [AmberActivityCoordinator.Outcome.NoForegroundActivity] immediately at `awaitApproval()` entry
     * instead of queuing behind the active prompt and launching after foreground resumes (#5126).
     */
    @Test
    fun backgroundRequestsFailImmediatelyWithoutQueuingBehindOutstandingSerializedPrompt() {
        val interactiveAllowed = AtomicBoolean(true)
        AmberActivityCoordinator.attach(context, coordinatorLauncher) { interactiveAllowed.get() }
        val activeOutcome = AtomicReference<AmberActivityCoordinator.Outcome>()
        val activeDone = CountDownLatch(1)
        Thread {
            activeOutcome.set(
                AmberActivityCoordinator.awaitApproval(
                    Nip55.buildGetPublicKeyIntent("active-serialized"),
                    timeoutMs = 5_000,
                    requestId = "active-serialized",
                ),
            )
            activeDone.countDown()
        }.start()
        val activeLaunch = awaitRelayLaunch()
        assertEquals("active-serialized", activeLaunch.getStringExtra(AmberSignerRelay.EXTRA_REQUEST_ID))

        // Background/lock while active-serialized is still open.
        interactiveAllowed.set(false)

        val bgSerialized = AtomicReference<AmberActivityCoordinator.Outcome>()
        val bgGrouped = AtomicReference<AmberActivityCoordinator.Outcome>()
        val bgDone = CountDownLatch(2)
        Thread {
            bgSerialized.set(
                AmberActivityCoordinator.awaitApproval(
                    Nip55.buildGetPublicKeyIntent("bg-serialized"),
                    timeoutMs = 5_000,
                    requestId = "bg-serialized",
                ),
            )
            bgDone.countDown()
        }.start()
        Thread {
            bgGrouped.set(
                AmberActivityCoordinator.awaitApproval(
                    groupedCryptoIntent("bg-grouped", currentUser = "locked-account"),
                    timeoutMs = 5_000,
                    requestId = "bg-grouped",
                    allowGrouping = true,
                ),
            )
            bgDone.countDown()
        }.start()

        // Both must fail immediately while active-serialized is still pending.
        assertTrue(bgDone.await(1, TimeUnit.SECONDS))
        assertEquals(AmberActivityCoordinator.Outcome.NoForegroundActivity, bgSerialized.get())
        assertEquals(AmberActivityCoordinator.Outcome.NoForegroundActivity, bgGrouped.get())
        assertEquals("active serialized request must still be in flight", 1, activeDone.count)

        // Returning to foreground and finishing active-serialized must not launch either rejected request.
        interactiveAllowed.set(true)
        AmberActivityCoordinator.deliverResult(
            resultOk = false,
            data = AmberSignerRelay.buildResultIntent("active-serialized", signerData = null),
        )
        assertTrue(activeDone.await(2, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, launches.size)
    }
}

private const val SLOW_LAUNCH_TIMEOUT_MS = 500L
