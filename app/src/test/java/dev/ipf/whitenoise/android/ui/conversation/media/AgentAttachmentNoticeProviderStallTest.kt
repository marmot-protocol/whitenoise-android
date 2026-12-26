package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.conversation.STALL_AUTHORITY
import dev.ipf.whitenoise.android.ui.conversation.StallableEntry
import dev.ipf.whitenoise.android.ui.conversation.StallablePickProvider
import dev.ipf.whitenoise.android.ui.conversation.WAIT_SECONDS
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #6385: the agent notice's document checks run behind the provider watchdog, so a stalled provider cannot pin
 * them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentAttachmentNoticeProviderStallTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val release = CountDownLatch(1)
    private val file by lazy { File(context.cacheDir, "notes.txt").apply { writeText("plain notes") } }

    /** Registers the scripted provider. */
    @Before
    fun registerProvider() {
        Robolectric.setupContentProvider(StallablePickProvider::class.java, STALL_AUTHORITY)
    }

    /** Frees held provider calls and removes the test file. */
    @After
    fun releaseProvider() {
        release.countDown()
        StallablePickProvider.releaseAll()
        file.delete()
    }

    /** A provider that never answers the type lookup leaves its file unclassified once the idle limit passes. */
    @Test
    fun stalledTypeLookupGivesUpAtTheIdleLimit() =
        runBlocking {
            StallablePickProvider.entries["notes.txt"] =
                StallableEntry(file, "text/plain", release = release, stallOnGetType = true)
            val started = System.nanoTime()

            val nonImages = unpreparedNonImages(context.contentResolver, listOf(uri()), timeoutMs = IDLE_TIMEOUT_MS)

            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertEquals("a stalled provider's file stays unclassified", emptySet<Uri>(), nonImages)
            assertTrue("the check must stop near the idle limit, took $elapsedMs ms", elapsedMs < STALL_BOUND_MS)
        }

    /** A provider that answers still has its plain file named as a file an image-only agent cannot read. */
    @Test
    fun answeredLookupStillNamesThePlainFile() =
        runBlocking {
            StallablePickProvider.entries["notes.txt"] = StallableEntry(file, "text/plain")

            val nonImages = unpreparedNonImages(context.contentResolver, listOf(uri()), timeoutMs = HEALTHY_TIMEOUT_MS)

            assertEquals(setOf(uri()), nonImages)
        }

    private fun uri(): Uri = Uri.parse("content://$STALL_AUTHORITY/notes.txt")

    private companion object {
        const val IDLE_TIMEOUT_MS = 300L
        const val HEALTHY_TIMEOUT_MS = 10_000L

        /** Well past the idle limit and well short of the provider's [WAIT_SECONDS] stall. */
        const val STALL_BOUND_MS = WAIT_SECONDS * 1_000 / 2
    }
}
