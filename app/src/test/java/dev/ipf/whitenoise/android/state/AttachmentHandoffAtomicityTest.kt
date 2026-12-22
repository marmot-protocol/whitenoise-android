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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import kotlin.coroutines.CoroutineContext

/** Regression tests for atomic job publication, tracked-to-async release handoff, and message/switch retirement. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentHandoffAtomicityTest {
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

    /** Verifies retireAccountAndAwait awaits an admitted open job even before it starts, skipping native open. */
    @Test
    fun retireAccountAndAwaitAwaitsAtomicJobPublicationBeforeOpenStarts() =
        runBlocking {
            val paused = GatedDispatcher(Dispatchers.IO)
            val openCalls = AtomicInteger(0)
            val controls = CopyOnWriteArrayList<SpyControl>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, _, _ ->
                        openCalls.incrementAndGet()
                        null
                    },
                )
            val pausedScope = CoroutineScope(SupervisorJob() + paused)
            try {
                val coordinator =
                    newCoordinator(
                        gateway = gateway,
                        newControl = { SpyControl().also(controls::add) },
                        ioDispatcher = paused,
                        scope = pausedScope,
                    )

                val caller =
                    async(Dispatchers.Default) {
                        runCatching { coordinator.acquireMessageHandoff(req("alice")) }.exceptionOrNull()
                    }
                paused.firstDispatched.await()

                val retireJob = async(Dispatchers.Default) { coordinator.retireAccountAndAwait("alice") }
                delay(30L)
                assertFalse("retire must await admitted open job before it runs", retireJob.isCompleted)

                paused.releaseAll()
                assertTrue(withTimeout(5_000L) { retireJob.await() })
                val error = withTimeout(5_000L) { caller.await() }
                assertTrue(error is CancellationException)
                assertEquals("pre-cancelled open must never invoke native open", 0, openCalls.get())
                assertEquals(1, controls.single().closeCount.get())
            } finally {
                paused.releaseAll()
                pausedScope.cancel()
            }
        }

    /** Verifies retireAccountAndAwait waits for in-flight grant revocation and release transferred atomically. */
    @Test
    fun retireAccountAndAwaitAwaitsAtomicAsyncRevocationAndReleaseFromOtherCaller() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "race.pdf", "race".encodeToByteArray())
            val revokeEntered = CompletableDeferred<Unit>()
            val finishRevoke = CompletableDeferred<Unit>()
            val releaseEntered = CompletableDeferred<Unit>()
            val finishRelease = CompletableDeferred<Unit>()
            val revokeAttempts = AtomicInteger(0)
            val failures = CopyOnWriteArrayList<String>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, _, _ -> handoffRecord(LEASE_1, file, pdfVerification("race.pdf")) },
                    onRelease = {
                        releaseEntered.complete(Unit)
                        finishRelease.await()
                    },
                )
            val coordinator =
                newCoordinator(
                    gateway = gateway,
                    revokeGrant = {
                        revokeAttempts.incrementAndGet()
                        revokeEntered.complete(Unit)
                        runBlocking { finishRevoke.await() }
                        throw SecurityException("revoke failed")
                    },
                )

            val handle = coordinator.acquireMessageHandoff(req("alice"))!!
            handle.markDispatched()

            // Concurrent non-awaiting retirement removes handle and enqueues tracked async revocation/release.
            coordinator.retireAccount("alice")
            revokeEntered.await()

            val awaitRetire =
                async(Dispatchers.Default) {
                    coordinator.retireAccountAndAwait("alice") { area, _ -> failures += area }
                }
            delay(30L)
            assertFalse("retireAccountAndAwait must wait for in-flight grant revocation", awaitRetire.isCompleted)

            finishRevoke.complete(Unit)
            releaseEntered.await()
            delay(30L)
            assertFalse("retireAccountAndAwait must wait for in-flight native release", awaitRetire.isCompleted)

            finishRelease.complete(Unit)
            val ok = withTimeout(5_000L) { awaitRetire.await() }
            assertFalse("revocation failure must surface as false", ok)
            assertEquals("failed revocation must not double-run in same pass", 1, revokeAttempts.get())
            assertTrue("attachment_handoff_revoke" in failures)
        }

    /** Verifies retireMessages awaits matching in-flight async releases and propagates failures without cross-talk. */
    @Test
    fun retireMessagesAwaitsMatchingInFlightAsyncReleaseAndPropagatesFailure() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "msg.pdf", "msg".encodeToByteArray())
            val releaseEntered = CompletableDeferred<Unit>()
            val finishRelease = CompletableDeferred<Unit>()
            val failures = CopyOnWriteArrayList<String>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, _, _ -> handoffRecord(LEASE_1, file, pdfVerification("msg.pdf")) },
                    onRelease = {
                        releaseEntered.complete(Unit)
                        finishRelease.await()
                        throw MarmotKitException.Io("busy")
                    },
                )
            val coordinator = newCoordinator(gateway, retryDelaysMs = listOf(1L))

            val handle = coordinator.acquireMessageHandoff(req("alice", msgId = MSG_A))!!
            handle.releaseIfUndispatched()
            releaseEntered.await()

            // An unrelated message must not block on MSG_A's in-flight async release.
            assertTrue(withTimeout(2_000L) { coordinator.retireMessages("alice", setOf(MSG_B)) })

            val retireMsg =
                async(Dispatchers.Default) {
                    coordinator.retireMessages("alice", setOf(MSG_A)) { area, _ -> failures += area }
                }
            delay(30L)
            assertFalse("retireMessages must wait for matching in-flight async release", retireMsg.isCompleted)

            finishRelease.complete(Unit)
            val ok = withTimeout(5_000L) { retireMsg.await() }
            assertFalse("failed async release must propagate through retireMessages", ok)
            assertTrue("attachment_handoff_release" in failures)
            assertTrue(LEASE_1 in coordinator.pendingReleaseRetries())
        }

    /** Verifies retireAccountsExcept fences and cancels in-flight acquisitions for non-preserved accounts. */
    @Test
    fun retireAccountsExceptCancelsInFlightAcquisitionForNonPreservedAccount() =
        runBlocking {
            val fAlice = handoffFile("acct1", LEASE_1, "alice.pdf", "a".encodeToByteArray())
            val fBob = handoffFile("acct2", LEASE_2, "bob.pdf", "b".encodeToByteArray())
            val aliceOpenEntered = CompletableDeferred<Unit>()
            val finishAliceOpen = CompletableDeferred<Unit>()
            val aliceReleased = CompletableDeferred<String>()
            val controls = CopyOnWriteArrayList<SpyControl>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { account, _, _, _ ->
                        if (account == "alice") {
                            aliceOpenEntered.complete(Unit)
                            finishAliceOpen.await()
                            handoffRecord(LEASE_1, fAlice, pdfVerification("alice.pdf"))
                        } else {
                            handoffRecord(LEASE_2, fBob, pdfVerification("bob.pdf"))
                        }
                    },
                    onRelease = { lease ->
                        if (lease == LEASE_1) aliceReleased.complete(lease)
                    },
                )
            val coordinator = newCoordinator(gateway, newControl = { SpyControl().also(controls::add) })

            val bob = coordinator.acquireMessageHandoff(req("bob"))!!
            bob.markDispatched()

            val aliceOpen =
                async(Dispatchers.Default) {
                    runCatching { coordinator.acquireMessageHandoff(req("alice")) }.exceptionOrNull()
                }
            aliceOpenEntered.await()

            coordinator.retireAccountsExcept("bob")
            assertTrue("non-preserved in-flight open must be cancelled", controls.last().isCancelled())

            finishAliceOpen.complete(Unit)
            val error = withTimeout(5_000L) { aliceOpen.await() }
            assertTrue(error is CancellationException)
            assertEquals(LEASE_1, withTimeout(5_000L) { aliceReleased.await() })
            assertTrue("preserved bob lease must remain active", bob.isActive())
        }

    /** Verifies a recorded rebind on sourceMessageIdHex to an already-removed target rejects before open starts. */
    @Test
    fun rebindOnSourceMessageIdAlreadyRemovedRejectsBeforeOpenStarts() =
        runBlocking {
            val openCalls = AtomicInteger(0)
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, _, _ ->
                        openCalls.incrementAndGet()
                        null
                    },
                )
            val coordinator = newCoordinator(gateway)

            AttachmentCachePublication.fenceMessagePublications(setOf(MSG_REMOVED), emptySet())
            coordinator.rebindMessageId(MSG_TEMP, MSG_REMOVED)

            val request =
                MessageHandoffRequest(
                    accountRef = "alice",
                    groupIdHex = GROUP_HEX,
                    target = NativeAttachmentTarget(MSG_A, MSG_TEMP, 0),
                    ciphertextSha256 = null,
                    messageFenceGeneration = AttachmentCachePublication.captureMessageFence(),
                )
            val error = runCatching { coordinator.acquireMessageHandoff(request) }.exceptionOrNull()
            assertTrue(error is CancellationException)
            assertEquals("already-removed rebound source must never invoke open", 0, openCalls.get())
        }

    /** Verifies concurrent awaited retirements share tracked release jobs and all block until settlement. */
    @Test
    fun concurrentAwaitedRetirementsAllBlockUntilNativeReleaseSettles() =
        runBlocking {
            val file = handoffFile("acct1", LEASE_1, "shared.pdf", "pdf".encodeToByteArray())
            val releaseEntered = CompletableDeferred<Unit>()
            val finishRelease = CompletableDeferred<Unit>()
            val releaseAttempts = AtomicInteger(0)
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, _, _ -> handoffRecord(LEASE_1, file, pdfVerification("shared.pdf")) },
                    onRelease = {
                        releaseAttempts.incrementAndGet()
                        releaseEntered.complete(Unit)
                        finishRelease.await()
                        throw MarmotKitException.Io("busy")
                    },
                )
            val coordinator = newCoordinator(gateway, retryDelaysMs = listOf(1L))

            val handle = coordinator.acquireMessageHandoff(req("alice", msgId = MSG_A))!!
            handle.markDispatched()

            val retireAcct = async(Dispatchers.Default) { coordinator.retireAccountAndAwait("alice") }
            releaseEntered.await()

            val retireAll = async(Dispatchers.Default) { coordinator.retireAllAndAwait() }
            val retireMsg = async(Dispatchers.Default) { coordinator.retireMessages("alice", setOf(MSG_A)) }
            delay(30L)
            assertFalse("retireAccountAndAwait must wait for native release", retireAcct.isCompleted)
            assertFalse("concurrent retireAllAndAwait must await the same release job", retireAll.isCompleted)
            assertFalse("concurrent retireMessages must await the same release job", retireMsg.isCompleted)

            finishRelease.complete(Unit)
            assertFalse(withTimeout(5_000L) { retireAcct.await() })
            assertFalse(withTimeout(5_000L) { retireAll.await() })
            assertFalse(withTimeout(5_000L) { retireMsg.await() })
            assertEquals(
                "shared release job must not be double-executed across concurrent callers",
                2,
                releaseAttempts.get(),
            )
        }

    /** Verifies rebound multi-attachment async releases preserve attachmentIndex hash and confirmed identity. */
    @Test
    fun reboundMultiAttachmentTrackedAsyncReleaseMatchesConfirmedIdAndHash() =
        runBlocking {
            val f1 = handoffFile("acct1", LEASE_1, "slot1.pdf", "one".encodeToByteArray())
            val f2 = handoffFile("acct1", LEASE_2, "slot2.pdf", "two".encodeToByteArray())
            val release1Entered = CompletableDeferred<Unit>()
            val finishRelease1 = CompletableDeferred<Unit>()
            val release2Entered = CompletableDeferred<Unit>()
            val finishRelease2 = CompletableDeferred<Unit>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, target, _ ->
                        if (target.messageIdHex == MSG_TEMP) {
                            handoffRecord(LEASE_1, f1, pdfVerification("slot1.pdf"))
                        } else {
                            handoffRecord(LEASE_2, f2, pdfVerification("slot2.pdf"))
                        }
                    },
                    onRelease = { lease ->
                        if (lease == LEASE_1) {
                            release1Entered.complete(Unit)
                            finishRelease1.await()
                        } else {
                            release2Entered.complete(Unit)
                            finishRelease2.await()
                        }
                    },
                )
            val coordinator = newCoordinator(gateway)

            // Part A: Rebind an in-flight async release for attachment index 1 to confirmed ID + per-index hash.
            val handle1 = coordinator.acquireMessageHandoff(req("alice", msgId = MSG_TEMP, index = 1, hash = null))!!
            handle1.releaseIfUndispatched()
            release1Entered.await()
            coordinator.rebindMessageId(MSG_TEMP, MSG_CONFIRMED, listOf(HASH_A, HASH_B))
            assertTrue(withTimeout(2_000L) { coordinator.retireMessages("alice", emptySet(), setOf(HASH_A)) })
            val hashRetire =
                async(Dispatchers.Default) { coordinator.retireMessages("alice", emptySet(), setOf(HASH_B)) }
            delay(30L)
            assertFalse("rebound async release must match resolved per-index hash", hashRetire.isCompleted)
            finishRelease1.complete(Unit)
            assertTrue(withTimeout(5_000L) { hashRetire.await() })

            // Part B: Rebind a live handle onto an already-removed ID; retiredRemoved preserves rebound ID & hash.
            coordinator.retireMessages("alice", setOf(MSG_REMOVED))
            val handle2 = coordinator.acquireMessageHandoff(req("alice", msgId = MSG_TEMP_2, index = 1, hash = null))!!
            handle2.markDispatched()
            coordinator.rebindMessageId(MSG_TEMP_2, MSG_REMOVED, listOf(HASH_A, HASH_REMOVED))
            release2Entered.await()
            val removedHashRetire =
                async(Dispatchers.Default) { coordinator.retireMessages("alice", emptySet(), setOf(HASH_REMOVED)) }
            delay(30L)
            assertFalse("retiredRemoved async release must preserve rebound hash", removedHashRetire.isCompleted)
            finishRelease2.complete(Unit)
            assertTrue(withTimeout(5_000L) { removedHashRetire.await() })
        }

    /** Builds a coordinator configured with the test registry and temporary accounts root. */
    private fun newCoordinator(
        gateway: AttachmentHandoffGateway,
        revokeGrant: (Uri) -> Unit = {},
        newControl: () -> HandoffTransferControl = { SpyControl() },
        retryDelaysMs: List<Long> = listOf(1L),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        scope: CoroutineScope = coordinatorScope,
    ): AttachmentHandoffCoordinator =
        AttachmentHandoffCoordinator(
            authority = "dev.ipf.whitenoise.android.test.attachment-handoff",
            gateway = gateway,
            revokeGrant = revokeGrant,
            allowedRoot = { accountsRoot },
            registry = registry,
            newControl = newControl,
            releaseRetryDelaysMs = retryDelaysMs,
            ioDispatcher = ioDispatcher,
            coordinatorScope = scope,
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

    private class GatedDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        private val lock = Any()
        private val pauseNext = AtomicBoolean(true)
        private val queued = ArrayList<Pair<CoroutineContext, Runnable>>()
        val firstDispatched = CompletableDeferred<Unit>()

        /** Parks only the first dispatched task until [releaseAll] runs; subsequent tasks execute immediately. */
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            val runNow =
                synchronized(lock) {
                    if (pauseNext.compareAndSet(true, false)) {
                        queued += context to block
                        false
                    } else {
                        true
                    }
                }
            if (!runNow) {
                firstDispatched.complete(Unit)
            } else {
                delegate.dispatch(context, block)
            }
        }

        /** Releases any parked task onto [delegate]. */
        fun releaseAll() {
            val pending =
                synchronized(lock) {
                    pauseNext.set(false)
                    queued.toList().also { queued.clear() }
                }
            pending.forEach { (ctx, task) -> delegate.dispatch(ctx, task) }
        }
    }

    private class SpyControl : HandoffTransferControl {
        val cancelCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)

        /** Records cancel. */
        override fun cancel() {
            cancelCount.incrementAndGet()
        }

        /** Reports whether cancel was called. */
        override fun isCancelled(): Boolean = cancelCount.get() > 0

        /** Returns zero progress bytes. */
        override fun processedBytes(): ULong = 0uL

        /** Records close. */
        override fun close() {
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
        const val HASH_B = "2222222222222222222222222222222222222222222222222222222222222222"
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
