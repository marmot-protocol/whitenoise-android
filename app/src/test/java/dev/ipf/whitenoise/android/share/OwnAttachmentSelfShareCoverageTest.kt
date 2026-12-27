package dev.ipf.whitenoise.android.share

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentHandoffFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepReportFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentHandoffProvider
import dev.ipf.whitenoise.android.media.AttachmentHandoffRegistry
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.DeletedMessageCleanups
import dev.ipf.whitenoise.android.media.HandoffRegistrationRequest
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.RegisteredAttachmentHandoff
import dev.ipf.whitenoise.android.media.SHARED_MEDIA_MESSAGE_INDEX
import dev.ipf.whitenoise.android.media.SharedAttachmentLinks
import dev.ipf.whitenoise.android.media.WIPE_PREFERENCES
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import dev.ipf.whitenoise.android.media.discardSharedPlaintextWipe
import dev.ipf.whitenoise.android.media.playbackPlaintextFileName
import dev.ipf.whitenoise.android.media.recordSharedPlaintextWipe
import dev.ipf.whitenoise.android.media.sharedPlaintextMutex
import dev.ipf.whitenoise.android.media.unlinkSharedMediaChecked
import dev.ipf.whitenoise.android.media.wipeSharedPlaintext
import dev.ipf.whitenoise.android.state.AttachmentHandoffCoordinator
import dev.ipf.whitenoise.android.state.AttachmentHandoffGateway
import dev.ipf.whitenoise.android.state.ConversationActionFixtures
import dev.ipf.whitenoise.android.state.HandoffTransferControl
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MessageHandoffRequest
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.NativeAttachmentTarget
import dev.ipf.whitenoise.android.state.NotificationReadReconciliationCoordinator
import dev.ipf.whitenoise.android.state.OptimisticSendDiscard
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.applyRetentionSweepOutcomes
import dev.ipf.whitenoise.android.state.attachmentHandoffs
import dev.ipf.whitenoise.android.state.deleteMessageForEveryone
import dev.ipf.whitenoise.android.state.discardOptimisticSend
import dev.ipf.whitenoise.android.state.handleNotificationContentEvent
import dev.ipf.whitenoise.android.state.installAttachmentHandoffsForTesting
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.runRetentionSweep
import dev.ipf.whitenoise.android.state.wipeDecryptedMediaFromDisk
import dev.ipf.whitenoise.android.ui.conversation.media.OpenAttachmentResult
import dev.ipf.whitenoise.android.ui.conversation.media.attachmentOpenIntent
import dev.ipf.whitenoise.android.ui.conversation.media.materializeDocumentAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.messageShareAttachmentSources
import dev.ipf.whitenoise.android.ui.conversation.media.openAttachmentExternally
import dev.ipf.whitenoise.android.ui.conversation.media.stageMessageShareStreams
import dev.ipf.whitenoise.android.ui.conversation.share.ReceivedContactAction
import dev.ipf.whitenoise.android.ui.conversation.share.ReceivedContactActionLabels
import dev.ipf.whitenoise.android.ui.conversation.share.SharedContact
import dev.ipf.whitenoise.android.ui.conversation.share.dispatchReceivedContactViewOrAdd
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Executor

private val context get() = ApplicationProvider.getApplicationContext<Application>()
private val accountsRoot get() = attachmentHandoffAccountsRoot(context)
private const val ACCOUNT = "alice"
private const val LEASE = "0123456789abcdef0123456789abcdef"
private const val PDF = "application/pdf"
private const val BINARY = "application/octet-stream"
private const val ANY_TYPE = "*/*"
private const val VCARD_ALIAS = "text/x-vcard"
private const val SHARE_KEY = "shared_plaintext_filename_key"

/** A PDF name whose extension Android does not know. */
private const val CYRILLIC = "report.\u043f\u0434\u0444"
private val PENDING_MEDIA_TAG = listOf("_media_pending", "report.pdf", PDF)
private const val PENDING_MESSAGE = "7f3c2f0e-6a0b-4c2e-9c55-0d1f2a3b4c5d"
private val MESSAGE = "11".repeat(32)
private val PAYLOAD = "%PDF-1.7 lease agreement".encodeToByteArray()

/** Bytes that White Noise recognizes as a PNG image. */
private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) + ByteArray(24)
private val PDF_VERIFICATION =
    AttachmentVerificationFfi(
        kind = AttachmentKindFfi.PDF,
        declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
        declaredMediaType = PDF,
        openClass = AttachmentOpenClassFfi.DOCUMENT,
        fileName = "report.pdf",
    )
private val REMOVED = TimelineRemoveReasonFfi.entries.first { it != TimelineRemoveReasonFfi.NO_LONGER_MATCHES_QUERY }
private const val CLEANUP_TIMEOUT_MILLIS = 10_000L

/**
 * Invariant gate: a chat attachment White Noise handed to another app can be shared back into White Noise, and every
 * other URI on its own providers is still rejected before any read.
 *
 * Accepted shares take the URI from a production producer and import it through [ShareFileImporter]'s production
 * constructor, the one incoming shares use. [strictImporter] fails if a provider is called, so an admitted copy is
 * shown to come from the attachment file itself and a rejected URI is shown never to be read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OwnAttachmentSelfShareCoverageTest {
    private val fileAuthority get() = "${context.packageName}.fileprovider"
    private val sharedDir get() = File(context.cacheDir, MediaCacheDirs.SHARED).apply { mkdirs() }
    private lateinit var privateRoot: File
    private lateinit var files: PrivateShareFiles
    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val productionFiles by lazy { PrivateShareFiles(context) }

    @get:Rule
    val fileProviderStrategyCacheRule = FileProviderStrategyCacheRule()

    /** Starts with no handed-out attachment and an empty private intake directory. */
    @Before
    fun setUp() {
        DeletedMessageCleanups.clearForTesting()
        SharedAttachmentLinks.restartForTesting()
        AttachmentHandoffRegistry.shared.clearForTesting()
        AttachmentHandoffProvider.registryOverride = AttachmentHandoffRegistry.shared
        AttachmentHandoffProvider.allowedRootOverride = null
        accountsRoot.mkdirs()
        shadowOf(android.webkit.MimeTypeMap.getSingleton()).run {
            addExtensionMimeTypeMapping("pdf", PDF)
            addExtensionMimeTypeMapping("png", "image/png")
            addExtensionMimeTypeMapping("svg", "image/svg+xml")
            addExtensionMimeTypeMapping("html", "text/html")
            addExtensionMimeTypeMapping("bin", BINARY)
            addExtensionMimeTypeMapping("apk", "application/vnd.android.package-archive")
        }
        privateRoot = Files.createTempDirectory("own-attachment-intake").toFile()
        files = PrivateShareFiles(privateRoot, "test.private-share")
    }

    /** Removes every file and registration this case created. */
    @After
    fun tearDown() {
        coordinatorScope.cancel()
        AttachmentHandoffRegistry.shared.clearForTesting()
        accountsRoot.deleteRecursively()
        sharedDir.deleteRecursively()
        privateRoot.deleteRecursively()
        runBlocking { discardSharedPlaintextWipe(context, ACCOUNT) }
    }

    /** A PDF opened from a chat in another viewer comes back with its bytes, name and type, as often as needed. */
    @Test
    fun handedOffPdfSharedBackIsImportedEachTime() =
        runBlocking<Unit> {
            val request = viewerShares(handOff().uri)

            repeat(2) {
                val imported = ShareFileImporter(context).import(request.copy(requestId = "share-$it"))
                assertImported(imported, "report.pdf")
            }
        }

    /** A PDF without an MDK handoff, such as one still sending, is opened through FileProvider and also comes back. */
    @Test
    fun fileProviderPdfSharedBackIsImportedUnderItsOwnName() =
        runBlocking<Unit> {
            val document = materialize()
            val viewed = viewerShares(openedElsewhere(document))
            assertImported(strictImporter().import(viewed), "report.pdf", files)
            assertAccepted(viewed, "report.pdf")

            val verified = File(sharedDir, "${document.nameWithoutExtension}_verified.pdf")
            verified.writeBytes(PAYLOAD)
            val verifiedUri = openedElsewhere(verified)
            assertAccepted(viewerShares(verifiedUri), "report.pdf")
        }

    /** The type comes from how the attachment was handed out, even when its name says otherwise or says nothing. */
    @Test
    fun shareSheetCopySharedBackKeepsItsNameAndType() =
        runBlocking<Unit> {
            val renamed = listOf("scan.png", "scan.svg", "page.html", "report.apk", ".gitignore", CYRILLIC)
            (listOf("Lease 2026.pdf") + renamed).forEach { name ->
                val imported = assertAccepted(viewerShares(shareSheetCopy(name), ANY_TYPE), name)
                val shelves =
                    classifyImportedShareStreams(
                        imported.payload.streamUris,
                        { productionFiles.metadata(it)!!.getString("mime") },
                    )
                assertEquals(name, imported.payload.streamUris, shelves.documentUris)
            }
            listOf(PAYLOAD, PNG).forEach { payload ->
                val binary = shareSheetCopy("scan.png", mediaType = BINARY, payload = payload)
                val imported = ShareFileImporter(context).import(viewerShares(binary, ANY_TYPE))
                assertImported(imported, "scan.png", mime = BINARY, payload = payload)
            }
        }

    /** The same holds for a copy opened in a viewer, also when the viewer is given a harmless type instead. */
    @Test
    fun openedCopySharedBackKeepsItsNameAndType() =
        runBlocking<Unit> {
            listOf("Lease 2026.pdf", "scan.svg", "page.html", ".gitignore", CYRILLIC).forEach { name ->
                val opened = openInViewer(materialize(name), name)
                val harmless = name.endsWith(".svg") || name.endsWith(".html")
                assertEquals(name, if (harmless) "text/plain" else PDF, opened.type)
                assertAccepted(viewerShares(opened.data!!, ANY_TYPE), name)
            }
        }

    /** Save can write a swept copy again at the same path. That does not bring back the link a viewer still has. */
    @Test
    fun copyWrittenAgainDoesNotReviveAnOldLink() =
        runBlocking<Unit> {
            val swept = materialize()
            val old = openedElsewhere(swept)
            assertTrue(swept.delete())

            val saved = materialize()
            assertEquals("the new copy reuses the path", swept.path, saved.path)
            assertRejected(old)

            // The attachment still exists and the user opened it again, so its unchanged link works again.
            assertEquals(old, openedElsewhere(saved))
            assertAccepted(viewerShares(old), "report.pdf")
        }

    /** After a restart no link comes back, so a deleted message cannot either. Opening the attachment again works. */
    @Test
    fun restartEndsEveryLinkUntilTheAttachmentIsOpenedAgain() =
        runBlocking<Unit> {
            val document = materialize()
            val copy = openedElsewhere(document)
            val handoff = handOff().uri

            SharedAttachmentLinks.restartForTesting()
            AttachmentHandoffRegistry.shared.clearForTesting()
            assertTrue("the copy outlives the process", document.isFile)
            assertRejected(copy)
            assertRejected(handoff)

            assertAccepted(viewerShares(openedElsewhere(document)), "report.pdf")
        }

    /** Until a recorded account wipe has deleted a copy, a new process must not take it back in. */
    @Test
    fun copyAwaitingAccountWipeCleanupIsRejected() =
        runBlocking<Unit> {
            val survivor = materialize()
            val uri = openedElsewhere(survivor)
            val handoff = messageHandoff(handoffCoordinator(coordinatorScope))
            listOf(true, false).forEach { includeUnscoped ->
                assertTrue(recordSharedPlaintextWipe(context, ACCOUNT, includeUnscoped))
                assertTrue("cleanup has not run yet", survivor.isFile)
                assertRejected(uri)
                assertRejected(handoff)
                assertTrue(discardSharedPlaintextWipe(context, ACCOUNT, includeUnscoped))
            }

            // Neither a refused wipe nor another account's wipe keeps the links from working.
            assertTrue(recordSharedPlaintextWipe(context, "bob", includeUnscoped = false))
            assertAccepted(viewerShares(uri), "report.pdf")
            assertAccepted(viewerShares(handoff), "report.pdf")
            assertTrue(discardSharedPlaintextWipe(context, "bob", includeUnscoped = false))
        }

    /** The wipe clears its record with the copies, so the handoffs must have ended by then. */
    @Test
    fun accountWipeEndsHandoffsBeforeItsRecordClears() =
        runBlocking<Unit> {
            val state = appState()
            val handoff = messageHandoff(state.attachmentHandoffs)
            // The wipe needs this lock to delete the copies and clear its record.
            val wipe =
                sharedPlaintextMutex.withLock {
                    val wiping =
                        coordinatorScope.launch { state.wipeDecryptedMediaFromDisk(ACCOUNT, retireSession = false) }
                    withTimeout(CLEANUP_TIMEOUT_MILLIS) {
                        while (AttachmentHandoffRegistry.shared.snapshot().isNotEmpty()) delay(10)
                    }
                    assertRejected(handoff)
                    wiping
                }
            wipe.join()
            assertRejected(handoff)
        }

    /** Sending the first share from another account switches to it, which ends the first account's handoff links. */
    @Test
    fun accountSwitchEndsHandoffAdmission() =
        runBlocking<Unit> {
            val coordinator = handoffCoordinator(coordinatorScope)
            val handoff = messageHandoff(coordinator)

            coordinator.retireAccountsExcept(ACCOUNT)
            assertAccepted(viewerShares(handoff), "report.pdf")

            coordinator.retireAccountsExcept("bob")
            assertRejected(handoff)
        }

    /** Releasing the handoff, as message removal and account wipe do, ends its admission. */
    @Test
    fun releasedResizedOrLinkedHandoffIsRejected() =
        runBlocking<Unit> {
            val released = handOff()
            AttachmentHandoffRegistry.shared.unregister(released.token)
            assertRejected(released.uri)

            val resized = handOff()
            resized.canonicalFile.appendBytes(byteArrayOf(1))
            assertRejected(resized.uri)

            val linked = handOff()
            val outside = File(context.filesDir, "outside.pdf").apply { writeBytes(PAYLOAD) }
            linked.canonicalFile.delete()
            Files.createSymbolicLink(linked.canonicalFile.toPath(), outside.toPath())
            assertRejected(linked.uri)
            outside.delete()
        }

    /** A removed copy is refused at once, even while a reader still holds its file open. */
    @Test
    fun removedOrWipedFileProviderCopyIsRejected() =
        runBlocking<Unit> {
            val held = materialize()
            val heldUri = openedElsewhere(held)
            AttachmentPlaintextCache.protectPublicationFile(held)
            try {
                AttachmentPlaintextCache.deleteNowOrOnRelease(held)
                assertTrue("the reader keeps the file for now", held.isFile)
                assertRejected(heldUri)
            } finally {
                AttachmentPlaintextCache.unprotectPublicationFile(held)
            }

            val wiped = openedElsewhere(materialize())
            wipeSharedPlaintext(context, ACCOUNT) { area, failure -> throw AssertionError(area, failure) }
            assertRejected(wiped)
        }

    /** From the moment MDK deletes a message, its attachment is refused, although file cleanup has not run yet. */
    @Test
    fun deletedMessageIsRejectedBeforeItsCleanupRuns() =
        runBlocking<Unit> {
            val document = materialize()
            val copy = openedElsewhere(document)
            val state = appState()
            val handoff = messageHandoff(state.attachmentHandoffs)
            val conversation = ConversationActionFixtures.controller(state)

            val refused =
                runCatching {
                    conversation.deleteMessageForEveryone(ACCOUNT, MESSAGE) { commit { throw IOException("refused") } }
                }
            assertTrue(refused.exceptionOrNull() is IOException)
            assertFalse("a refused deletion owes no cleanup", DeletedMessageCleanups.isPending)
            assertAccepted(viewerShares(copy), "report.pdf")
            assertAccepted(viewerShares(handoff), "report.pdf")

            // Cleanup needs this lock before it can remove a shared copy.
            sharedPlaintextMutex.withLock {
                conversation.deleteMessageForEveryone(ACCOUNT, MESSAGE) {}
                assertTrue("cleanup has not run yet", document.isFile)
                assertRejected(copy)
                assertRejected(handoff)
            }

            awaitCleanup()
            assertFalse("cleanup removed the copy", document.exists())
            assertRejected(copy)
            assertRejected(handoff)
            assertAccepted(viewerShares(handOff().uri), "report.pdf")
        }

    /** From the moment an expired message is reported, its attachment is refused, although no copy is removed yet. */
    @Test
    fun expiredMessageIsRejectedBeforeItsCopiesAreRemoved() =
        runBlocking<Unit> {
            val document = materialize()
            val copy = openedElsewhere(document)
            val state = appState()
            val hash = MediaDownloadIntegrationFixture.reference(0).ciphertextSha256
            val handoff = messageHandoff(state.attachmentHandoffs, hash)
            assertAccepted(viewerShares(copy), "report.pdf")

            // Cleanup needs this lock before it can remove a shared copy.
            val sweep =
                sharedPlaintextMutex.withLock {
                    val running =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            state.applyRetentionSweepOutcomes(ACCOUNT, listOf(expiredIn("ab", hash)), null)
                        }
                    assertTrue("cleanup has not run yet", document.isFile)
                    assertRejected(copy)
                    assertRejected(handoff)
                    running
                }

            awaitCleanup()
            sweep.join()
            assertFalse("cleanup removed the copy", document.exists())
            assertRejected(copy)
            assertRejected(handoff)
            assertAccepted(viewerShares(handOff().uri), "report.pdf")
        }

    /** The refusal starts with MDK's report, also while the main thread is too busy to run the next step. */
    @Test
    fun expiredMessageIsRejectedAsSoonAsMdkReportsIt() =
        runBlocking<Unit> {
            val hash = MediaDownloadIntegrationFixture.reference(0).ciphertextSha256
            val state = appState(native = { RetentionSweepReportFfi(listOf(expiredIn("ab", hash))) })
            val copy = openedElsewhere(materialize())
            val handoff = messageHandoff(state.attachmentHandoffs, hash)

            // The next step needs the main looper, which stands still until this test runs it.
            val sweep = coordinatorScope.launch { state.runRetentionSweep(ACCOUNT, 1L) }
            withTimeout(CLEANUP_TIMEOUT_MILLIS) { while (!DeletedMessageCleanups.isPending) delay(10) }
            assertRejected(copy)
            assertRejected(handoff)

            awaitCleanup()
            sweep.join()
            assertRejected(copy)
            assertRejected(handoff)
        }

    /** A chat whose cleanup fails keeps no other chat's expired attachment shareable, and the failure is reported. */
    @Test
    fun expiredMessageIsRejectedWhenAnotherChatsCleanupFails() =
        runBlocking<Unit> {
            val state = appState()
            val (firstHash, secondHash) = "a1".repeat(32) to "b2".repeat(32)
            val first = messageHandoff(state.attachmentHandoffs, firstHash)
            val second = messageHandoff(state.attachmentHandoffs, secondHash, messageIdHex = "ef".repeat(32))
            assertAccepted(viewerShares(second), "report.pdf")
            val index = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
            index.edit().putStringSet(SHARED_MEDIA_MESSAGE_INDEX, setOf("unreadable")).commit()
            try {
                val expired = listOf(expiredIn("ab", firstHash), expiredIn("cd", secondHash))
                val failure = runCatching { state.applyRetentionSweepOutcomes(ACCOUNT, expired, null) }
                assertTrue("the failure is reported", failure.exceptionOrNull() is IOException)
                assertRejected(first)
                assertRejected(second)
            } finally {
                index.edit().remove(SHARED_MEDIA_MESSAGE_INDEX).commit()
            }
        }

    /** When the index of handed-out copies cannot be read, no copy comes back, and the handoff still ends. */
    @Test
    fun deletedMessageStaysRejectedWhenItsCleanupFails() =
        runBlocking<Unit> {
            val document = materialize()
            val copy = openedElsewhere(document)
            val state = appState()
            val handoff = messageHandoff(state.attachmentHandoffs)
            val other = messageHandoff(state.attachmentHandoffs, messageIdHex = "ef".repeat(32))
            val conversation = ConversationActionFixtures.controller(state)
            val index = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
            index.edit().putStringSet(SHARED_MEDIA_MESSAGE_INDEX, setOf("unreadable")).commit()
            val voice = File(context.cacheDir, MediaCacheDirs.VOICE)
            val played = File(voice, playbackPlaintextFileName(MESSAGE, 0, 1uL, "m4a"))
            val original = storedOriginal(mediaCacheKey(ACCOUNT, conversation.group.groupIdHex, MESSAGE, 0))
            listOf(played, original).forEach { file ->
                file.parentFile!!.mkdirs()
                file.writeBytes(PAYLOAD)
            }
            try {
                conversation.deleteMessageForEveryone(ACCOUNT, MESSAGE) {}
                awaitCleanup()
                assertTrue("cleanup could not remove the copy", document.isFile)
                assertRejected(copy)
                assertRejected(handoff)
                assertAccepted(viewerShares(other), "report.pdf")
                assertFalse("the playback copy is gone", played.exists())
                assertFalse("the original that only the playback copy named is gone", original.exists())

                // An open that was already under way when the message was deleted records its link only now.
                assertEquals("the late open has the same link", copy, openedElsewhere(document))
                assertRejected(copy)
            } finally {
                index.edit().remove(SHARED_MEDIA_MESSAGE_INDEX).commit()
            }
        }

    /** A damaged installation key hides which copies are the deleted message's, so no copy comes back. */
    @Test
    fun deletedMessageStaysRejectedWhenTheInstallationKeyIsDamaged() =
        runBlocking<Unit> {
            val copy = openedElsewhere(materialize())
            val state = appState()
            val handoff = messageHandoff(state.attachmentHandoffs)
            withDamagedInstallationKey {
                ConversationActionFixtures.controller(state).deleteMessageForEveryone(ACCOUNT, MESSAGE) {}
                awaitCleanup()
            }
            // The key works again, so only the failed cleanup refuses the copy.
            assertRejected(copy)
            assertRejected(handoff)
        }

    /** A stalled native release keeps no deleted link alive, refuses no other attachment and ends no later handoff. */
    @Test
    fun stalledHandoffReleaseDoesNotBlockOtherAttachments() =
        runBlocking<Unit> {
            val release = CompletableDeferred<Unit>()
            val releasing = CompletableDeferred<Unit>()
            val state =
                appState(Dispatchers.Unconfined) {
                    releasing.complete(Unit)
                    release.await()
                }
            val deleted = messageHandoff(state.attachmentHandoffs)
            val other = shareSheetCopy("Lease 2026.pdf", messageIdHex = "ef".repeat(32))
            try {
                ConversationActionFixtures.controller(state).deleteMessageForEveryone(ACCOUNT, MESSAGE) {}
                awaitCleanup()
                withTimeout(CLEANUP_TIMEOUT_MILLIS) { releasing.await() }
                assertRejected(deleted)
                assertAccepted(viewerShares(other), "Lease 2026.pdf")

                val openedAgain = messageHandoff(state.attachmentHandoffs)
                // Runs the late sweep that follows the release to its end, because nothing here switches threads.
                release.complete(Unit)
                assertRejected(deleted)
                assertAccepted(viewerShares(openedAgain), "report.pdf")
            } finally {
                release.complete(Unit)
            }
        }

    /** A message deleted after its link was admitted, but before the file is opened, is not imported. */
    @Test
    fun messageDeletedBetweenAdmissionAndReadIsNotImported() =
        runBlocking<Unit> {
            val links =
                listOf<suspend (WhiteNoiseAppState) -> Uri>(
                    { openedElsewhere(materialize()) },
                    { state -> messageHandoff(state.attachmentHandoffs) },
                )
            links.forEach { link ->
                val state = appState()
                val conversation = ConversationActionFixtures.controller(state)
                val uri = link(state)
                // Cleanup needs this lock, so the files are still there when the import opens them.
                sharedPlaintextMutex.withLock {
                    val importer =
                        strictImporter(Dispatchers.Unconfined) { source ->
                            runBlocking { conversation.deleteMessageForEveryone(ACCOUNT, MESSAGE) {} }
                            source
                        }
                    val imported = importer.import(viewerShares(uri))
                    assertEquals("$uri", listOf(ShareImportError.Scheme), imported.payload.importErrors)
                    assertTrue(imported.payload.streamUris.isEmpty())
                }
                awaitCleanup()
                assertRejected(uri)
            }
        }

    /** MDK reports an accepted deletion before its call returns, so a call that then fails revives no attachment. */
    @Test
    fun deletionThatFailsAfterMdkReportedItIsRejected() =
        runBlocking<Unit> {
            val document = materialize()
            val copy = openedElsewhere(document)
            val state = appState()
            val listener = CoroutineScope(Dispatchers.IO)
            val reads = NotificationReadReconciliationCoordinator(listener, 0L) { _, _ -> }

            val failed =
                runCatching {
                    ConversationActionFixtures.controller(state).deleteMessageForEveryone(ACCOUNT, MESSAGE) {
                        commit {
                            state.handleNotificationContentEvent(messageRemoved(MESSAGE), reads, listener)
                            throw IOException("failed after acceptance")
                        }
                    }
                }
            assertTrue(failed.exceptionOrNull() is IOException)
            assertRejected(copy)

            awaitCleanup()
            listener.cancel()
            assertFalse("cleanup removed the copy", document.exists())
            assertRejected(copy)
        }

    /** Another member's deletion is cleaned up although an account wipe has already stopped the event listener. */
    @Test
    fun remotelyDeletedMessageIsRejectedAfterTheListenerStops() =
        runBlocking<Unit> {
            val document = materialize()
            val copy = openedElsewhere(document)
            val native = ConversationActionFixtures.native { name, _ -> error(name) }
            val stopped = CoroutineScope(Dispatchers.IO).apply { cancel() }

            ConversationActionFixtures.appState(native).handleNotificationContentEvent(
                messageRemoved(MESSAGE),
                NotificationReadReconciliationCoordinator(stopped, 0L) { _, _ -> },
                stopped,
            )
            assertRejected(copy)

            awaitCleanup()
            assertFalse("cleanup removed the copy", document.exists())
            assertRejected(copy)
        }

    /** Withdrawing a send that is still pending also ends the link its attachment was shared with. */
    @Test
    fun withdrawnSendIsRejected() =
        runBlocking<Unit> {
            val key = "msg:$PENDING_MESSAGE"
            val pending = PendingAttachment(PAYLOAD, PDF, "report.pdf")
            val upload = RetainedMediaUpload(attachments = listOf(pending), caption = null)
            val row = StateRecords.messageRecord(PENDING_MESSAGE, tags = listOf(MessageTagFfi(PENDING_MEDIA_TAG)))
            // The upload budget can evict the upload of a send that is still shown as pending.
            listOf(false, true).forEach { evicted ->
                val conversation = ConversationActionFixtures.controller(appState())
                conversation.optimisticMessages[key] = TimelineMessage(key, row, MessageStatus.Pending)
                if (!evicted) conversation.retainedMediaUploads.put(key, upload)
                val copy = shareSheetCopy("report.pdf", messageIdHex = PENDING_MESSAGE)
                val other = shareSheetCopy("other.pdf", messageIdHex = MESSAGE)
                assertAccepted(viewerShares(copy), "report.pdf")

                conversation.discardOptimisticSend(key, PENDING_MESSAGE, OptimisticSendDiscard.CANCELLED)
                assertRejected(copy)

                awaitCleanup()
                assertRejected(copy)
                assertAccepted(viewerShares(other), "other.pdf")
            }
        }

    /** A size trim that removes a copy after a failed deletion settles it, so a fresh copy lives normally. */
    @Test
    fun copyMadeAfterATrimRemovedARetiredOneStaysShareable() =
        runBlocking<Unit> {
            val retired = materialize()
            AttachmentPlaintextCache.deleteNowOrOnRelease(undeletable(retired))
            assertTrue(AttachmentPlaintextCache.isRetired(retired))
            val afterReaders = System.currentTimeMillis() + 2 * AttachmentPlaintextCache.SHARED_READER_WINDOW_MILLIS
            AttachmentPlaintextCache.trimDirectoryToByteCap(sharedDir, maxBytes = 0L, nowMillis = afterReaders)
            assertFalse("the trim removed the retired copy", retired.exists())

            val fresh = materialize()
            assertEquals("the fresh copy reuses the name", retired.path, fresh.path)
            val executor = AttachmentPlaintextCache.purgeOnReleaseExecutor
            AttachmentPlaintextCache.purgeOnReleaseExecutor = Executor(Runnable::run)
            try {
                AttachmentPlaintextCache.protectPublicationFile(fresh)
                AttachmentPlaintextCache.unprotectPublicationFile(fresh)
            } finally {
                AttachmentPlaintextCache.purgeOnReleaseExecutor = executor
            }
            assertTrue("a released reader keeps the fresh copy", fresh.isFile)
            assertAccepted(viewerShares(openedElsewhere(fresh)), "report.pdf")
        }

    /** A removed copy whose file could not be deleted stays refused until a later deletion succeeds. */
    @Test
    fun removedCopyStaysRejectedWhenItsDeletionFails() =
        runBlocking<Unit> {
            val removals =
                listOf<(File) -> Unit>(
                    AttachmentPlaintextCache::deleteNowOrOnRelease,
                    { file -> AttachmentPlaintextCache.clearUnheldFiles(directoryListing(file)) },
                    { file -> assertTrue(runCatching { unlinkSharedMediaChecked(context, file) }.isFailure) },
                )
            removals.forEach { remove ->
                val copy = materialize()
                val uri = openedElsewhere(copy)
                assertAccepted(viewerShares(uri), "report.pdf")

                remove(undeletable(copy))
                assertTrue("the deletion failed", copy.isFile)
                assertRejected(uri)

                AttachmentPlaintextCache.deleteNowOrOnRelease(copy)
                assertFalse(copy.exists())
                assertFalse("a deleted file is no longer marked", AttachmentPlaintextCache.isRetired(copy))
            }
        }

    /** Guessed tokens, neighbouring private files and altered URIs never reach a read. */
    @Test
    fun forgedAndNeighbouringOwnProviderUrisStayRejected() =
        runBlocking<Unit> {
            val handoff = handOff()
            val document = materialize()
            val copyUri = openedElsewhere(document)
            val neighbours = listOf("qr_card_1.png", "draft_source.pdf", "legacy.pdf", "account_x_document_1.pdf")
            // The form File.createTempFile gave before: its random part can be predicted, so it proves nothing.
            val predictable = listOf("message", "share").map { "account_${"a".repeat(64)}_${it}_1234567890.pdf" }
            (neighbours + predictable).forEach { File(sharedDir, it).writeBytes(PAYLOAD) }
            val handoffAuthority = attachmentHandoffAuthority(context)

            (neighbours + predictable).forEach { name ->
                assertRejected(Uri.parse("content://$fileAuthority/shared_media/$name"))
            }
            assertRejected(Uri.parse("content://$handoffAuthority/handoff/${"f".repeat(64)}/report.pdf"))
            assertRejected(Uri.parse("content://$handoffAuthority/handoff/${handoff.token}/other.pdf"))
            assertRejected(Uri.parse("${handoff.uri}#"))
            assertRejected(Uri.parse("content://0@$handoffAuthority${handoff.uri.encodedPath}"))
            assertRejected(Uri.parse("content://0@$fileAuthority${copyUri.encodedPath}"))
            assertRejected(Uri.parse("content://$fileAuthority/camera/${document.name}"))
            assertRejected(Uri.parse("content://$fileAuthority/shared_media/..%2Fshared_media%2F${document.name}"))
            assertRejected(copyUri.buildUpon().appendQueryParameter("other", "1").build())
            assertRejected(copyUri.buildUpon().appendQueryParameter("displayName", "other.pdf").build())
            assertRejected(Uri.parse("file://${document.absolutePath}"))
        }

    /** An attachment file that changed size since it was handed out is no longer what the other app received. */
    @Test
    fun resizedAttachmentFileIsRejected() =
        runBlocking<Unit> {
            val document = materialize()
            val links = listOf(document to openedElsewhere(document), handOff().let { it.canonicalFile to it.uri })
            links.forEach { (file, uri) ->
                file.appendBytes(PAYLOAD)
                assertRejected(uri)
                file.writeBytes(PAYLOAD)
                assertAccepted(viewerShares(uri), "report.pdf")
            }
        }

    /** An attachment whose state cannot be read is refused alone; the file shared with it still arrives. */
    @Test
    fun failedLookupRefusesOnlyItsOwnAttachment() =
        runBlocking<Unit> {
            val copy = shareSheetCopy("Lease 2026.pdf")
            val handoff = handOff().uri
            withDamagedInstallationKey {
                val send =
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = PDF
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(handoff, copy))
                    }
                val imported = strictImporter().import(requireNotNull(parseShareRequest(send)))
                assertEquals(listOf(ShareImportError.Scheme), imported.payload.importErrors)
                val arrived = files.metadata(imported.payload.streamUris.single())!!
                assertEquals("Lease 2026.pdf", arrived.getString("name"))
            }
        }

    /** Viewing a contact card with its own action leaves the same record as opening it, so its type does not change. */
    @Test
    fun contactCardKeepsItsTypeWhicheverActionOpenedIt() =
        runBlocking<Unit> {
            val card = materialize("Ada.vcf")
            val reference =
                MediaDownloadIntegrationFixture.reference(0).copy(mediaType = VCARD_ALIAS, fileName = "Ada.vcf")
            openAttachmentExternally(context, card, reference.mediaType, reference.fileName)
            val opened = shadowOf(context).nextStartedActivity.data!!

            val labels = ReceivedContactActionLabels("", "", "", "", "")
            val contact = SharedContact("Ada", null, null)
            val action = ReceivedContactAction.View
            assertNull(dispatchReceivedContactViewOrAdd(action, context, card, reference, contact, labels))
            assertEquals("both actions give the same link", opened, shadowOf(context).nextStartedActivity.data)
            val imported = ShareFileImporter(context).import(viewerShares(opened, ANY_TYPE))
            assertImported(imported, "Ada.vcf", mime = VCARD_ALIAS)
        }

    /** App state without a runtime, whose handoffs serve [writeHandoffFile] and end with [release] on [dispatcher]. */
    private fun appState(
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        native: (String) -> Any? = { error(it) },
        release: suspend () -> Unit = {},
    ): WhiteNoiseAppState =
        ConversationActionFixtures
            .appState(ConversationActionFixtures.native { name, _ -> native(name) })
            .apply { installAttachmentHandoffsForTesting(handoffCoordinator(coordinatorScope, dispatcher, release)) }

    /** Fails unless [uri] is refused before anything is staged. */
    private suspend fun assertRejected(uri: Uri) {
        val imported = strictImporter().import(viewerShares(uri))
        assertEquals("$uri", listOf(ShareImportError.Scheme), imported.payload.importErrors)
        assertTrue(imported.payload.streamUris.isEmpty())
    }

    /** Fails unless the importer that incoming shares use takes [request] in as a PDF called [name]. */
    private suspend fun assertAccepted(
        request: ShareRequest,
        name: String,
    ): ShareRequest = ShareFileImporter(context).import(request).also { assertImported(it, name) }

    /** Fails unless [imported] holds one private copy in [files] with the PDF's bytes, the type [mime] and [name]. */
    private fun assertImported(
        imported: ShareRequest,
        name: String,
        files: PrivateShareFiles = productionFiles,
        mime: String = PDF,
        payload: ByteArray = PAYLOAD,
    ) {
        assertEquals(emptyList<ShareImportError>(), imported.payload.importErrors)
        val copy = imported.payload.streamUris.single()
        assertTrue(files.owns(copy))
        assertArrayEquals(payload, files.resolve(copy)!!.readBytes())
        val metadata = files.metadata(copy)!!
        assertEquals(name, metadata.getString("name"))
        assertEquals(mime, metadata.getString("mime"))
    }

    /**
     * The production admission rules, with provider callbacks that fail if one of our own URIs is ever resolved.
     * [afterAdmission] runs between the lookup of a link and the read of its file.
     */
    private fun strictImporter(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        afterAdmission: (TrustedShareSource?) -> TrustedShareSource? = { it },
    ) = ShareFileImporter(
        files,
        { _, _ -> error("Must not query the app's own provider") },
        { _, _ -> error("Must not open the app's own provider") },
        isAppOwnedProvider = { ForeignContentSource.isAppOwned(context, it) },
        ioDispatcher = ioDispatcher,
        trustedSource = { afterAdmission(trustedSelfShareSource(context, it)) },
    )
}

/** Registers one confined MDK handoff the way the coordinator does for a confirmed attachment. */
private fun handOff(): RegisteredAttachmentHandoff {
    val file = writeHandoffFile()
    return AttachmentHandoffRegistry.shared.register(
        HandoffRegistrationRequest(
            authority = attachmentHandoffAuthority(context),
            leaseId = LEASE,
            accountRef = ACCOUNT,
            file = file,
            displayName = "report.pdf",
            verifiedMime = PDF,
            declaredMediaType = PDF,
            byteCount = file.length(),
            verification = PDF_VERIFICATION,
            allowedRoot = accountsRoot,
        ),
    )
}

/** Writes the attachment body where MDK puts a handoff. */
private fun writeHandoffFile(): File =
    File(accountsRoot, "acct1/handoff/$LEASE/report.pdf").apply {
        parentFile!!.mkdirs()
        delete()
        writeBytes(PAYLOAD)
    }

/** Hands out one PDF body, as MDK does for a confirmed attachment. */
private class SingleHandoffGateway(
    private val body: File,
    private val release: suspend () -> Unit,
) : AttachmentHandoffGateway {
    override suspend fun openMessageHandoff(
        accountRef: String,
        groupIdHex: String,
        target: AttachmentLocalTargetFfi,
        control: HandoffTransferControl,
    ): AttachmentHandoffFfi =
        AttachmentHandoffFfi(
            lease = LEASE,
            path = body.absolutePath,
            byteCount = body.length().toULong(),
            mediaType = PDF,
            fileName = PDF_VERIFICATION.fileName,
            verification = PDF_VERIFICATION,
        )

    override suspend fun openDraftHandoff(
        accountRef: String,
        revision: MessageDraftRevisionFfi,
        attachmentId: String,
        control: HandoffTransferControl,
    ): AttachmentHandoffFfi? = null

    override suspend fun releaseHandoff(lease: String) = release()
}

private object InertControl : HandoffTransferControl {
    override fun cancel() = Unit

    override fun isCancelled(): Boolean = false

    override fun processedBytes(): ULong = 0uL

    override fun close() = Unit
}

/** The same path as [file], which the file system refuses to delete. */
private fun undeletable(file: File) =
    object : File(file.path) {
        override fun delete(): Boolean = false
    }

/** The directory of [file], listing only that file. */
private fun directoryListing(file: File) =
    object : File(file.parentFile!!.path) {
        override fun listFiles(): Array<File> = arrayOf(file)
    }

/** The event MDK sends when [messageIdHex] is removed for [ACCOUNT]. */
private fun messageRemoved(messageIdHex: String): MarmotEventFfi =
    MarmotEventFfi.ProjectionUpdated(
        RuntimeProjectionUpdateFfi(
            accountIdHex = "account-hex",
            accountLabel = ACCOUNT,
            update =
                TimelineProjectionUpdateFfi(
                    groupIdHex = "ab".repeat(16),
                    messages = emptyList(),
                    changes = listOf(TimelineMessageChangeFfi.Remove(messageIdHex, REMOVED)),
                    chatListRow = null,
                    chatListTrigger = ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH,
                ),
        ),
    )

/** What MDK reports for the chat [groupByte] after one message with the attachment [ciphertextSha256] expired. */
private fun expiredIn(
    groupByte: String,
    ciphertextSha256: String,
) = RetentionSweepGroupOutcomeFfi(
    groupIdHex = groupByte.repeat(16),
    status = RetentionSweepStatusFfi.PRUNED,
    prunedMessages = 1uL,
    secretsDeleted = 0uL,
    mediaCiphertextSha256 = listOf(ciphertextSha256),
    failureKind = null,
)

/** Runs [block] while the key that ties copies to their messages and accounts cannot be used. */
private suspend fun withDamagedInstallationKey(block: suspend () -> Unit) {
    val key = File(context.noBackupFilesDir, SHARE_KEY)
    val intact = key.readBytes()
    key.writeBytes(byteArrayOf(1))
    try {
        block()
    } finally {
        key.writeBytes(intact)
    }
}

/** A coordinator on [scope] that hands out one PDF, as MDK does for a confirmed attachment. */
private fun handoffCoordinator(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    release: suspend () -> Unit = {},
) = AttachmentHandoffCoordinator(
    authority = attachmentHandoffAuthority(context),
    gateway = SingleHandoffGateway(writeHandoffFile(), release),
    revokeGrant = {},
    allowedRoot = { accountsRoot },
    newControl = { InertControl },
    ioDispatcher = dispatcher,
    coordinatorScope = CoroutineScope(scope.coroutineContext + dispatcher),
)

/** Runs the main looper until every deleted message is cleaned up. */
private suspend fun awaitCleanup() =
    withTimeout(CLEANUP_TIMEOUT_MILLIS) {
        while (DeletedMessageCleanups.isPending) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(10)
        }
    }

/** The link a viewer gets when it opens the attachment of [messageIdHex] through [coordinator]. */
private suspend fun messageHandoff(
    coordinator: AttachmentHandoffCoordinator,
    ciphertextSha256: String? = null,
    messageIdHex: String = MESSAGE,
): Uri {
    val handoff =
        coordinator.acquireMessageHandoff(
            MessageHandoffRequest(
                accountRef = ACCOUNT,
                groupIdHex = "ab".repeat(16),
                target = NativeAttachmentTarget(messageIdHex, messageIdHex, 0),
                ciphertextSha256 = ciphertextSha256,
                messageFenceGeneration = AttachmentCachePublication.captureMessageFence(),
            ),
        )!!
    handoff.markDispatched()
    return handoff.uri
}

/** Another app opens [uri] from our intent and shares that same URI back, calling it [mediaType]. */
private fun viewerShares(
    uri: Uri,
    mediaType: String = PDF,
): ShareRequest {
    val opened = attachmentOpenIntent(uri, mediaType)
    val send =
        Intent(Intent.ACTION_SEND).apply {
            type = opened.type
            putExtra(Intent.EXTRA_STREAM, opened.data)
        }
    return requireNotNull(parseShareRequest(send))
}

/** Where the encrypted original called [key] is stored. */
private fun storedOriginal(key: String): File {
    val digest = MessageDigest.getInstance("SHA-256").digest("local-upload-v2:$key".toByteArray())
    val name = digest.joinToString("") { "%02x".format(it) }
    return File(context.cacheDir, "${MediaCacheDirs.ORIGINALS}/$name.enc")
}

/** Stages one attachment called [name] for the share sheet and returns the link the other app gets. */
private suspend fun shareSheetCopy(
    name: String,
    mediaType: String = PDF,
    messageIdHex: String? = null,
    payload: ByteArray = PAYLOAD,
): Uri =
    stageMessageShareStreams(
        context,
        ACCOUNT,
        messageShareAttachmentSources(
            emptyList(),
            listOf(PendingAttachment(payload, mediaType, name)),
            messageIdHex,
        ),
    ) { AttachmentPlaintext.Bytes(payload) }
        .streams
        .single()
        .uri

/** Publishes the viewer copy through the production document path. */
private suspend fun materialize(name: String = "report.pdf"): File =
    materializeDocumentAttachmentSource(
        context = context,
        accountRef = ACCOUNT,
        messageIdHex = MESSAGE,
        attachmentIndex = 0,
        reference =
            MediaDownloadIntegrationFixture.reference(0).copy(
                mediaType = PDF,
                fileName = name,
                displayName = name,
            ),
    ) { AttachmentPlaintext.Bytes(PAYLOAD) }

/** The link another app gets when [file] is opened there. */
private suspend fun openedElsewhere(file: File): Uri = openInViewer(file, "report.pdf").data!!

/** Opens the PDF attachment [name], held in [file], and returns the intent its viewer is started with. */
private suspend fun openInViewer(
    file: File,
    name: String,
): Intent {
    assertEquals(OpenAttachmentResult.Opened, openAttachmentExternally(context, file, PDF, name))
    return shadowOf(context).nextStartedActivity
}
