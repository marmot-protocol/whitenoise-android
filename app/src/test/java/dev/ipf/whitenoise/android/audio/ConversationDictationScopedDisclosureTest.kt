package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.content.Context
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies that non-verified dictation disclosure acceptance is scoped to `(packageName, signerSha256)`
 * so accepting one third-party dictation app never auto-accepts another package or a re-signed replacement.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationScopedDisclosureTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun clearPreferences() {
        preferences().edit().clear().commit()
    }

    /** Accepting disclosure for (pkgA, sigA) authorizes only (pkgA, sigA), not (pkgB, sigB) or (pkgA, sigB). */
    @Test
    fun disclosureAcceptanceIsScopedToPackageAndSignerDigest() {
        val platform = ScopedFakePlatform(providerPackage = "org.alpha", signerSha256 = SIG_A)
        val controller = newController(platform)

        // First use for (org.alpha, SIG_A) requires disclosure.
        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        val firstDisclosure = controller.state as ConversationDictationState.DisclosureRequired
        assertEquals(DictationDisclosureIdentity("org.alpha", SIG_A), firstDisclosure.disclosureIdentity)
        controller.acceptDisclosure()
        assertTrue(controller.state is ConversationDictationState.Starting)
        controller.cancel()

        // Subsequent use for the same (org.alpha, SIG_A) skips disclosure.
        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        assertTrue(controller.state is ConversationDictationState.Starting)
        controller.cancel()

        // Switching to a different package (org.beta, SIG_B) requires fresh disclosure.
        platform.providerPackage = "org.beta"
        platform.signerSha256 = SIG_B
        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        val otherPackageDisclosure = controller.state as ConversationDictationState.DisclosureRequired
        assertEquals(DictationDisclosureIdentity("org.beta", SIG_B), otherPackageDisclosure.disclosureIdentity)
        controller.cancel()

        // Re-signed replacement of the original package (org.alpha, SIG_B) requires fresh disclosure.
        platform.providerPackage = "org.alpha"
        platform.signerSha256 = SIG_B
        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        val resignedDisclosure = controller.state as ConversationDictationState.DisclosureRequired
        assertEquals(DictationDisclosureIdentity("org.alpha", SIG_B), resignedDisclosure.disclosureIdentity)
        controller.cancel()
    }

    /** The retired install-wide boolean never authorizes a third-party provider and is removed on write. */
    @Test
    fun legacyInstallWideBooleanDoesNotAuthorizeThirdPartyProvider() {
        preferences()
            .edit()
            .putBoolean(ConversationDictationController.DISCLOSURE_ACCEPTED_KEY, true)
            .commit()
        val platform = ScopedFakePlatform(providerPackage = "org.alpha", signerSha256 = SIG_A)
        val controller = newController(platform)

        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        assertTrue(controller.state is ConversationDictationState.DisclosureRequired)

        controller.acceptDisclosure()
        assertFalse(preferences().contains(ConversationDictationController.DISCLOSURE_ACCEPTED_KEY))
        assertTrue(
            ConversationDictationDisclosureStore.isAccepted(
                preferences(),
                DictationDisclosureIdentity("org.alpha", SIG_A),
            ),
        )
    }

    /** Missing package name or missing signer digest fails closed and never persists durable acceptance. */
    @Test
    fun missingSignerDigestAlwaysRequiresDisclosureAndNeverPersistsAcceptance() {
        val platform = ScopedFakePlatform(providerPackage = "org.alpha", signerSha256 = null)
        val controller = newController(platform)

        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        assertTrue(controller.state is ConversationDictationState.DisclosureRequired)
        controller.acceptDisclosure()
        controller.cancel()

        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        assertTrue(controller.state is ConversationDictationState.DisclosureRequired)
        assertTrue(
            preferences()
                .getStringSet(ConversationDictationDisclosureStore.ACCEPTED_PROVIDERS_KEY, emptySet())
                .orEmpty()
                .isEmpty(),
        )
    }

    private fun newController(platform: ConversationDictationPlatform): ConversationDictationController =
        ConversationDictationController(
            platform = platform,
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue(), 0) },
            writeDraft = { _, _, _, _ -> 0L },
            providerDisclosureAccepted = { identity ->
                ConversationDictationDisclosureStore.isAccepted(context, identity)
            },
            markProviderDisclosureAccepted = { identity ->
                ConversationDictationDisclosureStore.markAccepted(context, identity)
            },
        )

    private fun preferences(): android.content.SharedPreferences {
        val prefsName = CONVERSATION_DICTATION_PREFERENCES_NAME
        return context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    }

    private companion object {
        const val ACCOUNT = "acct-1"
        const val GROUP = "group-1"
        val SIG_A = "aa".repeat(32)
        val SIG_B = "bb".repeat(32)
    }
}

private class ScopedFakePlatform(
    var providerPackage: String?,
    var signerSha256: String?,
    var verifiedOffline: Boolean = false,
) : ConversationDictationPlatform {
    override fun hasRecordAudioPermission(): Boolean = true

    override fun recognitionAvailable(): Boolean = true

    override fun speechProviderPackage(): String? = providerPackage

    override fun speechProviderSignerSha256(): String? = signerSha256

    override fun isVerifiedOfflineSpeechProvider(): Boolean = verifiedOffline

    override fun createSession(listener: ConversationDictationRecognitionListener) =
        object : ConversationDictationRecognitionSession {
            override fun start() = Unit

            override fun stop() = Unit

            override fun cancel() = Unit

            override fun destroy() = Unit
        }
}
