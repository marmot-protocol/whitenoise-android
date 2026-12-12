package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupCoordinatorTest {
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
                    coordinator.open({ construct().also { constructed = it } }, configure, start, closeAfterFailure)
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
            val open: suspend () -> Any = {
                coordinator.open(
                    construct = { Any().also(constructed::add) },
                    configure = { if (++configurations == 1) error("configure failed") },
                    start = { starts += 1 },
                    closeAfterFailure = { closed += it },
                )
            }
            assertTrue(runCatching { open() }.isFailure)
            val retry = open()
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
            val open: suspend () -> Any = {
                coordinator.open(
                    construct = { Any().also(constructed::add) },
                    configure = { configured += it },
                    start = { if (++starts == 1) error("start failed") },
                    closeAfterFailure = { closed += it },
                )
            }
            assertTrue(runCatching { open() }.isFailure)
            val retry = open()
            assertEquals(2, constructed.size)
            assertSame(constructed[0], closed.single())
            assertSame(constructed[1], retry)
            assertEquals(1, configured.count { it === constructed[0] })
            assertEquals(1, configured.count { it === retry })
            assertEquals(2, starts)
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
            val open: suspend () -> Result<Any> = {
                runCatching {
                    coordinator.open(
                        construct = {
                            constructions += 1
                            Any()
                        },
                        configure = { configurations += 1 },
                        start = {
                            starts += 1
                            throw startupFailure
                        },
                        closeAfterFailure = {
                            closes += 1
                            throw cleanupFailure
                        },
                    )
                }
            }
            assertSame(startupFailure, open().exceptionOrNull())
            assertSame(startupFailure, open().exceptionOrNull())
            assertEquals(cleanupFailure::class, startupFailure.suppressed.single()::class)
            assertEquals(cleanupFailure.message, startupFailure.suppressed.single().message)
            assertEquals(1, constructions)
            assertEquals(1, configurations)
            assertEquals(1, starts)
            assertEquals(1, closes)
        }

    private class FakeAttachmentRuntime {
        val accounts = listOf("existing")
        var policy = AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
        var automaticPermissionGranted = false
        var admittedAutomaticRequests = 0

        fun start() {
            if (policy.automatic && automaticPermissionGranted) admittedAutomaticRequests += 1
        }
    }
}
