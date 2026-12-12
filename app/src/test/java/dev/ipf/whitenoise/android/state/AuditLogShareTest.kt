package dev.ipf.whitenoise.android.state

import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AuditLogFileFfi
import dev.ipf.whitenoise.android.audio.DictationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.share.TrustedShareSource
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
class AuditLogShareTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun selectedAuditExportPreservesRawBytesAndIncludesOnlySelectedFiles() {
        val cache = temporaryFolder.newFolder()
        val source = temporaryFolder.newFolder()
        val first = writeFile(source, "audit-first-v5.jsonl", "{\"seq\":1}\n")
        val second = writeFile(source, "audit-second-v5.jsonl", "{\"seq\":2}\n")
        writeFile(source, "audit-unselected-v5.jsonl", "{\"seq\":3}\n")
        val raw = prepareSelectedAuditLogExport(cache, source, listOf(first.path))
        assertEquals(first.name, raw.name)
        assertEquals(AUDIT_LOG_JSONL_MIME_TYPE, auditLogExportMimeType(raw))
        assertArrayEquals(first.readBytes(), raw.readBytes())
        val zip = prepareSelectedAuditLogExport(cache, source, listOf(first.path, second.path))
        assertEquals(AUDIT_LOG_ARCHIVE_MIME_TYPE, auditLogExportMimeType(zip))
        assertEquals(mapOf(first.name to first.readText(), second.name to second.readText()), zip.entries())
    }

    @Test
    fun selectedAuditExportRejectsAnIncompleteFileWithoutStagingAPartialZip() {
        val cache = temporaryFolder.newFolder()
        val source = temporaryFolder.newFolder()
        val complete = writeFile(source, "audit-complete-v5.jsonl", "{\"seq\":1}\n")
        val partial = writeFile(source, "audit-partial-v5.jsonl", "{\"seq\":")
        assertThrows(IOException::class.java) {
            prepareSelectedAuditLogExport(cache, source, listOf(complete.path, partial.path))
        }
        assertTrue(File(cache, AUDIT_LOG_SHARE_DIRECTORY).listFiles().orEmpty().isEmpty())
    }

    @Test
    fun auditPickerOrdersNonemptyForensicsFilesAndExcludesKeyRevealRecords() {
        val older = AuditLogFileFfi("profile", "/older", "audit-older-v5.jsonl", 1uL, 10uL)
        val newer = older.copy(path = "/newer", fileName = "audit-newer-v5.jsonl", modifiedAtMs = 20uL)
        val empty = older.copy(path = "/empty", sizeBytes = 0uL)
        val keyReveal = older.copy(path = "/keys", fileName = "audit-key-reveal.jsonl")
        assertEquals(listOf(newer, older), auditLogExportCandidates(listOf(older, empty, keyReveal, newer)))
    }

    @Test
    fun retainedDiagnosticExportAndClearWorkWithoutNativeLogs() =
        withDiagnostics {
            assertNull(prepareAuditAndDictationLogArchive(context, emptyList()))
            val performance = "schema=2 op=app_start phase=accepted\n".toByteArray()
            val perfOnly = requireNotNull(prepareAuditAndDictationLogArchive(context, emptyList(), performance))
            assertEquals(performance.decodeToString(), perfOnly.entries()["performance-session.log"])
            DictationDiagnostics.setEnabled(true)
            DictationDiagnostics.record("event=session_started session=4")
            val archive = requireNotNull(prepareAuditAndDictationLogArchive(context, emptyList()))
            ZipFile(archive).use { zip -> assertTrue(zip.getEntry("dictation-current.jsonl") != null) }
            assertTrue(clearAuditAndDictationLogShares(context.cacheDir))
            assertNull(prepareAuditAndDictationLogArchive(context, emptyList()))
        }

    @Test
    fun explicitNativeOnlySnapshotIsIncludedOnceWithoutBecomingRetainedCapture() =
        withDiagnostics {
            DictationDiagnostics.setEnabled(false)
            val native = "native_performance schema=1 scope=process_cumulative\n".toByteArray()
            val archive =
                requireNotNull(
                    prepareAuditAndDictationLogArchive(
                        context,
                        emptyList(),
                        performanceLogBytes = null,
                        nativePerformanceLogBytes = native,
                    ),
                )
            val entries = archive.entries()
            assertEquals(native.decodeToString(), entries["native-performance-snapshot.txt"])
            assertEquals(setOf("dictation-manifest.json", "native-performance-snapshot.txt"), entries.keys)
            assertFalse(JSONObject(entries.getValue("dictation-manifest.json")).getBoolean("collection_enabled"))
            clearAuditAndDictationLogShares(context.cacheDir)
            assertNull(prepareAuditAndDictationLogArchive(context, emptyList(), performanceLogBytes = null))
        }

    @Test
    fun invalidRetainedFileStillExportsItsRecoveryManifest() =
        withDiagnostics {
            val directory = File(context.noBackupFilesDir, "dictation-diagnostics")
            File(directory, "dictation-current.jsonl").writeText("PRIVATE_PARTIAL")
            val archive = requireNotNull(prepareAuditAndDictationLogArchive(context, emptyList()))
            val entries = archive.entries()
            assertEquals(setOf("dictation-manifest.json"), entries.keys)
            assertFalse(entries.values.any { it.contains("PRIVATE") })
            assertEquals(1L, JSONObject(entries.values.single()).getLong("invalid_files_in_process"))
            assertTrue(clearAuditAndDictationLogShares(context.cacheDir))
            assertNull(prepareAuditAndDictationLogArchive(context, emptyList()))
        }

    @Test
    fun exportContainsRetainedDictationEvenWithoutNativeAuditFiles() {
        val archive =
            prepareAuditLogArchive(
                temporaryFolder.newFolder("dictation-cache"),
                File(temporaryFolder.root, "absent-engine"),
                emptyList(),
                mapOf("dictation-current.jsonl" to "{\"event\":\"session_started\"}\n".toByteArray()),
            )
        assertEquals(setOf("dictation-current.jsonl"), archive.entries().keys)
        assertTrue(archive.entries().getValue("dictation-current.jsonl").contains("session_started"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun supplementalExportRejectsUnknownEntryNames() {
        prepareAuditLogArchive(
            temporaryFolder.newFolder("bad-supplement-cache"),
            temporaryFolder.root,
            emptyList(),
            mapOf("../private.txt" to "PRIVATE".toByteArray()),
        )
    }

    @Test
    fun prepareAuditLogArchiveWritesEveryConfinedLogIntoOneArchive() {
        val first = temporaryFolder.newFile("audit.jsonl").apply { writeText("one") }
        val second = temporaryFolder.newFile("audit-b.jsonl").apply { writeText("two") }
        val cache = temporaryFolder.newFolder("cache")
        val archive =
            prepareAuditLogArchive(cache, temporaryFolder.root, listOf(first.absolutePath, second.absolutePath))
        assertEquals(AUDIT_LOG_ARCHIVE_NAME, archive.name)
        assertEquals(File(cache, "audit_logs"), archive.parentFile?.parentFile)
        assertEquals(mapOf("audit.jsonl" to "one", "audit-b.jsonl" to "two"), archive.entries())
    }

    @Test
    fun prepareAuditLogArchiveIncludesPerformanceSessionWithAndWithoutAuditFiles() {
        val audit = temporaryFolder.newFile("audit.jsonl").apply { writeText("audit") }
        val cache = temporaryFolder.newFolder("performance-cache")
        val performance = "schema=2 op=app_start phase=accepted\n".toByteArray()
        val combined =
            prepareAuditLogArchive(
                cache,
                temporaryFolder.root,
                listOf(audit.absolutePath),
                supplementalEntries = mapOf("dictation-current.jsonl" to "dictation".toByteArray()),
                performanceLogBytes = performance,
            )
        assertEquals(
            mapOf(
                "performance-session.log" to performance.decodeToString(),
                "audit.jsonl" to "audit",
                "dictation-current.jsonl" to "dictation",
            ),
            combined.entries(),
        )
        val onlyPerformance =
            prepareAuditLogArchive(cache, temporaryFolder.root, emptyList(), performanceLogBytes = performance)
        assertEquals(mapOf("performance-session.log" to performance.decodeToString()), onlyPerformance.entries())
    }

    @Test
    fun prepareAuditLogArchiveAcceptsTheConfiguredRootThroughItsFilesystemAlias() {
        val realRoot = temporaryFolder.newFolder("real-allowed")
        val source = writeFile(realRoot, "audit.jsonl", "entry")
        val rootAlias = File(temporaryFolder.root, "allowed-alias")
        Files.createSymbolicLink(rootAlias.toPath(), realRoot.toPath())
        val archive =
            prepareAuditLogArchive(
                temporaryFolder.newFolder("alias-cache"),
                rootAlias,
                listOf(File(rootAlias, source.name).absolutePath),
            )
        assertEquals(mapOf("audit.jsonl" to "entry"), archive.entries())
    }

    @Test
    fun prepareAuditLogArchiveFailsClosedInsteadOfWritingAPartialArchive() {
        val allowed = temporaryFolder.newFolder("allowed")
        val good = writeFile(allowed, "audit.jsonl", "kept")
        val outside = temporaryFolder.newFolder("outside")
        val secret = writeFile(outside, "secret.jsonl", "secret")
        val fileLink = File(allowed, "link.jsonl").also { Files.createSymbolicLink(it.toPath(), good.toPath()) }
        val linkedDir = File(allowed, "linked").also { Files.createSymbolicLink(it.toPath(), outside.toPath()) }
        val rejected =
            listOf(
                fileLink.absolutePath,
                File(allowed, "missing.jsonl").absolutePath,
                secret.absolutePath,
                File(linkedDir, secret.name).absolutePath,
            )
        rejected.forEachIndexed { index, unsafe ->
            val cache = temporaryFolder.newFolder("cache-$index")
            val shared = prepareAuditLogArchive(cache, allowed, listOf(good.absolutePath))
            val failure =
                runCatching { prepareAuditLogArchive(cache, allowed, listOf(good.absolutePath, unsafe)) }
                    .exceptionOrNull()
            assertTrue("$unsafe must abort the export", failure != null)
            assertTrue("$unsafe must not destroy an archive already handed out", shared.exists())
            assertEquals(
                "$unsafe must leave no session of its own",
                listOf(shared.parentFile!!.name),
                File(cache, "audit_logs").listFiles().orEmpty().map { it.name },
            )
        }
    }

    @Test
    fun prepareAuditLogArchiveUsesDistinctSafeEntryNamesAndClearsPriorExports() {
        val firstDir = temporaryFolder.newFolder("first")
        val secondDir = temporaryFolder.newFolder("second")
        val first = writeFile(firstDir, "../first/audit.jsonl", "one")
        val second = writeFile(secondDir, "audit.jsonl", "two")
        val cache = temporaryFolder.newFolder("cache")
        val stale = writeFile(cache, "audit_logs/stale-secret.jsonl", "stale")
        val archive =
            prepareAuditLogArchive(cache, temporaryFolder.root, listOf(first.absolutePath, second.absolutePath))
        assertEquals(mapOf("audit.jsonl" to "one", "audit-2.jsonl" to "two"), archive.entries())
        archive.entries().keys.forEach { entry ->
            assertFalse(entry.contains('/'))
            assertFalse(entry.contains('\\'))
            assertFalse(entry.contains(".."))
        }
        assertFalse(stale.exists())
        val firstSession = archive.parentFile!!.name
        val next = prepareAuditLogArchive(cache, temporaryFolder.root, listOf(first.absolutePath))
        assertNotEquals(firstSession, next.parentFile!!.name)
    }

    @Test
    fun prepareAuditLogArchiveKeepsThePreviousSessionAndPrunesOlderOnes() {
        val source = temporaryFolder.newFile("audit.jsonl").apply { writeText("body") }
        val cache = temporaryFolder.newFolder("cache")
        val paths = listOf(source.absolutePath)
        val first =
            prepareAuditLogArchive(cache, temporaryFolder.root, paths).also {
                it.parentFile!!.setLastModified(1_000L)
            }
        val second =
            prepareAuditLogArchive(cache, temporaryFolder.root, paths).also {
                it.parentFile!!.setLastModified(2_000L)
            }
        assertTrue("the just-shared archive must survive the next export", first.exists())
        assertTrue(second.exists())
        val third =
            prepareAuditLogArchive(cache, temporaryFolder.root, paths).also {
                it.parentFile!!.setLastModified(3_000L)
            }
        assertTrue(third.exists())
        assertTrue(second.exists())
        assertFalse("older sessions must not accumulate", first.exists())
        assertEquals(
            RETAINED_AUDIT_EXPORT_SESSIONS,
            File(cache, "audit_logs").listFiles().orEmpty().count { it.isDirectory },
        )
    }

    @Test
    fun prepareAuditLogArchiveNamesAnEntryEvenWhenTheSourceNameIsUnusable() {
        val source = temporaryFolder.newFile("...").apply { writeText("body") }
        val cache = temporaryFolder.newFolder("cache")
        val archive = prepareAuditLogArchive(cache, temporaryFolder.root, listOf(source.absolutePath))
        assertEquals(mapOf("audit-log.jsonl" to "body"), archive.entries())
    }

    @Test
    fun clearPreparedAuditLogSharesRemovesEveryStagedSession() {
        val cache = temporaryFolder.newFolder("cache")
        val first = writeFile(cache, "audit_logs/session-a/one.zip", "one")
        writeFile(cache, "audit_logs/session-b/two.zip", "two")
        assertTrue(clearPreparedAuditLogShares(cache))
        assertFalse(first.exists())
        assertFalse(File(cache, "audit_logs").exists())
        assertFalse(clearPreparedAuditLogShares(cache))
    }

    @Test
    fun auditLogShareIntentPublishesOneReadOnlySensitiveArchive() {
        val archive = writeFile(context.cacheDir, "audit_logs/session/$AUDIT_LOG_ARCHIVE_NAME", "zip")
        val send = auditLogShareIntent(context, archive)
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals(AUDIT_LOG_ARCHIVE_MIME_TYPE, send.type)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, send.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertTrue(send.getBooleanExtra(ClipDescription.EXTRA_IS_SENSITIVE, false))
        assertTrue(
            send.clipData!!
                .description.extras!!
                .getBoolean(ClipDescription.EXTRA_IS_SENSITIVE),
        )
        assertEquals(1, send.clipData!!.itemCount)
        assertNull(send.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))
        val uri = send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("content", uri.scheme)
        assertEquals("${context.packageName}.fileprovider", uri.authority)
        assertEquals(listOf("audit_logs", "session"), uri.pathSegments.take(2))
        val chooser = auditLogShareChooserIntent(context, archive, "Export")
        assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(1, chooser.clipData!!.itemCount)
    }

    @Test
    fun selfShareResolvesOnlyTheBoundUriOfARecordedArchive() {
        clearPreparedAuditLogShares(context.cacheDir)
        try {
            val archive = stagePerformanceOnlyArchive()
            assertNull("A recorded but unshared archive has no handle", resolveSent(archive, bind = false))
            val source = requireNotNull(resolveSent(archive))
            assertEquals(archive.length(), source.size)
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(archive.readBytes()), source.sha256)
            assertEquals(AUDIT_LOG_ARCHIVE_NAME, source.name)
            assertEquals(AUDIT_LOG_ARCHIVE_MIME_TYPE, source.mime)
            assertArrayEquals(archive.readBytes(), source.open().use { it.readBytes() })
            val handWritten = writeFile(context.cacheDir, "audit_logs/session/$AUDIT_LOG_ARCHIVE_NAME", "zip")
            assertNull("An archive the export never wrote is not trusted", resolveSent(handWritten))
        } finally {
            clearPreparedAuditLogShares(context.cacheDir)
        }
    }

    @Test
    fun clearPreparedAuditLogSharesRetiresSelfShareHandles() {
        val archive = stagePerformanceOnlyArchive()
        val uri = auditLogShareIntent(context, archive).getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        val bytes = archive.readBytes()
        assertTrue(clearPreparedAuditLogShares(context.cacheDir))
        archive.parentFile!!.mkdirs()
        archive.writeBytes(bytes)
        assertNull(stagedDiagnosticExportSource(context, uri))
        clearPreparedAuditLogShares(context.cacheDir)
    }

    private fun withDiagnostics(block: () -> Unit) {
        DictationDiagnostics.attach(context)
        try {
            PerformanceDiagnostics.stop()
            clearAuditAndDictationLogShares(context.cacheDir)
            block()
        } finally {
            DictationDiagnostics.setEnabled(false)
            clearAuditAndDictationLogShares(context.cacheDir)
        }
    }

    private fun writeFile(
        dir: File,
        relativePath: String,
        content: String,
    ): File =
        File(dir, relativePath).apply {
            parentFile?.mkdirs()
            writeText(content)
        }

    private fun stagePerformanceOnlyArchive(): File =
        prepareAuditLogArchive(context.cacheDir, context.filesDir, emptyList(), performanceLogBytes = "p".toByteArray())

    private fun resolveSent(
        archive: File,
        bind: Boolean = true,
    ): TrustedShareSource? {
        val uri =
            if (bind) {
                auditLogShareIntent(context, archive).getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
            } else {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", archive)
            }
        return stagedDiagnosticExportSource(context, uri)
    }

    private fun File.entries(): Map<String, String> =
        ZipFile(this).use { zip ->
            zip
                .entries()
                .asSequence()
                .associate { entry -> entry.name to zip.getInputStream(entry).bufferedReader().readText() }
        }
}
