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

/** Regression tests for group-scoped retirement, concurrent rebind late sweeps, and live pending retry lookups. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentHandoffGroupAndRebindTest {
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

    /** Verifies retireGroupAndAwait retires active leases, in-flight opens, and pending retries for one group only. */
    @Test
    fun retireGroupAndAwaitRetiresOnlyTargetGroupLeasesOpensAndPendingRetries() =
        runBlocking {
            val fA1 = handoffFile("acct1", LEASE_1, "a1.pdf", "a1".encodeToByteArray())
            val fA2 = handoffFile("acct1", LEASE_2, "a2.pdf", "a2".encodeToByteArray())
            val fB1 = handoffFile("acct1", LEASE_3, "b1.pdf", "b1".encodeToByteArray())
            val openEntered = CompletableDeferred<Unit>()
            val finishOpen = CompletableDeferred<Unit>()
            val failLease1 = AtomicBoolean(true)
            val released = CopyOnWriteArrayList<String>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, groupId, target, _ ->
                        when {
                            groupId == GROUP_A && target.attachmentIndex == 0u ->
                                handoffRecord(LEASE_1, fA1, pdfVerification("a1.pdf"))
                            groupId == GROUP_A -> {
                                openEntered.complete(Unit)
                                finishOpen.await()
                                handoffRecord(LEASE_2, fA2, pdfVerification("a2.pdf"))
                            }
                            else -> handoffRecord(LEASE_3, fB1, pdfVerification("b1.pdf"))
                        }
                    },
                    onRelease = { lease ->
                        if (lease == LEASE_1 && failLease1.get()) throw MarmotKitException.Io("busy")
                        released += lease
                    },
                )
            val coordinator = newCoordinator(gateway)

            val hGroupA = coordinator.acquireMessageHandoff(req("alice", GROUP_A, index = 0))!!
            val hGroupB = coordinator.acquireMessageHandoff(req("alice", GROUP_B, index = 0))!!
            hGroupA.markDispatched()
            hGroupB.markDispatched()

            val inFlightA =
                async(Dispatchers.Default) {
                    runCatching {
                        coordinator.acquireMessageHandoff(req("alice", GROUP_A, index = 1))
                    }.exceptionOrNull()
                }
            openEntered.await()

            val retireJob = async(Dispatchers.Default) { coordinator.retireGroupAndAwait("alice", GROUP_A) }
            delay(30L)
            assertFalse("retireGroupAndAwait must wait for in-flight group open", retireJob.isCompleted)
            finishOpen.complete(Unit)
            assertFalse("failed release for GROUP_A must return false", withTimeout(5_000L) { retireJob.await() })
            assertTrue(withTimeout(5_000L) { inFlightA.await() } is CancellationException)
            assertFalse(hGroupA.isActive())
            assertTrue("other group lease on same account must stay active", hGroupB.isActive())
            assertTrue(LEASE_1 in coordinator.pendingReleaseRetries())
            assertTrue(LEASE_2 in released)

            failLease1.set(false)
            assertTrue(coordinator.retireGroupAndAwait("alice", GROUP_A))
            assertTrue(coordinator.pendingReleaseRetries().isEmpty())
            assertTrue("retiring GROUP_A must never touch GROUP_B", hGroupB.isActive())
        }

    /** Verifies retireMessages late sweep awaits a concurrent rebindMessageId retirement into inFlightAsyncReleases. */
    @Test
    fun retireMessagesLateSweepAwaitsConcurrentRebindRetirement() =
        runBlocking {
            val f1 = handoffFile("acct1", LEASE_1, "m1.pdf", "1".encodeToByteArray())
            val f2 = handoffFile("acct1", LEASE_2, "m2.pdf", "2".encodeToByteArray())
            val r1Entered = CompletableDeferred<Unit>()
            val finishR1 = CompletableDeferred<Unit>()
            val r2Entered = CompletableDeferred<Unit>()
            val finishR2 = CompletableDeferred<Unit>()
            val gateway =
                FakeGateway(
                    onOpenMessage = { _, _, target, _ ->
                        if (target.messageIdHex == MSG_A) {
                            handoffRecord(LEASE_1, f1, pdfVerification("m1.pdf"))
                        } else {
                            handoffRecord(LEASE_2, f2, pdfVerification("m2.pdf"))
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

            val h1 = coordinator.acquireMessageHandoff(req("alice", GROUP_A, msgId = MSG_A))!!
            val hTemp = coordinator.acquireMessageHandoff(req("alice", GROUP_A, msgId = MSG_TEMP, hash = null))!!
            h1.markDispatched()
            hTemp.markDispatched()

            val retireJob =
                async(Dispatchers.Default) {
                    coordinator.retireMessages("alice", setOf(MSG_A, MSG_CONFIRMED))
                }
            r1Entered.await()

            // Concurrent rebind sees MSG_CONFIRMED was fenced and enqueues hTemp straight into inFlightAsyncReleases.
            coordinator.rebindMessageId(MSG_TEMP, MSG_CONFIRMED, listOf(HASH_CONFIRMED))
            r2Entered.await()

            finishR1.complete(Unit)
            delay(30L)
            assertFalse("retireMessages late sweep must await concurrent rebind release", retireJob.isCompleted)

            finishR2.complete(Unit)
            assertTrue(withTimeout(5_000L) { retireJob.await() })
            assertEquals(0, coordinator.activeLeaseCount())
        }

    /** Verifies creating a new identity retires prior-account handoff leases while keeping the new account clean. */
    @Test
    fun clearStateForCreatedIdentityRetiresPreviousAccountHandoffs() =
        runBlocking {
            val fixture = MediaDownloadIntegrationFixture()
            try {
                fixture.retainNatively(0, "pdf".encodeToByteArray())
                val request = MediaDownloadIntegrationFixture.request(0)
                val target =
                    NativeAttachmentTarget(
                        displayMessageIdHex = request.messageIdHex,
                        sourceMessageIdHex = checkNotNull(request.sourceMessageIdHex),
                        attachmentIndex = 0,
                    )
                val handle =
                    fixture.state.attachmentHandoffs.acquireMessageHandoff(
                        MessageHandoffRequest(
                            accountRef = MediaDownloadIntegrationFixture.ACCOUNT,
                            groupIdHex = MediaDownloadIntegrationFixture.GROUP,
                            target = target,
                        ),
                    )!!
                handle.markDispatched()
                assertTrue(handle.isActive())

                fixture.state.clearStateForCreatedIdentity("newly-created-account")

                assertFalse("creating a new identity must retire prior account handoffs", handle.isActive())
                assertEquals(0, fixture.state.attachmentHandoffs.activeLeaseCount())
            } finally {
                fixture.close()
            }
        }

    /** Builds a coordinator configured with the test registry and temporary accounts root. */
    private fun newCoordinator(gateway: AttachmentHandoffGateway): AttachmentHandoffCoordinator =
        AttachmentHandoffCoordinator(
            authority = "dev.ipf.whitenoise.android.test.attachment-handoff",
            gateway = gateway,
            revokeGrant = {},
            allowedRoot = { accountsRoot },
            registry = registry,
            newControl = { SpyControl() },
            releaseRetryDelaysMs = listOf(1L),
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

    /** Builds a [MessageHandoffRequest] targeting [accountRef] and [groupIdHex]. */
    private fun req(
        accountRef: String,
        groupIdHex: String,
        msgId: String = MSG_A,
        index: Int = 0,
        hash: String? = HASH_A,
    ) = MessageHandoffRequest(
        accountRef = accountRef,
        groupIdHex = groupIdHex,
        target = NativeAttachmentTarget(msgId, msgId, index),
        ciphertextSha256 = hash,
        messageFenceGeneration = AttachmentCachePublication.captureMessageFence(),
    )

    private class SpyControl : HandoffTransferControl {
        private val cancelCount = AtomicInteger(0)

        /** Records cancel. */
        override fun cancel() {
            cancelCount.incrementAndGet()
        }

        /** Reports whether cancel was called. */
        override fun isCancelled(): Boolean = cancelCount.get() > 0

        /** Returns zero synthetic progress bytes. */
        override fun processedBytes(): ULong = 0uL

        /** No-op close. */
        override fun close() = Unit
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

        /** Unused in group/rebind tests. */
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
        const val GROUP_A = "ab12cd34ab12cd34ab12cd34ab12cd34"
        const val GROUP_B = "fe98dc76fe98dc76fe98dc76fe98dc76"
        const val MSG_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val MSG_TEMP = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
        const val MSG_CONFIRMED = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"
        const val HASH_A = "1111111111111111111111111111111111111111111111111111111111111111"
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
    }
}
