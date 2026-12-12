package dev.ipf.whitenoise.android.updates

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUpdateNavigationTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun acceptsOnlyAuthenticatedUpdateIntentsMintedByAppUpdateNavigation() {
        val tokens = NotificationTapTokens.create(context)
        val token = AppUpdateNavigation.issueToken(context, "2026.6.20")
        val minted = Intent()
        AppUpdateNavigation.applyToIntent(minted, "2026.6.20", token)
        assertTrue(AppUpdateNavigation.isUpdateTap(minted, tokens))

        // Forged intent with matching URI but missing or wrong token must be rejected.
        assertFalse(
            AppUpdateNavigation.isUpdateTap(
                Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE, Uri.parse("darkmatter-update://available/2026.6.20")),
                tokens,
            ),
        )
        val wrongVersion = Intent()
        AppUpdateNavigation.applyToIntent(wrongVersion, "2026.6.21", token)
        assertFalse(AppUpdateNavigation.isUpdateTap(wrongVersion, tokens))

        assertFalse(AppUpdateNavigation.isUpdateTap(Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE), tokens))
        assertFalse(
            AppUpdateNavigation.isUpdateTap(
                Intent(
                    AppUpdateNavigation.ACTION_OPEN_UPDATE,
                    Uri.parse("https://zapstore.dev/apps/org.parres.darkmatter"),
                ),
                tokens,
            ),
        )
        assertFalse(
            AppUpdateNavigation.isUpdateTap(
                Intent(AppUpdateNavigation.ACTION_OPEN_UPDATE, Uri.parse("darkmatter-update://other/2026.6.20")),
                tokens,
            ),
        )
    }
}
