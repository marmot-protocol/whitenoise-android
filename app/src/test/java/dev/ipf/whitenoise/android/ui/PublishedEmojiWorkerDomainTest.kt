package dev.ipf.whitenoise.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.EmojiSetEmojiFfi
import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.marmotkit.InstalledCustomEmojiAssetFfi
import dev.ipf.marmotkit.InstalledCustomEmojiFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaImageRegion
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.emojiSetFixture
import dev.ipf.whitenoise.android.state.installedEmojiFixture
import dev.ipf.whitenoise.android.ui.settings.EmojiSetImage
import dev.ipf.whitenoise.android.ui.settings.EmojiSetImageSource
import dev.ipf.whitenoise.android.ui.settings.EmojiSetImages
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.util.Collections

/**
 * Every emoji of a published set decodes in the account's one public worker. A decode that names no domain gets a
 * worker of its own, so a grid of emoji would start one process each.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PublishedEmojiWorkerDomainTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val requests = Collections.synchronizedList(mutableListOf<Pair<MediaTrustDomain, Int>>())
    private val assets =
        (1..EMOJI_COUNT).associate { index ->
            val entry = installedEmojiFixture("e$index", "30030:${"1".repeat(64)}:forest")
            entry.copy(sha256 = "%064x".format(index)) to image(index)
        }

    /** Records the domain and the input of each request, then decodes in-process. */
    @Before
    fun recordDomains() {
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by TestMediaDecodeTransport {
                /** Records the request, then inspects as usual. */
                override fun inspect(bytes: ByteArray): ImageInspection? {
                    record(bytes)
                    return TestMediaDecodeTransport.inspect(bytes)
                }

                /** Records the request, then decodes as usual. */
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ): Bitmap? {
                    record(bytes)
                    return TestMediaDecodeTransport.decode(bytes, edge, oriented, operation)
                }

                /** Records the request, then decodes the region as usual. */
                override fun region(
                    bytes: ByteArray,
                    region: MediaImageRegion,
                    edge: Int,
                ): Bitmap? {
                    record(bytes)
                    return TestMediaDecodeTransport.region(bytes, region, edge)
                }
            },
        )
    }

    /** Restores the shared in-process codec for the next test. */
    @After
    fun restoreCodec() = IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)

    /** Every emoji in the installed picker decodes in the same worker. */
    @Test
    fun installedPickerEmojiShareOneWorker() {
        var picker: InstalledEmojiPicker? = null
        val state = appState()
        composeRule.setContent { picker = rememberInstalledEmojiPicker(state) }
        composeRule.waitUntil(TIMEOUT_MILLIS) { picker != null }
        val loaded = checkNotNull(picker)
        assertEquals(EMOJI_COUNT, loaded.entries.size)
        loaded.entries.values.forEach { entry -> assertNotNull(runBlocking { loaded.artwork(entry) }) }
        assertOneSharedWorker()
    }

    /** A remote set's cover and its emoji decode in the same worker. */
    @Test
    fun aSetsCoverAndEmojiShareOneWorker() =
        runBlocking {
            val codes = assets.keys.map { it.shortcode }
            val set =
                emojiSetFixture().copy(
                    emoji = codes.map { EmojiSetEmojiFfi(it, "https://emoji.example/$it.png") },
                )
            val images = EmojiSetImages(set, AssetSource(), ACCOUNT_REF).apply { request() }
            images.loadCover()
            assertTrue(images.cover is EmojiSetImage.Ready)
            assertOneSharedWorker(expected = 1)
            codes.forEach { code ->
                images.load(code)
                assertTrue(code, images[code] is EmojiSetImage.Ready)
            }
            assertOneSharedWorker(expected = EMOJI_COUNT + 1)
        }

    /** The codec saw every image, and each request named the account's public worker. */
    private fun assertOneSharedWorker(expected: Int = EMOJI_COUNT) {
        val seen = requests.toList()
        assertTrue("the codec saw every image", seen.map { it.second }.toSet().size >= expected)
        assertEquals(setOf(MediaTrustDomain.publicProfiles(ACCOUNT_REF)), seen.map { it.first }.toSet())
    }

    /** Notes which trust domain asked for these bytes. */
    private fun record(bytes: ByteArray) {
        requests += MediaTrustScope.current() to bytes.contentHashCode()
    }

    /** App state for one signed-in account, backed by the fake client. */
    private fun appState() =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, "11".repeat(32))),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime("published-emoji-worker-test", marmot()),
        )

    /** A runtime with [assets] installed. */
    private fun marmot(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "installedCustomEmoji" -> assets.keys.toList()
                "readInstalledCustomEmoji" -> asset(args!![2] as String)
                "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                "toString" -> "PublishedEmojiAssets"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> throw IllegalArgumentException("Marmot is not initialized")
            }
        } as MarmotInterface

    /** The installed emoji image for [shortcode]. */
    private fun asset(shortcode: String): InstalledCustomEmojiAssetFfi {
        val entry: InstalledCustomEmojiFfi = assets.keys.single { it.shortcode == shortcode }
        return InstalledCustomEmojiAssetFfi(entry, assets.getValue(entry))
    }

    /** Serves the same images as the remote set. */
    private inner class AssetSource : EmojiSetImageSource {
        override suspend fun cover(set: EmojiSetFfi): ByteArray = image(EMOJI_COUNT + 1)

        override suspend fun emoji(
            set: EmojiSetFfi,
            shortcode: String,
            local: Boolean,
        ): ByteArray = asset(shortcode).bytes
    }

    /** A small image whose bytes differ by [seed]. */
    private fun image(seed: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(EDGE, EDGE, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(seed * COLOR_STEP, 0, 0))
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private companion object {
        const val ACCOUNT_REF = "alice"
        const val EMOJI_COUNT = 6
        const val EDGE = 32
        const val COLOR_STEP = 30
        const val TIMEOUT_MILLIS = 5_000L
    }
}
