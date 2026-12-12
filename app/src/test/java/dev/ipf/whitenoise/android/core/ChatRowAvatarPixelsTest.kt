package dev.ipf.whitenoise.android.core

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.state.residencyOrder
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatRowAvatarPixelsTest {
    @After
    fun clear() {
        ChatRowAvatarPixels.evictStoredAvatars { true }
    }

    @Test
    fun rowPixelsServeOnlyRowsNoWiderThanTheyWerePreparedFor() {
        val image = image(EDGE)
        assertTrue(ChatRowAvatarPixels.put(KEY, ChatRowAvatarPixels.Entry(image, EDGE), ChatRowAvatarPixels.epoch()))

        assertSame(image, ChatRowAvatarPixels.get(KEY, EDGE))
        assertSame(image, ChatRowAvatarPixels.get(KEY, EDGE - 1))
        assertNull(ChatRowAvatarPixels.get(KEY, EDGE + 1))
        assertTrue(ChatRowAvatarPixels.isRowCopy(image))
        assertFalse(ChatRowAvatarPixels.isRowCopy(image(EDGE)))
    }

    @Test
    fun aClearDuringAFillRejectsItsPixels() {
        val epoch = ChatRowAvatarPixels.epoch()
        AvatarImageLoader.clear()

        assertFalse(ChatRowAvatarPixels.put(KEY, ChatRowAvatarPixels.Entry(image(EDGE), EDGE), epoch))
        assertNull(ChatRowAvatarPixels.get(KEY, EDGE))
    }

    @Test
    fun aMemoryTrimDuringAFillRejectsItsPixels() {
        val epoch = ChatRowAvatarPixels.epoch()
        ChatRowAvatarPixels.trimMemory(PresentationMemoryTrim.WARM)

        assertFalse(ChatRowAvatarPixels.put(KEY, ChatRowAvatarPixels.Entry(image(EDGE), EDGE), epoch))
        assertNull(ChatRowAvatarPixels.get(KEY, EDGE))
    }

    @Test
    fun retiringStoredKeysKeepsOtherAccountsRows() {
        val epoch = ChatRowAvatarPixels.epoch()
        ChatRowAvatarPixels.put(
            "${STORED_AVATAR_KEY_PREFIX}a:one@1",
            ChatRowAvatarPixels.Entry(image(EDGE), EDGE),
            epoch,
        )
        ChatRowAvatarPixels.put(
            "${STORED_AVATAR_KEY_PREFIX}b:two@1",
            ChatRowAvatarPixels.Entry(image(EDGE), EDGE),
            epoch,
        )

        AvatarImageLoader.clearStoredAvatarsWithPrefix("${STORED_AVATAR_KEY_PREFIX}a:")

        assertNull(ChatRowAvatarPixels.get("${STORED_AVATAR_KEY_PREFIX}a:one@1", EDGE))
        assertTrue(ChatRowAvatarPixels.contains("${STORED_AVATAR_KEY_PREFIX}b:two@1", EDGE))
    }

    @Test
    fun memoryTrimReleasesRowsWithoutRecyclingDrawnPixels() {
        val image = image(EDGE)
        ChatRowAvatarPixels.put(KEY, ChatRowAvatarPixels.Entry(image, EDGE), ChatRowAvatarPixels.epoch())

        ChatRowAvatarPixels.trimMemory(PresentationMemoryTrim.EMPTY)

        assertNull(ChatRowAvatarPixels.get(KEY, EDGE))
        assertFalse(image.asAndroidBitmap().isRecycled)
    }

    @Test
    fun capacityEvictionDropsRowsTouchedLeastRecently() {
        val edge = 512
        val capacity = ChatRowAvatarPixels.capacity(edge)
        val epoch = ChatRowAvatarPixels.epoch()
        val keys = (0..capacity).map { "${STORED_AVATAR_KEY_PREFIX}a:row$it@1" }
        keys.take(capacity).forEach {
            ChatRowAvatarPixels.put(it, ChatRowAvatarPixels.Entry(image(edge), edge), epoch)
        }
        // The first row is the most important one now, so the second is the oldest.
        ChatRowAvatarPixels.touch(listOf(keys[0]))

        ChatRowAvatarPixels.put(keys[capacity], ChatRowAvatarPixels.Entry(image(edge), edge), epoch)

        assertTrue(ChatRowAvatarPixels.contains(keys[0], edge))
        assertFalse(ChatRowAvatarPixels.contains(keys[1], edge))
        assertTrue(ChatRowAvatarPixels.contains(keys[capacity], edge))
    }

    @Test
    fun aWaitingRowAdoptsPixelsWhenTheyArePublished() =
        runTest {
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { ChatRowAvatarPixels.await(KEY, EDGE) }
            assertFalse(waiting.isCompleted)
            val image = image(EDGE)

            ChatRowAvatarPixels.put(KEY, ChatRowAvatarPixels.Entry(image, EDGE), ChatRowAvatarPixels.epoch())

            assertSame(image, waiting.await())
        }

    @Test
    fun rowSizedCopiesAreCentredSquaresThatFitTheRow() {
        val wide = Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888)
        val sized = rowSizedAvatar(wide, 137)

        assertEquals(137, sized.width)
        assertEquals(137, sized.height)
        assertEquals(Bitmap.Config.ARGB_8888, sized.config)
        assertFalse(wide.isRecycled)
        val small = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        assertSame(small, rowSizedAvatar(small, 137))
        val smallWide = rowSizedAvatar(Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888), 137)
        assertEquals(48, smallWide.width)
        assertEquals(48, smallWide.height)
    }

    @Test
    fun aFullDecodeKeptAsIsStillStandsInForFullPixels() {
        val decode = image(EDGE)
        ChatRowAvatarPixels.put(
            KEY,
            ChatRowAvatarPixels.Entry(decode, EDGE),
            ChatRowAvatarPixels.epoch(),
            rowCopy = false,
        )

        assertSame(decode, ChatRowAvatarPixels.get(KEY, EDGE))
        assertFalse(ChatRowAvatarPixels.isRowCopy(decode))
    }

    @Test
    fun wideSourcesCostNoMoreThanTheCapacityAssumes() {
        val edge = 137
        val epoch = ChatRowAvatarPixels.epoch()
        val keys = (0 until ChatRowAvatarPixels.capacity(edge)).map { "${STORED_AVATAR_KEY_PREFIX}a:wide$it@1" }
        val wide = Bitmap.createBitmap(512, 288, Bitmap.Config.ARGB_8888)
        keys.forEach { key ->
            val sized = rowSizedAvatar(wide, edge)
            ChatRowAvatarPixels.put(key, ChatRowAvatarPixels.Entry(sized.asImageBitmap(), edge), epoch)
        }

        assertTrue(keys.all { ChatRowAvatarPixels.contains(it, edge) })
    }

    @Test
    fun residencyVisitsVisibleRowsThenLeadsInTheScrollDirection() {
        assertEquals(listOf(3, 4, 5, 6, 2, 7, 8, 1, 9, 0), residencyOrder(3, 4, 10, forward = true))
        assertEquals(listOf(5, 6, 4, 3, 7, 2, 1, 8, 0, 9), residencyOrder(5, 6, 10, forward = false))
        assertEquals(listOf(0, 1, 2), residencyOrder(-1, -1, 3, forward = true))
        assertEquals(emptyList<Int>(), residencyOrder(0, 0, 0, forward = true))
    }

    @Test
    fun rowPixelsStoreAndEvictAnimationClassification() {
        val epoch = ChatRowAvatarPixels.epoch()
        assertTrue(ChatRowAvatarPixels.put(KEY, ChatRowAvatarPixels.Entry(image(EDGE), EDGE, animated = false), epoch))
        assertEquals(false, ChatRowAvatarPixels.cachedAnimationClassification(KEY))

        ChatRowAvatarPixels.evictStoredAvatars { true }
        assertNull(ChatRowAvatarPixels.cachedAnimationClassification(KEY))
    }

    private fun image(edge: Int): ImageBitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888).asImageBitmap()

    private companion object {
        const val EDGE = 52
        const val KEY = "${STORED_AVATAR_KEY_PREFIX}acct:ref@1"
    }
}
