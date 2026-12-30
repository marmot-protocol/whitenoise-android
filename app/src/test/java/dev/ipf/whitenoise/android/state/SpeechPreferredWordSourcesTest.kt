package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Speech hints name only the people and title of the chat being spoken into, from memory alone (#5810). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class SpeechPreferredWordSourcesTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** Member names come before the group's title, and the app's own vocabulary comes last. */
    @Test
    fun theChatsOwnNamesComeFirst() {
        val app = openChat()

        val words = app.preferredSpeechWordCandidates(ACCOUNT_REF, GROUP_ID).toList()

        assertEquals("Grace Hopper", words.first())
        assertEquals(listOf("White Noise", "Marmot", "Nostr"), words.takeLast(3))
    }

    /** A nickname the user gave someone is private, so the speech app only hears the published name. */
    @Test
    fun aPrivateNicknameIsNeverOffered() {
        val app = openChat()
        app.setContactNickname(PEER_ID, "Secret nickname")

        val words = app.preferredSpeechWordCandidates(ACCOUNT_REF, GROUP_ID).toList()

        assertEquals(false, words.any { "Secret" in it })
        assertEquals("Grace Hopper", words.first())
    }

    /** Another chat, another account and a chat that is not in memory give away no names. */
    @Test
    fun otherChatsAndAccountsOfferNoNames() {
        val app = openChat()
        val vocabulary = listOf("White Noise", "Marmot", "Nostr")

        assertEquals(vocabulary, app.preferredSpeechWordCandidates(ACCOUNT_REF, "ff".repeat(32)).toList())
        assertEquals(vocabulary, app.preferredSpeechWordCandidates("another-account", GROUP_ID).toList())
    }

    /** Opens the fixture's chat with its members loaded and its peer's published name already in memory. */
    private fun openChat(): WhiteNoiseAppState {
        val fixture = fixture()
        fixture.conversationController.members = members()
        fixture.appState.profiles.seedPresentationForTest(PEER_ID, ProfilePresentation("Grace Hopper", null))
        return fixture.appState
    }
}
