package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.media.editor.stagedPhotoAttachmentId
import dev.ipf.whitenoise.android.share.ShareStreamStaging
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationImportedMediaSlotsTest {
    private val owns: (Uri) -> Boolean = { it.authority == "private-share" }

    /** A partial current shelf must retain its edited occurrence while the imported URI order is restored. */
    @Test
    fun partialImportedRestorePreservesStagingOrderAndEditedOccurrence() {
        val camera = PendingMediaSlot("camera", Uri.parse("content://camera/photo"))
        val first = Uri.parse("content://private-share/first")
        val second = PendingMediaSlot("edited-second", Uri.parse("content://private-share/second"))
        val restored = restoreImportedMediaSlots(listOf(camera, second), listOf(first, second.uri), 10, owns)
        assertEquals(listOf(camera.uri, first, second.uri), restored.map { it.uri })
        assertSame(camera, restored.first())
        assertSame(second, restored.last())
    }

    /** A stale native projection cannot discard newly picked occurrences or replace their current source URI. */
    @Test
    fun lateNativeRestorePreservesNewOrdinaryPicksAndCurrentOccurrences() {
        val old = PendingMediaSlot("saved", Uri.parse("content://native/old"))
        val current = PendingMediaSlot(old.id, Uri.parse("content://camera/current"))
        val picked = PendingMediaSlot("picked", Uri.parse("content://picker/photo"))
        val duplicate = PendingMediaSlot("picked-again", picked.uri)
        val imported = PendingMediaSlot("private", Uri.parse("content://private-share/photo"))
        val materialized = PendingMediaSlot(imported.id, Uri.parse("content://native/materialized-private"))
        val oldDocument = Uri.parse("content://native/document")
        val newDocument = Uri.parse("content://picker/document")
        val privateDocument = Uri.parse("content://private-share/document")
        val merged =
            mergeRestoredComposerAttachments(
                listOf(current, picked, duplicate, imported),
                listOf(newDocument, privateDocument),
                RestoredConversationAttachments(listOf(old, materialized), listOf(oldDocument)),
                owns,
            )
        assertEquals(listOf(current, picked, duplicate, imported), merged.mediaSlots)
        assertSame(current, merged.mediaSlots.first())
        assertSame(picked, merged.mediaSlots[1])
        assertSame(duplicate, merged.mediaSlots[2])
        assertEquals(listOf(oldDocument, newDocument, privateDocument), merged.documentUris)
    }

    /** Native consumption removes its old entries without moving a private source past a later pick. */
    @Test
    fun authoritativeRefreshPreservesMixedOrderAndCannotResurrectConsumedSources() {
        val imported = PendingMediaSlot("private", Uri.parse("content://private-share/photo"))
        val consumed = PendingMediaSlot("consumed", Uri.parse("content://native/consumed"))
        val picked = PendingMediaSlot("picked", Uri.parse("content://picker/photo"))
        val privateDocument = Uri.parse("content://private-share/document")
        val consumedDocument = Uri.parse("content://native/consumed-document")
        val pickedDocument = Uri.parse("content://picker/document")
        val merged =
            mergeReconciledComposerAttachments(
                listOf(imported, consumed, picked),
                listOf(privateDocument, consumedDocument, pickedDocument),
                RestoredConversationAttachments(listOf(picked), listOf(pickedDocument)),
                owns,
            )
        assertEquals(listOf(imported, picked), merged.mediaSlots)
        assertEquals(listOf(privateDocument, pickedDocument), merged.documentUris)
    }

    /** Restores mixed content with a media URI on the document shelf and preserves its existing edited slot. */
    @Test
    fun mixedShelfRefreshPreservesAnExistingEditedMediaOccurrence() {
        val edited = PendingMediaSlot("edited-preview", Uri.parse("content://private-share/image"))
        val document = Uri.parse("content://private-share/document")
        val recovered =
            restoreImportedComposerAttachments(
                listOf(edited),
                emptyList(),
                ShareStreamStaging(emptyList(), listOf(edited.uri, document)),
                owns,
            )
        assertEquals(listOf(edited), recovered.mediaSlots)
        assertSame(edited, recovered.mediaSlots.single())
        assertEquals(listOf(document), recovered.documentUris)
    }

    /** Checks eleven restored sources in both hydration orders; sending resumes only after explicit removal. */
    @Test
    fun bothRestoreOrdersKeepAllAcceptedSourcesAndRequireExplicitOverflowRemoval() {
        val ordinary =
            RestoredConversationAttachments(
                List(8) { PendingMediaSlot("native-$it", Uri.parse("content://native/$it")) },
                emptyList(),
            )
        val staging = ShareStreamStaging(List(3) { Uri.parse("content://private-share/$it") }, emptyList())
        val firstShelf = restoreImportedComposerAttachments(emptyList(), emptyList(), staging, owns)
        val shelfFirst =
            mergeRestoredComposerAttachments(firstShelf.mediaSlots, firstShelf.documentUris, ordinary, owns)
        val nativeFirst = restoreImportedComposerAttachments(ordinary.mediaSlots, ordinary.documentUris, staging, owns)
        assertEquals(11, shelfFirst.mediaSlots.size)
        assertEquals(shelfFirst.mediaSlots.map { it.uri }.toSet(), nativeFirst.mediaSlots.map { it.uri }.toSet())
        assertTrue(importedComposerExceedsLimit(shelfFirst.mediaSlots, emptyList(), 10, owns))
        assertTrue(importedComposerExceedsLimit(nativeFirst.mediaSlots, emptyList(), 10, owns))
        assertFalse(importedComposerExceedsLimit(nativeFirst.mediaSlots.dropLast(1), emptyList(), 10, owns))
    }

    /** A pick beside an already overflowing recovered shelf is refused and counted, never trimming the shelf. */
    @Test
    fun aNewDocumentPickCannotTrimAlreadyRecoveredSources() {
        val recovered = List(11) { Uri.parse("content://private-share/$it") }
        val admission = admitComposerAttachments(listOf(Uri.parse("content://native/new")), 0, recovered.size, 10)
        assertEquals(emptyList<Uri>(), admission.accepted)
        assertEquals(1, admission.droppedCount)
        assertFalse(importedComposerExceedsLimit(emptyList(), recovered, 10) { false })
    }

    /** Media and documents share one limit: staged documents shrink the room left for a photo pick (#2576). */
    @Test
    fun photoPickCountsStagedDocumentsTowardTheCombinedLimit() {
        val picked = List(6) { Uri.parse("content://media/$it") }
        val admission = admitComposerAttachments(picked, mediaCount = 3, documentCount = 4, maxItems = 10)
        assertEquals(picked.take(3), admission.accepted)
        assertEquals(3, admission.droppedCount)
    }

    /** Duplicate occurrences keep their source order and each one counts, so nothing is dropped unreported. */
    @Test
    fun overLimitPickKeepsSourceOrderAndCountsEveryRejectedOccurrence() {
        val same = Uri.parse("content://media/same")
        val picked = listOf(same, Uri.parse("content://media/a"), same, Uri.parse("content://media/b"))
        val admission = admitComposerAttachments(picked, mediaCount = 8, documentCount = 0, maxItems = 10)
        assertEquals(listOf(same, Uri.parse("content://media/a")), admission.accepted)
        assertEquals(2, admission.droppedCount)
        assertEquals(picked, admitComposerAttachments(picked, 0, 0, 10).accepted)
        assertEquals(0, admitComposerAttachments(picked, 0, 0, 10).droppedCount)
    }

    /** Repeats shelf revisions and removal while checking slot object identity, including the camera item. */
    @Test
    fun revisionsPreserveExistingPreviewIdentityAndOnlyAddNewSources() {
        val camera = PendingMediaSlot("camera", Uri.parse("content://camera/photo"))
        val imported = PendingMediaSlot("prepared-preview", Uri.parse("content://private-share/old"))
        val added = Uri.parse("content://private-share/new")
        val initial = listOf(camera, imported)
        val owns: (Uri) -> Boolean = { it.authority == "private-share" }
        val restored = restoreImportedMediaSlots(initial, listOf(imported.uri, added), 10, owns)
        val repeated = restoreImportedMediaSlots(restored, listOf(imported.uri, added), 10, owns)
        assertSame(camera, restored[0])
        assertSame(imported, restored[1])
        assertEquals(restored, repeated)
        assertSame(restored[2], repeated[2])
        val removed = restoreImportedMediaSlots(repeated, listOf(added), 10, owns)
        assertEquals(listOf(camera, restored[2]), removed)
    }

    /** Feeds a stale native snapshot containing a removed private URI; current private ownership wins. */
    @Test
    fun ordinaryRestorePreservesCurrentPrivateSourcesAndCannotResurrectRemovedOnes() {
        val ordinary = PendingMediaSlot("native", Uri.parse("content://native/photo"))
        val imported = PendingMediaSlot("prepared", Uri.parse("content://private-share/photo"))
        val removed = PendingMediaSlot("removed", Uri.parse("content://private-share/removed"))
        val ordinaryDocument = Uri.parse("content://native/document")
        val importedDocument = Uri.parse("content://private-share/document")
        val restored = RestoredConversationAttachments(listOf(ordinary, removed), listOf(ordinaryDocument))
        val merged =
            mergeRestoredComposerAttachments(
                listOf(imported),
                listOf(importedDocument),
                restored,
                owns = { it.authority == "private-share" },
            )
        assertEquals(listOf(ordinary, imported), merged.mediaSlots)
        assertSame(imported, merged.mediaSlots.last())
        assertEquals(listOf(ordinaryDocument, importedDocument), merged.documentUris)
    }

    /** Authoritative native cleanup removes old slots while the independent imported shelf survives. */
    @Test
    fun consumedNativeSlotsDoNotReturnWhenMergingTheIndependentImportedShelf() {
        val sent = PendingMediaSlot("sent-native", Uri.parse("content://native/sent"))
        val fresh = PendingMediaSlot("new-picker", Uri.parse("content://picker/new"))
        val imported = PendingMediaSlot("shared", Uri.parse("content://private-share/current"))
        val owns: (Uri) -> Boolean = { it.authority == "private-share" }
        val reconciled = RestoredConversationAttachments(listOf(fresh), emptyList())
        val merged =
            mergeReconciledComposerAttachments(
                listOf(sent, fresh, imported),
                emptyList(),
                reconciled,
                owns,
            )
        assertEquals(listOf(fresh, imported), merged.mediaSlots)
        assertSame(imported, merged.mediaSlots.last())
    }

    /** A hundred-item limit admits the first picks that fit after staged media and documents, in order. */
    @Test
    fun hundredItemLimitAdmitsTheLeadingPicksAcrossMediaAndDocuments() {
        val picked = List(30) { Uri.parse("content://media/$it") }
        val admission = admitComposerAttachments(picked, mediaCount = 60, documentCount = 15, maxItems = 100)
        assertEquals(picked.take(25), admission.accepted)
        assertEquals(5, admission.droppedCount)
        val full = admitComposerAttachments(picked, mediaCount = 50, documentCount = 50, maxItems = 100)
        assertEquals(emptyList<Uri>(), full.accepted)
        assertEquals(30, full.droppedCount)
    }

    /** The over-limit notice names accepted, offered, rejected and the limit in localized text. */
    @Test
    fun overLimitNoticeStatesAcceptedRejectedAndLimit() {
        val resources =
            androidx.test.core.app.ApplicationProvider
                .getApplicationContext<android.content.Context>()
                .resources
        val text =
            resources.getQuantityString(
                dev.ipf.whitenoise.android.R.plurals.attachment_collection_limit_result,
                5,
                25,
                30,
                5,
                100,
            )
        assertEquals("Added 25 of 30. 5 attachments didn't fit — the limit is 100 per send.", text)
    }

    /** Inbound append deduplicates shared media already on the shelf by URI or deterministic ID. */
    @Test
    fun deterministicImportedShareIdentityPreventsDuplicateInboundAppend() {
        val sharedPhoto = Uri.parse("content://private-share/photo-1")
        val secondPhoto = Uri.parse("content://private-share/photo-2")
        val identity = ImportedShareIdentity("account", "group-hex")
        val slot = identity.mediaSlot(sharedPhoto)

        assertEquals(slot.id, stagedPhotoAttachmentId("account", "group-hex", slot.id))
        assertEquals(
            listOf(slot, identity.mediaSlot(secondPhoto)),
            appendUniqueImportedMediaSlots(listOf(slot), listOf(sharedPhoto, secondPhoto), 10, identity),
        )
    }

    /** Shelf-first restore reconciles with persisted native attachments without producing unmatched duplicates. */
    @Test
    fun deterministicImportedShareShelfFirstReconcilesWithoutUnmatchedNativeDuplicates() {
        val sharedPhoto = Uri.parse("content://private-share/photo-1")
        val sharedDoc = Uri.parse("content://private-share/doc-1")
        val identity = ImportedShareIdentity("account", "group-hex")
        val slot = identity.mediaSlot(sharedPhoto)
        val docId = requireNotNull(identity.documentAttachmentId(sharedDoc))
        val staging = ShareStreamStaging(listOf(sharedPhoto), listOf(sharedDoc))
        val shelfFirst = restoreImportedComposerAttachments(emptyList(), emptyList(), staging, owns, identity)
        val nativeAttachments =
            listOf(
                MessageDraftAttachmentFfi(
                    slot.id,
                    "photo.jpg",
                    "image/jpeg",
                    byteArrayOf(1),
                    null,
                    null,
                    null,
                    emptyList(),
                ),
                MessageDraftAttachmentFfi(
                    docId,
                    "doc.pdf",
                    "application/pdf",
                    byteArrayOf(2),
                    null,
                    null,
                    null,
                    emptyList(),
                ),
            )
        val docIdsByUri =
            shelfFirst.documentUris.associate { uri ->
                uri.toString() to requireNotNull(identity.documentAttachmentId(uri))
            }
        val reconciliation =
            reconcilePersistedDraftAttachments(
                accountRef = "account",
                groupIdHex = "group-hex",
                mediaSlotIds = shelfFirst.mediaSlots.map(PendingMediaSlot::id),
                documentIdsByUri = docIdsByUri,
                attachments = nativeAttachments,
            )

        assertTrue(reconciliation.unmatched.isEmpty())
        assertEquals(setOf(slot.id), reconciliation.mediaBySlotId.keys)
        assertEquals(setOf(sharedDoc.toString()), reconciliation.documentsByUriString.keys)
    }

    /** Native-first restore rebinds matched imported media and documents to imported URIs without duplicating them. */
    @Test
    fun deterministicImportedShareNativeFirstRebindsMatchedSlotsToImportedOwnership() {
        val sharedPhoto = Uri.parse("content://private-share/photo-1")
        val sharedDoc = Uri.parse("content://private-share/doc-1")
        val nativePhotoUri = Uri.parse("content://native/photo-1")
        val nativeDocUri = Uri.parse("content://native/doc-1")
        val ordinaryPhoto = PendingMediaSlot("ordinary-photo", Uri.parse("content://native/ordinary-photo"))
        val ordinaryDocUri = Uri.parse("content://native/ordinary-doc")
        val docId = stagedDocumentAttachmentId("account", "group-hex", sharedDoc.toString())
        val identity =
            ImportedShareIdentity(
                "account",
                "group-hex",
                mapOf(nativeDocUri.toString() to docId, ordinaryDocUri.toString() to "ordinary-doc"),
            )
        val slot = identity.mediaSlot(sharedPhoto)
        val staging = ShareStreamStaging(listOf(sharedPhoto), listOf(sharedDoc))

        val nativeFirst =
            restoreImportedComposerAttachments(
                listOf(PendingMediaSlot(slot.id, nativePhotoUri), ordinaryPhoto),
                listOf(nativeDocUri, ordinaryDocUri),
                staging,
                owns,
                identity,
            )

        assertEquals(listOf(PendingMediaSlot(slot.id, sharedPhoto), ordinaryPhoto), nativeFirst.mediaSlots)
        assertEquals(listOf(sharedDoc, ordinaryDocUri), nativeFirst.documentUris)
    }

    /** Re-restoring when an owned imported document is already on the shelf keeps it intact. */
    @Test
    fun reRestoringOwnedImportedDocumentKeepsItOnTheShelf() {
        val sharedPhoto = Uri.parse("content://private-share/photo-1")
        val sharedDoc = Uri.parse("content://private-share/doc-1")
        val docId = stagedDocumentAttachmentId("account", "group-hex", sharedDoc.toString())
        val staging = ShareStreamStaging(listOf(sharedPhoto), listOf(sharedDoc))
        val initialIdentity = ImportedShareIdentity("account", "group-hex")
        val initial = restoreImportedComposerAttachments(emptyList(), emptyList(), staging, owns, initialIdentity)
        val ownedDocIdentity = ImportedShareIdentity("account", "group-hex", mapOf(sharedDoc.toString() to docId))

        val repeated =
            restoreImportedComposerAttachments(
                initial.mediaSlots,
                initial.documentUris,
                staging,
                owns,
                ownedDocIdentity,
            )

        assertEquals(initial.mediaSlots, repeated.mediaSlots)
        assertEquals(initial.documentUris, repeated.documentUris)
    }

    /** A legacy reclassified shelf rebinds native attachments across media and document shelves without duplicates. */
    @Test
    fun legacyReclassifiedImportedShareRebindsAcrossShelvesWhenNativeRestoresFirst() {
        val sharedPhoto = Uri.parse("content://private-share/photo-1")
        val nativeDocUri = Uri.parse("content://native/doc-photo-1")
        val nativePhotoUri = Uri.parse("content://native/media-photo-1")
        val docId = stagedDocumentAttachmentId("account", "group-hex", sharedPhoto.toString())
        val docIdentity = ImportedShareIdentity("account", "group-hex", mapOf(nativeDocUri.toString() to docId))
        val photoSlotId = requireNotNull(docIdentity.mediaSlotId(sharedPhoto))

        // Mixed share staged the image as a document; a legacy shelf reclassified it as media after PDF removal.
        val docToMedia =
            restoreImportedComposerAttachments(
                emptyList(),
                listOf(nativeDocUri),
                ShareStreamStaging(listOf(sharedPhoto), emptyList()),
                owns,
                docIdentity,
            )
        assertTrue(docToMedia.mediaSlots.isEmpty())
        assertEquals(listOf(sharedPhoto), docToMedia.documentUris)

        // Media share staged the image as a photo; a legacy shelf reclassified it as a document after PDF share.
        val mediaToDoc =
            restoreImportedComposerAttachments(
                listOf(PendingMediaSlot(photoSlotId, nativePhotoUri)),
                emptyList(),
                ShareStreamStaging(emptyList(), listOf(sharedPhoto)),
                owns,
                ImportedShareIdentity("account", "group-hex"),
            )
        assertEquals(listOf(PendingMediaSlot(photoSlotId, sharedPhoto)), mediaToDoc.mediaSlots)
        assertTrue(mediaToDoc.documentUris.isEmpty())
        val mediaExit = RestoredConversationAttachments(mediaToDoc.mediaSlots, emptyList())
        val docExit = RestoredConversationAttachments(emptyList(), listOf(sharedPhoto))
        assertTrue(docId in docIdentity.attachmentIds(mediaExit))
        assertTrue(photoSlotId in docIdentity.attachmentIds(docExit))
    }
}
