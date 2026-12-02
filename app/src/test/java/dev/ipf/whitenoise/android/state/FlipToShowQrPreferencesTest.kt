package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FlipToShowQrPreferencesTest {
    @Test fun optInIsOffByDefaultSurvivesRecreationAndResets() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = context.getSharedPreferences("flip-to-show-qr-test", Context.MODE_PRIVATE)
        storage.edit().clear().commit()
        val preferences = SwipePreferences(storage)
        assertFalse(preferences.state.flipToShowQr)
        preferences.setPullUnread(false)
        preferences.setFlipToShowQr(true)
        val recreated = SwipePreferences(storage)
        assertTrue(recreated.state.flipToShowQr)
        assertFalse(recreated.state.pullUnread)
        recreated.reset()
        assertFalse(SwipePreferences(storage).state.flipToShowQr)
        assertEquals(SwipePreferenceState(), SwipePreferences(storage).state)
    }
}
