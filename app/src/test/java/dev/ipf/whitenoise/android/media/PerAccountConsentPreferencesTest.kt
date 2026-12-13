package dev.ipf.whitenoise.android.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PerAccountConsentPreferencesTest {
    /**
     * Literal file names pin the stored choices, so renaming a constant cannot silently reset every user's consent.
     * A distinct account per file also fails the test if the two stores swap or share a file.
     */
    @Test
    fun factoriesReadChoicesFromTheirOwnShippedFileNames() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        seed(context, "whitenoise.public_jpeg_previews", "alice")
        seed(context, "whitenoise.remote_giphy_auto_load", "bob")
        val previews = publicJpegPreviewPreferences(context) { true }
        val remoteGiphy = remoteGiphyAutoLoadPreferences(context) { true }
        assertTrue(previews.enabled("alice"))
        assertFalse(previews.enabled("bob"))
        assertTrue(remoteGiphy.enabled("bob"))
        assertFalse(remoteGiphy.enabled("alice"))
    }

    /** Clears [fileName] and stores an explicit opt-in for [accountId] only. */
    private fun seed(
        context: Context,
        fileName: String,
        accountId: String,
    ) {
        context
            .getSharedPreferences(fileName, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putBoolean(accountId, true)
            .commit()
    }
}
