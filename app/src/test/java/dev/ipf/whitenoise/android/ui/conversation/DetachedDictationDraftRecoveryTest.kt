package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.media.editor.FileBackedDraftNative
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.forgetDeletedGroup
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.ui.conversation.composer.conversationDictationDraftWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a detached dictation's collection gives back when it is dropped after it took the dictation (#6524): the words
 * as dictated, and nothing at all once the account or the chat was removed. [DetachedDictationAttachmentSendTest]
 * holds the sends themselves and the ordinary account switch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DetachedDictationDraftRecoveryTest {
    /**
     * A wipe removes the account with its collection, and the draft can no longer be read. Nothing of the dictation
     * is written into the removed account's draft, and nobody is told about a message of an account that is gone.
     */
    @Test
    fun aWipedAccountGetsNoWordsBack() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 3)
            val wipe: () -> Unit = {
                fixture.draft.beforeRead = { error("the account is wiped") }
                fixture.state.attachmentCollections.forgetAccount(fixture.account)
            }

            val sent = fixture.dictate(this, whenPending = wipe).await()
            awaitUntil("the collection followed to its end") { !fixture.followsACollection }
            fixture.draft.beforeRead = null

            assertTrue("the collection took the dictation", sent)
            assertEquals("", fixture.draftText)
            assertFalse("nobody is told", fixture.saidNotSent)
        }

    /**
     * An account switch drops the collection, and the wipe lands while the dropped collection's draft is being
     * read. That read fails, and the removed account still gets no words and no notice.
     */
    @Test
    fun aDraftReadThatAWipeOvertakesGivesNoWordsBack() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 3)
            val wipeDuringTheRead = {
                fixture.draft.beforeRead = {
                    if (fixture.operation == null) {
                        fixture.state.attachmentCollections.forgetAccount(fixture.account)
                        error("the account is wiped")
                    }
                }
                fixture.activateAccount("other")
            }

            val sent = fixture.dictate(this, atHandover = wipeDuringTheRead).await()
            awaitUntil("the collection followed to its end") { !fixture.followsACollection }
            fixture.draft.beforeRead = null

            assertTrue("the collection took the dictation", sent)
            assertEquals(listOf("handover", "pending"), fixture.events)
            assertEquals("", fixture.draftText)
            assertFalse("nobody is told", fixture.saidNotSent)
        }

    /**
     * Leave and Delete commits while the dropped collection's draft is being read, and the read returns the draft as
     * it was before. The deleted chat's cleared draft gets no words back, and nobody is told about its message.
     */
    @Test
    fun aChatDeletedWhileItsDraftIsReadGetsNoWordsBack() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val reading = AtomicBoolean(false)
            val deleted = CountDownLatch(1)
            val loseAFile = fixture.losingAFile(this) {}
            val holdTheDroppedCollectionsRead = {
                fixture.draft.beforeRead = {
                    if (fixture.operation == null && reading.compareAndSet(false, true)) {
                        deleted.await(DELETE_WAIT_SECONDS, TimeUnit.SECONDS)
                    }
                }
                loseAFile()
            }

            val sent = fixture.dictate(this, whenPending = holdTheDroppedCollectionsRead).await()
            awaitUntil("the dropped collection's draft read") { reading.get() }
            // What the local deletion runs on the main thread once MDK has deleted the chat, then its draft cleanup.
            fixture.state.forgetDeletedGroup(fixture.account, fixture.group)
            fixture.state.draftStore.replaceFromAuthoritative(fixture.account, fixture.group, null, null)
            deleted.countDown()
            awaitUntil("the collection followed to its end") { !fixture.followsACollection }
            fixture.draft.beforeRead = null

            assertTrue("the collection took the dictation", sent)
            assertEquals("", fixture.draftText)
            assertFalse("nobody is told", fixture.saidNotSent)
        }

    /** A sign-out or wipe that is running decides first: when it fails, the account keeps its draft and the words. */
    @Test
    fun aWipeThatFailsLeavesTheWordsToComeBack() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 3)
            val wipe = CompletableDeferred<Unit>()
            val teardown = fixture.state.accountSession.teardownSuppression
            val switchAsTheWipeStarts = {
                launch(start = CoroutineStart.UNDISPATCHED) { teardown.suppressing(fixture.account) { wipe.await() } }
                fixture.activateAccount("other")
            }

            val sent = fixture.dictate(this, atHandover = switchAsTheWipeStarts).await()
            awaitUntil("the collection dropped") { fixture.operation == null }
            assertEquals("nothing is written while the wipe runs", "", fixture.draftText)
            wipe.complete(Unit)
            awaitUntil("the words back in the draft") { fixture.draftText == "spoken" }

            assertTrue("the collection took the dictation", sent)
            assertTrue("the person is told", fixture.saidNotSent)
        }

    /**
     * The chat is open again when the dropped collection's words come back. Its editor reloads the draft, and a write
     * of the editor it showed before cannot replace the returned words.
     */
    @Test
    fun anOpenEditorsEarlierWriteCannotReplaceTheReturnedWords() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val dictation = fixture.state.conversationDictation
            var shownEditor: ((TextFieldValue, Boolean) -> Unit)? = null
            val loseAFile = fixture.losingAFile(this) {}
            val reopenThenLoseAFile = {
                // The writer an open composer of the chat holds, fenced by the revision it was shown at.
                val shownAt = dictation.completionRevision(fixture.account, fixture.group)
                shownEditor =
                    conversationDictationDraftWriter(dictation, fixture.account, fixture.group, shownAt) { value, _ ->
                        fixture.state.setDraft(fixture.account, fixture.group, value)
                    }
                loseAFile()
            }

            val sent = fixture.dictate(this, whenPending = reopenThenLoseAFile).await()
            assertTrue("the collection took the dictation", sent)
            awaitUntil("the words back in the draft") { fixture.draftText == "spoken" }
            requireNotNull(shownEditor)(TextFieldValue("typed before the reload"), true)

            assertEquals("spoken", fixture.draftText)
            assertTrue("the person is told", fixture.saidNotSent)
        }

    /**
     * Words typed in the reopened chat that happen to contain the dictated words, "spoken" in "outspoken", do not
     * stand for them: the dictated words go back ahead of the typing, with the notice.
     */
    @Test
    fun wordsInsideNewerTypingAreStillPutBack() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val loseAFile = fixture.losingAFile(this) {}
            val typeThenLoseAFile = {
                fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue("outspoken"))
                loseAFile()
            }

            val sent = fixture.dictate(this, whenPending = typeThenLoseAFile).await()
            assertTrue("the collection took the dictation", sent)
            awaitUntil("the collection followed to its end") { !fixture.followsACollection }

            assertEquals("spoken\noutspoken", fixture.draftText)
            assertTrue("the person is told", fixture.saidNotSent)
        }

    /** A frozen timeline cannot resolve an upload whose recorded token may still be accepted. */
    @Test
    fun freezingAfterRecordingTheTokenStillSettlesTheAcceptedDictation() {
        val native = FileBackedDraftNative()
        earlyPhotoConversation(runtime = AppMarmotRuntime("test", native.marmot)) { fixture ->
            fixture.leaveWith(this, photos = 2)
            fixture.draftRows.forEach(native::holdPhoto)
            assertEquals(2, native.attachmentIds.size)
            val uploading = CompletableDeferred<Unit>()
            fixture.installClosedChat(beforeUpload = { uploading.complete(Unit) })
            val sending =
                fixture.uploads.withLock {
                    val dictation = fixture.dictate(this)
                    awaitUntil("the upload started") { uploading.isCompleted }
                    assertTrue(requireNotNull(fixture.operation).chunks.any { it.clientToken != null })
                    fixture.state.attachmentCollections.invalidateConversation(fixture.account, fixture.group)
                    dictation
                }
            assertTrue("the collection took the dictation", sending.await())
            awaitUntil("the words accepted") { fixture.hasPublished && !fixture.followsACollection }

            assertFalse("no false failure notice", fixture.saidNotSent)
            assertEquals("", fixture.draftText)
            assertEquals(1, fixture.events.count { it == "publish spoken" })
            awaitUntil("native cleanup finished") { fixture.operation == null }
            assertTrue("the accepted originals were removed", native.attachmentIds.isEmpty())
        }
    }

    /** A temporarily frozen chat gets the unsent words back in its draft. */
    @Test
    fun openingAReadOnlyChatDuringPreparationReturnsTheWords() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val originalFiles = fixture.draftRows.map { it.id }
            val openReadOnlyChat = {
                val pending = requireNotNull(fixture.operation)
                assertTrue(pending.chunks.none { it.clientToken != null })
                // The read-only timeline drops this unqueued send as soon as it opens.
                fixture.state.attachmentCollections.invalidateConversation(fixture.account, fixture.group)
            }

            assertTrue(fixture.dictate(this, whenPending = openReadOnlyChat).await())
            awaitUntil("the collection followed to its end") { !fixture.followsACollection }

            assertEquals("spoken", fixture.draftText)
            assertEquals(originalFiles, fixture.draftRows.map { it.id })
            assertTrue("the person is told", fixture.saidNotSent)
        }

    /** A draft that already starts with the dictated words as recovery puts them back is left alone, with no notice. */
    @Test
    fun wordsAlreadyBackInTheDraftAreNotReported() = checkRestoredDraft("spoken")

    /** Reopening and typing a second line must not duplicate the transcript or report a failed send again. */
    @Test
    fun wordsBeforeNewerTypingAreNotReported() = checkRestoredDraft("spoken\nnew typing")

    /** Drops a pending collection after the transcript has already been restored to the draft. */
    private fun checkRestoredDraft(restored: String) =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val loseAFile = fixture.losingAFile(this) {}
            val restoreThenLoseAFile = {
                fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue(restored))
                loseAFile()
            }

            val sent = fixture.dictate(this, whenPending = restoreThenLoseAFile).await()
            assertTrue("the collection took the dictation", sent)
            awaitUntil("the collection followed to its end") { !fixture.followsACollection }

            assertEquals(restored, fixture.draftText)
            assertFalse("nobody is told", fixture.saidNotSent)
        }

    /**
     * With translation on, the request carries the translation. A collection dropped after it took the dictation
     * gives back the words as dictated, which the next send translates once, and never the translation.
     */
    @Test
    fun aDroppedTranslatedDictationGivesBackTheWordsAsDictated() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            var dropped: Boolean? = null
            val loseAFile = fixture.losingAFile(this) { dropped = it }

            val sent = fixture.dictate(this, whenPending = loseAFile, translation = "gesprochen").await()
            awaitUntil("the collection followed to its end") { !fixture.followsACollection }

            assertEquals("the collection was dropped", true, dropped)
            assertTrue("the collection took the dictation", sent)
            assertEquals("spoken", fixture.draftText)
            assertEquals(listOf("handover", "pending"), fixture.events)
        }

    /** A second message detected during preparation is still a refusal of the entire detached send. */
    @Test
    fun overflowDoesNotSendWordsWithOnlySomeOfThePhotos() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val overflow = {
                val live = requireNotNull(fixture.operation)
                val extra = live.items.last().id
                val prepared = PreparedChunk(emptyList(), emptyList(), emptySet(), null, emptyList(), extra)
                launch(start = CoroutineStart.UNDISPATCHED) {
                    fixture.state.dropsDetachedCollection(live, prepared)
                }
                Unit
            }
            assertTrue(fixture.dictate(this, whenPending = overflow).await())
            awaitUntil("collection released") { !fixture.followsACollection }
            assertEquals(listOf("handover", "pending"), fixture.events)
            assertEquals("spoken", fixture.draftText)
            assertEquals(2, fixture.draftRows.size)
            assertTrue(fixture.saidNotSent)
        }

    /** The collection runner must reject the whole message when a source disappears after handover. */
    @Test
    fun preparationFailureKeepsTheOriginalPhotosAndRecoversAfterTwoFailedReads() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val ids = fixture.draftRows.map { it.id }
            val reads = AtomicInteger()
            val loseSource = {
                val op = requireNotNull(fixture.operation)
                // Lose the staging slot and its fallback URI. Keep the saved draft itself intact.
                fixture.state.attachmentCollections.update(op.id) { live ->
                    val missing = live.items.last().copy(id = "lost", uri = "file:///missing/photo.jpg")
                    val items = live.items.dropLast(1) + missing
                    val chunk = live.chunks.single().copy(itemIds = items.map { it.id })
                    live.copy(items = items, chunks = listOf(chunk))
                }
                fixture.draft.beforeRead = {
                    if (fixture.operation == null && reads.incrementAndGet() <= 2) error("busy")
                }
            }

            assertTrue(fixture.dictate(this, whenPending = loseSource).await())
            awaitUntil("recovery finished") { !fixture.followsACollection }
            fixture.draft.beforeRead = null
            assertTrue(reads.get() >= 3)
            assertEquals(listOf("handover", "pending"), fixture.events)
            assertTrue(fixture.controller.optimisticMessages.isEmpty())
            assertEquals(ids, fixture.draftRows.map { it.id })
            assertEquals("spoken", fixture.draftText)
            assertTrue(fixture.saidNotSent)
        }

    /** The account remains a member, but no outgoing row can be created once disbanding starts. */
    @Test
    fun refusedFirstRowReturnsTheWordsAndPhotosToTheClosedChat() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val ids = fixture.draftRows.map { it.id }
            lateinit var closed: ConversationController
            fixture.installClosedChat(onController = { closed = it })
            val blockSend = {
                assertTrue(closed.isSelfMember)
                closed.group = closed.group.copy(disbanding = true)
            }

            assertTrue(fixture.dictate(this, whenPending = blockSend).await())
            awaitUntil("recovered or blocked") {
                !fixture.followsACollection ||
                    fixture.operation?.chunks?.any { it.state == CollectionChunkState.FAILED } == true
            }
            assertTrue(closed.optimisticMessages.isEmpty())
            assertTrue(fixture.operation == null)
            assertEquals(listOf("handover", "pending"), fixture.events)
            assertEquals(ids, fixture.draftRows.map { it.id })
            assertEquals("spoken", fixture.draftText)
            assertTrue(fixture.saidNotSent)
        }

    /** App Lock can appear while recovery is reading the draft. Recheck the saved files on unlock. */
    @Test
    fun lockingDuringRecoveryDefersTheWriteAndRechecksTheDraft() = recoverAfterUnlock(removePhoto = true)

    /** Unlock still returns the transcript when all the original photos remain in the draft. */
    @Test
    fun unlockingWithBothPhotosReturnsTheWordsAheadOfEdits() = recoverAfterUnlock(removePhoto = false)

    private fun recoverAfterUnlock(removePhoto: Boolean) =
        earlyPhotoConversation(scheduleDraftIo = true) { fixture ->
            fixture.leaveWith(this, photos = 2)
            val lose = fixture.losingAFile(this) {}
            var captured = false
            val lockDuringRead = {
                fixture.draft.beforeRead = {
                    if (fixture.operation == null && !captured) {
                        fixture.state.setAppLockScreenVisibleForTest(true)
                        captured = true
                    }
                }
                lose()
            }
            assertTrue(fixture.dictate(this, whenPending = lockDuringRead).await())
            // Both the gateway and Main drain on this scheduler, delivering the original two-photo result while locked.
            awaitUntil("locked draft read") { captured }
            fixture.draft.beforeRead = null
            assertTrue(fixture.followsACollection)
            assertFalse(fixture.saidNotSent)
            assertEquals("", fixture.draftText)

            val original = requireNotNull(fixture.draft.current)
            assertEquals(2, original.mediaAttachments.size)
            val photos = if (removePhoto) original.mediaAttachments.dropLast(1) else original.mediaAttachments
            val edited = original.copy(content = "new typing", mediaAttachments = photos)
            fixture.draft.current = edited
            val store = fixture.state.draftStore
            store.replaceFromAuthoritative(fixture.account, fixture.group, edited.content, edited.updatedAtMs)
            fixture.state.setAppLockScreenVisibleForTest(false)
            awaitUntil("unlocked recovery") { !fixture.followsACollection }
            assertEquals(if (removePhoto) "new typing" else "spoken\nnew typing", fixture.draftText)
            assertEquals(photos, fixture.draftRows)
            assertEquals(!removePhoto, fixture.saidNotSent)
            val notices = fixture.state.attachmentCollections.retiredDictations.words.value
            assertEquals(if (removePhoto) listOf("spoken") else emptyList(), notices.map { it.text })
        }

    /** A deleted chat releases its pending transcript even if App Lock never opens again. */
    @Test
    fun deletedChatStopsWaitingForUnlock() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val lose = fixture.losingAFile(this) {}
            val lockAndDrop = {
                fixture.state.setAppLockScreenVisibleForTest(true)
                lose()
            }
            assertTrue(fixture.dictate(this, whenPending = lockAndDrop).await())
            awaitUntil("collection dropped") { fixture.operation == null }
            assertTrue(fixture.followsACollection)
            fixture.state.forgetDeletedGroup(fixture.account, fixture.group)
            awaitUntil("recovery abandoned") { !fixture.followsACollection }
            fixture.state.setAppLockScreenVisibleForTest(false)
            assertEquals("", fixture.draftText)
            assertFalse(fixture.saidNotSent)
        }

    /** A transient read error can recover only after another read verifies the original photos. */
    @Test
    fun temporaryReadFailureChecksTheDraftAgainBeforeRestoring() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val lose = fixture.losingAFile(this) {}
            val failed = AtomicBoolean()
            val failOnce = {
                fixture.draft.beforeRead = {
                    if (failed.compareAndSet(false, true)) error("busy")
                }
                lose()
            }
            assertTrue(fixture.dictate(this, whenPending = failOnce).await())
            awaitUntil("recovery finished") { !fixture.followsACollection }
            fixture.draft.beforeRead = null
            assertTrue(failed.get())
            assertEquals("spoken", fixture.draftText)
            assertTrue(fixture.saidNotSent)
        }

    /** Acceptance and cleanup can appear as just a removal to a delayed collector. */
    @Test
    fun completedBeforeTheCollectorRunsDoesNotOfferSentWords() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val registry = fixture.state.attachmentCollections
            val acceptAndFinish = {
                val operation = requireNotNull(fixture.operation)
                registry.update(operation.id) { live ->
                    val sent = CollectionChunkState.ACCEPTED
                    val published = CollectionItemState.PUBLISHED
                    val accepted = live.withChunkState(live.chunks.single().id, sent, published, registry.now())
                    accepted.copy(items = accepted.items.map { it.copy(storedDraft = null) }, sentCaption = null)
                }
                assertEquals(null, fixture.operation)
            }
            assertTrue(fixture.dictate(this, whenPending = acceptAndFinish).await())
            awaitUntil("accepted caption cleanup") { !fixture.followsACollection }
            assertEquals("", fixture.draftText)
            assertFalse(fixture.saidNotSent)
            val notices = registry.retiredDictations.words.value
            assertTrue(notices.isEmpty())
        }

    /** Losing all photos after a failed read must keep unsent words out of the changed draft. */
    @Test
    fun unreadableDraftThenManualRemovalOffersWordsSeparately() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val lose = fixture.losingAFile(this) {}
            val reads = AtomicInteger()
            val failRead = {
                fixture.draft.beforeRead = {
                    if (fixture.operation == null) {
                        if (reads.incrementAndGet() <= 2) error("draft unavailable")
                        val original = requireNotNull(fixture.draft.current)
                        fixture.draft.current = original.copy(mediaAttachments = emptyList())
                    }
                }
                lose()
            }
            assertTrue(fixture.dictate(this, whenPending = failRead).await())
            awaitUntil("recovery finished") { !fixture.followsACollection }
            fixture.draft.beforeRead = null
            assertTrue(reads.get() >= 3)
            val notices = fixture.state.attachmentCollections.retiredDictations
            val entry = notices.words.value.single()
            assertEquals("spoken", entry.text)
            assertEquals("", fixture.draftText)
            assertFalse(fixture.saidNotSent)
        }

    /** With translation on, a collection that is sent publishes the translation and leaves the draft empty. */
    @Test
    fun aSentTranslatedDictationPublishesTheTranslation() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)

            assertTrue("the collection took the dictation", fixture.dictate(this, translation = "gesprochen").await())
            awaitUntil("the words accepted") { fixture.hasPublished && !fixture.followsACollection }

            assertEquals("publish gesprochen", fixture.events.last())
            assertEquals("", fixture.draftText)
        }
}

private const val DELETE_WAIT_SECONDS = 10L
