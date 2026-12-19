package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which media sends a media session reset carries across an account switch, sign-out or wipe (#5666). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MediaSessionSendsTest {
    private val appState = mediaSendReconciliationAppState()

    /** A switch lets every send finish for its account and drops only conversations with nothing in flight. */
    @Test
    fun aSwitchCancelsNoSendAndEndsOnlyIdleConversations() {
        val composer = send("composer", RetainedDraftHandling.COMPOSER_SELECTION)
        val chunk = send("collection", RetainedDraftHandling.COLLECTION_CHUNK)
        val uploading =
            Job().also {
                appState.inFlightMediaUploads.track(conversation("uploading"), "upload", it)
            }
        appState.retainedConversationStates.optimisticMessages(ACCOUNT_REF, "uploading")
        appState.retainedConversationStates.optimisticMessages(ACCOUNT_REF, "idle")

        appState.endMediaSessionSends(endedAccount = null)

        assertFalse(composer.isCancelled)
        assertFalse(chunk.isCancelled)
        assertFalse(uploading.isCancelled)
        assertEquals(setOf(conversation("composer"), conversation("collection"), conversation("uploading")), retained())
    }

    /** Sign-out cancels the departing account's sends and leaves another account's sends running. */
    @Test
    fun signingOutEndsThatAccountsSendsAndKeepsAnotherAccountsSends() {
        val signedOut = send("composer", RetainedDraftHandling.COMPOSER_SELECTION)
        val other = send("other", RetainedDraftHandling.LEGACY, account = "bob")

        appState.endMediaSessionSends(endedAccount = ACCOUNT_REF)

        assertTrue(signedOut.isCancelled)
        assertFalse(other.isCancelled)
        assertEquals(setOf(RetainedConversationStates.key("bob", "other")), retained())
    }

    /** A wipe of a background account cancels only that account's sends. */
    @Test
    fun aBackgroundWipeEndsOnlyTheWipedAccountsSends() {
        val wiped = send("wiped", RetainedDraftHandling.COLLECTION_CHUNK, account = "bob")
        val active = send("active", RetainedDraftHandling.COLLECTION_CHUNK)

        appState.endAccountMediaSends("bob")

        assertTrue(wiped.isCancelled)
        assertFalse(active.isCancelled)
        assertEquals(setOf(conversation("active")), retained())
    }

    /** A cleanup revision can exist before a conversation has any retained send state. */
    @Test
    fun aBackgroundWipeClearsOnlyItsAccountsCleanupRevisions() {
        val states = appState.retainedConversationStates
        states.recordNativeComposerCleanup(ACCOUNT_REF, "active")
        states.recordNativeComposerCleanup("bob", "wiped")
        val activeRevision = states.nativeComposerCleanupRevision(ACCOUNT_REF, "active")

        appState.endAccountMediaSends("bob")

        assertTrue(activeRevision > 0L)
        assertEquals(activeRevision, states.nativeComposerCleanupRevision(ACCOUNT_REF, "active"))
        assertEquals(0L, states.nativeComposerCleanupRevision("bob", "wiped"))
    }

    /** Retains one media send in [groupIdHex] and tracks a running job for it. */
    private fun send(
        groupIdHex: String,
        handling: RetainedDraftHandling,
        account: String = ACCOUNT_REF,
    ): Job {
        val upload = RetainedMediaUpload(emptyList(), null).apply { draftHandling = handling }
        appState.retainedConversationStates.retainedMediaUploads(account, groupIdHex).put("upload", upload)
        return Job().also {
            appState.inFlightMediaUploads.track(RetainedConversationStates.key(account, groupIdHex), "upload", it)
        }
    }

    /** The retained-state key of [groupIdHex] for the test's account. */
    private fun conversation(groupIdHex: String) = RetainedConversationStates.key(ACCOUNT_REF, groupIdHex)

    /** Every conversation that still has retained state. */
    private fun retained() = appState.retainedConversationStates.conversationsWhere { _, _ -> true }
}
