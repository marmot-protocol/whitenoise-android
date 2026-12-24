package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
 * Send takes photos the composer has not prepared yet (#5944). Each provider call that path makes, classifying the
 * picks, planning their sizes and copying them, must give up on a stalled provider instead of holding Send (#5847).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EarlyPhotoProviderStallTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tempFiles = mutableListOf<File>()
    private val release = CountDownLatch(1)

    /** Registers the stallable provider the draft stall tests share. */
    @Before
    fun setUp() {
        Robolectric.setupContentProvider(StallablePickProvider::class.java, STALL_AUTHORITY)
    }

    /** Releases every stalled provider call and deletes the test files. */
    @After
    fun tearDown() {
        release.countDown()
        StallablePickProvider.releaseAll()
        tempFiles.forEach(File::delete)
    }

    /** A provider whose getType never answers leaves its pick unclassified, while a healthy sibling is a photo. */
    @Test
    fun classifyGivesUpOnStalledGetTypeAndKeepsHealthyAnswers() =
        runBlocking {
            val stalled = entry("stalled.jpg", stallOnGetType = true)
            val healthy = entry("healthy.jpg")
            val readiness = EarlyPhotoReadiness()

            val elapsed =
                timed {
                    readiness.classify(
                        context.contentResolver,
                        listOf(PendingMediaSlot("stalled", stalled), PendingMediaSlot("healthy", healthy)),
                        providerReadTimeoutMs = TIMEOUT_MS,
                    )
                }

            assertTrue("classify waited ${elapsed}ms on a stalled provider", elapsed < BOUND_MS)
            assertFalse("a pick nobody could classify is not a photo", readiness.isPhoto("stalled"))
            assertTrue("a healthy photo is still classified", readiness.isPhoto("healthy"))
        }

    /** Planning an early send gives a stalled photo an unknown type instead of waiting for its provider. */
    @Test
    fun plannedTypesGiveUpOnStalledGetType() =
        runBlocking {
            val stalled = entry("plan-stalled.jpg", stallOnGetType = true)
            val healthy = entry("plan-healthy.jpg")
            val request =
                CollectionSendRequest(
                    imageSlots = listOf(PendingMediaSlot("a", stalled), PendingMediaSlot("b", healthy)),
                    documentUris = emptyList(),
                    caption = null,
                    unpreparedPhotoIds = setOf("a", "b"),
                )

            var types: Map<Uri, String>? = null
            val elapsed = timed { types = resolveUnpreparedPhotoTypes(context, request, TIMEOUT_MS) }

            assertTrue("planning waited ${elapsed}ms on a stalled provider", elapsed < BOUND_MS)
            assertEquals(mapOf(stalled to "", healthy to "image/jpeg"), types)
        }

    /** Copying an early photo returns null for a provider that never delivers its bytes, and reads a healthy one. */
    @Test
    fun earlyPhotoReadGivesUpOnStalledOpenAndReadsHealthyPhoto() =
        runBlocking {
            val bytes = byteArrayOf(1, 2, 3, 4)
            val stalled = entry("open-stalled.jpg", stallOnOpen = true)
            val healthy = entry("open-healthy.jpg", bytes = bytes)

            var read: PickedPhotoRead? = PickedPhotoRead("", null)
            val elapsed = timed { read = readPickedPhotoBounded(context, stalled, MAX_BYTES, TIMEOUT_MS) }

            assertTrue("the early copy waited ${elapsed}ms on a stalled provider", elapsed < BOUND_MS)
            assertNull("a stalled photo keeps its picker URI, to fail when its message is prepared", read)
            val healthyRead = readPickedPhotoBounded(context, healthy, MAX_BYTES, TIMEOUT_MS)
            assertArrayEquals(bytes, healthyRead?.bytes)
        }

    /** Serves [bytes] as `image/jpeg` under [name], stalling getType or open on [release] when asked. */
    private fun entry(
        name: String,
        bytes: ByteArray = byteArrayOf(0),
        stallOnGetType: Boolean = false,
        stallOnOpen: Boolean = false,
    ): Uri {
        val file = File(context.cacheDir, "early-$name").apply { writeBytes(bytes) }
        tempFiles += file
        val latch = release.takeIf { stallOnGetType || stallOnOpen }
        StallablePickProvider.entries[name] =
            StallableEntry(file, "image/jpeg", release = latch, stallOnGetType = stallOnGetType)
        return Uri.parse("content://$STALL_AUTHORITY/$name")
    }

    /** Wall-clock milliseconds [block] took. */
    private suspend fun timed(block: suspend () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    }

    private companion object {
        const val TIMEOUT_MS = 300L

        /** Well under the provider's [WAIT_SECONDS] stall, so only a bounded read finishes in time. */
        const val BOUND_MS = 3_000L
        const val MAX_BYTES = 1 shl 20
    }
}
