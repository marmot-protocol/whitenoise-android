package dev.ipf.whitenoise.android.media

import android.app.Application
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.whitenoise.android.PushWakeRecoveryStart
import dev.ipf.whitenoise.android.detachFrom
import dev.ipf.whitenoise.android.share.ForeignContentSource
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AttachmentHandoffProviderTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val authority get() = attachmentHandoffAuthority(app)
    private lateinit var provider: AttachmentHandoffProvider
    private lateinit var accountsRoot: File

    /** Initializes a clean registry and builds the manifest-declared provider. */
    @Before
    fun setUp() {
        AttachmentHandoffRegistry.shared.clearForTesting()
        AttachmentHandoffProvider.registryOverride = AttachmentHandoffRegistry.shared
        AttachmentHandoffProvider.allowedRootOverride = null
        accountsRoot = attachmentHandoffAccountsRoot(app).apply { mkdirs() }
        val info = app.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)
        assertNotNull("AttachmentHandoffProvider must be declared in AndroidManifest", info)
        provider = Robolectric.buildContentProvider(AttachmentHandoffProvider::class.java).create(info).get()
    }

    /** Clears test registrations and temporary accounts root files. */
    @After
    fun tearDown() {
        AttachmentHandoffRegistry.shared.clearForTesting()
        AttachmentHandoffProvider.allowedRootOverride = null
        accountsRoot.deleteRecursively()
    }

    /** Verifies the manifest provider is non-exported, grantable, and recognized as app-owned. */
    @Test
    fun manifestDeclaresNonExportedGrantableProviderRecognizedAsAppOwned() {
        val info = app.packageManager.resolveContentProvider(authority, 0)!!
        assertFalse(info.exported)
        assertTrue(info.grantUriPermissions)
        val probe = Uri.parse("content://$authority/handoff/${"a".repeat(64)}/doc.pdf")
        assertTrue(ForeignContentSource.isAppOwned(app, probe))
    }

    /** Verifies a registered lease serves verified metadata, MIME type, and read-only bytes. */
    @Test
    fun registeredLeaseServesVerifiedMetadataMimeAndReadOnlyBytes() {
        val payload = "%PDF-1.7 verified content".encodeToByteArray()
        val file = createConfinedHandoffFile("acct1", LEASE_A, "report.pdf", payload)
        val entry = registerHandoff(file, "report.pdf", pdfVerification("report.pdf"))

        assertEquals("application/pdf", provider.getType(entry.uri))
        assertNull("ungranted callers must never learn MIME type", provider.getTypeAnonymous(entry.uri))
        assertArrayEquals(arrayOf("application/pdf"), provider.getStreamTypes(entry.uri, "*/*"))
        assertArrayEquals(arrayOf("application/pdf"), provider.getStreamTypes(entry.uri, "application/*"))
        assertNull(provider.getStreamTypes(entry.uri, "image/*"))

        provider.query(entry.uri, null, null, null, null)!!.use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("report.pdf", cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(payload.size.toLong(), cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }

        provider.openFile(entry.uri, "r").use { pfd ->
            val read =
                android.os.ParcelFileDescriptor
                    .AutoCloseInputStream(pfd)
                    .use { it.readBytes() }
            assertArrayEquals(payload, read)
        }
        provider.openAssetFile(entry.uri, "r").use { afd ->
            assertArrayEquals(payload, afd.createInputStream().use { it.readBytes() })
        }
        provider.openTypedAssetFile(entry.uri, "application/pdf", null).use { afd ->
            assertArrayEquals(payload, afd.createInputStream().use { it.readBytes() })
        }
    }

    /** Verifies unknown, released, mismatched-name, and query-override URIs fail closed. */
    @Test
    fun unknownReleasedAndMismatchedUrisAreRejected() {
        val file = createConfinedHandoffFile("acct1", LEASE_A, "note.txt", "hello".encodeToByteArray())
        val entry = registerHandoff(file, "note.txt", textVerification("note.txt"))
        val unknownTokenUri = Uri.parse("content://$authority/handoff/${"f".repeat(64)}/note.txt")
        val wrongNameUri = Uri.parse("content://$authority/handoff/${entry.token}/spoofed.apk")
        val queryOverrideUri = Uri.parse("${entry.uri}?displayName=evil.apk")

        assertNull(provider.query(unknownTokenUri, null, null, null, null))
        assertNull(provider.getType(unknownTokenUri))
        assertThrows<FileNotFoundException> { provider.openFile(unknownTokenUri, "r") }
        assertThrows<SecurityException> { provider.openFile(wrongNameUri, "r") }
        assertThrows<SecurityException> { provider.query(wrongNameUri, null, null, null, null) }
        assertThrows<SecurityException> { provider.openFile(queryOverrideUri, "r") }
        assertThrows<SecurityException> { provider.query(queryOverrideUri, null, null, null, null) }

        AttachmentHandoffRegistry.shared.unregister(entry.token)
        assertNull(provider.query(entry.uri, null, null, null, null))
        assertNull(provider.getType(entry.uri))
        assertThrows<FileNotFoundException> { provider.openFile(entry.uri, "r") }
    }

    /** Verifies traversal, wrong authorities, write modes, and mutations are rejected. */
    @Test
    fun traversalWrongAuthorityWriteModesAndMutationsAreRejected() {
        val file = createConfinedHandoffFile("acct1", LEASE_A, "doc.pdf", "pdf".encodeToByteArray())
        val entry = registerHandoff(file, "doc.pdf", pdfVerification("doc.pdf"))
        val badUris =
            listOf(
                Uri.parse("content://$authority/handoff/../accounts/acct1/db.sqlite"),
                Uri.parse("content://$authority/handoff/${entry.token}/..%2F..%2Fdb.sqlite"),
                Uri.parse("content://$authority/handoff/${entry.token}/sub%2Fdoc.pdf"),
                Uri.parse("content://$authority/handoff/${entry.token}/sub%5Cdoc.pdf"),
                Uri.parse("content://$authority/other/${entry.token}/doc.pdf"),
                Uri.parse("content://$authority/handoff/short-token/doc.pdf"),
                Uri.parse("content://${app.packageName}.fileprovider/handoff/${entry.token}/doc.pdf"),
            )
        for (bad in badUris) {
            assertThrows<SecurityException>("openFile must reject $bad") { provider.openFile(bad, "r") }
            assertThrows<SecurityException>("query must reject $bad") { provider.query(bad, null, null, null, null) }
            assertThrows<SecurityException>("getType must reject $bad") { provider.getType(bad) }
        }
        for (mode in listOf("w", "rw", "wa", "rwt", "")) {
            assertThrows<SecurityException>("openFile must reject mode '$mode'") { provider.openFile(entry.uri, mode) }
        }
        assertThrows<UnsupportedOperationException> { provider.insert(entry.uri, ContentValues()) }
        assertThrows<UnsupportedOperationException> { provider.update(entry.uri, ContentValues(), null, null) }
        assertThrows<UnsupportedOperationException> { provider.delete(entry.uri, null, null) }
    }

    /** Verifies account DBs, encrypted media, and symlink escapes cannot be registered or opened. */
    @Test
    fun accountDbMediaAndSymlinkEscapesCannotBeRegisteredOrOpened() {
        val dbFile =
            File(accountsRoot, "acct1/account.sqlite").apply {
                parentFile?.mkdirs()
                writeText("secret-db")
            }
        val mediaFile =
            File(accountsRoot, "acct1/media/blob.enc").apply {
                parentFile?.mkdirs()
                writeText("encrypted-media")
            }
        val outside = File(app.cacheDir, "outside.txt").apply { writeText("outside") }
        val leaseDir = File(accountsRoot, "acct1/handoff/$LEASE_A").apply { mkdirs() }
        val symlinkFile = File(leaseDir, "link.txt")
        Files.createSymbolicLink(symlinkFile.toPath(), outside.toPath())

        assertThrows<SecurityException> {
            registerHandoff(dbFile, "account.sqlite", textVerification("account.sqlite"))
        }
        assertThrows<SecurityException> {
            registerHandoff(mediaFile, "blob.enc", textVerification("blob.enc"))
        }
        assertThrows<java.io.IOException> {
            registerHandoff(symlinkFile, "link.txt", textVerification("link.txt"))
        }

        // If a previously valid file is swapped for a symlink after registration, provider access fails closed.
        val valid = createConfinedHandoffFile("acct1", LEASE_B, "swap.txt", "ok".encodeToByteArray())
        val entry = registerHandoff(valid, "swap.txt", textVerification("swap.txt"))
        assertTrue(valid.delete())
        Files.createSymbolicLink(valid.toPath(), outside.toPath())
        assertThrows<SecurityException> { provider.openFile(entry.uri, "r") }
    }

    /** Verifies consecutive dots in verified filenames sanitize cleanly without tripping URI traversal rejection. */
    @Test
    fun consecutiveDotsInDisplayNameSanitizeAndServeCleanly() {
        val pdfBytes = "%PDF-1.7 dots".encodeToByteArray()
        val pdfFile = createConfinedHandoffFile("acct1", LEASE_A, "notes..v2.pdf", pdfBytes)
        val pdfEntry = registerHandoff(pdfFile, "notes..v2.pdf", pdfVerification("notes..v2.pdf"))
        assertEquals("notes.v2.pdf", pdfEntry.displayName)
        assertFalse("registered URI must never contain '..'", ".." in pdfEntry.uri.toString())
        assertEquals("application/pdf", provider.getType(pdfEntry.uri))
        provider.query(pdfEntry.uri, null, null, null, null)!!.use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("notes.v2.pdf", cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
        }
        provider.openFile(pdfEntry.uri, "r").use { pfd ->
            val read =
                android.os.ParcelFileDescriptor
                    .AutoCloseInputStream(pfd)
                    .use { it.readBytes() }
            assertArrayEquals(pdfBytes, read)
        }

        val txtFile = createConfinedHandoffFile("acct1", LEASE_B, "a...b.txt", "abc".encodeToByteArray())
        val txtEntry = registerHandoff(txtFile, "a...b.txt", textVerification("a...b.txt"))
        assertEquals("a.b.txt", txtEntry.displayName)
        assertEquals("text/plain", provider.getType(txtEntry.uri))
        assertEquals("attachment", safeHandoffDisplayName(". ."))
        assertEquals("attachment", safeHandoffDisplayName(".. .."))
    }

    /** Verifies symlinked ancestor directories fail closed at both registration and provider open time. */
    @Test
    fun symlinkedAncestorDirectoriesAreRejectedAtRegistrationAndOpen() {
        val realFile = createConfinedHandoffFile("acct1", LEASE_A, "secret.pdf", "secret".encodeToByteArray())
        val symlinkAccount = File(accountsRoot, "acct2")
        Files.createSymbolicLink(symlinkAccount.toPath(), File(accountsRoot, "acct1").toPath())
        val viaSymlinkAccount = File(accountsRoot, "acct2/handoff/$LEASE_A/secret.pdf")
        assertThrows<SecurityException> {
            registerHandoff(viaSymlinkAccount, "secret.pdf", pdfVerification("secret.pdf"))
        }

        val acct3HandoffDir = File(accountsRoot, "acct3/handoff").apply { mkdirs() }
        val symlinkLeaseDir = File(acct3HandoffDir, LEASE_B)
        Files.createSymbolicLink(symlinkLeaseDir.toPath(), realFile.parentFile!!.toPath())
        val viaSymlinkLease = File(symlinkLeaseDir, "secret.pdf")
        assertThrows<SecurityException> {
            registerHandoff(viaSymlinkLease, "secret.pdf", pdfVerification("secret.pdf"))
        }

        // Dot-segment paths (such as alias/../file) must be rejected before normalization.
        val dotSegmentTarget = File(realFile.parentFile!!, "sub/../secret.pdf")
        assertThrows<SecurityException> {
            registerHandoff(dotSegmentTarget, "secret.pdf", pdfVerification("secret.pdf"))
        }

        // Swapping an already-registered lease parent directory to a symlink must also fail closed on open.
        val liveFile = createConfinedHandoffFile("acct4", LEASE_B, "secret.pdf", "live".encodeToByteArray())
        val liveEntry = registerHandoff(liveFile, "secret.pdf", pdfVerification("secret.pdf"))
        val liveLeaseDir = liveFile.parentFile!!
        assertTrue(liveLeaseDir.deleteRecursively())
        Files.createSymbolicLink(liveLeaseDir.toPath(), realFile.parentFile!!.toPath())
        assertThrows<SecurityException> { provider.openFile(liveEntry.uri, "r") }
    }

    /** Verifies every provider operation notifies [PushWakeRecoveryStart]. */
    @Test
    fun everyProviderEntryPointReportsPushWakeRecoveryStart() {
        val file = createConfinedHandoffFile("acct1", LEASE_A, "doc.pdf", "pdf".encodeToByteArray())
        val entry = registerHandoff(file, "doc.pdf", pdfVerification("doc.pdf"))
        val requests =
            mapOf<String, () -> Unit>(
                "query" to { provider.query(entry.uri, null, null, null, null)?.close() },
                "getType" to { provider.getType(entry.uri) },
                "getTypeAnonymous" to { provider.getTypeAnonymous(entry.uri) },
                "getStreamTypes" to { provider.getStreamTypes(entry.uri, "*/*") },
                "openFile" to { provider.openFile(entry.uri, "r").close() },
                "openAssetFile" to { provider.openAssetFile(entry.uri, "r").close() },
                "openTypedAssetFile" to { provider.openTypedAssetFile(entry.uri, "*/*", null).close() },
                "canonicalize" to { provider.canonicalize(entry.uri) },
                "uncanonicalize" to { provider.uncanonicalize(entry.uri) },
                "insert" to { provider.insert(entry.uri, ContentValues()) },
                "update" to { provider.update(entry.uri, ContentValues(), null, null) },
                "delete" to { provider.delete(entry.uri, null, null) },
            )
        requests.forEach { (name, action) ->
            var checks = 0
            val start = PushWakeRecoveryStart { checks++ }
            start.attach(app)
            runCatching(action)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            start.detachFrom(app)
            assertEquals("provider entry '$name' must report to PushWakeRecoveryStart", 1, checks)
        }
    }

    /** Writes a test file under `<accountsRoot>/<accountDir>/handoff/<lease>/<fileName>`. */
    private fun createConfinedHandoffFile(
        accountDir: String,
        lease: String,
        fileName: String,
        bytes: ByteArray,
    ): File =
        File(accountsRoot, "$accountDir/handoff/$lease/$fileName").apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }

    /** Registers [file] in the shared handoff registry beneath [accountsRoot]. */
    private fun registerHandoff(
        file: File,
        displayName: String,
        verification: AttachmentVerificationFfi,
    ): RegisteredAttachmentHandoff =
        AttachmentHandoffRegistry.shared.register(
            HandoffRegistrationRequest(
                authority = authority,
                leaseId = LEASE_A,
                accountRef = "alice",
                file = file,
                displayName = displayName,
                verifiedMime = verification.verifiedMime,
                declaredMediaType = verification.verifiedMime,
                byteCount = file.length(),
                verification = verification,
                allowedRoot = accountsRoot,
            ),
        )

    /** Asserts that [block] throws an exception of type [T]. */
    private inline fun <reified T : Throwable> assertThrows(
        message: String = "expected ${T::class.java.simpleName}",
        block: () -> Unit,
    ) {
        try {
            block()
            fail(message)
        } catch (error: Throwable) {
            assertTrue("$message, got $error", error is T)
        }
    }

    private companion object {
        const val LEASE_A = "0123456789abcdef0123456789abcdef"
        const val LEASE_B = "fedcba9876543210fedcba9876543210"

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
