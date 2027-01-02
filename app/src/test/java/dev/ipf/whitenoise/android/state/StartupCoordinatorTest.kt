package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupCoordinatorTest {
    /** Existing-account requests remain blocked until the host grants native automatic permission. */
    @Test
    fun hostPermissionContainmentPreventsStartupRequestAdmission() =
        runTest {
            val coordinator = BootstrapRuntimeCoordinator<FakeAttachmentRuntime>()
            val runtime = FakeAttachmentRuntime()
            coordinator.open(
                construct = { runtime },
                configure = { opened ->
                    enforceAppOwnedAttachmentAcquisitionPolicy(
                        accountRefs = opened.accounts,
                        readPolicy = { opened.policy },
                        writePolicy = { _, policy -> opened.policy = policy },
                    )
                },
                start = FakeAttachmentRuntime::start,
                closeAfterFailure = {},
            )
            assertEquals(0, runtime.admittedAutomaticRequests)
            assertEquals(true, runtime.policy.automatic)
        }

    /** Configuration follows construction in the native context, ahead of caller work queued while constructing. */
    @Test
    fun configureDoesNotWaitBehindCallerWorkQueuedDuringConstruction() =
        runTest {
            val caller = StandardTestDispatcher(testScheduler, name = "caller")
            val native = StandardTestDispatcher(testScheduler, name = "native")
            val coordinator = BootstrapRuntimeCoordinator<Any>(nativeContext = native)
            val events = mutableListOf<String>()
            launch(caller) {
                coordinator.open(
                    construct = {
                        // Stands in for the first composition the main thread produces while the client is built.
                        launch(caller) { events += "caller work" }
                        Any()
                    },
                    configure = { events += "configure" },
                    start = { events += "start" },
                    closeAfterFailure = {},
                )
            }
            advanceUntilIdle()
            assertEquals(listOf("configure", "caller work", "start"), events)
        }

    @Test
    fun timedOutRetryReusesTheRunningBootstrapAttempt() =
        runTest {
            val coordinator = BootstrapAttemptCoordinator()
            val releaseBootstrap = CompletableDeferred<Unit>()
            var starts = 0
            var phase: AppPhase = AppPhase.Bootstrapping
            val start = {
                starts += 1
                async {
                    releaseBootstrap.await()
                    phase = AppPhase.Ready
                }
            }
            val first = coordinator.currentOrStart(start)
            if (!awaitBootstrapAttempt(first, timeoutMillis = 1L)) {
                phase = AppPhase.Failed(ErrorPresentation(AppText.Plain("safe"), "operation=TEST"))
            }
            assertTrue(phase is AppPhase.Failed)
            phase = AppPhase.Bootstrapping
            val retry = coordinator.currentOrStart(start)
            assertSame(first, retry)
            assertEquals(1, starts)
            releaseBootstrap.complete(Unit)
            assertTrue(awaitBootstrapAttempt(retry, timeoutMillis = 1L))
            assertTrue(phase is AppPhase.Ready)
        }

    @Test
    fun retryAfterLaterStageFailureDoesNotReconstructOrRestartRuntime() =
        runTest {
            val coordinator = BootstrapRuntimeCoordinator<Any>()
            var constructions = 0
            var configurations = 0
            var starts = 0
            var closes = 0
            val construct = {
                constructions += 1
                Any()
            }
            val configure: suspend (Any) -> Unit = { configurations += 1 }
            val start: suspend (Any) -> Unit = { starts += 1 }
            val closeAfterFailure: suspend (Any) -> Unit = { closes += 1 }
            var constructed: Any? = null
            val firstAttempt =
                runCatching {
                    coordinator.open(
                        construct = { construct().also { constructed = it } },
                        configure = configure,
                        start = start,
                        closeAfterFailure = closeAfterFailure,
                    )
                    error("later bootstrap stage failed")
                }
            val retry = coordinator.open(construct, configure, start, closeAfterFailure)
            assertTrue(firstAttempt.isFailure)
            assertSame(constructed, retry)
            assertEquals(1, constructions)
            assertEquals(1, configurations)
            assertEquals(1, starts)
            assertEquals(0, closes)
        }

    @Test
    fun retryAfterConfigureFailureClosesRuntimeBeforeReconstructing() =
        runTest {
            val coordinator = BootstrapRuntimeCoordinator<Any>()
            val constructed = mutableListOf<Any>()
            val closed = mutableListOf<Any>()
            var configurations = 0
            var starts = 0
            val construct = {
                Any().also { constructed += it }
            }
            val configure: suspend (Any) -> Unit = {
                configurations += 1
                if (configurations == 1) error("configure failed")
            }
            val start: suspend (Any) -> Unit = { starts += 1 }
            val closeAfterFailure: suspend (Any) -> Unit = { closed += it }
            val firstAttempt = runCatching { coordinator.open(construct, configure, start, closeAfterFailure) }
            val retry = coordinator.open(construct, configure, start, closeAfterFailure)
            assertTrue(firstAttempt.isFailure)
            assertEquals(2, constructed.size)
            assertSame(constructed[0], closed.single())
            assertSame(constructed[1], retry)
            assertEquals(2, configurations)
            assertEquals(1, starts)
        }

    @Test
    fun retryAfterStartFailureClosesRuntimeBeforeReconstructing() =
        runTest {
            val coordinator = BootstrapRuntimeCoordinator<Any>()
            val constructed = mutableListOf<Any>()
            val configured = mutableListOf<Any>()
            val closed = mutableListOf<Any>()
            var starts = 0
            val construct = { Any().also { constructed += it } }
            val configure: suspend (Any) -> Unit = { configured += it }
            val start: suspend (Any) -> Unit = {
                starts += 1
                if (starts == 1) error("start failed")
            }
            val closeAfterFailure: suspend (Any) -> Unit = { closed += it }
            val firstAttempt = runCatching { coordinator.open(construct, configure, start, closeAfterFailure) }
            val retry = coordinator.open(construct, configure, start, closeAfterFailure)
            assertTrue(firstAttempt.isFailure)
            assertEquals(2, constructed.size)
            assertSame(constructed[0], closed.single())
            assertSame(constructed[1], retry)
            assertEquals(1, configured.count { it === constructed[0] })
            assertEquals(1, configured.count { it === retry })
            assertEquals(2, starts)
        }

    /** A caller cancelled during the last steps still closes the runtime, and the next attempt opens a new one. */
    @Test
    fun cancellationWhileFinishingClosesTheRuntimeBeforeReconstructing() =
        runTest {
            val coordinator = BootstrapRuntimeCoordinator<Any>()
            val closed = mutableListOf<Any>()
            val closeAfterFailure: suspend (Any) -> Unit = {
                yield()
                closed += it
            }
            val first = coordinator.open({ Any() }, {}, {}, closeAfterFailure)
            val finishing = launch { coordinator.finish({ awaitCancellation() }, closeAfterFailure) }
            runCurrent()
            finishing.cancelAndJoin()
            assertSame(first, closed.single())
            assertNotSame(first, coordinator.open({ Any() }, {}, {}, closeAfterFailure))
        }

    @Test
    fun cleanupFailurePreventsAnotherRuntimeConstruction() =
        runTest {
            val coordinator = BootstrapRuntimeCoordinator<Any>()
            val startupFailure = IllegalStateException("start failed")
            val cleanupFailure = IllegalStateException("cleanup failed")
            var constructions = 0
            var configurations = 0
            var starts = 0
            var closes = 0
            val construct = {
                constructions += 1
                Any()
            }
            val configure: suspend (Any) -> Unit = { configurations += 1 }
            val start: suspend (Any) -> Unit = {
                starts += 1
                throw startupFailure
            }
            val closeAfterFailure: suspend (Any) -> Unit = {
                closes += 1
                throw cleanupFailure
            }
            val firstAttempt = runCatching { coordinator.open(construct, configure, start, closeAfterFailure) }
            val retry = runCatching { coordinator.open(construct, configure, start, closeAfterFailure) }
            assertSame(startupFailure, firstAttempt.exceptionOrNull())
            assertSame(startupFailure, retry.exceptionOrNull())
            assertEquals(cleanupFailure::class, startupFailure.suppressed.single()::class)
            assertEquals(cleanupFailure.message, startupFailure.suppressed.single().message)
            assertEquals(1, constructions)
            assertEquals(1, configurations)
            assertEquals(1, starts)
            assertEquals(1, closes)
        }

    /** Minimal native-worker model with separate account policy and host permission containment. */
    private class FakeAttachmentRuntime {
        val accounts = listOf("existing")
        var policy = dev.ipf.marmotkit.AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
        var automaticPermissionGranted = false
        var admittedAutomaticRequests = 0

        fun start() {
            if (policy.automatic && automaticPermissionGranted) admittedAutomaticRequests += 1
        }
    }
}
