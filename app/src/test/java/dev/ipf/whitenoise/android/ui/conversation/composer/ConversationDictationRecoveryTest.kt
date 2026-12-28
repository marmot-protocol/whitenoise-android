package dev.ipf.whitenoise.android.ui.conversation.composer

import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import org.junit.Assert.assertEquals
import org.junit.Test

/** Each dictation failure maps to the single in-app action that can clear it. */
class ConversationDictationRecoveryTest {
    /** A provider or model problem is fixed in the speech app, so trying again here would only repeat it. */
    @Test
    fun unusableProviderOffersItsOwnSetupInsteadOfRetry() {
        listOf(
            ConversationDictationFailure.ProviderAccessRejected,
            ConversationDictationFailure.ProviderUnavailable,
            ConversationDictationFailure.SpeechModelNeeded,
            ConversationDictationFailure.SpeechModelDownloading,
            ConversationDictationFailure.SpeechLanguageUnsupported,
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
