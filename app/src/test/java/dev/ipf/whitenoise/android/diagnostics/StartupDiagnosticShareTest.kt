package dev.ipf.whitenoise.android.diagnostics

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Shares host memory without requiring a native handle, with bounded explicit read grants. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartupDiagnosticShareTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** A recipient receives exactly the selected text file; previous copies remain immutable. */
    @Test fun exportContainsOnlyTheRequestedSnapshotAndKeepsThreeCopies() {
        val first = "schema=whitenoise-startup-v1\nstage=NATIVE_CONSTRUCT"
        val intent = createStartupDiagnosticShareIntent(context, first)
        val uri = requireNotNull(intent.clipData).getItemAt(0).uri
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(
            first,
            context.contentResolver
                .openInputStream(uri)!!
                .bufferedReader()
                .use { it.readText() },
        )
        repeat(4) { createStartupDiagnosticShareIntent(context, "snapshot=$it") }
        val files = File(context.cacheDir, "startup_diagnostics").listFiles().orEmpty()
        assertEquals(3, files.count { it.name.startsWith("startup-") })
    }

    /** Oversized data is rejected before creating an export artifact. */
    @Test fun exportRejectsOversizedUtf8Report() {
        val failure = runCatching { createStartupDiagnosticShareIntent(context, "é".repeat(MAX_STARTUP_REPORT_BYTES)) }
        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    /** A substituted cache directory cannot redirect the writer or the share grant. */
    @Test fun exportRejectsSymlinkedDirectory() {
        val directory = File(context.cacheDir, "startup_diagnostics")
        directory.deleteRecursively()
        val external = Files.createTempDirectory("startup-unrelated-").toFile()
        try {
            Files.createSymbolicLink(directory.toPath(), external.toPath())
            assertTrue(runCatching { createStartupDiagnosticShareIntent(context, "safe") }.isFailure)
            assertTrue(external.listFiles().orEmpty().isEmpty())
        } finally {
            Files.deleteIfExists(directory.toPath())
            external.deleteRecursively()
        }
    }

    /** Real recorder capture defers AppRevision loading into the bounded IO exporter during share. */
    @Test fun shareDefersAppRevisionIntoBoundedIoExportAndIncludesRecordedStages() =
        withStartupShareHarness("startup-share-io") { dir, exporter ->
            val callerThread = Thread.currentThread().name.substringBefore(" @")
            val revisionThreads = mutableListOf<String>()
            val capture =
                StartupDiagnosticCapture(
                    headerPrefix = "White Noise startup diagnostics\n",
                    headerSuffix = "mdk_sha=deadbeef\n",
                    fileStore = StartupDiagnosticFileStore(dir),
                    appRevision = {
                        synchronized(revisionThreads) { revisionThreads += Thread.currentThread().name }
                        "rev1234"
                    },
                    clock = { 42L },
                )
            capture.beginAttempt()
            capture.measure(StartupDiagnosticStage.NATIVE_CONSTRUCT) { Unit }
            val deferredBeforeExport = capture.snapshot()
            synchronized(revisionThreads) {
                assertTrue(revisionThreads.none { it.startsWith(callerThread) })
            }

            val launched = AtomicReference<Intent>()
            val hostContext =
                object : ContextWrapper(context) {
                    override fun startActivity(intent: Intent) {
                        launched.set(intent)
                    }
                }
            shareStartupDiagnostics(
                context = hostContext,
                captureSnapshot = { deferredBeforeExport },
                nativeSnapshot = { null },
                exporter = exporter,
            ) { true }

            synchronized(revisionThreads) {
                assertTrue(revisionThreads.any { it.startsWith("startup-share-io") })
                assertTrue(revisionThreads.none { it.startsWith(callerThread) })
            }
            val target = requireNotNull(launched.get()).getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            val uri = requireNotNull(requireNotNull(target).clipData).getItemAt(0).uri
            val exported =
                context.contentResolver
                    .openInputStream(uri)!!
                    .bufferedReader()
                    .use { it.readText() }
            assertTrue(exported.contains("app_sha=rev1234"))
            assertTrue(exported.contains("NATIVE_CONSTRUCT"))
            capture.clear()
        }

    /** A failing AppRevision read during share routes through normal export failure handling without throwing. */
    @Test fun shareHandlesAppRevisionFailureThroughNormalExportFailurePath() =
        withStartupShareHarness("startup-share-fail-io") { dir, exporter ->
            val launchedCount = AtomicInteger(0)
            val capture =
                StartupDiagnosticCapture(
                    headerPrefix = "White Noise startup diagnostics\n",
                    headerSuffix = "mdk_sha=deadbeef\n",
                    fileStore = StartupDiagnosticFileStore(dir),
                    appRevision = { error("simulated apk resource failure") },
                    clock = { 10L },
                )
            capture.beginAttempt()
            val hostContext =
                object : ContextWrapper(context) {
                    override fun startActivity(intent: Intent) {
                        launchedCount.incrementAndGet()
                    }
                }
            shareStartupDiagnostics(
                context = hostContext,
                captureSnapshot = { capture.snapshot() },
                nativeSnapshot = { null },
                exporter = exporter,
            ) { true }

            assertEquals(0, launchedCount.get())
            assertEquals(
                context.getString(R.string.startup_diagnostics_share_failed),
                ShadowToast.getTextOfLatestToast(),
            )
            capture.clear()
        }

    /** Runs [block] with an isolated temp directory and single-threaded IO export coordinator. */
    private fun withStartupShareHarness(
        threadName: String,
        block: suspend (File, StartupDiagnosticExportCoordinator) -> Unit,
    ) = runBlocking {
        val dir = Files.createTempDirectory("$threadName-").toFile()
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, threadName) }
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        try {
            block(dir, StartupDiagnosticExportCoordinator(ioScope))
        } finally {
            ioScope.cancel()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
