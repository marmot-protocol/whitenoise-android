package dev.ipf.whitenoise.android.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberComposerEmojiPainters
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/**
 * Verifies Compose lazy rendering of [EmojiArt.Deferred] entries owned by [CustomEmojiStore]:
 * - Only visibly rendered custom emoji are decoded from disk.
 * - Overwriting a shortcode replaces the painter with fresh artwork instead of retaining stale pixels.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class CustomEmojiLazyRenderTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    /** Decodes in process, so the test never depends on an isolated worker another test happened to leave set up. */
    @Before
    fun installInProcessDecoder() {
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
    }

    /** Restores the default decode transport for later tests in the same JVM. */
    @After
    fun removeInProcessDecoder() {
        IsolatedMediaDecoder.installTestTransport(null)
    }

    /** Composing one saved emoji decodes only that emoji and reloads cleanly when its file is overwritten. */
    @Test
    fun composeDecodesOnlyRenderedEmojiAndReloadsOnOverwrite() {
        val directory = folder.newFolder("emoji")
        repeat(10) { idx ->
            directory.resolve("item_$idx.png").writeBytes(samplePng(if (idx == 0) Color.RED else Color.GREEN))
        }
        val store = CustomEmojiStore(directory)
        runBlocking { store.load() }
        assertEquals(0, store.cachedArtworkCount)

        var observedPainters: Map<String, Painter> = emptyMap()
        composeRule.setContent {
            CompositionLocalProvider(LocalCustomEmoji provides store.emoji) {
                val entry = requireNotNull(store.emoji[":item_0:"])
                EmojiArtImage(entry.art, contentDescription = null, modifier = Modifier.size(32.dp))
                observedPainters = rememberComposerEmojiPainters("hi :item_0:")
            }
        }
        composeRule.waitUntil(timeoutMillis = DECODE_WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            store.cachedArtworkCount == 1 && ":item_0:" in observedPainters
        }
        val firstPainter = observedPainters[":item_0:"]
        assertNotNull(firstPainter)
        assertEquals("only the visibly rendered emoji may be decoded", 1, store.cachedArtworkCount)

        runBlocking {
            assertEquals(CustomEmojiSaveResult.Saved, store.save("item_0", samplePng(Color.BLUE)))
        }
        composeRule.waitUntil(timeoutMillis = DECODE_WAIT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            val next = observedPainters[":item_0:"]
            next != null && next !== firstPainter
        }
        assertNotSame(firstPainter, observedPainters[":item_0:"])
        assertTrue(store.cachedArtworkCount == 1)
    }

    /** Produces a small solid-color PNG for lazy decode and overwrite assertions. */
    private fun samplePng(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return try {
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        /** Off-main decodes on a loaded CI runner can take several seconds. */
        const val DECODE_WAIT_MS = 15_000L
    }
}
