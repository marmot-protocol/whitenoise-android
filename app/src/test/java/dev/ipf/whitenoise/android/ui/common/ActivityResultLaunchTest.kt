package dev.ipf.whitenoise.android.ui.common

import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** #6392: a launch that finds no app to answer it reports that through its callback instead of crashing. */
@RunWith(RobolectricTestRunner::class)
class ActivityResultLaunchTest {
    /** A launch that Android accepts reports success and never calls the unavailable callback. */
    @Test
    fun acceptedLaunchReportsSuccess() {
        val launcher = FakeLauncher<Array<String>>(ActivityResultContracts.OpenDocument())
        var unavailable = 0

        val launched = launcher.launchOrElse(arrayOf("image/*")) { unavailable++ }

        assertTrue(launched)
        assertEquals(0, unavailable)
        assertEquals(listOf("image/*"), launcher.inputs.single().toList())
    }

    /** A launch with no app to answer it calls the unavailable callback once and reports failure. */
    @Test
    fun missingActivityCallsTheUnavailableCallback() {
        val launcher = FakeLauncher<Array<String>>(ActivityResultContracts.OpenDocument(), ActivityNotFoundException())
        var unavailable = 0

        val launched = launcher.launchOrElse(arrayOf("image/*")) { unavailable++ }

        assertFalse(launched)
        assertEquals(1, unavailable)
    }

    /** Only a missing activity is handled; any other launch failure still reaches the caller. */
    @Test
    fun otherLaunchFailuresStillPropagate() {
        val launcher = FakeLauncher<Array<String>>(ActivityResultContracts.OpenDocument(), SecurityException())
        var unavailable = 0

        assertThrows(SecurityException::class.java) { launcher.launchOrElse(arrayOf("image/*")) { unavailable++ } }

        assertEquals(0, unavailable)
    }

    /** The photo picker helper asks for a single image, never a video. */
    @Test
    fun photoPickerHelperAsksForImagesOnly() {
        val launcher = FakeLauncher<PickVisualMediaRequest>(ActivityResultContracts.PickVisualMedia())

        assertTrue(launcher.pickImageOrElse { error("the picker is available") })

        assertEquals(ActivityResultContracts.PickVisualMedia.ImageOnly, launcher.inputs.single().mediaType)
    }

    /** Records each input and throws [failure], when set, as the platform would. */
    private class FakeLauncher<I>(
        override val contract: ActivityResultContract<I, *>,
        private val failure: RuntimeException? = null,
    ) : ActivityResultLauncher<I>() {
        val inputs = mutableListOf<I>()

        /** Records [input], then fails with [failure] if one was given. */
        override fun launch(
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            inputs += input
            failure?.let { throw it }
        }

        /** Nothing to release. */
        override fun unregister() = Unit
    }
}
