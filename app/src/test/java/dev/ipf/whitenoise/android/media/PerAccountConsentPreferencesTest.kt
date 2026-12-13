package dev.ipf.whitenoise.android.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PerAccountConsentPreferencesTest {
    /** Literal file names pin the stored choices, so renaming a constant cannot silently reset every user's consent. */
    @Test
    fun factoriesReadChoicesFromTheShippedFileNames() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        listOf("whitenoise.public_jpeg_previews", "whitenoise.remote_giphy_auto_load").forEach { fileName ->
            context
                .getSharedPreferences(fileName, Context.MODE_PRIVATE)
                .edit()
                .putBoolean("alice", true)
                .commit()
        }
        assertTrue(publicJpegPreviewPreferences(context) { true }.enabled("alice"))
        assertTrue(remoteGiphyAutoLoadPreferences(context) { true }.enabled("alice"))
    }
}
