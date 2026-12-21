package dev.ipf.whitenoise.android.ui.common

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.ChatRowAvatarPixels
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.ui.navigation.ReturnFixture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

/**
 * A chat row that draws its row-sized copy still loads the picture's full pixels once it is visible, so the
 * conversation header and other surfaces opened from the row find them in the shared cache, as they did before the
 * row tier existed.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ChatRowAvatarFullPixelsTest {
    @get:Rule val rule = createComposeRule()

    /** Leaves no decoded or row-sized pixels behind for other fixtures. */
    @After fun clearPixels() = AvatarImageLoader.clear()

    @Test
    fun aRowShowingItsRowCopyStillLoadsFullPixels() {
        // Resolve the native buffer classes on the test thread before a background decode does.
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
            copyPixelsToBuffer(java.nio.ByteBuffer.allocate(byteCount))
            recycle()
        }
        val fixture = ReturnFixture(readAvatars = { references -> references.map(::storedAvatar) })
        fixture.appState.setAppInForeground(true)
        val asset =
            AvatarAssetFfi(TARGET, REFERENCE, AvatarAvailabilityFfi.READY, AvatarAcquisitionStateFfi.IDLE, 1uL, 1_024uL)
        val key = checkNotNull(asset.cacheKey(ACCOUNT))
        val rowCopy = ImageBitmap(ROW_EDGE, ROW_EDGE)
        assertTrue(
            ChatRowAvatarPixels.put(key, ChatRowAvatarPixels.Entry(rowCopy, ROW_EDGE), ChatRowAvatarPixels.epoch()),
        )
        val frames = mutableListOf<ImageBitmap?>()

        rule.setContent {
            CompositionLocalProvider(LocalChatRowAvatarEdgePx provides ROW_EDGE) {
                val image = rememberDurableAvatar(fixture.appState, asset, ACCOUNT)
                SideEffect { frames += image }
            }
        }
        rule.waitUntil(TIMEOUT_MS) { AvatarImageLoader.cachedImage(key) != null }
        rule.waitForIdle()

        assertSame("the first frame draws the row copy", rowCopy, frames.first())
        assertSame("the row then draws the full pixels it loaded", AvatarImageLoader.cachedImage(key), frames.last())
        assertEquals("one stored read", 1, fixture.avatarReads.get())
    }

    /** A small avatar outside the chat list draws resident row pixels while loading the full image. */
    @Test
    fun aRowSizedSurfaceOffTheChatListDrawsTheRowCopyWhileItsFullLoadRuns() {
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
            copyPixelsToBuffer(java.nio.ByteBuffer.allocate(byteCount))
            recycle()
        }
        val fixture = ReturnFixture(readAvatars = { references -> references.map(::storedAvatar) })
        fixture.appState.setAppInForeground(true)
        val asset =
            AvatarAssetFfi(TARGET, REFERENCE, AvatarAvailabilityFfi.READY, AvatarAcquisitionStateFfi.IDLE, 1uL, 1_024uL)
        val key = checkNotNull(asset.cacheKey(ACCOUNT))
        val rowCopy = ImageBitmap(ROW_EDGE, ROW_EDGE)
        assertTrue(
            ChatRowAvatarPixels.put(key, ChatRowAvatarPixels.Entry(rowCopy, ROW_EDGE), ChatRowAvatarPixels.epoch()),
        )
        val small = mutableListOf<ImageBitmap?>()
        val large = mutableListOf<ImageBitmap?>()

        // A header or sender avatar after the full picture was evicted: no chat-list edge, only its own size.
        rule.setContent {
            val smallImage = rememberDurableAvatar(fixture.appState, asset, ACCOUNT, rowCopyEdgePx = ROW_EDGE - 8)
            val largeImage = rememberDurableAvatar(fixture.appState, asset, ACCOUNT, rowCopyEdgePx = ROW_EDGE + 1)
            SideEffect {
                small += smallImage
                large += largeImage
            }
        }
        rule.waitUntil(TIMEOUT_MS) { AvatarImageLoader.cachedImage(key) != null }
        rule.waitForIdle()

        assertSame("a surface no larger than the copy draws it on its first frame", rowCopy, small.first())
        assertNull("a surface larger than the copy never upscales it", large.first())
        assertSame("the full load still replaces the copy", AvatarImageLoader.cachedImage(key), small.last())
        assertSame("both surfaces end on the full pixels", AvatarImageLoader.cachedImage(key), large.last())
        assertTrue("the full pixels were read from storage", fixture.avatarReads.get() >= 1)
    }

    @Test
    fun aCopyPublishedForAnEarlierPictureIsDroppedWhenThePictureChanges() {
        // Full loads stay off, so only the published row copy can draw the first picture.
        val fixture = ReturnFixture()
        fixture.appState.setAppInForeground(true)
        val first =
            AvatarAssetFfi(TARGET, REFERENCE, AvatarAvailabilityFfi.READY, AvatarAcquisitionStateFfi.IDLE, 1uL, 1_024uL)
        val second = first.copy(reference = "row-reference-2", contentRevision = 2uL)
        val asset = mutableStateOf(first)
        val frames = mutableListOf<ImageBitmap?>()
        rule.setContent {
            CompositionLocalProvider(
                LocalChatRowAvatarEdgePx provides ROW_EDGE,
                LocalAvatarLoadsAllowed provides false,
            ) {
                val image = rememberDurableAvatar(fixture.appState, asset.value, ACCOUNT)
                SideEffect { frames += image }
            }
        }
        rule.waitForIdle()
        // The residency worker publishes the first picture's copy while the row waits for it.
        val rowCopy = ImageBitmap(ROW_EDGE, ROW_EDGE)
        val firstKey = checkNotNull(first.cacheKey(ACCOUNT))
        assertTrue(
            ChatRowAvatarPixels.put(
                firstKey,
                ChatRowAvatarPixels.Entry(rowCopy, ROW_EDGE),
                ChatRowAvatarPixels.epoch(),
            ),
        )
        rule.waitForIdle()
        assertSame("the row adopts the published copy", rowCopy, frames.last())

        rule.runOnIdle { asset.value = second }
        rule.waitForIdle()

        assertNull("the row does not keep the earlier picture's copy", frames.last())
    }

    private fun storedAvatar(reference: String): AvatarBytesFfi {
        val bitmap = Bitmap.createBitmap(SOURCE_EDGE, SOURCE_EDGE, Bitmap.Config.ARGB_8888)
        val bytes =
            try {
                ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        return AvatarBytesFfi(
            reference,
            AvatarAvailabilityFfi.READY,
            1uL,
            bytes.size.toULong(),
            false,
            bytes,
            "image/png",
            SOURCE_EDGE.toUInt(),
            SOURCE_EDGE.toUInt(),
        )
    }

    private companion object {
        const val ACCOUNT = ConversationTimelineTestIds.ACCOUNT_REF
        const val TARGET = "row-target"
        const val REFERENCE = "row-reference"
        const val ROW_EDGE = 52
        const val SOURCE_EDGE = 256
        const val TIMEOUT_MS = 10_000L
    }
}
