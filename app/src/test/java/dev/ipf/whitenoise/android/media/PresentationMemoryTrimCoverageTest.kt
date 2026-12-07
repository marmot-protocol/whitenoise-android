package dev.ipf.whitenoise.android.media

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.AvatarCacheChanges
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The production callback releases references without bootstrapping MDK or entering teardown paths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = PresentationTrimTestApplication::class)
class PresentationMemoryTrimCoverageTest {
    /** Synthetic cache entries cannot leak into another fixture. */
    @After
    fun clearPixels() {
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
    }

    /** A real application callback reaches both global image caches while leaving a cold runtime cold. */
    @Test
    fun backgroundCallbackTrimsGlobalPixelsWithoutCreatingAppState() {
        val application = ApplicationProvider.getApplicationContext<PresentationTrimTestApplication>()
        val image = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).asImageBitmap()
        AvatarImageLoader.putCached("trim-profile", image)
        GroupAvatarImageLoader.putCached("trim-group", image)
        assertNull(application.initializedAppState())
        val published = AvatarCacheChanges.revision.value
        application.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertNull(AvatarImageLoader.peek("trim-profile"))
        assertNull(GroupAvatarImageLoader.peek("trim-group"))
        assertFalse(image.asAndroidBitmap().isRecycled)
        org.junit.Assert.assertSame(
            "cache-only eviction must not rewrite launcher icons",
            published,
            AvatarCacheChanges.revision.value,
        )
        assertNull(application.initializedAppState())
        AvatarImageLoader.putCached("fresh", image)
        org.junit.Assert.assertNotSame(published, AvatarCacheChanges.revision.value)
    }
}

/** Leaves startup services disabled so the trim callback itself is the only operation under test. */
class PresentationTrimTestApplication : WhiteNoiseApplication() {
    /** No background work or native bootstrap is part of this cache-only fixture. */
    override fun onCreate() = Unit
}
