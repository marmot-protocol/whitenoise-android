package dev.ipf.whitenoise.android.media

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.AvatarCacheChanges
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.ChatRowAvatarPixels
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaWorkerResidency
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.ui.CustomEmojiStore
import dev.ipf.whitenoise.android.ui.decodedArtwork
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/** The production callback releases references without bootstrapping MDK or entering teardown paths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = PresentationTrimTestApplication::class)
class PresentationMemoryTrimCoverageTest {
    /** Synthetic cache entries cannot leak into another fixture. */
    @After
    fun clearPixels() {
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        Thumbhash.trimMemory(PresentationMemoryTrim.EMPTY)
        MediaWorkerResidency.showUiForTest()
    }

    /** A real application callback reaches both global image caches while leaving a cold runtime cold. */
    @Test
    fun backgroundCallbackTrimsGlobalPixelsWithoutCreatingAppState() {
        val application = ApplicationProvider.getApplicationContext<PresentationTrimTestApplication>()
        val image = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).asImageBitmap()
        AvatarImageLoader.putCached("trim-profile", image)
        GroupAvatarImageLoader.putCached("trim-group", image)
        val rowKey = "${dev.ipf.whitenoise.android.core.STORED_AVATAR_KEY_PREFIX}trim:row@1"
        val rows = ChatRowAvatarPixels
        rows.put(rowKey, ChatRowAvatarPixels.Entry(image, 4), rows.epoch())
        val thumbhash = requireNotNull(Thumbhash.encodeBase64(image.asAndroidBitmap()))
        assertTrue(Thumbhash.decodeToImageBitmapCached(thumbhash) != null)
        assertNull(application.initializedAppState())
        assertNull(application.initializedCustomEmojiStore())
        val published = AvatarCacheChanges.revision.value
        application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertNull(AvatarImageLoader.peek("trim-profile"))
        assertNull(GroupAvatarImageLoader.peek("trim-group"))
        assertNull("row-sized chat pixels follow the shared avatar trim", rows.get(rowKey, 4))
        assertNull("decoded thumbhash placeholders follow background trim", Thumbhash.cachedImageBitmap(thumbhash))
        assertFalse(image.asAndroidBitmap().isRecycled)
        org.junit.Assert.assertSame(
            "cache-only eviction must not rewrite launcher icons",
            published,
            AvatarCacheChanges.revision.value,
        )
        assertNull(application.initializedAppState())
        assertNull("trim must not initialize customEmojiStore when cold", application.initializedCustomEmojiStore())
        AvatarImageLoader.putCached("fresh", image)
        org.junit.Assert.assertNotSame(published, AvatarCacheChanges.revision.value)
    }

    /** Every image tier is wired, and trim cannot accidentally become account teardown or disk eviction. */
    @Test
    fun productionTrimKeepsTheCacheOwnershipBoundary() {
        val application = source("WhiteNoiseApplication.kt")
        val callback = application.functionBody("releasePresentationMemory").filterNot(Char::isWhitespace)
        listOf("onTrimMemory", "onLowMemory").forEach {
            val body = application.functionBody(it).filterNot(Char::isWhitespace)
            assertTrue("$it must release through the shared path", body.contains("releasePresentationMemory("))
        }
        // Whole-name match, so the GroupAvatarImageLoader call cannot satisfy the AvatarImageLoader row.
        listOf(
            "AvatarImageLoader.trimMemory",
            "GroupAvatarImageLoader.trimMemory",
            "trimRemoteGiphyMemory",
            "Thumbhash.trimMemory",
            "IsolatedMediaDecoder.trimMemory",
        ).forEach {
            val call = Regex("(?<![A-Za-z0-9_])${Regex.escape(it)}")
            assertTrue("missing process-cache trim: $it", call.containsMatchIn(callback))
        }
        assertTrue(callback.contains("initializedCustomEmojiStore()?.trimMemory(trim)"))
        assertTrue(callback.contains("initializedAppState()?.trimPresentationMemory(trim)"))
        val state = source("state/AppState.kt").functionBody("trimPresentationMemory")
        assertTrue(state.contains("assertMainThread"))
        val stateTrims =
            listOf(
                "mediaPlaintextCache.trimToSize",
                "mediaThumbnailCache.trimToSize",
                "publicJpegPreviewLoader.trimMemory",
                "stickers.trimMemory",
            )
        stateTrims.forEach { assertTrue("missing app-cache trim: $it", state.contains(it)) }
        val trimBodies =
            callback + state +
                source("core/AvatarImageLoader.kt").functionBody("trimMemory") +
                source("core/GroupAvatarImageLoader.kt").functionBody("trimMemory") +
                source("media/Thumbhash.kt").functionBody("trimMemory") +
                source("ui/CustomEmojiStore.kt").functionBody("trimMemory")
        val destructiveCalls =
            listOf(
                ".clear(",
                ".recycle(",
                "resetForAccount",
                "retireRequests",
                "diskMediaCache",
                "retainedMediaUploads",
            )
        destructiveCalls.forEach {
            assertFalse("trim must not retire active or durable ownership: $it", trimBodies.contains(it))
        }
    }

    /**
     * A device-wide low-memory call empties the global image caches but neither marks a shown UI hidden nor clears a
     * hidden one, which a foreground service can receive it in.
     */
    @Test
    fun lowMemoryCallbackEmptiesGlobalPixelsWithoutChangingUiVisibility() {
        val application = ApplicationProvider.getApplicationContext<PresentationTrimTestApplication>()
        MediaWorkerResidency.showUiForTest()
        val image = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).asImageBitmap()
        AvatarImageLoader.putCached("low-profile", image)
        GroupAvatarImageLoader.putCached("low-group", image)
        val thumbhash = requireNotNull(Thumbhash.encodeBase64(image.asAndroidBitmap()))
        assertTrue(Thumbhash.decodeToImageBitmapCached(thumbhash) != null)
        @Suppress("DEPRECATION")
        application.onLowMemory()
        assertNull(AvatarImageLoader.peek("low-profile"))
        assertNull(GroupAvatarImageLoader.peek("low-group"))
        assertNull(Thumbhash.cachedImageBitmap(thumbhash))
        assertFalse(MediaWorkerResidency.uiHidden)
        application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        @Suppress("DEPRECATION")
        application.onLowMemory()
        assertTrue(MediaWorkerResidency.uiHidden)
        assertNull(application.initializedAppState())
        MediaWorkerResidency.showUiForTest()
    }

    /** A UI-hidden callback stops spare decoder warming; a background-only trim of a shown app does not. */
    @Test
    fun hiddenCallbackStopsSpareWorkerWarming() {
        val application = ApplicationProvider.getApplicationContext<PresentationTrimTestApplication>()
        application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertTrue(MediaWorkerResidency.uiHidden)
        assertNull(application.initializedAppState())
    }

    /**
     * Every isolated media lane is covered (#4906): idle still-image workers and parked playback streams are retired,
     * while trim never revokes a request in flight, a playing stream or an account's media session.
     */
    @Test
    fun isolatedWorkerTrimRetiresOnlyIdleWorkers() {
        val residency = source("media/sandbox/MediaWorkerResidency.kt").functionBody("trim")
        listOf("MediaWorkerPool::retireIdle", "IsolatedAvStream.retireParked").forEach {
            assertTrue("missing isolated worker trim: $it", residency.contains(it))
        }
        val idlePool = source("media/sandbox/MediaWorkerPool.kt").functionBody("retireIdle")
        assertTrue("a worker serving a request is never retired by trim", idlePool.contains("!it.busy"))
        assertTrue(source("media/sandbox/IsolatedAvStream.kt").functionBody("retireParked").contains("preemptIdle"))
        val revocations = listOf("retireActive", "retireAll", "detachAll", "invalidateSession", "close(", ".clear(")
        (residency + idlePool).let { body ->
            revocations.forEach { assertFalse("trim must not revoke active media work: $it", body.contains(it)) }
        }
    }

    /** A warm trim halves the 256-entry thumbhash cache to 128 entries and stays idempotent on duplicate trims. */
    @Test
    fun warmTrimHalvesThumbhashCacheAndIsIdempotent() {
        val hashes =
            (0 until 256)
                .map { index ->
                    val red = (index and 7) * 36
                    val green = ((index shr 3) and 7) * 36
                    val blue = ((index shr 6) and 3) * 85
                    val bitmap =
                        Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
                            eraseColor(Color.rgb(red, green, blue))
                        }
                    try {
                        requireNotNull(Thumbhash.encodeBase64(bitmap))
                    } finally {
                        bitmap.recycle()
                    }
                }.distinct()
        assertEquals(256, hashes.size)
        hashes.forEach { assertTrue(Thumbhash.decodeToImageBitmapCached(it) != null) }

        Thumbhash.trimMemory(PresentationMemoryTrim.WARM)
        assertEquals(128, hashes.count { Thumbhash.cachedImageBitmap(it) != null })
        assertTrue(hashes.take(128).all { Thumbhash.cachedImageBitmap(it) == null })
        assertTrue(hashes.drop(128).all { Thumbhash.cachedImageBitmap(it) != null })

        Thumbhash.trimMemory(PresentationMemoryTrim.WARM)
        assertEquals(128, hashes.count { Thumbhash.cachedImageBitmap(it) != null })
    }

    /** When initialized, CustomEmojiStore artwork empties on background and low-memory trims while keeping metadata. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun backgroundAndLowMemoryCallbacksTrimInitializedCustomEmojiStore() {
        val application = ApplicationProvider.getApplicationContext<PresentationTrimTestApplication>()
        MediaWorkerResidency.showUiForTest()
        // The fixture skips onCreate, so decode through the in-process test transport.
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        val directory = File(application.filesDir, CustomEmojiStore.DIRECTORY)
        directory.mkdirs()
        val emojiFile = File(directory, "trim_wave.png")
        val png =
            Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).let { bmp ->
                try {
                    bmp.eraseColor(Color.GREEN)
                    ByteArrayOutputStream()
                        .also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        .toByteArray()
                } finally {
                    bmp.recycle()
                }
            }
        emojiFile.writeBytes(png)
        try {
            val store = application.customEmojiStore
            runBlocking {
                store.load()
                val entry = requireNotNull(store.emoji[":trim_wave:"])
                assertEquals(0, store.cachedArtworkCount)
                assertTrue(requireNotNull(entry.decodedArtwork()).width > 0)
                assertEquals(1, store.cachedArtworkCount)
            }
            application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            assertEquals(0, store.cachedArtworkCount)
            assertEquals(0L, store.cachedArtworkBytes)
            assertTrue("saved emoji metadata must survive memory trim", store.emoji[":trim_wave:"] != null)

            runBlocking {
                val entry = requireNotNull(store.emoji[":trim_wave:"])
                assertTrue(requireNotNull(entry.decodedArtwork()).width > 0)
                assertEquals(1, store.cachedArtworkCount)
            }
            @Suppress("DEPRECATION")
            application.onLowMemory()
            assertEquals(0, store.cachedArtworkCount)
            assertEquals(0L, store.cachedArtworkBytes)
        } finally {
            emojiFile.delete()
            IsolatedMediaDecoder.installTestTransport(null)
        }
    }

    /** Source lookup works from either the repository root or the Gradle app project directory. */
    private fun source(path: String): String {
        val relative = "src/main/java/dev/ipf/whitenoise/android/$path"
        return listOf(File(relative), File("app/$relative")).first { it.isFile }.readText()
    }
}

/** Leaves startup services disabled so the trim callback itself is the only operation under test. */
class PresentationTrimTestApplication : WhiteNoiseApplication() {
    /** No background work or native bootstrap is part of this cache-only fixture. */
    override fun onCreate() = Unit
}
