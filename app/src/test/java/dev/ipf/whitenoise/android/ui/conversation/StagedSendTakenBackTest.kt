package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import kotlinx.coroutines.Job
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
            fixture.dictateWith(composer, this) { true }
            awaitUntil("the photos to be published") { "publish spoken" in fixture.events }

            assertEquals(listOf("claimed", "published"), fixture.events.take(2))
            assertTrue("accepted true" in fixture.events)
            assertEquals(1, fixture.events.count { it == "claimed" })
            assertEquals(1, fixture.events.count { it.startsWith("publish ") })
            assertTrue(composer.pendingMediaSlots.isEmpty())
        }

    /**
     * Cancel during the copy of a slow album takes the caption back, although the copy still runs to its limit.
     * Nothing is sent, and the photos stay ready for the next dictation.
     */
    @Test
    fun aCancelWhileASlowAlbumIsCopiedSendsNothing() =
        earlyPhotoConversation(providerReadTimeoutMs = IDLE_MS) { fixture ->
            PickedPhotoProvider.stallReads()
            val composer = fixture.slowComposer(this, photos = 2)
            val staged = composer.pendingMediaSlots
            val opensBeforeSend = PickedPhotoProvider.opens.get()
            var cancelled = false
            val dictation = fixture.dictateWith(composer, this) { !cancelled }
            awaitUntil("Send copying the album") { PickedPhotoProvider.opens.get() > opensBeforeSend }
            assertTrue("the caption is still the dictation's", fixture.events.isEmpty())

            cancelled = true
            dictation.cancel()
            awaitUntil("the send to be refused", PATIENT_ROUNDS) { !composer.sendClaim.isHeld }
            assertEquals(listOf("claimed"), fixture.events)
            fixture.assertNothingSent()

            PickedPhotoProvider.stopStalling()
            awaitUntil("the photos prepared", PATIENT_ROUNDS) { !composer.mediaDraftState.isPreparing }
            assertEquals(staged, composer.pendingMediaSlots)
            fixture.events.clear()
            fixture.dictateWith(composer, this) { true }
            awaitUntil("the photos to be published", PATIENT_ROUNDS) { "publish spoken" in fixture.events }
            assertEquals(1, fixture.events.count { it.startsWith("publish ") })
        }

    /**
     * A slow album is handed over once Send stops copying it. Its photos are then read with the long wait, and a
     * Cancel that comes this late belongs to the visible message, so the dictation's own changes nothing.
     */
    @Test
    fun aSlowAlbumIsHandedOverBeforeItsLongWait() =
        earlyPhotoConversation(providerReadTimeoutMs = IDLE_MS) { fixture ->
            repeat(2) { PickedPhotoProvider.downloads["$it"] = 3 * IDLE_MS }
            val composer = fixture.slowComposer(this, photos = 2)
            var wanted = true
            fixture.dictateWith(composer, this) { wanted }
            awaitUntil("the handover", PATIENT_ROUNDS) { "published" in fixture.events }
            assertEquals(listOf("claimed", "published"), fixture.events.take(2))
            assertTrue("no photo has uploaded yet", fixture.events.none { it.startsWith("upload ") })

            wanted = false
            awaitUntil("operation finished", PATIENT_ROUNDS) { fixture.hasEnded }
            val upload = "upload " + List(2) { "${PICKED_WIDTH + it}x30" }.joinToString()
            assertEquals(listOf("claimed", "published", "accepted true", upload, "publish spoken"), fixture.events)
        }

    /** Send holds a slow album for less time than a dictation waits for its handover, so it is never cut off. */
    @Test
    fun aSlowAlbumFitsInTheDictationsWait() {
        assertTrue(DEFAULT_PROVIDER_READ_TIMEOUT_MS < ConversationDictationController.PROCESSING_TIMEOUT_MILLIS)
    }

    /** Refuses the handover of [photos] sent with a dictated caption, and expects an untouched chat and no notice. */
    private fun EarlyPhotoFixture.assertTakenBack(
        scope: TestScope,
        photos: Int,
    ) {
        val composer = preparedComposer(scope, photos)
        val staged = composer.pendingMediaSlots
        dictateWith(composer, scope) { false }
        scope.awaitUntil("the send to be refused") { "accepted false" in events }

        assertEquals(listOf("claimed", "accepted false"), events)
        assertEquals(staged, composer.pendingMediaSlots)
        assertEquals("the composer keeps its stored photos", photos, draftRows.size)
        assertNothingSent()
    }

    /** The refused send left no message, no stored operation, no copies of its own and no notice. */
    private fun EarlyPhotoFixture.assertNothingSent() {
        assertNull(operation)
        assertTrue("the send's own copies are deleted", copies.isEmpty())
        assertEquals(0, controller.timeline.size)
        assertNull("the dictation reports its own outcome", state.toast)
    }

    /** A composer whose [photos] still wait for a slow provider, which Send no longer waits for. */
    private fun EarlyPhotoFixture.slowComposer(
        scope: TestScope,
        photos: Int,
    ): ConversationStagedAttachments {
        val composer = composerWith(List(photos) { photo(it) })
        val draft = composer.mediaDraftState
        scope.awaitUntil("Send available") {
            draft.isPreparing && !draft.blocksSend(composer.pendingMediaSlots, emptyList(), isReply = false)
        }
        return composer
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

    /** Dictates over the staged photos through the sender [composer] registers, where [claim] answers the handover. */
    private fun EarlyPhotoFixture.dictateWith(
        composer: ConversationStagedAttachments,
        scope: TestScope,
        claim: () -> Boolean,
    ): Job {
        val drops = ComposerImageDropImport(scope.backgroundScope, { "" }, { uri, _ -> uri }, {})
        val claimHandover = {
            events += "claimed"
            claim()
        }
        return scope.launch {
            val accepted =
                composer.registeredSender(drops).sendWithCaption("spoken", claimHandover) { events += "published" }
            events += "accepted $accepted"
        }
    }

    private companion object {
        /** An idle limit that ends a stalled read soon and still lets a slow machine finish a healthy one. */
        const val IDLE_MS = 1_000L

        /** Enough rounds of at least a millisecond for a send that waits several limits for its provider. */
        const val PATIENT_ROUNDS = 30_000
    }
}
