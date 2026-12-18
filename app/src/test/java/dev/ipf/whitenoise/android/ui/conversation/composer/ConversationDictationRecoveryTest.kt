package dev.ipf.whitenoise.android.ui.conversation.composer

import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import org.junit.Assert.assertEquals
import org.junit.Test

/** Each dictation failure maps to the single in-app action that can clear it. */
class ConversationDictationRecoveryTest {
    @Test
    fun unusableProviderOffersItsOwnSetupInsteadOfRetry() {
        listOf(
            ConversationDictationFailure.ProviderAccessRejected,
            ConversationDictationFailure.ProviderUnavailable,
        ).forEach { reason ->
            assertEquals(
                ConversationDictationRecovery.SpeechProviderSetup,
                dictationFailureRecovery(reason),
            )
        }
    }

    @Test
    fun permanentMicrophoneDenialStillOffersAppSettings() {
        assertEquals(
            ConversationDictationRecovery.AppSettings,
            dictationFailureRecovery(ConversationDictationFailure.PermissionPermanentlyDenied),
        )
    }

    @Test
    fun transientFailuresStillOfferRetry() {
        listOf(
            ConversationDictationFailure.NoSpeech,
            ConversationDictationFailure.NoMatch,
            ConversationDictationFailure.Network,
            ConversationDictationFailure.RecognizerBusy,
            ConversationDictationFailure.TimedOut,
            ConversationDictationFailure.MicrophoneInUse,
            ConversationDictationFailure.MicrophoneMuted,
            ConversationDictationFailure.PermissionDenied,
            ConversationDictationFailure.ProviderDisconnected,
            ConversationDictationFailure.Unknown,
        ).forEach { reason ->
            assertEquals(
                ConversationDictationRecovery.Retry,
                dictationFailureRecovery(reason),
            )
        }
    }
}
