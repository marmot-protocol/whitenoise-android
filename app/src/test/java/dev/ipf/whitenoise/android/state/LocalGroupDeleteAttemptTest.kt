package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.core.DiagnosticFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalGroupDeleteAttemptTest {
    private val pending = PendingLocalGroupDeleteCleanup("account", "group", listOf("old-cache"), setOf("tag"))

    private fun attempt(
        current: () -> Boolean = { true },
        budget: LocalGroupDeleteReadinessBudget = LocalGroupDeleteReadinessBudget(),
        recover: suspend () -> Unit = {},
    ) = LocalGroupDeleteAttempt(current, recover, readinessBudget = budget)

    private suspend fun deleteFailure(block: suspend () -> Unit): LocalGroupDeleteFailure {
        val err = runCatching { block() }.exceptionOrNull()
        return err as LocalGroupDeleteFailure
    }

    private fun ops(
        previous: suspend () -> PendingLocalGroupDeleteCleanup? = { pending },
        present: suspend () -> Boolean = { true },
        prepare: suspend () -> PendingLocalGroupDeleteCleanup = { pending },
        stage: suspend (PendingLocalGroupDeleteCleanup) -> Unit = {},
        delete: suspend () -> Unit = {},
        preflightFallback: ((Throwable) -> PendingLocalGroupDeleteCleanup)? = null,
    ) = LocalGroupDeleteOperations(previous, present, prepare, stage, delete, preflightFallback)

    @Test
    fun terminalClosedReadDoesNotSpendRecoveryWithoutAnotherRead() =
        runTest {
            var reads = 0
            var recoveries = 0
            val closed = MarmotKitException.TransportClosed()
            val attempt = attempt { recoveries++ }
            val failure =
                deleteFailure {
                    attempt.present {
                        if (++reads == IDEMPOTENT_RUNTIME_MUTATION_RETRY_ATTEMPTS) throw closed
                        throw MarmotKitException.StorageBusy("private storage details")
                    }
                }
            assertSame(closed, failure.cause)
            assertEquals(IDEMPOTENT_RUNTIME_MUTATION_RETRY_ATTEMPTS, reads)
            assertEquals(0, recoveries)
            assertTrue(failure.diagnosticTechnicalDetail.contains("exhausted=1;presence=unknown"))
            attempt.recoverOnce()
            assertEquals(1, recoveries)
        }

    @Test
    fun largeBatchSharesOneReadinessRecoveryEvenWhenEveryChatNeedsRecovery() =
        runTest {
            val budget = LocalGroupDeleteReadinessBudget()
            var recoveries = 0
            repeat(500) {
                val attempt = attempt(budget = budget) { recoveries++ }
                attempt.recoverOnce()
                attempt.recoverOnce()
            }
            assertEquals(1, recoveries)
            attempt { recoveries++ }.recoverOnce()
            assertEquals(2, recoveries)
        }

    @Test
    fun explicitRetryOfLostCommitReturnsOriginalCleanupWithoutPreparingOrDeleting() =
        runTest {
            val events = mutableListOf<String>()
            val result =
                stageAndDeleteLocalGroup(
                    attempt { events += "ready" },
                    ops(
                        present = { false.also { events += "absent" } },
                        prepare = { error("must keep original cleanup keys") },
                        stage = { error("must not replace the journal") },
                        delete = { error("must not repeat committed deletion") },
                    ),
                )
            assertSame(pending, result)
            assertEquals(listOf("ready", "absent"), events)
        }

    @Test
    fun freshGestureChecksNativePresenceBeforePreflightJournalAndDelete() =
        runTest {
            val events = mutableListOf<String>()
            val result =
                stageAndDeleteLocalGroup(
                    attempt { error("healthy worker needs no recovery") },
                    ops(
                        previous = { null.also { events += "journal-read" } },
                        present = { true.also { events += "present" } },
                        prepare = { pending.also { events += "media" } },
                        stage = { events += "stage" },
                        delete = { events += "delete" },
                    ),
                )
            assertSame(pending, result)
            assertEquals(listOf("journal-read", "present", "media", "stage", "delete"), events)
        }

    @Test
    fun failedPreflightWithFallbackStagesNoMediaKeysAndStillDeletesOnce() =
        runTest {
            val events = mutableListOf<String>()
            val fallback = pending.copy(mediaCacheKeys = emptyList(), ciphertextTags = emptySet())
            var staged: PendingLocalGroupDeleteCleanup? = null
            val result =
                stageAndDeleteLocalGroup(
                    attempt { error("a failed listing needs no recovery") },
                    ops(
                        previous = { null },
                        prepare = {
                            events += "media"
                            throw IllegalStateException("listing failed")
                        },
                        stage = { staged = it },
                        delete = { events += "delete" },
                        preflightFallback = { fallback },
                    ),
                )
            assertSame(fallback, result)
            assertSame(fallback, staged)
            assertEquals(listOf("media", "delete"), events)
        }

    @Test
    fun presentExplicitRetryPreservesOldAndNewCleanupKeysBeforeDeleting() =
        runTest {
            val prepared = pending.copy(mediaCacheKeys = listOf("new-cache"), ciphertextTags = setOf("new-tag"))
            var staged: PendingLocalGroupDeleteCleanup? = null
            var deletes = 0
            val op = ops(prepare = { prepared }, stage = { staged = it }, delete = { deletes++ })
            val result = stageAndDeleteLocalGroup(attempt(), op)
            val keys = listOf("old-cache", "new-cache")
            val merged = pending.copy(mediaCacheKeys = keys, ciphertextTags = setOf("tag", "new-tag"))
            assertEquals(merged, staged)
            assertEquals(merged, result)
            assertEquals(1, deletes)
        }

    @Test
    fun mismatchedPriorCleanupIdentityNeverStagesOrDeletes() =
        runTest {
            val failure =
                deleteFailure {
                    stageAndDeleteLocalGroup(
                        attempt(),
                        ops(
                            previous = { pending.copy(account = "foreign-account") },
                            stage = { error("mismatched intent must not be replaced") },
                            delete = { error("mismatched intent must not delete") },
                        ),
                    )
                }
            assertTrue(failure.diagnosticTechnicalDetail.startsWith("phase=client_journal;"))
        }

    @Test
    fun unknownPreviousOutcomeNeverPreparesStagesOrDeletes() =
        runTest {
            var recoveries = 0
            val failure =
                deleteFailure {
                    stageAndDeleteLocalGroup(
                        attempt { recoveries++ },
                        ops(
                            present = { throw MarmotKitException.TransportClosed() },
                            prepare = { error("unknown must retain media") },
                            stage = { error("unknown must retain journal") },
                            delete = { error("unknown must never delete") },
                        ),
                    )
                }
            assertEquals(1, recoveries)
            val detail = failure.diagnosticTechnicalDetail
            assertEquals("phase=presence_reconciliation;attempt=3;exhausted=1;presence=unknown", detail)
        }

    @Test
    fun closedPreflightRecoversOnceAndCanFinishWithinBudget() =
        runTest {
            var recoveries = 0
            var reads = 0
            val value =
                attempt { recoveries++ }.read(LocalDeletePhase.MediaPreflight) {
                    if (++reads < 3) throw MarmotKitException.TransportClosed()
                    pending
                }
            assertSame(pending, value)
            assertEquals(1, recoveries)
            assertEquals(3, reads)
        }

    @Test
    fun persistentPreflightFailureIdentifiesExhaustionWithoutNativeText() =
        runTest {
            val native = MarmotKitException.TransportClosed()
            val failure = deleteFailure { attempt().read(LocalDeletePhase.MediaPreflight) { throw native } }
            assertSame(native, failure.cause)
            val detail = failure.diagnosticTechnicalDetail
            assertEquals("phase=media_preflight;attempt=3;exhausted=1;presence=unknown", detail)
            assertEquals("CONNECTIVITY", failure.diagnosticErrorCode)
        }

    @Test
    fun recoveryMustPrecedeReadThatAuthorizesAnotherMutation() =
        runTest {
            val events = mutableListOf<String>()
            var calls = 0
            attempt { events += "ready" }.delete(
                delete = {
                    events += "delete"
                    if (++calls == 1) throw MarmotKitException.TransportClosed()
                },
                readPresence = { true.also { events += "present" } },
            )
            assertEquals(listOf("delete", "ready", "present", "delete"), events)
        }

    @Test
    fun closedConfirmationReadCanRecoverAfterANonTransportMutationFailure() =
        runTest {
            var ready = false
            var recoveries = 0
            var deletes = 0
            var reads = 0
            attempt {
                recoveries++
                ready = true
            }.delete(
                delete = { if (++deletes == 1) throw MarmotKitException.StorageBusy("private storage details") },
                readPresence = {
                    reads++
                    if (!ready) throw MarmotKitException.TransportClosed()
                    true
                },
            )
            assertEquals(1, recoveries)
            assertEquals(2, deletes)
            assertEquals(2, reads)
        }

    @Test
    fun exhaustedNativeMutationIsDistinctFromExhaustedPresenceRead() =
        runTest {
            val failure = deleteFailure { attempt().delete({ throw MarmotKitException.TransportClosed() }, { true }) }
            val detail = failure.diagnosticTechnicalDetail
            assertEquals("phase=native_delete;attempt=3;exhausted=1;presence=present", detail)
        }

    @Test
    fun failedRecoveryNeverSubstitutesForAuthoritativePresence() =
        runTest {
            var reads = 0
            attempt { throw MarmotKitException.TransportClosed() }.delete(
                delete = { throw MarmotKitException.TransportClosed() },
                readPresence = { false.also { reads++ } },
            )
            assertEquals(1, reads)
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun stalledReadinessIsBoundedAndStillRequiresAnAuthoritativeRead() =
        runTest {
            var deletes = 0
            var reads = 0
            attempt { awaitCancellation() }.delete(
                delete = {
                    deletes++
                    throw MarmotKitException.TransportClosed()
                },
                readPresence = { false.also { reads++ } },
            )
            assertEquals(1, deletes)
            assertEquals(1, reads)
            assertEquals(LOCAL_DELETE_READINESS_TIMEOUT_MS, testScheduler.currentTime)
        }

    @Test
    fun runtimeReplacementDuringReadDiscardsPresenceResult() =
        runTest {
            var current = true
            val failure =
                runCatching {
                    attempt({ current }).present { true.also { current = false } }
                }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertFalse(failure is LocalGroupDeleteFailure)
        }

    @Test
    fun accountSwitchDuringRecoveryNeverAdmitsAnotherNativeCall() =
        runTest {
            var current = true
            var deletes = 0
            val failure =
                runCatching {
                    attempt({ current }) { current = false }.delete(
                        delete = {
                            deletes++
                            throw MarmotKitException.TransportClosed()
                        },
                        readPresence = { error("stale recovery must stop before querying") },
                    )
                }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(1, deletes)
        }

    @Test
    fun journalAndPostCommitFailuresHaveDifferentSafeDiagnostics() =
        runTest {
            for (phase in listOf(LocalDeletePhase.ClientJournal, LocalDeletePhase.PostCommitCleanup)) {
                val failure = deleteFailure { attempt().phase(phase) { error("private group secret") } }
                val detail = failure.diagnosticTechnicalDetail
                assertEquals("phase=${phase.code};attempt=0;exhausted=0;presence=unknown", detail)
                assertFalse(detail.contains("private"))
            }
        }

    @Test
    fun copiedReportIncludesPhaseAndTypedCauseButNoNativeMessageOrIdentities() {
        val secret = "nsec1" + "q".repeat(60)
        val cause = MarmotKitException.StorageBusy("private account and group $secret")
        val failure = LocalGroupDeleteFailure(LocalDeletePhase.PresenceReconciliation, 3, true, null, cause)
        val ctx = DiagnosticFormatter.ErrorReportContext("test", "test", "test")
        val report = DiagnosticFormatter.errorReport("CHAT_LOCAL_DELETE", failure, ctx)
        assertTrue(report.contains("phase=presence_reconciliation;attempt=3;exhausted=1;presence=unknown"))
        assertTrue(report.contains("marmot=StorageBusy"))
        assertFalse(report.contains("private account"))
        assertFalse(report.contains(secret))
    }
}
