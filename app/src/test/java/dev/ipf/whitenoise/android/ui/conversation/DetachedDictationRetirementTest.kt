package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.CollectionRecoveryTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.forgetDeletedGroup
import dev.ipf.whitenoise.android.state.rejectedCollectionPublishMarmot
import dev.ipf.whitenoise.android.state.staleEpochRejection
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicReference

/** A closed chat can retire, disappear or lose its attachments before recovery finishes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DetachedDictationRetirementTest {
    /** The album has a pending owner but MDK now resolves the original id to a different chat. */
    @Test
    fun upgradeAfterQueueingKeepsBothPhotosAndOneCaption() = upgradeQueuedAlbum(duringUpload = false)

    /** A replacement that joins during the transfer still cannot receive the uploaded references. */
    @Test
    fun upgradeWhileUploadingKeepsBothPhotosAndOneCaption() = upgradeQueuedAlbum(duringUpload = true)

    /** A stale transfer loses its references. Retry must recheck the original chat before uploading again. */
    @Test
    fun upgradeAfterStaleUploadStopsRetryBeforeAnotherTransfer() {
        val probed = AtomicReference<String>()
        val runtime = AppMarmotRuntime("test", rejectedCollectionPublishMarmot(probed::set))
        earlyPhotoConversation(runtime = runtime) { fixture ->
            fixture.leaveWith(this, photos = 2)
            val successor = fixture.controller.group.copy(groupIdHex = "ba".repeat(16))
            lateinit var sender: ConversationController
            var changed = false
            fixture.installClosedChat(
                onController = { sender = it },
                readGroup = { _, _ -> if (changed) successor else fixture.controller.group },
                beforePublish = { if (!changed) throw staleEpochRejection() },
            )
            assertTrue(fixture.dictate(this).await())
            awaitUntil("failed transfer") { sender.optimisticMessages.values.any { it.status == MessageStatus.Failed } }
            changed = true
            val failed = sender.optimisticMessages.values.single()
            sender.retryFailedSend(failed)
            awaitUntil("withdrawn or published") { !fixture.followsACollection || fixture.hasPublished }
            assertEquals(failed.record.messageIdHex, probed.get())
            assertFalse(fixture.hasPublished)
            assertEquals(1, fixture.events.count { it.startsWith("upload ") })
            assertEquals(2, fixture.draftRows.size)
            val notices = fixture.state.attachmentCollections.retiredDictations
            val entry = notices.words.value.single()
            assertEquals("spoken", entry.text)
        }
    }

    /** Sending a single photo after leaving the chat must provide the same protection as several photos. */
    @Test
    fun singlePhotoCannotFollowAnUpgrade() = upgradeQueuedAlbum(duringUpload = true, photos = 1)

    private fun upgradeQueuedAlbum(
        duringUpload: Boolean,
        photos: Int = 2,
    ) = earlyPhotoConversation { fixture ->
        fixture.leaveWith(this, photos = photos)
        val original = requireNotNull(fixture.draft.current)
        val successor = fixture.controller.group.copy(groupIdHex = "ba".repeat(16))
        val next = original.copy(groupIdHex = successor.groupIdHex, content = "new typing")
        val upgrade = { fixture.draft.current = next }
        fixture.installClosedChat(
            beforeUpload = { if (duringUpload) upgrade() },
            readGroup = { _, _ -> if (fixture.draft.current == next) successor else fixture.controller.group },
        )
        val queued = { if (!duringUpload) upgrade() }
        assertTrue(fixture.dictate(this, translation = "translated", whenPending = queued).await())
        val notices = fixture.state.attachmentCollections.retiredDictations
        awaitUntil("withdrawal or incorrect send") { notices.words.value.isNotEmpty() || fixture.hasPublished }
        assertFalse(fixture.hasPublished)
        assertEquals(duringUpload, fixture.events.any { it.startsWith("upload ") })
        assertEquals(next, fixture.draft.current)
        assertEquals(photos, fixture.draftRows.size)
        assertEquals(null, fixture.operation)
        assertTrue(fixture.controller.optimisticMessages.isEmpty())
        val only = notices.words.value.single()
        assertEquals(successor.groupIdHex, only.group)
        assertEquals("spoken", only.text)
    }

    /** MDK follows the upgrade when opening the shelf. The new photo belongs only to the replacement. */
    @Test
    fun replacementPhotoCannotLeaveWithTheOldCaption() = refuseReplacement(duringOpen = true)

    /** A redirected draft can be visible even before the sender opens. */
    @Test
    fun replacementDraftCannotLeaveWithTheOldCaption() = refuseReplacement(duringOpen = false)

    private fun refuseReplacement(duringOpen: Boolean) =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val app = fixture.state
            val next = "ba".repeat(16)
            val successor = fixture.controller.group.copy(groupIdHex = next)
            val original = requireNotNull(fixture.draft.current)
            val replacement =
                original.copy(
                    groupIdHex = next,
                    content = "new draft",
                    mediaAttachments = listOf(original.mediaAttachments.last()),
                )
            fixture.draft.current = original.copy(mediaAttachments = listOf(original.mediaAttachments.first()))
            val request = fixture.dictation().translated("translation")
            if (!duringOpen) fixture.draft.current = replacement
            val notices = app.attachmentCollections.retiredDictations
            fixture.installClosedChat(
                onController = { closed ->
                    closed.group = successor
                    fixture.draft.current = replacement
                },
                readGroup = { _, _ ->
                    // Resolving the destination can suspend. No Paste or timeout can reclaim the words by then.
                    val pending = notices.words.value.single()
                    assertEquals("spoken", pending.text)
                    successor
                },
            )

            assertFalse(app.sendDictationTranscriptIfOriginUnchanged(request))
            assertTrue(fixture.events.isEmpty())
            assertEquals(null, fixture.operation)
            if (!duringOpen) {
                val old = notices.words.value.single()
                assertEquals(fixture.group, old.group)
                app.followRetiredDictation(old)
            }
            app.composerDraftExpansionBridge.flushText(fixture.account, fixture.group)
            assertEquals(replacement, fixture.draft.current)
            val notice = notices.words.value.single()
            assertEquals(next, notice.group)
            assertEquals("spoken", notice.text)
            assertTrue(notice.upgraded)
        }

    /** The original dispatch can have a debounced clear waiting when MDK starts resolving the new chat. */
    @Test
    fun queuedClearCannotEraseTheReplacementDraft() =
        earlyPhotoConversation(scheduleDraftIo = true) { fixture ->
            fixture.leaveWith(this, photos = 1)
            val app = fixture.state
            val next = "ba".repeat(16)
            val draft = requireNotNull(fixture.draft.current).copy(groupIdHex = next, content = "new draft")
            val generation = app.composerDraftGeneration(fixture.account, fixture.group)
            val bridge = app.composerDraftExpansionBridge
            assertTrue(bridge.setDraftIfCurrent(fixture.account, fixture.group, generation, TextFieldValue("")))
            fixture.draft.current = draft
            app.composerDraftExpansionBridge.flushText(fixture.account, fixture.group)
            assertEquals(draft, fixture.draft.current)
        }

    /** A lookup by the old id resolves to an upgraded chat with its own draft and composer. */
    @Test
    fun successorOffersOldWordsWithoutChangingItsDraft() = recoverSuccessor()

    /** A successor edit during the old chat lookup remains untouched. */
    @Test
    fun successorKeepsTypingDuringTheLookup() = recoverSuccessor(edit = true)

    /** A successor deleted before we know its id cannot have its words restored. */
    @Test
    fun successorDeletedBeforeLookupGetsNoWords() = recoverSuccessor(delete = true)

    private fun recoverSuccessor(
        edit: Boolean = false,
        delete: Boolean = false,
    ) = earlyPhotoConversation { fixture ->
        fixture.leaveWith(this, photos = 2)
        val app = fixture.state
        val account = fixture.account
        val next = "ba".repeat(16)
        val source = fixture.group
        val registry = app.attachmentCollections
        val successor = fixture.controller.group.copy(groupIdHex = next)
        fixture.installClosedChat(
            readGroup = { owner, id ->
                assertEquals(account, owner)
                if (edit && id == source) {
                    app.messageDraftRepository.coordinated.acceptMutation(account, next)
                    fixture.draft.current = requireNotNull(fixture.draft.current).copy(content = "new edit")
                }
                successor
            },
        )
        val lose = fixture.losingAFile(this) {}
        val upgrade = {
            app.draftStore.replaceFromAuthoritative(account, source, "old chat", null)
            val draft = requireNotNull(fixture.draft.current)
            fixture.draft.current = draft.copy(groupIdHex = next, content = "new typing")
            if (delete) registry.invalidateConversation(account, next, deleted = true)
            lose()
        }

        assertTrue(fixture.dictate(this, whenPending = upgrade).await())
        awaitUntil("successor recovery") { !fixture.followsACollection }

        assertEquals("old chat", fixture.draftText)
        assertEquals(0, app.conversationDictation.completionRevision(account, source))
        assertEquals(0, app.conversationDictation.completionRevision(account, next))
        assertEquals(null, app.draftStore.get(account, next))
        assertFalse(fixture.saidNotSent)
        val notices = registry.retiredDictations
        if (delete) {
            assertTrue(notices.words.value.isEmpty())
        } else {
            val entry = notices.words.value.single()
            assertEquals(next, entry.group)
            assertEquals("spoken", entry.text)
            notices.discard(entry)
            assertTrue(notices.words.value.isEmpty())
            app.composerDraftExpansionBridge.flushText(account, next)
            val saved = requireNotNull(fixture.draft.current)
            assertEquals(next, saved.groupIdHex)
            assertEquals(if (edit) "new edit" else "new typing", saved.content)
            assertEquals(2, saved.mediaAttachments.size)
        }
    }

    /** A queued empty edit is newer than a saved successor draft, even when the cache has no entry. */
    @Test
    fun clearedSuccessorDoesNotLoseMatchingTranscript() = recoverAfterClear(failSave = false)

    /** A failed save leaves the cleared text authoritative until another edit succeeds. */
    @Test
    fun clearedSuccessorDoesNotResurrectTextAfterSaveFailure() = recoverAfterClear(failSave = true)

    private fun recoverAfterClear(failSave: Boolean) =
        earlyPhotoConversation(scheduleDraftIo = true) { fixture ->
            fixture.leaveWith(this, photos = 2)
            val app = fixture.state
            val account = fixture.account
            val next = "cb".repeat(16)
            val stored = if (failSave) "erased" else "spoken"
            val successor = fixture.controller.group.copy(groupIdHex = next)
            fixture.installClosedChat(
                readGroup = { _, group ->
                    if (failSave && group == fixture.group) {
                        app.composerDraftExpansionBridge.flushText(account, next)
                        assertEquals(stored, fixture.draft.current?.content)
                        fixture.draft.failSave = false
                    }
                    successor
                },
            )
            val lose = fixture.losingAFile(this) {}
            val clear = {
                val draft = requireNotNull(fixture.draft.current)
                fixture.draft.current = draft.copy(groupIdHex = next, content = stored)
                app.draftStore.replaceFromAuthoritative(account, next, stored, null)
                fixture.draft.failSave = failSave
                app.setDraft(account, next, TextFieldValue(""))
                lose()
            }
            assertTrue(fixture.dictate(this, whenPending = clear).await())
            awaitUntil("recovery after clearing") { !fixture.followsACollection }
            app.composerDraftExpansionBridge.flushText(account, next)

            assertEquals("", app.draftStore.get(account, next).orEmpty())
            assertEquals(if (failSave) stored else "", fixture.draft.current?.content)
            assertEquals(0, app.conversationDictation.completionRevision(account, next))
            val notices = app.attachmentCollections.retiredDictations
            val entry = notices.words.value.single()
            assertEquals("spoken", entry.text)
            assertEquals(next, entry.group)
            assertFalse(fixture.saidNotSent)
        }

    /** A stale terminal group result must not recreate the words of a deleted chat. */
    @Test
    fun deletionDuringTheGroupReadDropsTheTranscript() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.installClosedChat(
                readGroup = { _, _ ->
                    reading.complete(Unit)
                    release.await()
                    fixture.controller.group.copy(disbanded = true)
                },
            )
            val lose = fixture.losingAFile(this) {}
            assertTrue(fixture.dictate(this, whenPending = lose).await())
            awaitUntil("group lookup") { reading.isCompleted }
            fixture.state.forgetDeletedGroup(fixture.account, fixture.group)
            release.complete(Unit)
            awaitUntil("recovery stopped") { !fixture.followsACollection }

            val pending = fixture.state.attachmentCollections.retiredDictations.words
            assertTrue(pending.value.isEmpty())
            assertEquals("", fixture.draftText)
            assertFalse(fixture.saidNotSent)
        }

    /** If a photo is removed during the group lookup, the old draft no longer owns the words. */
    @Test
    fun changedDraftDuringTheGroupReadDoesNotGetTheWords() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val id = fixture.draftRows.last().id
            var changed = false
            fixture.installClosedChat(
                readGroup = { account, group ->
                    if (!changed) {
                        changed = true
                        fixture.state.messageDraftRepository.removeAttachment(account, group, id)
                    }
                    fixture.controller.group
                },
            )
            val lose = fixture.losingAFile(this) {}
            assertTrue(fixture.dictate(this, whenPending = lose).await())
            awaitUntil("recovery stopped") { !fixture.followsACollection }
            assertEquals(1, fixture.draftRows.size)
            assertEquals("", fixture.draftText)
            val notices = fixture.state.attachmentCollections.retiredDictations
            val notice = notices.words.value.single()
            assertEquals("spoken", notice.text)
            assertEquals(fixture.group, notice.group)
            assertFalse(fixture.saidNotSent)
        }

    /** The group disbands during the draft read without a timeline to invalidate the collection. */
    @Test
    fun closedDisbandedChatOffersTheTranscript() = recoverRetiredChat(upgraded = false)

    /** A predecessor also loses its composer. A failed first group read must not imply an editable draft. */
    @Test
    fun closedUpgradedChatOffersTheTranscriptAfterAReadFailure() = recoverRetiredChat(upgraded = true)

    private fun recoverRetiredChat(upgraded: Boolean) =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val ids = fixture.draftRows.map { it.id }
            var stored = fixture.controller.group
            var reads = 0
            fixture.installClosedChat(
                readGroup = { account, group ->
                    assertEquals(fixture.account, account)
                    assertEquals(fixture.group, group)
                    reads++
                    if (upgraded && reads == 1) null else stored
                },
            )
            val lose = fixture.losingAFile(this) {}
            val retireAndRefuse = {
                if (upgraded) {
                    stored = stored.copy(reinitialized = true)
                } else {
                    fixture.draft.beforeRead = {
                        if (fixture.operation == null) stored = stored.copy(disbanded = true)
                    }
                }
                lose()
            }
            assertTrue(fixture.dictate(this, whenPending = retireAndRefuse).await())
            awaitUntil("closed chat recovery") { !fixture.followsACollection }
            fixture.draft.beforeRead = null

            assertEquals("", fixture.draftText)
            assertFalse(fixture.hasPublished)
            assertEquals(ids, fixture.draftRows.map { it.id })
            val pending = fixture.state.attachmentCollections.retiredDictations.words
            val entry = pending.value.single()
            assertEquals("spoken", entry.text)
            assertEquals(fixture.account, entry.account)
            assertEquals(fixture.group, entry.group)
            assertEquals(if (upgraded) 2 else 1, reads)
        }

    /** The chat stays closed until the replacement joins. Its new draft belongs to the user. */
    @Test
    fun lateSuccessorOffersTheWordsSeparatelyFromLaterTyping() = lateSuccessor()

    /** A native lookup that finishes after Discard cannot bring the notice back. */
    @Test
    fun discardDuringRedirectIsFinal() = lateSuccessor(discard = true)

    /** A failed read that loses the notice while waiting cannot start another lookup. */
    @Test
    fun discardedNoticeDoesNotRetry() =
        earlyPhotoConversation { fixture ->
            val app = fixture.state
            val registry = app.attachmentCollections
            val target = CollectionRecoveryTarget(fixture.account, fixture.group, registry.admissions)
            val notices = registry.retiredDictations
            notices.recover(target, "old words", retiredInStorage = true)
            val old = notices.words.value.single()
            var attempts = 0
            fixture.installClosedChat(
                readGroup = { _, _ ->
                    attempts++
                    if (attempts == 1) notices.discard(old)
                    null
                },
            )
            app.followRetiredDictation(old)
            assertEquals(1, attempts)
            assertTrue(notices.words.value.isEmpty())
        }

    /** A successor deleted before the old chat lookup completes must not inherit a notice. */
    @Test
    fun removalDuringRedirectIsFinal() = lateSuccessor(delete = true)

    private fun lateSuccessor(
        discard: Boolean = false,
        delete: Boolean = false,
    ) = earlyPhotoConversation { fixture ->
        fixture.leaveWith(this, photos = 2)
        val app = fixture.state
        val account = fixture.account
        val next = "ba".repeat(16)
        val retired = fixture.controller.group.copy(reinitialized = true, successorGroupIdHex = next)
        fixture.installClosedChat(readGroup = { _, _ -> retired })
        val lose = fixture.losingAFile(this) {}
        assertTrue(fixture.dictate(this, whenPending = lose).await())
        awaitUntil("closed predecessor recovery") { !fixture.followsACollection }
        val notices = app.attachmentCollections.retiredDictations
        val old = notices.words.value.single()
        assertEquals(fixture.group, old.group)
        app.draftStore.replaceFromAuthoritative(account, next, "typed later", null)
        app.followRetiredDictation(old)
        assertEquals(old, notices.words.value.single())

        fixture.installClosedChat(
            readGroup = { owner, requested ->
                assertEquals(account, owner)
                assertEquals(fixture.group, requested)
                if (discard) notices.discard(old)
                if (delete) app.forgetDeletedGroup(account, next)
                fixture.controller.group.copy(groupIdHex = next)
            },
        )
        app.followRetiredDictation(old)
        if (!discard && !delete) {
            val moved = notices.words.value.single()
            assertEquals(next, moved.group)
            assertEquals("spoken", moved.text)
            notices.discard(moved)
            app.followRetiredDictation(old)
        }
        assertTrue(notices.words.value.isEmpty())
        assertEquals("typed later", app.draftStore.get(account, next))
        assertFalse(fixture.hasPublished)
    }

    /** A permanently retired chat has no composer in which to recover the words. */
    @Test
    fun retirementDuringPreparationKeepsTheWordsOutOfTheHiddenDraft() =
        earlyPhotoConversation { fixture ->
            fixture.leaveWith(this, photos = 2)
            val registry = fixture.state.attachmentCollections
            val retire = { registry.invalidateConversation(fixture.account, fixture.group, retired = true) }

            assertTrue(fixture.dictate(this, whenPending = retire).await())
            awaitUntil("the collection followed to its end") { !fixture.followsACollection }
            assertEquals("", fixture.draftText)
            assertFalse(fixture.hasPublished)
            val words = registry.retiredDictations.words
            val recovery = words.value.single()
            assertEquals("spoken", recovery.text)
            assertEquals(fixture.account, recovery.account)
            assertEquals(fixture.group, recovery.group)
            registry.invalidateConversation(fixture.account, fixture.group, deleted = true)
            assertTrue(words.value.isEmpty())
        }
}
