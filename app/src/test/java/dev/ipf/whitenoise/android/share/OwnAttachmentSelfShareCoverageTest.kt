package dev.ipf.whitenoise.android.share

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.whitenoise.android.media.AttachmentHandoffProvider
import dev.ipf.whitenoise.android.media.AttachmentHandoffRegistry
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.HandoffRegistrationRequest
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.RegisteredAttachmentHandoff
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import dev.ipf.whitenoise.android.media.wipeSharedPlaintext
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.ui.conversation.media.attachmentOpenIntent
import dev.ipf.whitenoise.android.ui.conversation.media.materializeDocumentAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.openAttachmentContentUri
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Invariant gate: a chat attachment White Noise handed to another app can be shared back into White Noise, and every
 * other URI on its own providers is still rejected before any read.
 *
 * Cases take the URI from the production open intent and import it through the production admission rule. The provider
 * callbacks fail if called, so an admitted copy is shown to come from the attachment file itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OwnAttachmentSelfShareCoverageTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val fileAuthority get() = "${context.packageName}.fileprovider"
    private val sharedDir get() = File(context.cacheDir, MediaCacheDirs.SHARED).apply { mkdirs() }
    private lateinit var accountsRoot: File
    private lateinit var privateRoot: File
    private lateinit var files: PrivateShareFiles

    /** Starts with no handed-out attachment and an empty private intake directory. */
    @Before
    fun setUp() {
        AttachmentHandoffRegistry.shared.clearForTesting()
        AttachmentHandoffProvider.registryOverride = AttachmentHandoffRegistry.shared
        AttachmentHandoffProvider.allowedRootOverride = null
        accountsRoot = attachmentHandoffAccountsRoot(context).apply { mkdirs() }
        shadowOf(android.webkit.MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("pdf", PDF)
        privateRoot = Files.createTempDirectory("own-attachment-intake").toFile()
        files = PrivateShareFiles(privateRoot, "test.private-share")
    }

    /** Removes every file and registration this case created. */
    @After
    fun tearDown() {
        AttachmentHandoffRegistry.shared.clearForTesting()
        accountsRoot.deleteRecursively()
        sharedDir.deleteRecursively()
        privateRoot.deleteRecursively()
    }

    /** A PDF opened from a chat in another viewer comes back with its bytes, name and type, as often as needed. */
    @Test
    fun handedOffPdfSharedBackIsImportedEachTime() =
        runBlocking<Unit> {
            val request = viewerShares(handOff().uri)

            repeat(2) {
                val imported = importer().import(request.copy(requestId = "share-$it"))
                assertImported(imported, "report.pdf")
            }
        }

    /** A PDF without an MDK handoff, such as one still sending, is opened through FileProvider and also comes back. */
    @Test
    fun fileProviderPdfSharedBackIsImportedUnderANeutralName() =
        runBlocking<Unit> {
            val document = materialize()
            val imported = importer().import(viewerShares(openAttachmentContentUri(context, document)!!))
            assertImported(imported, "document.pdf")

            val verified = File(sharedDir, "${document.nameWithoutExtension}_verified.pdf")
            verified.writeBytes(PAYLOAD)
            val verifiedUri = openAttachmentContentUri(context, verified)!!
            assertImported(importer().import(viewerShares(verifiedUri)), "document.pdf")
        }

    /** A copy sent to another app through the share sheet keeps the name that app was given. */
    @Test
    fun outboundShareCopySharedBackKeepsItsDisplayName() =
        runBlocking<Unit> {
            val copy = File(sharedDir, "account_${"a".repeat(64)}_message_1234567890.pdf").apply { writeBytes(PAYLOAD) }
            val uri = FileProvider.getUriForFile(context, fileAuthority, copy, "Lease 2026.pdf")

            assertImported(importer().import(viewerShares(uri)), "Lease 2026.pdf")
        }

    /** Releasing the handoff, as message removal and account wipe do, ends its admission. */
    @Test
    fun releasedOrReplacedHandoffIsRejected() =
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
            val heldUri = openAttachmentContentUri(context, held)!!
            AttachmentPlaintextCache.protectPublicationFile(held)
            try {
                AttachmentPlaintextCache.deleteNowOrOnRelease(held)
                assertTrue("the reader keeps the file for now", held.isFile)
                assertRejected(heldUri)
            } finally {
                AttachmentPlaintextCache.unprotectPublicationFile(held)
            }

            val wiped = openAttachmentContentUri(context, materialize())!!
            wipeSharedPlaintext(context, ACCOUNT) { area, failure -> throw AssertionError(area, failure) }
            assertRejected(wiped)
        }

    /** Guessed tokens, neighbouring private files and altered URIs never reach a read. */
    @Test
    fun forgedAndNeighbouringOwnProviderUrisStayRejected() =
        runBlocking<Unit> {
            val handoff = handOff()
            val document = materialize()
            val copyUri = openAttachmentContentUri(context, document)!!
            val neighbours = listOf("qr_card_1.png", "draft_source.pdf", "legacy.pdf", "account_x_document_1.pdf")
            neighbours.forEach { File(sharedDir, it).writeBytes(PAYLOAD) }
            val handoffAuthority = attachmentHandoffAuthority(context)

            neighbours.forEach { assertRejected(Uri.parse("content://$fileAuthority/shared_media/$it")) }
            assertRejected(Uri.parse("content://$handoffAuthority/handoff/${"f".repeat(64)}/report.pdf"))
            assertRejected(Uri.parse("content://$handoffAuthority/handoff/${handoff.token}/other.pdf"))
            assertRejected(Uri.parse("content://0@$handoffAuthority${handoff.uri.encodedPath}"))
            assertRejected(Uri.parse("content://0@$fileAuthority${copyUri.encodedPath}"))
            assertRejected(Uri.parse("content://$fileAuthority/camera/${document.name}"))
            assertRejected(Uri.parse("content://$fileAuthority/shared_media/..%2Fshared_media%2F${document.name}"))
            assertRejected(copyUri.buildUpon().appendQueryParameter("other", "1").build())
            assertRejected(Uri.parse("file://${document.absolutePath}"))
        }

    /** Registers one confined MDK handoff the way the coordinator does for a confirmed attachment. */
    private fun handOff(): RegisteredAttachmentHandoff {
        val file = File(accountsRoot, "acct1/handoff/$LEASE/report.pdf")
        file.parentFile!!.mkdirs()
        file.delete()
        file.writeBytes(PAYLOAD)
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
                verification =
                    AttachmentVerificationFfi(
                        kind = AttachmentKindFfi.PDF,
                        declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                        declaredMediaType = PDF,
                        openClass = AttachmentOpenClassFfi.DOCUMENT,
                        fileName = "report.pdf",
                    ),
                allowedRoot = accountsRoot,
            ),
        )
    }

    /** Publishes the viewer copy through the production document path. */
    private suspend fun materialize(): File =
        materializeDocumentAttachmentSource(
            context = context,
            accountRef = ACCOUNT,
            messageIdHex = "11".repeat(32),
            attachmentIndex = 0,
            reference =
                MediaDownloadIntegrationFixture.reference(0).copy(
                    mediaType = PDF,
                    fileName = "report.pdf",
                    displayName = "report.pdf",
                ),
        ) { AttachmentPlaintext.Bytes(PAYLOAD) }

    /** Another app opens [uri] from our intent and shares that same URI back. */
    private fun viewerShares(uri: Uri): ShareRequest {
        val opened = attachmentOpenIntent(uri, PDF)
        val send =
            Intent(Intent.ACTION_SEND).apply {
                type = opened.type
                putExtra(Intent.EXTRA_STREAM, opened.data)
            }
        return requireNotNull(parseShareRequest(send))
    }

    private suspend fun assertRejected(uri: Uri) {
        val imported = importer().import(viewerShares(uri))
        assertEquals("$uri", listOf(ShareImportError.Scheme), imported.payload.importErrors)
        assertTrue(imported.payload.streamUris.isEmpty())
    }

    private fun assertImported(
        imported: ShareRequest,
        name: String,
    ) {
        assertEquals(emptyList<ShareImportError>(), imported.payload.importErrors)
        val copy = imported.payload.streamUris.single()
        assertTrue(files.owns(copy))
        assertArrayEquals(PAYLOAD, files.resolve(copy)!!.readBytes())
        val metadata = files.metadata(copy)!!
        assertEquals(name, metadata.getString("name"))
        assertEquals(PDF, metadata.getString("mime"))
    }

    /** The production rules, with provider callbacks that fail if one of our own URIs is ever resolved. */
    private fun importer() =
        ShareFileImporter(
            files,
            { _, _ -> error("Must not query the app's own provider") },
            { _, _ -> error("Must not open the app's own provider") },
            isAppOwnedProvider = { ForeignContentSource.isAppOwned(context, it) },
            trustedSource = { trustedSelfShareSource(context, it) },
        )

    private companion object {
        const val ACCOUNT = "alice"
        const val LEASE = "0123456789abcdef0123456789abcdef"
        const val PDF = "application/pdf"
        val PAYLOAD = "%PDF-1.7 lease agreement".encodeToByteArray()
    }
}
