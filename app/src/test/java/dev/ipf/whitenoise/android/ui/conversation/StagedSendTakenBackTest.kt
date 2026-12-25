package dev.ipf.whitenoise.android.ui.conversation

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A dictated caption can be taken back until the first message of its attachments is published (#5926). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StagedSendTakenBackTest {
    /** One prepared photo stays on the shelf when its caption is taken back while the send is prepared. */
    @Test
    fun aSinglePhotoStaysStaged() = earlyPhotoConversation { it.assertTakenBack(this, photos = 1) }

    /** Several photos are journaled before their first message, and that record goes with the refused send. */
    @Test
    fun severalPhotosStayStagedAndLeaveNoStoredSend() {
        earlyPhotoConversation { it.assertTakenBack(this, photos = 3) }
    }

    /** The handover is asked once and settled before any photo uploads, so the controls close without waiting. */
    @Test
    fun anAcceptedHandoverPrecedesTheUpload() =
        earlyPhotoConversation { fixture ->
            val composer = fixture.preparedComposer(this, photos = 2)
            fixture.dictateWith(composer, this, claim = true)
            awaitUntil("the photos to be published") { "publish spoken" in fixture.events }

            assertEquals(listOf("claimed", "published"), fixture.events.take(2))
            assertTrue("accepted true" in fixture.events)
            assertEquals(1, fixture.events.count { it == "claimed" })
            assertEquals(1, fixture.events.count { it.startsWith("publish ") })
            assertTrue(composer.pendingMediaSlots.isEmpty())
        }

    /** Refuses the handover of [photos] sent with a dictated caption, and expects an untouched chat and no notice. */
    private fun EarlyPhotoFixture.assertTakenBack(
        scope: TestScope,
        photos: Int,
    ) {
        val composer = preparedComposer(scope, photos)
        val staged = composer.pendingMediaSlots
        dictateWith(composer, scope, claim = false)
        scope.awaitUntil("the send to be refused") { "accepted false" in events }

        assertEquals(listOf("claimed", "accepted false"), events)
        assertEquals(staged, composer.pendingMediaSlots)
        assertEquals("the composer keeps its stored photos", photos, draftRows.size)
        assertNull(operation)
        assertTrue("the send's own copies are deleted", copies.isEmpty())
        assertEquals(0, controller.timeline.size)
        assertNull("the dictation reports its own outcome", state.toast)
    }

    /** A composer whose [photos] are ready to send. */
    private fun EarlyPhotoFixture.preparedComposer(
        scope: TestScope,
        photos: Int,
    ): ConversationStagedAttachments {
        val slots = List(photos) { photo(it) }
        val composer = composerWith(slots)
        scope.awaitUntil("the photos prepared") { draftRows.size == photos && !composer.mediaDraftState.isPreparing }
        return composer
    }

    /** Dictates over the staged photos through the sender [composer] registers, noting what its owner is asked. */
    private fun EarlyPhotoFixture.dictateWith(
        composer: ConversationStagedAttachments,
        scope: TestScope,
        claim: Boolean,
    ) {
        val drops = ComposerImageDropImport(scope.backgroundScope, { "" }, { uri, _ -> uri }, {})
        val claimHandover = {
            events += "claimed"
            claim
        }
        scope.launch {
            val accepted =
                composer.registeredSender(drops).sendWithCaption("spoken", claimHandover) { events += "published" }
            events += "accepted $accepted"
        }
    }
}
