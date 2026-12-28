package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentHandoffFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentHandoffRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Focused concurrency, retirement settlement, rebind, and retry-isolation regressions for handoff leases. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentHandoffRetirementTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var accountsRoot: File
    private lateinit var registry: AttachmentHandoffRegistry
    private lateinit var coordinatorScope: CoroutineScope

    /** Sets up an isolated accounts root, registry, and coordinator scope. */
    @Before
    fun setUp() {
        accountsRoot = temp.newFolder("Marmot", "accounts")
        registry = AttachmentHandoffRegistry()
        coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    /** Cancels the coordinator scope and clears test registry state. */
    @After
    fun tearDown() {
        coordinatorScope.cancel()
        registry.clearForTesting()
    }

    /** Verifies retireAccountAndAwait awaits in-flight open settlement and propagates late release failures. */
    @Test
    fun retireAccountAndAwaitWaitsForInFlightOpenSettlementAndPropagatesLateReleaseFailure() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "doc.pdf", "pdf".encodeToByteArray())
            val openEntered = CompletableDeferred<Unit>()
            val finishOpen = CompletableDeferred<Unit>()
            val releaseEntered = CompletableDeferred<Unit>()
            val finishRelease = CompletableDeferred<Unit>()
            val releaseAttempts = AtomicInteger(0)
            val failures = CopyOnWriteArrayList<String>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, _, _ ->
                        openEntered.complete(Unit)
                        finishOpen.await()
                        handoffRecord(LEASE_1, file, pdfVerification("doc.pdf"))
                    },
                    onRelease = {
                        releaseAttempts.incrementAndGet()
                        releaseEntered.complete(Unit)
                        finishRelease.await()
                        throw MarmotKitException.Io("disk busy")
                    },
                )
            val coordinator = newCoordinator(gateway, retryDelaysMs = listOf(1L))

            val openJob =
                launch(Dispatchers.Default) {
                    runCatching { coordinator.acquireMessageHandoff(req("alice")) }
                }
            openEntered.await()

            val retireJob =
                async(Dispatchers.Default) {
                    coordinator.retireAccountAndAwait("alice") { area, _ -> failures += area }
                }
            delay(30L)
            assertFalse("retire must wait for in-flight open", retireJob.isCompleted)

            finishOpen.complete(Unit)
            releaseEntered.await()
            delay(30L)
            assertFalse("retire must wait for synchronous late release settlement", retireJob.isCompleted)

            finishRelease.complete(Unit)
            val result = withTimeout(5_000L) { retireJob.await() }
            openJob.join()

            assertFalse("late Io release failure must surface as false", result)
            assertEquals("exhausted lease must not be double-retried in the same pass", 2, releaseAttempts.get())
            assertTrue(failures.isNotEmpty())
            assertTrue(LEASE_1 in coordinator.pendingReleaseRetries())
            assertEquals(0, coordinator.activeLeaseCount())
        }

    /** Verifies retireAllAndAwait and retireMessages wait for matching in-flight opens to settle. */
    @Test
    fun retireAllAndAwaitAndRetireMessagesAwaitInFlightOpenSettlement() =
        runBlocking {
            val f1 = handoffFile("acct1", LEASE_1, "one.pdf", "one".encodeToByteArray())
            val f2 = handoffFile("acct1", LEASE_2, "two.pdf", "two".encodeToByteArray())
            val open1Entered = CompletableDeferred<Unit>()
            val finishOpen1 = CompletableDeferred<Unit>()
            val open2Entered = CompletableDeferred<Unit>()
            val finishOpen2 = CompletableDeferred<Unit>()
            val released = CopyOnWriteArrayList<String>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, target, _ ->
                        if (target.attachmentIndex == 0u) {
                            open1Entered.complete(Unit)
                            finishOpen1.await()
                            handoffRecord(LEASE_1, f1, pdfVerification("one.pdf"))
                        } else {
                            open2Entered.complete(Unit)
                            finishOpen2.await()
                            handoffRecord(LEASE_2, f2, pdfVerification("two.pdf"))
                        }
                    },
                    onRelease = { released += it },
                )
            val coordinator = newCoordinator(gateway)

            val job1 =
                launch(Dispatchers.Default) {
                    runCatching { coordinator.acquireMessageHandoff(req("alice", index = 0)) }
                }
            open1Entered.await()
            val retireMsgJob = async(Dispatchers.Default) { coordinator.retireMessages("alice", setOf(MSG_A)) }
            delay(30L)
            assertFalse("retireMessages must await matching in-flight open", retireMsgJob.isCompleted)
            finishOpen1.complete(Unit)
            withTimeout(5_000L) { retireMsgJob.await() }
            job1.join()
            assertEquals(listOf(LEASE_1), released)

            val job2 =
                launch(Dispatchers.Default) {
                    runCatching { coordinator.acquireMessageHandoff(req("alice", msgId = MSG_B, index = 1)) }
                }
            open2Entered.await()
            val retireAllJob = async(Dispatchers.Default) { coordinator.retireAllAndAwait() }
            delay(30L)
            assertFalse("retireAllAndAwait must await in-flight open", retireAllJob.isCompleted)
            finishOpen2.complete(Unit)
            assertTrue(withTimeout(5_000L) { retireAllJob.await() })
            job2.join()
            assertEquals(listOf(LEASE_1, LEASE_2), released)
            assertEquals(0, coordinator.activeLeaseCount())
        }

    /** Verifies retireAccountAndAwait awaits an already-running async release and propagates its failure. */
    @Test
    fun retireAccountAndAwaitWaitsForInFlightAsyncReleaseAndPropagatesFailure() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "async.pdf", "async".encodeToByteArray())
            val releaseEntered = CompletableDeferred<Unit>()
            val finishRelease = CompletableDeferred<Unit>()
            val releaseAttempts = AtomicInteger(0)
            val failures = CopyOnWriteArrayList<String>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, _, _ -> handoffRecord(LEASE_1, file, pdfVerification("async.pdf")) },
                    onRelease = {
                        releaseAttempts.incrementAndGet()
                        releaseEntered.complete(Unit)
                        finishRelease.await()
                        throw MarmotKitException.Io("busy")
                    },
                )
            val coordinator = newCoordinator(gateway, retryDelaysMs = listOf(1L))

            val handle = coordinator.acquireMessageHandoff(req("alice"))!!
            handle.releaseIfUndispatched()
            releaseEntered.await()

            val retireJob =
                async(Dispatchers.Default) {
                    coordinator.retireAccountAndAwait("alice") { area, _ -> failures += area }
                }
            delay(30L)
            assertFalse("retireAccountAndAwait must await in-flight async release", retireJob.isCompleted)

            finishRelease.complete(Unit)
            val ok = withTimeout(5_000L) { retireJob.await() }
            assertFalse("failed async release must propagate to retireAccountAndAwait", ok)
            assertEquals(2, releaseAttempts.get())
            assertTrue(failures.isNotEmpty())
            assertTrue(LEASE_1 in coordinator.pendingReleaseRetries())
        }

    /** Verifies rebindMessageId updates an in-flight open and cancels opens rebound to an already-removed target. */
    @Test
    fun rebindMessageIdUpdatesInFlightOpenAndCancelsAlreadyRemovedConfirmedTarget() =
        runBlocking {
            val f1 = handoffFile("acct1", LEASE_1, "rebound.pdf", "r1".encodeToByteArray())
            val f2 = handoffFile("acct1", LEASE_2, "removed.pdf", "r2".encodeToByteArray())
            val open1Entered = CompletableDeferred<Unit>()
            val finishOpen1 = CompletableDeferred<Unit>()
            val open2Entered = CompletableDeferred<Unit>()
            val finishOpen2 = CompletableDeferred<Unit>()
            val released = CopyOnWriteArrayList<String>()
            val controls = CopyOnWriteArrayList<SpyControl>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, target, _ ->
                        if (target.attachmentIndex == 0u) {
                            open1Entered.complete(Unit)
                            finishOpen1.await()
                            handoffRecord(LEASE_1, f1, pdfVerification("rebound.pdf"))
                        } else {
                            open2Entered.complete(Unit)
                            finishOpen2.await()
                            handoffRecord(LEASE_2, f2, pdfVerification("removed.pdf"))
                        }
                    },
                    onRelease = { released += it },
                )
            val coordinator = newCoordinator(gateway, newControl = { SpyControl().also(controls::add) })

            val activeOpen =
                async(Dispatchers.Default) {
                    coordinator.acquireMessageHandoff(req("alice", msgId = MSG_TEMP, index = 0, hash = null))
                }
            open1Entered.await()
            coordinator.rebindMessageId(MSG_TEMP, MSG_CONFIRMED, listOf(HASH_CONFIRMED))
            finishOpen1.complete(Unit)
            val handle = withTimeout(5_000L) { activeOpen.await() }
            assertNotNull(handle)
            assertEquals(MSG_CONFIRMED, handle!!.entry.messageIdHex)
            assertEquals(HASH_CONFIRMED, handle.entry.ciphertextSha256)
            coordinator.retireMessages("alice", setOf(MSG_CONFIRMED))
            assertFalse(handle.isActive())
            assertEquals(listOf(LEASE_1), released)

            // Rebinding an in-flight open onto an already-removed confirmed ID cancels and releases it immediately.
            coordinator.retireMessages("alice", setOf(MSG_REMOVED))
            val doomedOpen =
                async(Dispatchers.Default) {
                    runCatching {
                        coordinator.acquireMessageHandoff(req("alice", msgId = MSG_TEMP_2, index = 1, hash = null))
                    }.exceptionOrNull()
                }
            open2Entered.await()
            coordinator.rebindMessageId(MSG_TEMP_2, MSG_REMOVED, listOf("unused", HASH_REMOVED))
            assertTrue("rebind onto removed ID must cancel in-flight control", controls.last().isCancelled())
            finishOpen2.complete(Unit)
            val failure = withTimeout(5_000L) { doomedOpen.await() }
            assertTrue(failure is CancellationException)
            assertEquals(listOf(LEASE_1, LEASE_2), released)
            assertEquals(0, coordinator.activeLeaseCount())
        }

    /** Verifies retireAccountsExcept retires non-preserved accounts only, and retires all when preserve is null. */
    @Test
    fun retireAccountsExceptRetiresOtherAccountsOnlyAndAllWhenNull() =
        runBlocking {
            val fAlice = handoffFile("acct1", LEASE_1, "alice.pdf", "a".encodeToByteArray())
            val fBob = handoffFile("acct2", LEASE_2, "bob.pdf", "b".encodeToByteArray())
            val bobReleased = CompletableDeferred<String>()
            val aliceReleased = CompletableDeferred<String>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { account, _, _, _ ->
                        if (account == "alice") {
                            handoffRecord(LEASE_1, fAlice, pdfVerification("alice.pdf"))
                        } else {
                            handoffRecord(LEASE_2, fBob, pdfVerification("bob.pdf"))
                        }
                    },
                    onRelease = { lease ->
                        if (lease == LEASE_2) bobReleased.complete(lease)
                        if (lease == LEASE_1) aliceReleased.complete(lease)
                    },
                )
            val coordinator = newCoordinator(gateway)

            val alice = coordinator.acquireMessageHandoff(req("alice"))!!
            val bob = coordinator.acquireMessageHandoff(req("bob"))!!
            alice.markDispatched()
            bob.markDispatched()

            coordinator.retireAccountsExcept("alice")
            assertEquals(LEASE_2, withTimeout(5_000L) { bobReleased.await() })
            assertTrue("preserved account lease must stay active", alice.isActive())
            assertFalse("other account lease must retire", bob.isActive())

            coordinator.retireAccountsExcept(null)
            assertEquals(LEASE_1, withTimeout(5_000L) { aliceReleased.await() })
            assertFalse(alice.isActive())
            assertEquals(0, coordinator.activeLeaseCount())
        }

    /** Verifies pending release retries are account-scoped during single-account retire and global on full cleanup. */
    @Test
    fun accountScopedRetriesIsolateOtherAccountsWhileGlobalCleanupSweepsAll() =
        runBlocking {
            val fAlice = handoffFile("acct1", LEASE_1, "alice.pdf", "a".encodeToByteArray())
            val fBob = handoffFile("acct2", LEASE_2, "bob.pdf", "b".encodeToByteArray())
            val failBob = AtomicBoolean(true)
            val bobAttempts = AtomicInteger(0)
            val gateway =
                FakeGateway(
                    onOpenMessage = { account, _, _, _ ->
                        if (account == "alice") {
                            handoffRecord(LEASE_1, fAlice, pdfVerification("alice.pdf"))
                        } else {
                            handoffRecord(LEASE_2, fBob, pdfVerification("bob.pdf"))
                        }
                    },
                    onRelease = { lease ->
                        if (lease == LEASE_2) {
                            bobAttempts.incrementAndGet()
                            if (failBob.get()) throw MarmotKitException.Io("bob busy")
                        }
                    },
                )
            val coordinator = newCoordinator(gateway, retryDelaysMs = listOf(1L))

            val bob = coordinator.acquireMessageHandoff(req("bob"))!!
            bob.markDispatched()
            assertFalse(coordinator.retireAccountAndAwait("bob"))
            val bobAttemptsAfterBobRetire = bobAttempts.get()
            assertTrue(LEASE_2 in coordinator.pendingReleaseRetries())

            val aliceFailures = CopyOnWriteArrayList<String>()
            val alice = coordinator.acquireMessageHandoff(req("alice"))!!
            alice.markDispatched()
            assertTrue(coordinator.retireAccountAndAwait("alice") { area, _ -> aliceFailures += area })
            assertTrue("bob's pending retry must not fail alice's retirement", aliceFailures.isEmpty())
            assertEquals(
                "alice's retirement must not retry bob's pending lease",
                bobAttemptsAfterBobRetire,
                bobAttempts.get(),
            )

            failBob.set(false)
            assertTrue(coordinator.retireAllAndAwait())
            assertTrue(coordinator.pendingReleaseRetries().isEmpty())
        }

    /** Verifies unexpected non-retryable release exceptions are queued for retry instead of silently dropped. */
    @Test
    fun unexpectedReleaseFailureLogsAndEnqueuesRetryInsteadOfDropping() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "state.pdf", "s".encodeToByteArray())
            val attempts = AtomicInteger(0)
            val failures = CopyOnWriteArrayList<String>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, _, _ -> handoffRecord(LEASE_1, file, pdfVerification("state.pdf")) },
                    onRelease = {
                        if (attempts.incrementAndGet() == 1) {
                            throw IllegalStateException("worker restarting")
                        }
                    },
                )
            val coordinator = newCoordinator(gateway, retryDelaysMs = listOf(1L))

            val handle = coordinator.acquireMessageHandoff(req("alice"))!!
            handle.markDispatched()
            assertFalse(coordinator.retireAccountAndAwait("alice") { area, _ -> failures += area })
            assertEquals(1, attempts.get())
            assertTrue(failures.isNotEmpty())
            assertTrue(LEASE_1 in coordinator.pendingReleaseRetries())

            assertTrue(coordinator.retryPendingCleanups("alice"))
            assertEquals(2, attempts.get())
            assertTrue(coordinator.pendingReleaseRetries().isEmpty())
        }

    /** Verifies InFlightHandoffControl latches cancelRequested without calling native cancel() after close(). */
    @Test
    fun inFlightHandoffControlCloseSkipsPostCloseNativeCancelWhileLatchingFlag() {
        val spy = SpyControl(throwIfCancelledAfterClose = true)
        val inFlight =
            InFlightHandoffControl(
                accountRef = "alice",
                groupIdHex = GROUP_HEX,
                messageIdHex = MSG_A,
                sourceMessageIdHex = MSG_A,
                ciphertextSha256 = null,
                attachmentIndex = 0,
                control = spy,
            )

        inFlight.close()
        inFlight.cancel()

        assertTrue("cancelRequested must still latch after close", inFlight.cancelRequested.get())
        assertEquals(1, spy.closeCount.get())
        assertEquals(0, spy.cancelCount.get())
    }

    /** Verifies an exception from isStillWanted after open succeeds still releases the native lease. */
    @Test
    fun throwingIsStillWantedAfterOpenStillReleasesNativeLease() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "throw.pdf", "pdf".encodeToByteArray())
            val opened = AtomicBoolean(false)
            val released = CopyOnWriteArrayList<String>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, _, _ ->
                        opened.set(true)
                        handoffRecord(LEASE_1, file, pdfVerification("throw.pdf"))
                    },
                    onRelease = { released += it },
                )
            val coordinator = newCoordinator(gateway)
            val request =
                req("alice").copy(
                    isStillWanted = { if (opened.get()) throw IllegalStateException("disposed") else true },
                )

            val failure = runCatching { coordinator.acquireMessageHandoff(request) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(listOf(LEASE_1), released)
            assertEquals(0, coordinator.activeLeaseCount())
        }

    /** Builds a coordinator configured with the test registry and temporary accounts root. */
    private fun newCoordinator(
        gateway: AttachmentHandoffGateway,
        newControl: () -> HandoffTransferControl = { SpyControl() },
        retryDelaysMs: List<Long> = listOf(1L),
    ): AttachmentHandoffCoordinator =
        AttachmentHandoffCoordinator(
            authority = "dev.ipf.whitenoise.android.test.attachment-handoff",
            gateway = gateway,
            revokeGrant = {},
            allowedRoot = { accountsRoot },
            registry = registry,
            newControl = newControl,
            releaseRetryDelaysMs = retryDelaysMs,
            ioDispatcher = Dispatchers.IO,
            coordinatorScope = coordinatorScope,
        )

    /** Writes a confined handoff file under [accountsRoot]. */
    private fun handoffFile(
        accountDir: String,
        lease: String,
        fileName: String,
        bytes: ByteArray,
    ): File =
        File(accountsRoot, "$accountDir/handoff/$lease/$fileName").apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }

    /** Builds a synthetic [AttachmentHandoffFfi] pointing at [file]. */
    private fun handoffRecord(
        lease: String,
        file: File,
        verification: AttachmentVerificationFfi,
    ) = AttachmentHandoffFfi(
        lease = lease,
        path = file.absolutePath,
        byteCount = file.length().toULong(),
        mediaType = verification.declaredMediaType,
        fileName = verification.fileName,
        verification = verification,
    )

    /** Builds a [MessageHandoffRequest] targeting [accountRef]. */
    private fun req(
        accountRef: String,
        msgId: String = MSG_A,
        index: Int = 0,
        hash: String? = HASH_A,
    ) = MessageHandoffRequest(
        accountRef = accountRef,
        groupIdHex = GROUP_HEX,
        target = NativeAttachmentTarget(msgId, msgId, index),
        ciphertextSha256 = hash,
        messageFenceGeneration = AttachmentCachePublication.captureMessageFence(),
    )

    private class SpyControl(
        private val throwIfCancelledAfterClose: Boolean = false,
    ) : HandoffTransferControl {
        val cancelCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        private val closed = AtomicBoolean(false)

        /** Records cancel and optionally asserts close has not occurred yet. */
        override fun cancel() {
            if (throwIfCancelledAfterClose && closed.get()) {
                error("native cancel() must never be invoked after close()")
            }
            cancelCount.incrementAndGet()
        }

        /** Reports whether native cancel was called. */
        override fun isCancelled(): Boolean = cancelCount.get() > 0

        /** Returns zero progress bytes. */
        override fun processedBytes(): ULong = 0uL

        /** Records close. */
        override fun close() {
            closed.set(true)
            closeCount.incrementAndGet()
        }
    }

    private class FakeGateway(
        private val onOpenMessage: suspend (
            String,
            String,
            AttachmentLocalTargetFfi,
            HandoffTransferControl,
        ) -> AttachmentHandoffFfi? = { _, _, _, _ -> null },
        private val onRelease: suspend (String) -> Unit = {},
    ) : AttachmentHandoffGateway {
        /** Delegates message opens to [onOpenMessage]. */
        override suspend fun openMessageHandoff(
            accountRef: String,
            groupIdHex: String,
            target: AttachmentLocalTargetFfi,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi? = onOpenMessage(accountRef, groupIdHex, target, control)

        /** Returns null for unused draft opens. */
        override suspend fun openDraftHandoff(
            accountRef: String,
            revision: MessageDraftRevisionFfi,
            attachmentId: String,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi? = null

        /** Delegates native lease release to [onRelease]. */
        override suspend fun releaseHandoff(lease: String) = onRelease(lease)
    }

    private companion object {
        const val GROUP_HEX = "ab12cd34ab12cd34ab12cd34ab12cd34"
        const val MSG_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val MSG_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val MSG_TEMP = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
        const val MSG_TEMP_2 = "cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd"
        const val MSG_CONFIRMED = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"
        const val MSG_REMOVED = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
        const val HASH_A = "1111111111111111111111111111111111111111111111111111111111111111"
        const val HASH_CONFIRMED = "3333333333333333333333333333333333333333333333333333333333333333"
        const val HASH_REMOVED = "4444444444444444444444444444444444444444444444444444444444444444"
        const val LEASE_1 = "0123456789abcdef0123456789abcdef"
        const val LEASE_2 = "1123456789abcdef0123456789abcdef"

        /** Builds a verified PDF verdict for [fileName]. */
        fun pdfVerification(fileName: String) =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.PDF,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                declaredMediaType = "application/pdf",
                openClass = AttachmentOpenClassFfi.DOCUMENT,
                fileName = fileName,
            )
    }
}
