package dev.ipf.whitenoise.android.state

import android.net.Uri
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
import org.junit.Assert.assertNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentHandoffCoordinatorTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var accountsRoot: File
    private lateinit var registry: AttachmentHandoffRegistry
    private lateinit var coordinatorScope: CoroutineScope

    /** Sets up an isolated accounts directory, registry, and coordinator scope. */
    @Before
    fun setUp() {
        accountsRoot = temp.newFolder("Marmot", "accounts")
        registry = AttachmentHandoffRegistry()
        coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    /** Cancels the coordinator scope and clears test registry entries. */
    @After
    fun tearDown() {
        coordinatorScope.cancel()
        registry.clearForTesting()
    }

    /** Verifies zero-byte handoffs succeed, missing bodies return null, and StorageFull surfaces distinctly. */
    @Test
    fun acquiresZeroByteAndRegularHandoffsDistinguishesNullAndStorageFull() =
        runBlocking {
            val emptyFile = handoffFile("acct1", LEASE_1, "empty.txt", ByteArray(0))
            val gateway =
                FakeHandoffGateway(
                    onOpenMessage = { _, _, target, _ ->
                        when (target.attachmentIndex.toInt()) {
                            0 -> handoffRecord(LEASE_1, emptyFile, "text/plain", textVerification("empty.txt"))
                            1 -> null
                            else -> throw MarmotKitException.StorageFull("disk full")
                        }
                    },
                )
            val coordinator = newCoordinator(gateway)

            val empty = coordinator.acquireMessageHandoff(messageRequest("alice", index = 0))
            assertNotNull(empty)
            assertEquals(0L, empty!!.byteCount)
            assertTrue(empty.isActive())

            val missing = coordinator.acquireMessageHandoff(messageRequest("alice", index = 1))
            assertNull("missing retained body must return null without downloading", missing)

            val full =
                runCatching {
                    coordinator.acquireMessageHandoff(messageRequest("alice", index = 2))
                }.exceptionOrNull()
            assertTrue("StorageFull must surface distinctly from null", full is MarmotKitException.StorageFull)
        }

    /** Verifies caller cancel signals control.cancel() without cancelling native await and releases late leases. */
    @Test
    fun callerCancellationSignalsControlWithoutCancellingNativeAwaitAndReleasesLateCompletion() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "doc.pdf", "pdf".encodeToByteArray())
            val openStarted = CompletableDeferred<Unit>()
            val finishOpen = CompletableDeferred<Unit>()
            val nativeCoroutineCancelled = AtomicBoolean(false)
            val released = CompletableDeferred<String>()
            val controls = CopyOnWriteArrayList<FakeControl>()
            val gateway =
                FakeHandoffGateway(
                    onOpenMessage = { _, _, _, _ ->
                        openStarted.complete(Unit)
                        try {
                            finishOpen.await()
                        } catch (cancelled: CancellationException) {
                            nativeCoroutineCancelled.set(true)
                            throw cancelled
                        }
                        handoffRecord(LEASE_1, file, "application/pdf", pdfVerification("doc.pdf"))
                    },
                    onRelease = { lease -> released.complete(lease) },
                )
            val coordinator = newCoordinator(gateway, newControl = { FakeControl().also(controls::add) })

            val caller =
                launch(Dispatchers.Default) {
                    coordinator.acquireMessageHandoff(messageRequest("alice"))
                }
            openStarted.await()
            val control = controls.single()
            assertFalse(control.closed.get())

            caller.cancel()
            caller.join()

            assertTrue("caller cancel must signal control.cancel()", control.isCancelled())
            assertFalse("control must not close before FFI open settles", control.closed.get())
            assertFalse("native FFI coroutine must never be cancelled directly", nativeCoroutineCancelled.get())

            finishOpen.complete(Unit)
            assertEquals("late completion racing cancellation must be released", LEASE_1, released.await())
            assertTrue("control closes after FFI open settles", control.closed.get())
            assertEquals(0, coordinator.activeLeaseCount())
            assertTrue(registry.snapshot().isEmpty())
        }

    /** Verifies dispatched leases survive releaseIfUndispatched and evict oldest over cap, revoking before release. */
    @Test
    fun dispatchedLeaseSurvivesReleaseIfUndispatchedAndEvictsOldestOverByteCapRevokingFirst() =
        runBlocking {
            val events = CopyOnWriteArrayList<String>()
            val releaseLatch = CountDownLatch(1)
            val f1 = handoffFile("acct1", LEASE_1, "one.pdf", ByteArray(60))
            val f2 = handoffFile("acct1", LEASE_2, "two.pdf", ByteArray(60))
            val records =
                ArrayDeque(
                    listOf(
                        handoffRecord(LEASE_1, f1, "application/pdf", pdfVerification("one.pdf")),
                        handoffRecord(LEASE_2, f2, "application/pdf", pdfVerification("two.pdf")),
                    ),
                )
            val gateway =
                FakeHandoffGateway(
                    onOpenMessage = { _, _, _, _ -> records.removeFirst() },
                    onRelease = { lease ->
                        events += "release:$lease"
                        if (lease == LEASE_1) releaseLatch.countDown()
                    },
                )
            val coordinator =
                newCoordinator(
                    gateway = gateway,
                    revokeGrant = { uri -> events += "revoke:${uri.lastPathSegment}" },
                    maxDispatchedBytes = 100L,
                )

            val first = coordinator.acquireMessageHandoff(messageRequest("alice", index = 0))!!
            first.markDispatched()
            // Calling releaseIfUndispatched on a dispatched lease must NEVER release it.
            first.releaseIfUndispatched()
            assertTrue(first.isActive())
            assertEquals(60L, coordinator.dispatchedByteCount())

            val second = coordinator.acquireMessageHandoff(messageRequest("alice", index = 1))!!
            second.markDispatched()

            assertTrue(
                "oldest dispatched lease must be released when over byte cap",
                releaseLatch.await(5, TimeUnit.SECONDS),
            )
            assertFalse(first.isActive())
            assertTrue(second.isActive())
            assertEquals(60L, coordinator.dispatchedByteCount())
            assertEquals(listOf("revoke:one.pdf", "release:$LEASE_1"), events)
        }

    /** Verifies Io release failures retry and queue for later cleanup while InvalidMediaReference never retries. */
    @Test
    fun ioReleaseFailureRetriesWhileInvalidMediaReferenceDoesNotRetry() =
        runBlocking {
            val ioAttempts = AtomicInteger(0)
            val invalidAttempts = AtomicInteger(0)
            val f1 = handoffFile("acct1", LEASE_1, "io.pdf", "a".encodeToByteArray())
            val f2 = handoffFile("acct1", LEASE_2, "bad.pdf", "b".encodeToByteArray())
            val gateway =
                FakeHandoffGateway(
                    onOpenMessage = { _, _, target, _ ->
                        if (target.attachmentIndex == 0u) {
                            handoffRecord(LEASE_1, f1, "application/pdf", pdfVerification("io.pdf"))
                        } else {
                            handoffRecord(LEASE_2, f2, "application/pdf", pdfVerification("bad.pdf"))
                        }
                    },
                    onRelease = { lease ->
                        if (lease == LEASE_1) {
                            if (ioAttempts.incrementAndGet() <= 4) {
                                throw MarmotKitException.Io("busy")
                            }
                        } else {
                            invalidAttempts.incrementAndGet()
                            throw MarmotKitException.InvalidMediaReference("malformed lease")
                        }
                    },
                )
            val coordinator =
                newCoordinator(
                    gateway = gateway,
                    retryDelaysMs = listOf(1L, 1L),
                )

            val h1 = coordinator.acquireMessageHandoff(messageRequest("alice", index = 0))!!
            h1.markDispatched()
            val firstRetire = coordinator.retireAccountAndAwait("alice")
            assertFalse("exhausted Io retries must report incomplete cleanup", firstRetire)
            assertEquals(3, ioAttempts.get())
            assertTrue(LEASE_1 in coordinator.pendingReleaseRetries())

            // Retry after transient Io clears succeeds (attempts 4 fails, attempt 5 succeeds on second retry).
            assertTrue(coordinator.retryPendingCleanups())
            assertEquals(5, ioAttempts.get())
            assertTrue(coordinator.pendingReleaseRetries().isEmpty())

            val h2 = coordinator.acquireMessageHandoff(messageRequest("bob", index = 1))!!
            h2.markDispatched()
            assertTrue(coordinator.retireAccountAndAwait("bob"))
            assertEquals("InvalidMediaReference must never retry", 1, invalidAttempts.get())
            assertTrue(coordinator.pendingReleaseRetries().isEmpty())
        }

    /** Verifies account switch, sign-out, erase-all, message purge, and pending-ID rebind retire matching leases. */
    @Test
    fun accountSwitchSignOutEraseAllMessagePurgeAndRebindRetireMatchingLeasesOnly() =
        runBlocking {
            val revoked = CopyOnWriteArrayList<Uri>()
            val released = CopyOnWriteArrayList<String>()
            val fAlice1 = handoffFile("acct1", LEASE_1, "a1.pdf", "a1".encodeToByteArray())
            val fAlice2 = handoffFile("acct1", LEASE_2, "a2.pdf", "a2".encodeToByteArray())
            val fBob = handoffFile("acct2", LEASE_3, "b1.pdf", "b1".encodeToByteArray())
            val records =
                mapOf(
                    "alice#0" to handoffRecord(LEASE_1, fAlice1, "application/pdf", pdfVerification("a1.pdf")),
                    "alice#1" to handoffRecord(LEASE_2, fAlice2, "application/pdf", pdfVerification("a2.pdf")),
                    "bob#0" to handoffRecord(LEASE_3, fBob, "application/pdf", pdfVerification("b1.pdf")),
                )
            val gateway =
                FakeHandoffGateway(
                    onOpenMessage = { account, _, target, _ -> records.getValue("$account#${target.attachmentIndex}") },
                    onRelease = { released += it },
                )
            val coordinator = newCoordinator(gateway, revokeGrant = { revoked += it })

            val alice1 =
                coordinator.acquireMessageHandoff(
                    messageRequest("alice", displayMsg = MSG_A, sourceMsg = MSG_A, index = 0, hash = HASH_A),
                )!!
            val alice2 =
                coordinator.acquireMessageHandoff(
                    messageRequest("alice", displayMsg = MSG_TEMP, sourceMsg = MSG_TEMP, index = 1, hash = null),
                )!!
            val bob =
                coordinator.acquireMessageHandoff(
                    messageRequest("bob", displayMsg = MSG_B, sourceMsg = MSG_B, index = 0, hash = HASH_B),
                )!!
            alice1.markDispatched()
            alice2.markDispatched()
            bob.markDispatched()

            // Rebind pending message ID -> confirmed ID, then purge by confirmed ID.
            coordinator.rebindMessageId(MSG_TEMP, MSG_CONFIRMED, listOf("unused", HASH_CONFIRMED))
            coordinator.retireMessages("alice", setOf(MSG_CONFIRMED))
            assertFalse(alice2.isActive())
            assertTrue(alice1.isActive())
            assertTrue(bob.isActive())

            // Account switch / sign-out retires alice while preserving bob.
            assertTrue(coordinator.retireAccountAndAwait("alice"))
            assertFalse(alice1.isActive())
            assertTrue(bob.isActive())
            assertTrue(alice1.uri in revoked)
            assertTrue(LEASE_1 in released)
            assertFalse(LEASE_3 in released)

            // Erase-all retires every remaining account's handoffs.
            assertTrue(coordinator.retireAllAndAwait())
            assertFalse(bob.isActive())
            assertTrue(bob.uri in revoked)
            assertTrue(LEASE_3 in released)
            assertEquals(0, coordinator.activeLeaseCount())
            assertTrue(registry.snapshot().isEmpty())
        }

    /** Verifies a message removal fence tripped during copy causes immediate lease release. */
    @Test
    fun messageRemovalFenceRejectsLateCompletion() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "expiring.pdf", "exp".encodeToByteArray())
            val fence = AttachmentCachePublication.captureMessageFence()
            val released = CopyOnWriteArrayList<String>()
            val gateway =
                FakeHandoffGateway(
                    onOpenMessage = { _, _, _, _ ->
                        AttachmentCachePublication.fenceMessagePublications(setOf(MSG_A), setOf(HASH_A))
                        handoffRecord(LEASE_1, file, "application/pdf", pdfVerification("expiring.pdf"))
                    },
                    onRelease = { released += it },
                )
            val coordinator = newCoordinator(gateway)

            val error =
                runCatching {
                    coordinator.acquireMessageHandoff(
                        messageRequest("alice", displayMsg = MSG_A, sourceMsg = MSG_A, hash = HASH_A, fence = fence),
                    )
                }.exceptionOrNull()

            assertTrue(error is CancellationException)
            assertEquals(listOf(LEASE_1), released)
            assertEquals(0, coordinator.activeLeaseCount())
        }

    /** Verifies pending release retries preserve message identity across rebind and retry in retireMessages. */
    @Test
    fun retireMessagesRetriesPendingReleaseAfterRebindAndReportsResult() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "retry.pdf", "pdf".encodeToByteArray())
            val failRelease = AtomicBoolean(true)
            val gateway =
                FakeHandoffGateway(
                    onOpenMessage = { _, _, _, _ ->
                        handoffRecord(LEASE_1, file, "application/pdf", pdfVerification("retry.pdf"))
                    },
                    onRelease = { if (failRelease.get()) throw MarmotKitException.Io("busy") },
                )
            val coordinator = newCoordinator(gateway, retryDelaysMs = listOf(1L))

            val handle =
                coordinator.acquireMessageHandoff(
                    messageRequest("alice", displayMsg = MSG_TEMP, sourceMsg = MSG_TEMP, index = 1, hash = null),
                )!!
            handle.markDispatched()
            assertFalse(coordinator.retireMessages("alice", setOf(MSG_TEMP)))
            assertTrue(LEASE_1 in coordinator.pendingReleaseRetries())

            coordinator.rebindMessageId(MSG_TEMP, MSG_CONFIRMED, listOf(HASH_A, HASH_CONFIRMED))
            assertTrue(coordinator.retireMessages("alice", emptySet(), setOf(HASH_A)))
            val failures = CopyOnWriteArrayList<String>()
            assertFalse(
                coordinator.retireMessages("alice", emptySet(), setOf(HASH_CONFIRMED)) { area, _ -> failures += area },
            )
            assertTrue("attachment_handoff_release" in failures)

            failRelease.set(false)
            assertTrue(coordinator.retireMessages("alice", setOf(MSG_CONFIRMED)))
            assertTrue(coordinator.pendingReleaseRetries().isEmpty())
        }

    /** Verifies retireAccountAndAwait late sweep awaits an in-flight release removed by a concurrent caller. */
    @Test
    fun retireAccountAndAwaitLateSweepAwaitsConcurrentInFlightRelease() =
        runBlocking {
            val f1 = handoffFile("acct1", LEASE_1, "first.pdf", "one".encodeToByteArray())
            val f2 = handoffFile("acct1", LEASE_2, "second.pdf", "two".encodeToByteArray())
            val r1Entered = CompletableDeferred<Unit>()
            val finishR1 = CompletableDeferred<Unit>()
            val r2Entered = CompletableDeferred<Unit>()
            val finishR2 = CompletableDeferred<Unit>()
            val gateway =
                FakeHandoffGateway(
                    onOpenMessage = { _, _, target, _ ->
                        if (target.attachmentIndex == 0u) {
                            handoffRecord(LEASE_1, f1, "application/pdf", pdfVerification("first.pdf"))
                        } else {
                            handoffRecord(LEASE_2, f2, "application/pdf", pdfVerification("second.pdf"))
                        }
                    },
                    onRelease = { lease ->
                        if (lease == LEASE_1) {
                            r1Entered.complete(Unit)
                            finishR1.await()
                        } else {
                            r2Entered.complete(Unit)
                            finishR2.await()
                        }
                    },
                )
            val coordinator = newCoordinator(gateway)

            val h1 = coordinator.acquireMessageHandoff(messageRequest("alice", index = 0))!!
            h1.markDispatched()
            val retireJob = async(Dispatchers.Default) { coordinator.retireAccountAndAwait("alice") }
            r1Entered.await()

            // Concurrent acquire + undispatched release moves LEASE_2 straight into inFlightAsyncReleases.
            val h2 = coordinator.acquireMessageHandoff(messageRequest("alice", index = 1))!!
            h2.releaseIfUndispatched()
            r2Entered.await()

            finishR1.complete(Unit)
            delay(30L)
            assertFalse("late sweep must await concurrent in-flight release", retireJob.isCompleted)

            finishR2.complete(Unit)
            assertTrue(withTimeout(5_000L) { retireJob.await() })
        }

    /** Builds a coordinator wired to the test registry and temporary accounts root. */
    private fun newCoordinator(
        gateway: AttachmentHandoffGateway,
        revokeGrant: (Uri) -> Unit = {},
        newControl: () -> HandoffTransferControl = { FakeControl() },
        maxDispatchedBytes: Long = DEFAULT_MAX_DISPATCHED_HANDOFF_BYTES,
        maxDispatchedLeases: Int = DEFAULT_MAX_DISPATCHED_HANDOFF_LEASES,
        retryDelaysMs: List<Long> = listOf(1L),
    ): AttachmentHandoffCoordinator =
        AttachmentHandoffCoordinator(
            authority = "dev.ipf.whitenoise.android.test.attachment-handoff",
            gateway = gateway,
            revokeGrant = revokeGrant,
            allowedRoot = { accountsRoot },
            registry = registry,
            newControl = newControl,
            maxDispatchedBytes = maxDispatchedBytes,
            maxDispatchedLeases = maxDispatchedLeases,
            releaseRetryDelaysMs = retryDelaysMs,
            ioDispatcher = Dispatchers.IO,
            coordinatorScope = coordinatorScope,
        )

    /** Creates a confined handoff test file under `<accountsRoot>/<accountDir>/handoff/<lease>/<fileName>`. */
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

    /** Constructs an [AttachmentHandoffFfi] pointing to [file]. */
    private fun handoffRecord(
        lease: String,
        file: File,
        declaredMediaType: String,
        verification: AttachmentVerificationFfi,
    ) = AttachmentHandoffFfi(
        lease = lease,
        path = file.absolutePath,
        byteCount = file.length().toULong(),
        mediaType = declaredMediaType,
        fileName = verification.fileName,
        verification = verification,
    )

    /** Builds a [MessageHandoffRequest] targeting [accountRef] and [index]. */
    private fun messageRequest(
        accountRef: String,
        displayMsg: String = MSG_A,
        sourceMsg: String = MSG_A,
        index: Int = 0,
        hash: String? = HASH_A,
        fence: Long = AttachmentCachePublication.captureMessageFence(),
    ) = MessageHandoffRequest(
        accountRef = accountRef,
        groupIdHex = GROUP_HEX,
        target = NativeAttachmentTarget(displayMsg, sourceMsg, index),
        ciphertextSha256 = hash,
        messageFenceGeneration = fence,
    )

    private class FakeControl : HandoffTransferControl {
        private val cancelled = AtomicBoolean(false)
        val closed = AtomicBoolean(false)

        /** Marks this fake control cancelled. */
        override fun cancel() {
            cancelled.set(true)
        }

        /** Returns whether [cancel] was called. */
        override fun isCancelled(): Boolean = cancelled.get()

        /** Returns zero synthetic progress bytes. */
        override fun processedBytes(): ULong = 0uL

        /** Marks this fake control closed. */
        override fun close() {
            closed.set(true)
        }
    }

    private class FakeHandoffGateway(
        private val onOpenMessage: suspend (
            String,
            String,
            AttachmentLocalTargetFfi,
            HandoffTransferControl,
        ) -> AttachmentHandoffFfi? = { _, _, _, _ -> null },
        private val onOpenDraft: suspend (
            String,
            MessageDraftRevisionFfi,
            String,
            HandoffTransferControl,
        ) -> AttachmentHandoffFfi? = { _, _, _, _ -> null },
        private val onRelease: suspend (String) -> Unit = {},
    ) : AttachmentHandoffGateway {
        /** Delegates to [onOpenMessage]. */
        override suspend fun openMessageHandoff(
            accountRef: String,
            groupIdHex: String,
            target: AttachmentLocalTargetFfi,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi? = onOpenMessage(accountRef, groupIdHex, target, control)

        /** Delegates to [onOpenDraft]. */
        override suspend fun openDraftHandoff(
            accountRef: String,
            revision: MessageDraftRevisionFfi,
            attachmentId: String,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi? = onOpenDraft(accountRef, revision, attachmentId, control)

        /** Delegates to [onRelease]. */
        override suspend fun releaseHandoff(lease: String) = onRelease(lease)
    }

    private companion object {
        const val GROUP_HEX = "ab12cd34ab12cd34ab12cd34ab12cd34"
        const val MSG_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val MSG_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val MSG_TEMP = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
        const val MSG_CONFIRMED = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"
        const val HASH_A = "1111111111111111111111111111111111111111111111111111111111111111"
        const val HASH_B = "2222222222222222222222222222222222222222222222222222222222222222"
        const val HASH_CONFIRMED = "3333333333333333333333333333333333333333333333333333333333333333"
        const val LEASE_1 = "0123456789abcdef0123456789abcdef"
        const val LEASE_2 = "1123456789abcdef0123456789abcdef"
        const val LEASE_3 = "2123456789abcdef0123456789abcdef"

        /** Builds a verified PDF verdict for [fileName]. */
        fun pdfVerification(fileName: String) =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.PDF,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                declaredMediaType = "application/pdf",
                openClass = AttachmentOpenClassFfi.DOCUMENT,
                fileName = fileName,
            )

        /** Builds a verified plain-text verdict for [fileName]. */
        fun textVerification(fileName: String) =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.PLAIN_TEXT,
                declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                declaredMediaType = "text/plain",
                openClass = AttachmentOpenClassFfi.DOCUMENT,
                fileName = fileName,
            )
    }
}
