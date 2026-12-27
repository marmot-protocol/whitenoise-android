package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Guards essential safety and privacy disclosures across onboarding, push, secret-key, and TTS warnings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class SafetyCopyPreservationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Recovery explanation preserves the requirement to have access to the profile's private key or signer app. */
    @Test fun recoveryExplanationPreservesSignerAccessPrerequisite() {
        val copy = context.getString(R.string.onboarding_recover_setup_explanation)
        assertTrue("Expected access prerequisite in '$copy'", copy.contains("access to", ignoreCase = true))
        assertTrue("Expected private key or signer app in '$copy'", copy.contains("private key or signer app"))
    }

    /** Push unavailable subtitle explicitly names Push notifications and compatible Google Play services. */
    @Test fun googlePlayPushSubtitlePreservesCompatibleRequirement() {
        val copy = context.getString(R.string.native_push_google_play_unavailable_subtitle)
        assertTrue("Expected Push notifications subject in '$copy'", copy.startsWith("Push notifications"))
        assertTrue(
            "Expected compatible Google Play services in '$copy'",
            copy.contains("compatible Google Play services"),
        )
    }

    /** Encrypted-key send dialog explicitly warns Support never asks for your private key or backup. */
    @Test fun encryptedSecretDialogExplicitlyNamesPrivateKeyInSupportWarning() {
        val copy = context.getString(R.string.composer_secret_send_body_ncryptsec)
        assertTrue(
            "Expected explicit private key mention in Support warning: '$copy'",
            copy.contains("White Noise Support will never ask for your private key"),
        )
    }

    /** TTS trust warning keeps decrypted-text disclosure and names F-Droid and Zapstore for offline engines. */
    @Test fun ttsWarningPreservesDecryptedTextAndOfflineStores() {
        val copy = context.getString(R.string.tts_warning_message)
        assertTrue("Expected decrypted message text in '$copy'", copy.contains("decrypted message text"))
        assertTrue("Expected F-Droid in '$copy'", copy.contains("F-Droid"))
        assertTrue("Expected Zapstore in '$copy'", copy.contains("Zapstore"))
    }
}
