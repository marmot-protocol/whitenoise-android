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
class ConversationDictationScopedDisclosureTest : ConversationDictationControllerHarness() {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun clearPreferences() {
        preferences().edit().clear().commit()
    }

    /** Accepting disclosure for (pkgA, sigA) authorizes only (pkgA, sigA), not (pkgB, sigB) or (pkgA, sigB). */
    @Test
    fun disclosureAcceptanceIsScopedToPackageAndSignerDigest() {
        val platform = FakePlatform(providerPackage = "org.alpha", providerSignerSha256 = SIG_A)
        val controller = newController(platform)

        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        assertEquals(
            DictationDisclosureIdentity("org.alpha", SIG_A),
            (controller.state as ConversationDictationState.DisclosureRequired).disclosureIdentity,
        )
        controller.acceptDisclosure()
        assertTrue(controller.state is ConversationDictationState.Starting)
        controller.cancel()

        controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
        assertTrue(controller.state is ConversationDictationState.Starting)
        controller.cancel()

        listOf("org.beta" to SIG_B, "org.alpha" to SIG_B).forEach { (pkg, sig) ->
            platform.providerPackage = pkg
            platform.providerSignerSha256 = sig
            controller.requestStart(ACCOUNT, GROUP, TextFieldValue())
            assertEquals(
                DictationDisclosureIdentity(pkg, sig),
                (controller.state as ConversationDictationState.DisclosureRequired).disclosureIdentity,
            )
            controller.cancel()
        }
    }

    /** The retired install-wide boolean never authorizes a third-party provider and is removed on write. */
    @Test
    fun legacyInstallWideBooleanDoesNotAuthorizeThirdPartyProvider() {
        preferences().edit().putBoolean(ConversationDictationController.DISCLOSURE_ACCEPTED_KEY, true).commit()
        val controller = newController(FakePlatform(providerPackage = "org.alpha", providerSignerSha256 = SIG_A))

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
        val controller = newController(FakePlatform(providerPackage = "org.alpha", providerSignerSha256 = null))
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
            providerDisclosureAccepted = { ConversationDictationDisclosureStore.isAccepted(context, it) },
            markProviderDisclosureAccepted = { ConversationDictationDisclosureStore.markAccepted(context, it) },
        )

    private fun preferences(): android.content.SharedPreferences {
        val name = CONVERSATION_DICTATION_PREFERENCES_NAME
        return context.getSharedPreferences(name, Context.MODE_PRIVATE)
    }

    private companion object {
        val SIG_A = "aa".repeat(32)
        val SIG_B = "bb".repeat(32)
    }
}
