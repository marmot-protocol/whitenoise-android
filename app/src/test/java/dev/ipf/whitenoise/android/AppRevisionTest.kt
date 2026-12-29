package dev.ipf.whitenoise.android

import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnosticEmitter
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.StartupDiagnosticFileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AppRevisionTest {
    /** The packaged META-INF resource text matches the runtime values exposed by [AppRevision]. */
    @Test
    fun packagedResourcePopulatesAppRevisionProperties() {
        val stream = AppRevision::class.java.classLoader?.getResourceAsStream(AppRevision.RESOURCE_PATH)
        assertNotNull("Expected ${AppRevision.RESOURCE_PATH} on unit-test classpath", stream)
        val raw =
            stream!!.use { input ->
                input
                    .readBytes()
                    .toString(StandardCharsets.UTF_8)
                    .lineSequence()
                    .filter { it.contains('=') }
                    .associate { line -> line.substringBefore('=') to line.substringAfter('=') }
            }
        val expectedShort = raw["short_sha"]?.takeIf { it.isNotEmpty() } ?: "local"
        assertEquals(expectedShort, AppRevision.SHORT_SHA)
        assertEquals(raw["full_sha"].orEmpty(), AppRevision.FULL_SHA)
        assertEquals(raw["source_pr"].orEmpty(), AppRevision.SOURCE_PR)
    }

    /** Parsing reads explicit SHA and PR metadata and falls back safely when absent. */
    @Test
    fun parsesExplicitMetadataAndAppliesDefaults() {
        val encoded =
            "short_sha=1234567\nfull_sha=1234567890abcdef1234567890abcdef12345678\nsource_pr=6518\n"
                .toByteArray(StandardCharsets.UTF_8)
        val parsed = AppRevision.loadFromStream(ByteArrayInputStream(encoded))
        assertEquals("1234567", AppRevision.shortShaFrom(parsed))
        assertEquals("1234567890abcdef1234567890abcdef12345678", AppRevision.fullShaFrom(parsed))
        assertEquals("6518", AppRevision.sourcePrFrom(parsed))

        val empty = Properties()
        assertEquals("local", AppRevision.shortShaFrom(empty))
        assertEquals("", AppRevision.fullShaFrom(empty))
        assertEquals("", AppRevision.sourcePrFrom(empty))
    }

    /** Inactive performance diagnostics never resolve app revision on startup; active sessions still log it. */
    @Test
    fun performanceEmitterDefersAppRevisionUntilEmission() {
        val calls = AtomicInteger(0)
        val lines = mutableListOf<String>()
        val disabled =
            PerformanceDiagnosticEmitter(
                available = false,
                appRevisionProvider = {
                    calls.incrementAndGet()
                    "abc1234"
                },
                mdkRevision = "def5678",
                nowMs = { 0L },
                sink = lines::add,
            )
        disabled.status()
        disabled.start()
        assertEquals(0, calls.get())

        val enabled =
            PerformanceDiagnosticEmitter(
                available = true,
                appRevisionProvider = {
                    calls.incrementAndGet()
                    "abc1234"
                },
                mdkRevision = "def5678",
                nowMs = { 10L },
                sink = lines::add,
            )
        assertEquals(0, calls.get())
        enabled.start()
        val trace = enabled.begin(PerformanceOperation.APP_START)
        assertNotNull(trace)
        enabled.record(trace!!, PerformancePhase.FFI_RETURN, elapsedMs = 20L, durationMs = 20L)
        assertEquals(1, calls.get())
        assertTrue(lines.single().contains("app_rev=abc1234"))
    }

    /** Startup diagnostic file store evaluates its header/body provider off the calling thread. */
    @Test
    fun startupFileStoreDefersHeaderBuildOffCallingThread() {
        val dir = Files.createTempDirectory("startup-diag-test").toFile()
        try {
            val store = StartupDiagnosticFileStore(dir)
            val latch = CountDownLatch(1)
            val workerThread = AtomicReference<String>()
            store.offer {
                workerThread.set(Thread.currentThread().name)
                latch.countDown()
                "White Noise startup diagnostics\napp_sha=${AppRevision.SHORT_SHA}\n"
            }
            assertTrue("Expected background writer to execute", latch.await(5, TimeUnit.SECONDS))
            assertEquals("WNStartup-file", workerThread.get())
            val latest = File(dir, "latest.txt")
            val expectedLine = "app_sha=${AppRevision.SHORT_SHA}"
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var persisted = ""
            while (System.nanoTime() < deadline) {
                if (latest.isFile) {
                    persisted = latest.readText()
                    if (persisted.contains(expectedLine)) break
                }
                Thread.sleep(10)
            }
            assertTrue(
                "Expected latest.txt to contain $expectedLine, got: $persisted",
                persisted.contains(expectedLine),
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
