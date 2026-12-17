package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.DictationProviderRecoveryGuidance
import dev.ipf.whitenoise.android.audio.OFFLINE_SPEECH_TO_TEXT_PACKAGE
import dev.ipf.whitenoise.android.audio.OFFLINE_SPEECH_TO_TEXT_SIGNER
import dev.ipf.whitenoise.android.audio.SpeechProviderInstallation
import dev.ipf.whitenoise.android.audio.dictationProviderRecoveryGuidance
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Verifies dictation setup recovery copy requires the pinned Offline Speech to Text certificate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationRecoveryGuidanceTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun providerUnavailableResourceDistinguishesAbsentUnverifiedAndVerifiedInstallations() {
        val unsignedInstallation = SpeechProviderInstallation(null, 1L, 2L, 1L)
        val wrongSignerInstallation = SpeechProviderInstallation("0".repeat(64), 1L, 2L, 1L)
        val verifiedInstallation = SpeechProviderInstallation(OFFLINE_SPEECH_TO_TEXT_SIGNER, 1L, 2L, 1L)

        assertEquals(
            DictationProviderRecoveryGuidance.MissingOfflineProvider,
            dictationProviderRecoveryGuidance(chosenPackage = null, offlineInstallation = null),
        )
        assertEquals(
            DictationProviderRecoveryGuidance.GenericUnavailable,
            dictationProviderRecoveryGuidance(chosenPackage = null, offlineInstallation = unsignedInstallation),
        )
        assertEquals(
            DictationProviderRecoveryGuidance.GenericUnavailable,
            dictationProviderRecoveryGuidance(chosenPackage = null, offlineInstallation = wrongSignerInstallation),
        )
        assertEquals(
            DictationProviderRecoveryGuidance.VerifiedOfflineSetupNeeded,
            dictationProviderRecoveryGuidance(chosenPackage = null, offlineInstallation = verifiedInstallation),
        )
        assertEquals(
            DictationProviderRecoveryGuidance.GenericUnavailable,
            dictationProviderRecoveryGuidance(
                chosenPackage = "com.example.other",
                offlineInstallation = verifiedInstallation,
            ),
        )
    }

    @Test
    fun absentOfflineSpeechPackageShowsInstallGuidance() {
        renderFailureLabel()
        composeRule.onNodeWithText(context.getString(R.string.dictation_provider_missing)).assertIsDisplayed()
        composeRule.onAllNodesWithText(context.getString(R.string.dictation_provider_setup_needed)).assertCountEquals(0)
    }

    @Test
    fun unreadableOfflineSpeechSignatureNeverShowsSetupGuidance() {
        installOfflineSpeechPackage()
        renderFailureLabel()
        composeRule.onNodeWithText(context.getString(R.string.dictation_provider_unavailable)).assertIsDisplayed()
        composeRule.onAllNodesWithText(context.getString(R.string.dictation_provider_setup_needed)).assertCountEquals(0)
    }

    @Test
    fun incorrectOfflineSpeechSignerNeverShowsSetupGuidance() {
        installOfflineSpeechPackage(Signature(byteArrayOf(1, 2, 3)))
        renderFailureLabel()
        composeRule.onNodeWithText(context.getString(R.string.dictation_provider_unavailable)).assertIsDisplayed()
        composeRule.onAllNodesWithText(context.getString(R.string.dictation_provider_setup_needed)).assertCountEquals(0)
    }

    private fun renderFailureLabel() {
        composeRule.setContent {
            WhiteNoiseTheme {
                Text(dictationFailureLabel(ConversationDictationFailure.ProviderUnavailable))
            }
        }
    }

    private fun installOfflineSpeechPackage(vararg signatures: Signature) {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = OFFLINE_SPEECH_TO_TEXT_PACKAGE
                applicationInfo = ApplicationInfo().apply { packageName = OFFLINE_SPEECH_TO_TEXT_PACKAGE }
                if (signatures.isNotEmpty()) {
                    signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(*signatures)) }
                }
            },
        )
    }
}
