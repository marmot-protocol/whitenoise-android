package dev.ipf.whitenoise.android.updates

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUpdateNavigationTest {
    @Test
    fun acceptsOnlyUpdateIntentsMintedByAppUpdateNavigation() {
        val tokens = NotificationTapTokens.create(ApplicationProvider.getApplicationContext())
        val minted = Intent()
        AppUpdateNavigation.applyToIntent(minted, "2026.6.20", tokens)
        assertTrue(AppUpdateNavigation.isUpdateTap(minted, tokens))

        val unstamped = Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE, minted.data)
        assertFalse(
            "another app can copy the shape but not the token",
            AppUpdateNavigation.isUpdateTap(unstamped, tokens),
        )

        assertFalse(AppUpdateNavigation.isUpdateTap(Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE), tokens))
        assertFalse(
            AppUpdateNavigation.isUpdateTap(
                Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE, Uri.parse("https://zapstore.dev/apps/org.parres.darkmatter")),
                tokens,
            ),
        )
        assertFalse(
            AppUpdateNavigation.isUpdateTap(
                Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE, Uri.parse("darkmatter-update://other/2026.6.20"))
                    .also { tokens.stamp(it, "app-update") },
                tokens,
            ),
        )
    }
}
