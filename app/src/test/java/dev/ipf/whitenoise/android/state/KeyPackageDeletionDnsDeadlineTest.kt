package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

@OptIn(ExperimentalCoroutinesApi::class)
class KeyPackageDeletionDnsDeadlineTest {
    @Test
    fun stalledResolutionReturnsRecoveryAndCancelsTheLookup() =
        runTest {
            var cancelled = false
            var deleted = false
            val result =
                runSafeDelete(
                    sourceRelays = listOf("wss://stalled.example"),
                    resolve = {
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled = true
                        }
                    },
                    delete = { deleted = true },
                )
            assertEquals(KeyPackageDeletionResult.HostVerificationUnavailable, result)
            assertEquals(true, cancelled)
            assertFalse(deleted)
            assertEquals(2_000L, testScheduler.currentTime)
        }

    @Test
    fun stalledHostDoesNotPreventTheNextUsableSource() =
        runTest {
            var deletedThrough: List<String>? = null
            val result =
                runSafeDelete(
                    sourceRelays = listOf("wss://stalled.example", "wss://online.example"),
                    resolve = { host ->
                        if (host == "stalled.example") awaitCancellation() else arrayOf(miscPublicInetAddress())
                    },
                    delete = { deletedThrough = it },
                )
            assertEquals(KeyPackageDeletionResult.Deleted, result)
            assertEquals(listOf("wss://online.example"), deletedThrough)
            assertEquals(2_000L, testScheduler.currentTime)
        }

    @Test
    fun totalDeadlineRetainsCompletedPublicAnswersAndCancelsOutstandingWork() =
        runTest {
            var started = 0
            var cancelled = 0
            var active = 0
            var maxActive = 0
            var deletedThrough: List<String>? = null
            val result =
                runSafeDelete(
                    timeoutMs = 12_000,
                    sourceRelays = listOf("wss://stalled-prefix.example", "wss://online.example") + stalledRelays(),
                    resolve = { host ->
                        if (host == "online.example") {
                            arrayOf(miscPublicInetAddress())
                        } else {
                            started += 1
                            active += 1
                            maxActive = maxOf(maxActive, active)
                            try {
                                awaitCancellation()
                            } finally {
                                cancelled += 1
                                active -= 1
                            }
                        }
                    },
                    delete = { deletedThrough = it },
                )
            assertEquals(KeyPackageDeletionResult.Deleted, result)
            assertEquals(listOf("wss://online.example"), deletedThrough)
            assertTrue(started in 1..5)
            assertEquals(started, cancelled)
            assertEquals(0, active)
            assertEquals(1, maxActive)
            assertEquals(8_000L, testScheduler.currentTime)
        }

    @Test
    fun totalDeadlineWithoutPublicAnswersReturnsRecovery() =
        runTest {
            var deleted = false
            val result =
                runSafeDelete(
                    timeoutMs = 12_000,
                    sourceRelays = stalledRelays(),
                    resolve = { awaitCancellation() },
                    delete = { deleted = true },
                )
            assertEquals(KeyPackageDeletionResult.HostVerificationUnavailable, result)
            assertFalse(deleted)
            assertEquals(8_000L, testScheduler.currentTime)
        }

    @Test
    fun parentCancellationDoesNotBecomeRecoveryOrDeletion() =
        runTest {
            val started = CompletableDeferred<Unit>()
            var cancelled = false
            var returned = false
            var deleted = false
            val caller =
                async {
                    StandardTestDispatcher(testScheduler).deleteKeyPackageThroughSafeSourceRelays(
                        sourceRelays = listOf("wss://stalled.example"),
                        classify = ::miscAllowEveryRelay,
                        resolve = {
                            started.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                cancelled = true
                            }
                        },
                        delete = { deleted = true },
                    )
                    returned = true
                }
            withTimeout(9_000) { started.await() }
            caller.cancelAndJoin()
            assertTrue(caller.isCancelled)
            assertTrue(cancelled)
            assertFalse(returned)
            assertFalse(deleted)
            assertEquals(0L, testScheduler.currentTime)
        }

    @Test
    fun accountSwitchDuringStalledLookupSupersedesTimeoutRecovery() =
        runTest {
            var accountActive = true
            var lookups = 0
            var deleted = false
            val result =
                runSafeDelete(
                    sourceRelays = stalledRelays(),
                    resolve = {
                        lookups += 1
                        accountActive = false
                        awaitCancellation()
                    },
                    accountStillActive = { accountActive },
                    delete = { deleted = true },
                )
            assertEquals(KeyPackageDeletionResult.Superseded, result)
            assertEquals(1, lookups)
            assertFalse(deleted)
            assertEquals(2_000L, testScheduler.currentTime)
        }

    private suspend fun TestScope.runSafeDelete(
        sourceRelays: List<String>,
        resolve: suspend (String) -> Array<InetAddress>?,
        delete: suspend (List<String>) -> Unit,
        timeoutMs: Long = 9_000,
        accountStillActive: () -> Boolean = { true },
    ): KeyPackageDeletionResult =
        withTimeout(timeoutMs) {
            StandardTestDispatcher(testScheduler).deleteKeyPackageThroughSafeSourceRelays(
                sourceRelays = sourceRelays,
                classify = ::miscAllowEveryRelay,
                resolve = resolve,
                accountStillActive = accountStillActive,
                delete = delete,
            )
        }

    private fun stalledRelays(): List<String> = List(10) { "wss://stalled-$it.example" }
}
