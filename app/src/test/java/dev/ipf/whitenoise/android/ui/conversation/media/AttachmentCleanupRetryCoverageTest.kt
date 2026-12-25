package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalStateFfi
import dev.ipf.marmotkit.AttachmentHandoffFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentBodyRetiredException
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.PlaybackAttachmentOwner
import dev.ipf.whitenoise.android.media.SharedMediaOwnership
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import dev.ipf.whitenoise.android.state.AttachmentHandoffCoordinator
import dev.ipf.whitenoise.android.state.AttachmentHandoffGateway
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.HandoffTransferControl
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.GROUP
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.OwnedAttachmentHandoff
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.attachmentHandoffs
import dev.ipf.whitenoise.android.state.evictAttachmentBodies
import dev.ipf.whitenoise.android.state.installAttachmentHandoffsForTesting
import dev.ipf.whitenoise.android.state.verifiedTestPhoto
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Removing one attachment closes the whole account's body fence. A load of any other attachment that was already
 * running must still finish, while the removed attachment must not come back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentCleanupRetryCoverageTest {
    @get:Rule
    val fileProviderStrategyCacheRule = FileProviderStrategyCacheRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    /** Opens one conversation on a synthetic account. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
    }

    /** Stops fixture work and drops its files. */
    @After
    fun tearDown() {
        fixture.close()
    }

    /** A voice note still opens when another attachment is removed while it downloads. */
    @Test
    fun voiceNoteSurvivesAnUnrelatedRemoval() =
        onMain {
            fixture.verifyM4aVoice()
            val load = start { voice() }
            val download = fixture.entered.receive()
            remove(OTHER)
            download.succeed(BYTES)
            assertArrayEquals(BYTES, load.await().getOrThrow().readBytes())
        }

    /** A video still opens when another attachment is removed while it downloads. */
    @Test
    fun videoSurvivesAnUnrelatedRemoval() =
        onMain {
            fixture.verifyVideo()
            val load = start { video() }
            val download = fixture.entered.receive()
            remove(OTHER)
            download.succeed(BYTES)
            assertArrayEquals(BYTES, load.await().getOrThrow().readBytes())
        }

    /** The removed voice note itself stays removed: its load fails and asks MDK for nothing more. */
    @Test
    fun removedVoiceNoteIsNotFetchedAgain() =
        onMain {
            fixture.verifyM4aVoice()
            val load = start { voice() }
            val download = fixture.entered.receive()
            val demands = fixture.explicitDemands.get()
            remove(TARGET)
            download.succeed(BYTES)
            assertNotNull(load.await().exceptionOrNull())
            assertEquals(demands, fixture.explicitDemands.get())
        }

    /** A load that a cleanup ended must not take away the copy that a newer load of the same voice note made. */
    @Test
    fun anInterruptedVoiceLoadKeepsTheNewerLoadsCopy() =
        onMain {
            val source = GatedSource()
            val interrupted = start { ownedVoice(source) }
            var newerCopy: File? = null
            source.releaseAfter {
                remove(OTHER)
                val newer = start { ownedVoice(source) }
                source.releaseAfter {}
                newerCopy = newer.await().getOrThrow()
            }
            assertTrue(interrupted.await().exceptionOrNull() is AttachmentBodyRetiredException)
            val kept = checkNotNull(newerCopy)
            assertTrue("the newer copy is no longer offered for playback", EphemeralPlaybackStore.isTrackedFile(kept))
            assertArrayEquals(BYTES, kept.readBytes())
        }

    /** A document finishes after an unrelated removal, and after a cleanup that names no attachment. */
    @Test
    fun documentSurvivesAnUnrelatedRemovalAndAReset() =
        onMain {
            listOf<suspend () -> Unit>({ remove(OTHER) }, { reset() }).forEach { cleanUp ->
                val source = GatedSource()
                val load = start { document(source) }
                source.releaseAfter(cleanUp)
                source.releaseAfter {}
                val file = load.await().getOrThrow()
                assertArrayEquals(BYTES, file.readBytes())
                assertEquals(2, source.reads.get())
                // The next pass must read its source instead of reusing this finished copy.
                assertTrue(file.delete())
            }
        }

    /** A document that is itself removed is read once and never again. */
    @Test
    fun removedDocumentIsNotReadAgain() =
        onMain {
            val source = GatedSource()
            val load = start { document(source) }
            source.releaseAfter { remove(TARGET) }
            assertNotNull(load.await().exceptionOrNull())
            assertEquals(1, source.reads.get())
        }

    /** A second cleanup during the second read ends the load instead of starting a third. */
    @Test
    fun aSecondRemovalDoesNotStartAThirdRead() =
        onMain {
            val source = GatedSource()
            val load = start { document(source) }
            source.releaseAfter { remove(OTHER) }
            source.releaseAfter { remove(OTHER) }
            assertNotNull(load.await().exceptionOrNull())
            assertEquals(2, source.reads.get())
        }

    /** A share still stages its file when another attachment is removed while it is read. */
    @Test
    fun shareSurvivesAnUnrelatedRemoval() =
        onMain {
            val source = GatedSource()
            val load = start { share(source) }
            source.releaseAfter { remove(OTHER) }
            source.releaseAfter {}
            assertEquals(
                1,
                load
                    .await()
                    .getOrThrow()
                    .streams.size,
            )
            assertEquals(2, source.reads.get())
        }

    /** A share of the removed attachment stops as it did before, without reading it again. */
    @Test
    fun removedShareStopsWithoutReadingAgain() =
        onMain {
            val source = GatedSource()
            val load = start { share(source) }
            source.releaseAfter { remove(TARGET) }
            assertTrue(load.await().exceptionOrNull() is CancellationException)
            assertEquals(1, source.reads.get())
        }

    /** A share that already holds its MDK lease gives it back and acquires a new one after an unrelated removal. */
    @Test
    fun leasedShareAcquiresANewLeaseAfterAnUnrelatedRemoval() =
        onMain {
            fixture.retainNatively(0, BYTES)
            val leases = mutableListOf<OwnedAttachmentHandoff>()
            val staged =
                shareLease { lease ->
                    leases += lease
                    if (leases.size == 1) {
                        remove(OTHER)
                        assertTrue(lease.isActive())
                    } else {
                        assertFalse("the first lease is still held", leases.first().isActive())
                    }
                }
            assertEquals(2, leases.size)
            assertEquals(leases.last().uri, staged.streams.single().uri)
            assertTrue(leases.last().isActive())
            // The release reaches MDK in the background, which then deletes that lease's copy.
            while (leases.first().file.exists()) delay(LOOPER_STEP_MS)
            assertArrayEquals(BYTES, leases.last().file.readBytes())
        }

    /** A reset cancels a lease that is still opening. The share opens another one instead of ending silently. */
    @Test
    fun leasedShareSurvivesAResetWhileItsLeaseOpens() =
        onMain {
            val handoffs = SlowHandoffs()
            val load = start { shareLease() }
            handoffs.opening.await()
            reset()
            assertEquals(
                1,
                load
                    .await()
                    .getOrThrow()
                    .streams.size,
            )
            assertEquals(2, handoffs.opens.get())
        }

    /** An account wipe cancels the opening lease as well, but it ends the share and nothing is opened again. */
    @Test
    fun leasedShareStopsWhenItsAccountIsWiped() =
        onMain {
            val handoffs = SlowHandoffs()
            val load = start { shareLease() }
            handoffs.opening.await()
            fixture.state.attachmentHandoffs.retireAccountAndAwait(ACCOUNT)
            assertTrue(load.await().exceptionOrNull() is CancellationException)
            assertEquals(1, handoffs.opens.get())
        }

    /** Loads begun while a cleanup runs wait for it instead of failing at once. */
    @Test
    fun loadsBegunDuringACleanupWaitForIt() =
        onMain {
            fixture.verifyM4aVoice()
            fixture.retainNatively(0, BYTES)
            retainViewerVideo()
            registerVideoShareTarget()
            assertTrue(AttachmentBodyFence.beginReconciliation(ACCOUNT))
            val source = GatedSource()
            val loads =
                try {
                    listOf(start { voice() }, start { document(source) }, start { shareViewerVideo() })
                } finally {
                    AttachmentBodyFence.endReconciliation(ACCOUNT)
                }
            source.releaseAfter {}
            assertEquals(emptyList<Throwable>(), loads.mapNotNull { it.await().exceptionOrNull() })
            assertNotNull(shadowOf(context as Application).nextStartedActivity)
        }

    /** Runs the production voice materializer for the target attachment. */
    private suspend fun voice(): File =
        materializeVoiceAttachment(
            context = context,
            controller = controller,
            messageIdHex = TARGET.messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(mediaType = "audio/mp4", fileName = "clip.m4a"),
            mine = false,
            allowWhileBackgrounded = true,
        )

    /** Runs one voice load below the retry, so an interrupted one ends instead of starting over. */
    private suspend fun ownedVoice(source: GatedSource): File =
        materializeVoiceAttachmentSource(
            context = context,
            messageIdHex = TARGET.messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(mediaType = "audio/mp4", fileName = "clip.m4a"),
            owner = PlaybackAttachmentOwner(ACCOUNT, GROUP, TARGET.messageIdHex, TARGET.sourceMessageIdHex, 0),
        ) { source.read() }

    /** Runs the production video materializer for the target attachment. */
    private suspend fun video(): File =
        materializeVideoAttachment(
            context = context,
            controller = controller,
            messageIdHex = TARGET.messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(mediaType = "video/mp4", fileName = "clip.mp4"),
            mine = false,
        )

    /** Runs the materializer behind opening and saving a document for the target attachment. */
    private suspend fun document(source: GatedSource): File =
        materializeDocumentAttachmentSource(
            context = context,
            accountRef = ACCOUNT,
            messageIdHex = TARGET.messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(mediaType = "application/pdf", fileName = "file.pdf"),
            ownership = OWNERSHIP,
        ) { source.read() }

    /** Stages the target attachment as an outbound share. */
    private suspend fun share(source: GatedSource): StagedMessageShareStreams =
        stageMessageShareStreams(context, ACCOUNT, listOf(shareSource())) { source.read() }

    /** Stages the target attachment from an MDK lease, as every production share does, and reports each lease. */
    private suspend fun shareLease(onLease: suspend (OwnedAttachmentHandoff) -> Unit = {}): StagedMessageShareStreams =
        stageMessageShareStreams(
            context = context,
            accountRef = ACCOUNT,
            sources = listOf(shareSource()),
            acquireHandoff = { source ->
                acquireAttachmentHandoffForShare(
                    controller = controller,
                    messageIdHex = TARGET.messageIdHex,
                    attachmentIndex = 0,
                    reference = (source as MessageShareAttachmentSource.Confirmed).reference,
                    mine = false,
                )?.also { onLease(it) }
            },
        ) { error("a leased share must not stage plaintext") }

    /** Names the target attachment as one confirmed share source. */
    private fun shareSource() =
        MessageShareAttachmentSource.Confirmed(
            attachmentIndex = 0,
            reference = reference(0).copy(mediaType = "application/pdf", fileName = "file.pdf"),
            messageIdHex = TARGET.messageIdHex,
            ownership = OWNERSHIP,
        )

    /** Keeps an own video that is still uploading, as the chat does. */
    private suspend fun retainViewerVideo() =
        withContext(Dispatchers.Main.immediate) {
            controller.retainedMediaUploads.put(
                "msg:$VIEWER_VIDEO",
                RetainedMediaUpload(listOf(PendingAttachment(BYTES, "video/mp4", "clip.mp4")), caption = null),
            )
        }

    /** Shares that video from the media viewer. It reaches the cleanup fence before it first suspends. */
    private suspend fun shareViewerVideo() =
        shareMediaViewerAttachment(
            context = context,
            controller = controller,
            request =
                MediaViewerShareRequest(
                    messageIdHex = VIEWER_VIDEO,
                    attachmentIndex = 0,
                    reference = reference(0).copy(mediaType = "video/mp4", fileName = "clip.mp4"),
                    mine = true,
                ),
            chooserTitle = "Share",
            isCurrent = { true },
            requireOwner = {},
        )

    /** Installs one other app that accepts videos, so Android has somewhere to share to. */
    private fun registerVideoShareTarget() {
        val application = ApplicationInfo().apply { packageName = SHARE_TARGET_PACKAGE }
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_SEND).setType("video/mp4"),
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        packageName = SHARE_TARGET_PACKAGE
                        name = "$SHARE_TARGET_PACKAGE.ShareActivity"
                        exported = true
                        applicationInfo = application
                    }
            },
        )
    }

    /** Applies one journal removal through the production eviction. */
    private suspend fun remove(removal: AttachmentBodyRemovalFfi) {
        fixture.state.evictAttachmentBodies(ACCOUNT, listOf(removal)) { true }
    }

    /** Applies the account-wide cleanup that has no journal position to resume from. */
    private suspend fun reset() = fixture.state.evictAttachmentBodies(ACCOUNT, null) { true }

    /** Starts [block] at once and keeps its failure as a value, so one load cannot cancel the test. */
    private fun <T> CoroutineScope.start(block: suspend () -> T): Deferred<Result<T>> {
        val undispatched = CoroutineStart.UNDISPATCHED
        return async(Dispatchers.IO, undispatched) { runCatching { block() } }
    }

    /** Runs [block] off the main thread while the main looper keeps turning. */
    private fun onMain(block: suspend CoroutineScope.() -> Unit) {
        val scope = CoroutineScope(Dispatchers.IO)
        val run = scope.async { withTimeout(TIMEOUT_MS) { block() } }
        while (!run.isCompleted) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(LOOPER_STEP_MS)
        }
        runBlocking { run.await() }
    }

    /** Installs an MDK stand-in whose first lease stays open until it is cancelled. Later ones open at once. */
    private inner class SlowHandoffs : AttachmentHandoffGateway {
        val opening = CompletableDeferred<Unit>()
        val opens = AtomicInteger()
        private val root = attachmentHandoffAccountsRoot(context)

        init {
            fixture.state.installAttachmentHandoffsForTesting(
                AttachmentHandoffCoordinator(
                    authority = attachmentHandoffAuthority(context),
                    gateway = this,
                    revokeGrant = {},
                    allowedRoot = { root },
                    newControl = ::FlagControl,
                ),
            )
        }

        /** Reports a cancelled copy with the error MDK uses for it. */
        override suspend fun openMessageHandoff(
            accountRef: String,
            groupIdHex: String,
            target: AttachmentLocalTargetFfi,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi {
            val lease = opens.incrementAndGet().toString().padStart(32, '0')
            if (opening.complete(Unit)) {
                while (!control.isCancelled()) delay(LOOPER_STEP_MS)
                throw MarmotKitException.InvalidMediaReference("transfer cancelled")
            }
            val verification = verifiedTestPhoto()
            val file = File(root, "$accountRef/handoff/$lease/${verification.fileName}")
            checkNotNull(file.parentFile).mkdirs()
            file.writeBytes(BYTES)
            return AttachmentHandoffFfi(
                lease = lease,
                path = file.absolutePath,
                byteCount = BYTES.size.toULong(),
                mediaType = verification.declaredMediaType,
                fileName = verification.fileName,
                verification = verification,
            )
        }

        /** Shares of confirmed attachments never open a draft. */
        override suspend fun openDraftHandoff(
            accountRef: String,
            revision: MessageDraftRevisionFfi,
            attachmentId: String,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi? = null

        /** The fixture deletes the whole lease directory when it closes. */
        override suspend fun releaseHandoff(lease: String) = Unit
    }

    /** Remembers a cancellation without MDK's native control. */
    private class FlagControl : HandoffTransferControl {
        private val cancelled = AtomicBoolean()

        override fun cancel() = cancelled.set(true)

        override fun isCancelled(): Boolean = cancelled.get()

        override fun processedBytes(): ULong = 0uL

        override fun close() = Unit
    }

    /** A source whose every read waits until the test lets it finish. */
    private class GatedSource {
        val reads = AtomicInteger()
        private val entered = Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED)

        /** Reports one read and holds it. */
        suspend fun read(): AttachmentPlaintext {
            reads.incrementAndGet()
            val gate = CompletableDeferred<Unit>()
            entered.send(gate)
            gate.await()
            return AttachmentPlaintext.Bytes(BYTES)
        }

        /** Waits for the next read, runs [step] while it is held, then lets it finish. */
        suspend fun releaseAfter(step: suspend () -> Unit) {
            val gate = withContext(Dispatchers.IO) { withTimeout(READ_TIMEOUT_MS) { entered.receive() } }
            step()
            gate.complete(Unit)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        const val READ_TIMEOUT_MS = 5_000L
        const val LOOPER_STEP_MS = 5L
        const val SHARE_TARGET_PACKAGE = "org.example.share"
        val VIEWER_VIDEO = "f".repeat(64)
        val BYTES = ByteArray(64) { it.toByte() }
        val TARGET = removal(0)
        val OTHER = removal(1)
        val OWNERSHIP = SharedMediaOwnership(ACCOUNT, GROUP, TARGET.sourceMessageIdHex)

        /** The journal record that removes fixture attachment [index]. */
        fun removal(index: Int): AttachmentBodyRemovalFfi {
            val request = qualifiedRequest(index)
            return AttachmentBodyRemovalFfi(
                request.groupIdHex,
                request.messageIdHex,
                checkNotNull(request.sourceMessageIdHex),
                0u,
                AttachmentBodyRemovalStateFfi.REMOVED,
            )
        }
    }
}
