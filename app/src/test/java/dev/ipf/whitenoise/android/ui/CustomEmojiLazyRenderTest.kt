package dev.ipf.whitenoise.android.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.InstalledCustomEmojiAssetFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.emojiArtworkIn
import dev.ipf.whitenoise.android.state.installedEmojiFixture
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberComposerEmojiPainters
import dev.ipf.whitenoise.android.ui.conversation.messages.LoneCustomEmoji
import dev.ipf.whitenoise.android.ui.conversation.messages.LoneCustomEmojiImage
import dev.ipf.whitenoise.android.ui.conversation.messages.LoneCustomEmojiPresentation
import dev.ipf.whitenoise.android.ui.settings.CustomEmojiContent
import dev.ipf.whitenoise.android.ui.settings.CustomEmojiNameDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies Compose lazy rendering of [EmojiArt.Deferred] entries owned by [CustomEmojiStore]:
 * - Only visibly rendered custom emoji are decoded from disk.
 * - Overwriting a shortcode replaces the painter with fresh artwork instead of retaining stale pixels.
 * - A decode that gives nothing leaves the emoji listed in Settings and shows its shortcode, or other artwork for the
 *   same code, until a timed retry or a memory trim has it decoded again.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class CustomEmojiLazyRenderTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val composeRule = createComposeRule()

    private var shown by mutableStateOf(true)
    private var copies by mutableIntStateOf(1)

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
        val store = waveStore { _, _ -> null }
        composeRule.setContent { WaveCopies(store) }

        awaitFailure(store)
        composeRule.onNodeWithText(WAVE).assertIsDisplayed()
        assertNull("the message must fall back to its text bubble", loneEmojiIn(store, WAVE))
        assertNull("inline text must keep the shortcode", store.emoji.inlineContent[WAVE])
        assertFalse("the picker must not offer a blank tile", WAVE in store.emoji.composerShortcodes)
    }

    /** A saved file that cannot be drawn does not hide the image a message brings for the same code. */
    @Test
    fun aBrokenSavedEmojiLeavesItsCodeToTheMessagesOwnImage() {
        val store = waveStore { _, _ -> null }
        val received = EmojiArt.Decoded(solidBitmap())
        var inline: Map<String, InlineTextContent> = emptyMap()
        composeRule.setContent {
            WaveCopies(store)
            CompositionLocalProvider(LocalCustomEmoji provides store.emoji) {
                inline = EmojiShortcodes.content(ReceivedEmoji(mapOf(WAVE to received), emptySet()))
            }
        }

        awaitFailure(store)
        assertSame(received, EmojiShortcodes.art(WAVE, store.emoji, mapOf(WAVE to received)))
        assertTrue("inline text must draw the message's image", WAVE in inline)
    }

    /** A saved file that cannot be drawn does not hide the image an installed set has for the same code. */
    @Test
    fun aBrokenSavedEmojiLeavesItsCodeToAnInstalledSet() {
        val store = waveStore { _, _ -> null }
        val installedArt = EmojiArt.Decoded(solidBitmap())
        val installed = InstalledEmojiPicker(mapOf(WAVE to installedEmojiFixture("wave", "set"))) { installedArt }
        var library = CustomEmojiSet.Empty
        var picked: EmojiArt? = null
        composeRule.setContent {
            WaveCopies(store)
            CompositionLocalProvider(LocalCustomEmoji provides store.emoji) {
                library = rememberComposerEmojiLibrary(installed, conversation = null)
                picked = composerEmojiArtwork(WAVE, library)
            }
        }

        awaitFailure(store)
        awaitRendered({ "picked=$picked" }) { picked === installedArt }
        assertTrue(library.usesInstalledArtwork(WAVE))
    }

    /** When a device-local emoji fails to decode and falls back to an installed set, send uses the installed image. */
    @Test
    fun selectingAnInstalledFallbackEmojiUploadsTheInstalledImage() {
        val app = RuntimeEnvironment.getApplication() as WhiteNoiseApplication
        val installedBytes = samplePng(Color.BLUE)
        val state = installedWaveEmojiState(app, installedBytes)
        var failDecode = true
        val dir = File(app.filesDir, CustomEmojiStore.DIRECTORY).apply { mkdirs() }
        val file = File(dir, "wave.png").apply { writeBytes(samplePng(Color.RED)) }
        try {
            IsolatedMediaDecoder.installTestTransport(
                object : MediaDecodeTransport by TestMediaDecodeTransport {
                    /** Fails decode while [failDecode] is set so local artwork falls back to installed artwork. */
                    override fun decode(
                        bytes: ByteArray,
                        edge: Int,
                        oriented: Boolean,
                        operation: Int,
                    ): Bitmap? {
                        if (failDecode) return null
                        return TestMediaDecodeTransport.decode(bytes, edge, oriented, operation)
                    }
                },
            )
            val store = app.customEmojiStore
            runBlocking { store.load() }
            composeRule.setContent { WaveCopies(store) }
            awaitFailure(store)

            val whileFailed = runBlocking { state.emojiArtworkIn("alice", WAVE) }.single()
            assertArrayEquals(
                "send must upload the installed image shown in the picker",
                installedBytes,
                whileFailed.bytes,
            )

            // Even after the retry deadline passes while decoding still fails, send must keep uploading the fallback.
            composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)
            advanceFrames()
            val afterFailedDeadline = runBlocking { state.emojiArtworkIn("alice", WAVE) }.single()
            assertArrayEquals(
                "still-broken local file must not reclaim send precedence at the retry deadline",
                installedBytes,
                afterFailedDeadline.bytes,
            )

            failDecode = false
            store.trimMemory(PresentationMemoryTrim.EMPTY)
            awaitArtwork(store)
            val afterRecovery = runBlocking { state.emojiArtworkIn("alice", WAVE) }.single()
            assertFalse(
                "recovered local emoji resumes send precedence",
                afterRecovery.bytes.contentEquals(installedBytes),
            )
        } finally {
            IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
            file.delete()
            runBlocking { app.customEmojiStore.remove(WAVE) }
        }
    }

    /** Builds a [WhiteNoiseAppState] whose installed emoji set exposes [WAVE] with [installedBytes]. */
    private fun installedWaveEmojiState(
        app: WhiteNoiseApplication,
        installedBytes: ByteArray,
    ): WhiteNoiseAppState {
        val sha = MessageDigest.getInstance("SHA-256").digest(installedBytes).joinToString("") { "%02x".format(it) }
        val entry = installedEmojiFixture("wave", "set").copy(sha256 = sha, byteLen = installedBytes.size.toULong())
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "installedCustomEmoji" -> listOf(entry)
                    "readInstalledCustomEmoji" -> InstalledCustomEmojiAssetFfi(entry, installedBytes)
                    "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "toString" -> "InstalledEmojiSend"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw IllegalArgumentException(method.name)
                }
            } as MarmotInterface
        return WhiteNoiseAppState(
            context = app,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(UiOtherFixtures.account("alice", "11".repeat(32))),
            activeAccountRef = "alice",
            initialMarmotRuntime = AppMarmotRuntime("installed-emoji-send-test", marmot),
        )
    }

    /** Settings re-decodes a visible emoji at its retry deadline while keeping shortcode and remove action shown. */
    @Test
    fun settingsRedecodesVisibleEmojiAtRetryDeadline() {
        val decodes = AtomicInteger()
        val store = waveStore { _, _ -> if (decodes.incrementAndGet() == 1) null else solidBitmap() }
        composeRule.setContent {
            LaunchedEffect(store) { store.retryFailedDecodes() }
            WhiteNoiseTheme {
                Box(Modifier.requiredSize(360.dp, 900.dp)) {
                    CustomEmojiContent(store.emoji, onBack = {}, onChoosePhoto = {}, onChooseFile = {}, onRemove = {})
                }
            }
        }

        awaitFailure(store)
        composeRule.onNodeWithText(WAVE).assertExists()
        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)
        awaitRendered({ "decodes=${decodes.get()} cached=${store.cachedArtworkCount}" }) {
            store.cachedArtworkCount == 1 && decodes.get() == 2
        }
    }

    /** Reopening Settings does not bypass the retry limit for an emoji that already spent its timed retry. */
    @Test
    fun reopeningSettingsDoesNotBypassTheRetryLimit() {
        val decodes = AtomicInteger()
        val store = waveStore { _, _ -> null.also { decodes.incrementAndGet() } }
        composeRule.setContent {
            LaunchedEffect(store) { store.retryFailedDecodes() }
            if (shown) {
                WhiteNoiseTheme {
                    Box(Modifier.requiredSize(360.dp, 900.dp)) {
                        CustomEmojiContent(
                            store.emoji,
                            onBack = {},
                            onChoosePhoto = {},
                            onChooseFile = {},
                            onRemove = {},
                        )
                    }
                }
            }
        }

        awaitFailure(store)
        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)
        awaitRendered({ "decodes=${decodes.get()}" }) { decodes.get() == 2 }
        awaitFailure(store)

        drawAgain()
        advanceFrames()
        assertEquals("reopening Settings must not decode past the retry limit", 2, decodes.get())
    }

    /** Another emoji failing while a first retry decode is suspended (even with two collectors) never cancels it. */
    @Test
    fun aLaterEmojiFailureDuringSuspendedRetryDoesNotCancelTheFirstRetry() {
        val directory = folder.newFolder("emoji-concurrent-retry")
        val waveBytes = samplePng(Color.RED)
        val starBytes = samplePng(Color.BLUE)
        directory.resolve("wave.png").writeBytes(waveBytes)
        directory.resolve("star.png").writeBytes(starBytes)
        val waveDecodes = AtomicInteger()
        val starDecodes = AtomicInteger()
        val retryEntered = java.util.concurrent.CountDownLatch(1)
        val releaseRetry = java.util.concurrent.CountDownLatch(1)
        val store =
            CustomEmojiStore(directory, decodeImage = { bytes, _ ->
                if (bytes.contentEquals(waveBytes)) {
                    if (waveDecodes.incrementAndGet() == 1) {
                        null
                    } else {
                        retryEntered.countDown()
                        check(releaseRetry.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        solidBitmap()
                    }
                } else {
                    starDecodes.incrementAndGet()
                    null
                }
            }).also { runBlocking { it.load() } }
        var showStar by mutableStateOf(false)
        composeRule.setContent {
            // Two concurrent retryFailedDecodes collectors mirror MainShell + Settings mounted together.
            LaunchedEffect(store) { store.retryFailedDecodes() }
            LaunchedEffect(store) { store.retryFailedDecodes() }
            Column {
                store.emoji[WAVE]?.let { LoneCustomEmojiImage(LoneCustomEmoji(WAVE, it.art)) } ?: Text(WAVE)
                if (showStar) {
                    store.emoji[STAR]?.let { LoneCustomEmojiImage(LoneCustomEmoji(STAR, it.art)) } ?: Text(STAR)
                }
            }
        }
        awaitRendered({ "waveDecodes=${waveDecodes.get()} undrawable=${store.emoji.undrawable}" }) {
            waveDecodes.get() == 1 && store.emoji[WAVE] == null
        }
        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)
        awaitRendered({ "waiting for wave retry decode to enter" }) { retryEntered.count == 0L }
        composeRule.runOnIdle { showStar = true }
        awaitRendered({ "starDecodes=${starDecodes.get()}" }) { starDecodes.get() >= 1 }
        releaseRetry.countDown()
        awaitRendered({ "waveDecodes=${waveDecodes.get()} cached=${store.cachedArtworkCount}" }) {
            store.cachedArtworkCount == 1 && store.emoji[WAVE] != null
        }
    }

    /** Cancelling the retry collector during a suspended timed decode must not spend the emoji's timed retry. */
    @Test
    fun cancellingRetryOwnerDuringSuspendedDecodePreservesTimedRetryForReplacementOwner() {
        val directory = folder.newFolder("emoji")
        val waveBytes = samplePng(Color.RED)
        directory.resolve("wave.png").writeBytes(waveBytes)
        val decodes = AtomicInteger()
        val retryEntered = java.util.concurrent.CountDownLatch(1)
        val releaseRetry = java.util.concurrent.CountDownLatch(1)
        val store =
            CustomEmojiStore(directory, decodeImage = { _, _ ->
                when (decodes.incrementAndGet()) {
                    1 -> null
                    2 -> {
                        retryEntered.countDown()
                        check(releaseRetry.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        null
                    }
                    else -> solidBitmap()
                }
            }).also { runBlocking { it.load() } }
        var ownerEpoch by mutableStateOf(0)
        composeRule.setContent {
            LaunchedEffect(store, ownerEpoch) { store.retryFailedDecodes() }
            store.emoji[WAVE]?.let { LoneCustomEmojiImage(LoneCustomEmoji(WAVE, it.art)) } ?: Text(WAVE)
        }
        awaitFailure(store)
        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)
        awaitRendered({ "waiting for suspended retry decode" }) { retryEntered.count == 0L }
        composeRule.runOnIdle { ownerEpoch = 1 }
        composeRule.waitForIdle()
        releaseRetry.countDown()
        // Wait for owner 0's IO decode to release retryOwner and owner 1's timed retry to fire.
        awaitRendered({ "decodes=${decodes.get()} undrawable=${store.emoji.undrawable}" }) {
            composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)
            store.cachedArtworkCount == 1
        }
        awaitArtwork(store)
    }

    /** A later failure on another emoji must not postpone the first emoji's already scheduled retry deadline. */
    @Test
    fun aLaterEmojiFailureDoesNotPostponeAnEarlierRetryDeadline() {
        val directory = folder.newFolder("emoji")
        val waveBytes = samplePng(Color.RED)
        val starBytes = samplePng(Color.BLUE)
        directory.resolve("wave.png").writeBytes(waveBytes)
        directory.resolve("star.png").writeBytes(starBytes)
        val waveDecodes = AtomicInteger()
        val starDecodes = AtomicInteger()
        val store =
            CustomEmojiStore(directory, decodeImage = { bytes, _ ->
                if (bytes.contentEquals(waveBytes)) {
                    if (waveDecodes.incrementAndGet() == 1) null else solidBitmap()
                } else {
                    if (starDecodes.incrementAndGet() == 1) null else solidBitmap()
                }
            }).also { runBlocking { it.load() } }
        var showStar by mutableStateOf(false)
        composeRule.setContent {
            LaunchedEffect(store) { store.retryFailedDecodes() }
            Column {
                store.emoji[WAVE]?.let { LoneCustomEmojiImage(LoneCustomEmoji(WAVE, it.art)) } ?: Text(WAVE)
                if (showStar) {
                    store.emoji[STAR]?.let { LoneCustomEmojiImage(LoneCustomEmoji(STAR, it.art)) } ?: Text(STAR)
                }
            }
        }

        awaitRendered({ "wave=${store.emoji[WAVE]}" }) { store.emoji[WAVE] == null }
        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS - 11_000L)
        composeRule.runOnIdle { showStar = true }
        awaitRendered({ "star=${store.emoji[STAR]}" }) { store.emoji[STAR] == null }

        composeRule.mainClock.advanceTimeBy(12_000L)
        awaitRendered({ "waveDecodes=${waveDecodes.get()}" }) { waveDecodes.get() == 2 && store.emoji[WAVE] != null }
        assertEquals("second emoji's timer must still be pending", 1, starDecodes.get())
        assertNull(store.emoji[STAR])

        composeRule.mainClock.advanceTimeBy(50_000L)
        awaitRendered({ "starDecodes=${starDecodes.get()}" }) { starDecodes.get() == 2 && store.emoji[STAR] != null }
    }

    /** Settings still lists a file that cannot be drawn, so its owner can remove it. */
    @Test
    fun settingsStillListsABrokenEmoji() {
        val store = waveStore { _, _ -> null }
        composeRule.setContent {
            WhiteNoiseTheme {
                Box(Modifier.requiredSize(360.dp, 900.dp)) {
                    CustomEmojiContent(store.emoji, onBack = {}, onChoosePhoto = {}, onChooseFile = {}, onRemove = {})
                }
            }
        }

        awaitFailure(store)
        composeRule.onNodeWithText(WAVE).assertExists()
    }

    /** Adding an image under the code of a file that cannot be drawn says that it replaces that file. */
    @Test
    fun namingAnEmojiLikeABrokenOneSaysItReplacesIt() {
        val store = waveStore { _, _ -> null }
        val preview = solidBitmap()
        composeRule.setContent {
            WhiteNoiseTheme {
                WaveCopies(store)
                CustomEmojiNameDialog(preview, "wave", existing = store.emoji, onDismiss = {}, onSave = {})
            }
        }

        awaitFailure(store)
        val replaces = RuntimeEnvironment.getApplication().getString(R.string.custom_emoji_replaces, WAVE)
        composeRule.onNodeWithText(replaces).assertExists()
    }

    /** A failed emoji shows its code, also when its chat is reopened, until the decoder accepts its file again. */
    @Test
    fun aFailedEmojiIsDrawnOnceTheDecoderAcceptsItsFileAgain() {
        val decodes = AtomicInteger()
        val store = waveStore { _, _ -> if (decodes.incrementAndGet() == 1) null else solidBitmap() }
        composeRule.setContent { WaveCopies(store) }
        awaitFailure(store)

        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS / 2)
        drawAgain()
        advanceFrames()
        composeRule.onNodeWithText(WAVE).assertIsDisplayed()
        assertEquals("the decoder would refuse the file", 1, decodes.get())

        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)
        awaitArtwork(store)
        assertEquals(2, decodes.get())
    }

    /** A saved emoji whose first inspection gets no answer is listed at once and drawn when the decoder answers. */
    @Test
    fun aSavedEmojiStaysListedWhenItsFirstInspectionGetsNoAnswer() {
        var answering = false
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by TestMediaDecodeTransport {
                /** Gives no answer until [answering], as a worker that has to restart does. */
                override fun inspect(bytes: ByteArray) = TestMediaDecodeTransport.inspect(bytes).takeIf { answering }
            },
        )
        val store = waveStore { _, _ -> if (answering) solidBitmap() else null }
        assertEquals("the scan runs once per process", listOf(WAVE), store.emoji.entries.map { it.shortcode })

        composeRule.setContent { WaveCopies(store) }
        awaitFailure(store)
        answering = true
        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)
        awaitArtwork(store)
    }

    /** A file that never decodes gets one timed retry. After that only a memory trim has it tried again. */
    @Test
    fun aPermanentlyBrokenEmojiIsNotDecodedInALoop() {
        val decodes = AtomicInteger()
        val store = waveStore { _, _ -> null.also { decodes.incrementAndGet() } }
        copies = COPIES
        composeRule.setContent { WaveCopies(store) }
        awaitFailure(store)
        val first = decodes.get()
        assertTrue("each copy asks at most once, decodes=$first", first <= COPIES)

        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)
        awaitRendered({ "decodes=${decodes.get()}" }) { decodes.get() > first }
        awaitFailure(store)
        val second = decodes.get()

        repeat(3) { composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS) }
        drawAgain()
        advanceFrames()
        assertEquals("a file that failed twice must be left alone", second, decodes.get())
        composeRule.onAllNodesWithText(WAVE).assertCountEquals(COPIES)

        store.trimMemory(PresentationMemoryTrim.EMPTY)
        awaitRendered({ "decodes=${decodes.get()}" }) { decodes.get() > second }
    }

    /** A copy whose decode fails after another copy's succeeded uses that picture, and the emoji stays drawable. */
    @Test
    fun aFailedDecodeUsesThePictureAnotherCopyDecoded() {
        val decodes = AtomicInteger()
        val release = CountDownLatch(1)
        val store =
            waveStore { _, _ ->
                if (decodes.incrementAndGet() == 1) {
                    check(release.await(DECODE_WAIT_MS, TimeUnit.MILLISECONDS)) { "decode was never released" }
                    null
                } else {
                    solidBitmap()
                }
            }
        copies = COPIES
        composeRule.setContent { WaveCopies(store) }
        awaitRendered({ "decodes=${decodes.get()}" }) { store.cachedArtworkCount == 1 }

        release.countDown()

        awaitArtwork(store)
        advanceFrames()
        assertNotNull(store.emoji[WAVE])
        assertEquals("copies must share one picture", 2, decodes.get())
    }

    /** Low memory drops the picture. A decode that fails after that is tried again after the next trim. */
    @Test
    fun aFailedDecodeAfterAMemoryTrimIsTriedAgainAfterTheNextOne() {
        var fails = false
        val decodes = AtomicInteger()
        val store =
            waveStore { _, _ ->
                decodes.incrementAndGet()
                if (fails) null else solidBitmap()
            }
        composeRule.setContent { WaveCopies(store) }
        awaitArtwork(store)
        store.trimMemory(PresentationMemoryTrim.EMPTY)
        assertEquals(0, store.cachedArtworkCount)

        fails = true
        drawAgain()
        awaitFailure(store)
        assertEquals(2, decodes.get())
        fails = false
        store.trimMemory(PresentationMemoryTrim.EMPTY)

        awaitArtwork(store)
    }

    /** The decoder gives nothing for work an account switch interrupted. The retry uses the new account's. */
    @Test
    fun aDecodeLostToAnAccountSwitchIsTriedAgainForTheNewAccount() {
        var domain: MediaTrustDomain = MediaTrustDomain.Local("first")
        val asked = CopyOnWriteArrayList<MediaTrustDomain>()
        val store =
            waveStore({ domain }) { _, owner ->
                asked += owner
                if (owner == MediaTrustDomain.Local("first")) null else solidBitmap()
            }
        composeRule.setContent { WaveCopies(store) }
        awaitFailure(store)

        domain = MediaTrustDomain.Local("second")
        composeRule.mainClock.advanceTimeBy(CustomEmojiStore.FAILED_DECODE_RETRY_MS)

        awaitArtwork(store)
        assertEquals(listOf(MediaTrustDomain.Local("first"), MediaTrustDomain.Local("second")), asked)
    }

    /** A new image under the code of a file that could not be drawn shows at once. */
    @Test
    fun savingAnImageOverABrokenEmojiShowsIt() {
        val decodes = AtomicInteger()
        val store = waveStore { _, _ -> if (decodes.incrementAndGet() == 1) null else solidBitmap() }
        composeRule.setContent { WaveCopies(store) }
        awaitFailure(store)

        runBlocking { assertEquals(CustomEmojiSaveResult.Saved, store.save("wave", samplePng(Color.BLUE))) }

        awaitArtwork(store)
    }

    /** The lone emoji a stand-alone message [text] would draw with [store]'s current emoji. */
    private fun loneEmojiIn(
        store: CustomEmojiStore,
        text: String,
    ) = LoneCustomEmojiPresentation.of(text, standsAlone = true) { store.emoji[it]?.art }

    /** A loaded store whose only emoji is [WAVE]. */
    private fun waveStore(
        domain: () -> MediaTrustDomain = { MediaTrustDomain.Unique },
        decode: (ByteArray, MediaTrustDomain) -> ImageBitmap?,
    ): CustomEmojiStore {
        val directory = folder.newFolder("emoji")
        directory.resolve("wave.png").writeBytes(samplePng(Color.RED))
        return CustomEmojiStore(directory, decodeImage = decode, domain = domain).also { runBlocking { it.load() } }
    }

    /** Messages with only [WAVE], drawn as the chat does, with the app's timed retry running. */
    @Composable
    private fun WaveCopies(store: CustomEmojiStore) {
        LaunchedEffect(store) { store.retryFailedDecodes() }
        if (!shown) return
        Column {
            repeat(copies) {
                val art = store.emoji[WAVE]?.art
                if (art == null) Text(WAVE) else LoneCustomEmojiImage(LoneCustomEmoji(WAVE, art))
            }
        }
    }

    /** Takes the messages off screen and puts them back, as leaving the chat and returning does. */
    private fun drawAgain() {
        composeRule.runOnIdle { shown = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { shown = true }
    }

    /** Waits until [WAVE] counts as absent after a failed decode, which leaves it listed for Settings. */
    private fun awaitFailure(store: CustomEmojiStore) {
        awaitRendered({ "undrawable=${store.emoji.undrawable}" }) { store.emoji[WAVE] == null }
        advanceFrames()
        val listed = store.emoji.entries.map { it.shortcode }
        assertEquals("the owner must still be able to remove it", listOf(WAVE), listed)
    }

    /** Waits until every copy shows its picture instead of its shortcode. */
    private fun awaitArtwork(store: CustomEmojiStore) =
        awaitRendered({ "undrawable=${store.emoji.undrawable} cached=${store.cachedArtworkCount}" }) {
            store.cachedArtworkCount == 1 && composeRule.onAllNodesWithText(WAVE).fetchSemanticsNodes().isEmpty()
        }

    /** Lets the store finish what follows a decode, and gives a decode loop the time to show itself. */
    private fun advanceFrames() {
        repeat(SETTLE_FRAMES) {
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            Thread.sleep(FRAME_POLL_MS)
        }
    }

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

        const val SETTLE_FRAMES = 30
        const val WAVE = ":wave:"
        const val STAR = ":star:"

        /** More copies than the store decodes at the same time. */
        const val COPIES = 8
    }
}
