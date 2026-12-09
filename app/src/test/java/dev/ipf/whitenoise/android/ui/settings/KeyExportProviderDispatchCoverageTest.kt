package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * Invariant gate for #3717: a key export never opens, writes, flushes or closes the picked document on the main
 * thread, because a slow or remote document provider would freeze the app while it holds secret material.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeyExportProviderDispatchCoverageTest {
    /** Open, write, flush and close all run on the IO dispatcher; the caller only receives the result. */
    @Test fun providerWorkRunsOnlyOnTheIoDispatcher() =
        runTest {
            val io = QueueDispatcher()
            val events = mutableListOf<String>()
            val output =
                object : ByteArrayOutputStream() {
                    override fun write(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ) {
                        events += "write:${io.running}"
                        super.write(b, off, len)
                    }

                    override fun flush() {
                        events += "flush:${io.running}"
                    }

                    override fun close() {
                        events += "close:${io.running}"
                    }
                }
            val saved =
                async {
                    writeKeyExport(CONTENT, io) {
                        events += "open:${io.running}"
                        output
                    }
                }
            runCurrent()
            assertTrue("the provider must not be touched before IO runs", events.isEmpty())
            io.drain()
            assertTrue(saved.await())
            assertEquals(CONTENT, output.toString(Charsets.UTF_8.name()))
            val calls = events.map { it.substringBefore(':') }
            // bufferedWriter().use flushes the document before closing it; the flush must stay on IO as well.
            assertTrue(
                "open, write, flush and close must all be recorded: $events",
                calls.containsAll(listOf("open", "write", "flush", "close")),
            )
            assertTrue("every provider call runs on IO: $events", events.all { it.endsWith(":true") })
        }

    /** A provider that cannot open or accept the document reports failure instead of throwing to the screen. */
    @Test fun providerFailureReturnsFalse() =
        runTest {
            assertFalse(writeKeyExport(CONTENT) { null })
            assertFalse(writeKeyExport(CONTENT) { throw IOException("Synthetic provider refusal") })
            assertFalse(
                writeKeyExport(CONTENT) {
                    object : OutputStream() {
                        override fun write(b: Int): Unit = throw IOException("Synthetic provider write failure")
                    }
                },
            )
        }

    /** A save cancelled before it reaches IO, as on stop, sign-out, wipe or dispose, never opens the provider. */
    @Test fun cancelledSaveNeverOpensTheProvider() =
        runTest {
            val opens = AtomicInteger()
            val saved =
                async {
                    cancel()
                    writeKeyExport(CONTENT) { ByteArrayOutputStream().also { opens.incrementAndGet() } }
                }
            assertTrue(runCatching { saved.await() }.exceptionOrNull() is CancellationException)
            assertEquals(0, opens.get())
        }

    /** Holds dispatched work until [drain], recording whether a block is running on it. */
    private class QueueDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        var running = false
            private set

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queue += block
        }

        fun drain() {
            running = true
            while (queue.isNotEmpty()) queue.removeFirst().run()
            running = false
        }
    }

    /** The returned-URI callback hands the provider only to [writeKeyExport] through the cancellable save operation. */
    @Test fun pickerCallbackReachesTheProviderOnlyThroughTheOffMainWriter() {
        val screen = appModuleSource(FILE_EXPORT)
        val launcher =
            screen.kotlinBlockFrom(
                openDelimiter = screen.indexOf("val exportLauncher"),
                description = "export launcher callback",
                searchForOpening = true,
            )
        val save = screen.functionBody("saveExport")
        val parts = ACCOUNT_KEYS_PARTS.joinToString("\n") { appModuleSource(it) }
        assertFalse("the picker callback opens the provider itself", "contentResolver" in launcher)
        assertTrue("the picker callback retains the destination", "state.destination = uri" in launcher)
        assertTrue("saveExport must run through the save operation", "state.saveOperation.start(" in save)
        assertTrue("saveExport must write through writeKeyExport", "writeKeyExport(" in save)
        assertEquals(
            "only writeKeyExport may receive the provider stream",
            1,
            Regex("""\.openOutputStream\(""").findAll(parts).count(),
        )
        assertTrue(
            "stop and dispose must cancel a queued save",
            "saveOperation.cancel()" in screen.functionBody("cancelSave"),
        )
        val writer = appModuleSource(WRITER)
        assertTrue(
            "the writer must leave the caller's thread for IO",
            "ioDispatcher: CoroutineDispatcher = Dispatchers.IO" in writer && "withContext(ioDispatcher)" in writer,
        )
    }

    private companion object {
        const val ACCOUNT_KEYS = "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysScreen.kt"
        const val FILE_EXPORT = "src/main/java/dev/ipf/whitenoise/android/ui/settings/KeyFileExport.kt"
        const val WRITER = "src/main/java/dev/ipf/whitenoise/android/ui/settings/KeyExportWrite.kt"
        const val CONTENT = "synthetic-private-key-for-test"

        /** The screen and the files split out of it, so the single-stream count still covers all of them. */
        val ACCOUNT_KEYS_PARTS =
            listOf(
                ACCOUNT_KEYS,
                FILE_EXPORT,
                "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysDialogs.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountWipeAndSignOut.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountWipeProgressSheets.kt",
            )
    }
}
