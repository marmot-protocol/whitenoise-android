package dev.ipf.whitenoise.android.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberComposerEmojiPainters
import dev.ipf.whitenoise.android.ui.conversation.messages.LoneCustomEmoji
import dev.ipf.whitenoise.android.ui.conversation.messages.LoneCustomEmojiImage
import dev.ipf.whitenoise.android.ui.conversation.messages.LoneCustomEmojiPresentation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
        val unrendered = samplePng(Color.GREEN)
        repeat(10) { idx ->
            directory.resolve("item_$idx.png").writeBytes(if (idx == 0) samplePng(Color.RED) else unrendered)
        }
        val decodes = AtomicInteger()
        val unrenderedDecodes = AtomicInteger()
        val store =
            CustomEmojiStore(directory, decodeImage = { bytes, _ ->
                decodes.incrementAndGet()
                if (bytes.contentEquals(unrendered)) unrenderedDecodes.incrementAndGet()
                solidBitmap()
            })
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
        awaitRendered({ "decodes=${decodes.get()} cached=${store.cachedArtworkCount} painters=$observedPainters" }) {
            store.cachedArtworkCount == 1 && ":item_0:" in observedPainters
        }
        val firstPainter = observedPainters[":item_0:"]
        assertNotNull(firstPainter)
        assertEquals("only the visibly rendered emoji may be decoded", 0, unrenderedDecodes.get())
        assertEquals(1, store.cachedArtworkCount)

        runBlocking {
            assertEquals(CustomEmojiSaveResult.Saved, store.save("item_0", samplePng(Color.BLUE)))
        }
        awaitRendered({ "decodes=${decodes.get()} painters=$observedPainters" }) {
            val next = observedPainters[":item_0:"]
            next != null && next !== firstPainter
        }
        assertNotSame(firstPainter, observedPainters[":item_0:"])
        assertEquals("the overwrite still leaves unrendered emoji undecoded", 0, unrenderedDecodes.get())
        assertTrue(store.cachedArtworkCount == 1)
    }

    /**
     * Advances composition frame by frame, idling the main looper so off-main decodes resume, until [rendered] holds.
     * Fails with [state] so a CI timeout names the step that stalled.
     */
    private fun awaitRendered(
        state: () -> String,
        rendered: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DECODE_WAIT_MS)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            if (rendered()) return
            check(System.nanoTime() < deadline) { "Emoji never rendered: ${state()}" }
            Thread.sleep(FRAME_POLL_MS)
        }
    }

    /** A lone emoji whose artwork is still decoding shows its shortcode, then its artwork once a bitmap exists. */
    @Test
    fun loneEmojiShowsShortcodeUntilItsArtworkDecodes() {
        val directory = folder.newFolder("emoji")
        directory.resolve("wave.png").writeBytes(samplePng(Color.RED))
        val release = CountDownLatch(1)
        val store =
            CustomEmojiStore(directory, decodeImage = { _, _ ->
                check(release.await(DECODE_WAIT_MS, TimeUnit.MILLISECONDS)) { "decode was never released" }
                solidBitmap()
            })
        runBlocking { store.load() }
        val entry = requireNotNull(store.emoji[":wave:"])
        composeRule.setContent { LoneCustomEmojiImage(LoneCustomEmoji(entry.shortcode, entry.art)) }

        composeRule.onNodeWithText(":wave:").assertIsDisplayed()
        release.countDown()
        awaitRendered({ "cached=${store.cachedArtworkCount}" }) {
            store.cachedArtworkCount == 1 && composeRule.onAllNodesWithText(":wave:").fetchSemanticsNodes().isEmpty()
        }
    }

    /** Artwork that decodes to nothing keeps its shortcode visible and stops counting as a defined emoji. */
    @Test
    fun undecodableArtworkKeepsTheShortcodeAsText() {
        val directory = folder.newFolder("emoji")
        directory.resolve("broken.png").writeBytes(samplePng(Color.RED))
        val store = CustomEmojiStore(directory, decodeImage = { _, _ -> null })
        runBlocking { store.load() }
        val entry = requireNotNull(store.emoji[":broken:"])
        composeRule.setContent { LoneCustomEmojiImage(LoneCustomEmoji(entry.shortcode, entry.art)) }

        awaitRendered({ "entries=${store.emoji.entries.map { it.shortcode }}" }) { store.emoji[":broken:"] == null }
        composeRule.onNodeWithText(":broken:").assertIsDisplayed()
        assertNull("the message must fall back to its text bubble", loneEmojiIn(store, ":broken:"))
        assertNull("inline text must keep the shortcode", store.emoji.inlineContent[":broken:"])
    }

    /** The lone emoji a stand-alone message [text] would draw with [store]'s current emoji. */
    private fun loneEmojiIn(
        store: CustomEmojiStore,
        text: String,
    ) = LoneCustomEmojiPresentation.of(text, standsAlone = true) { store.emoji[it]?.art }

    /** A small solid bitmap standing in for decoded artwork. */
    private fun solidBitmap() =
        Bitmap
            .createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.BLUE) }
            .asImageBitmap()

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

        /** Real time between frames, so the store's IO read can finish between checks. */
        const val FRAME_POLL_MS = 10L
    }
}
