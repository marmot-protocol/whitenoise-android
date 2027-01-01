package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionStoredDraft
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_PILL_SURFACE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_RESIZE_GESTURE_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerResizeStripHeight
import dev.ipf.whitenoise.android.ui.conversation.media.ComposerAttachmentShelf
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

/** Exercises the mounted composer against a stored document with a controlled send settlement. */
@RunWith(AndroidJUnit4::class)
class ConversationCollectionDraftReturnDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** A last in-flight document returns in the open composer and can be removed from its stored draft. */
    @Test
    fun cancelledLastDocumentReturnsToTheOpenComposerAfterSettlement() {
        val group = conversationTimelineTestGroup()
        val document = nativeAttachment("returned-document", "notes.pdf", "application/pdf")
        val gateway = DraftRestoreRemovalGateway(MessageDraftFfi(group.groupIdHex, "", null, listOf(document), 1L, 1L))
        val repository = MessageDraftRepository(gateway, EditorSessionStore(EmptyRestoreEditorStrings))
        val app = rule.runOnUiThread { createDraftRestoreTestApp(rule.activity, repository) }
        val controller = ConversationController(app, initialGroup = group, startOnConstruction = false)
        val registry = app.attachmentCollections
        val operation =
            uploadingDocument(group.groupIdHex, document.id, document.plaintext.size.toLong(), registry.now())
        val initialRestore = AtomicBoolean()

        try {
            assertTrue(registry.start(operation))
            mountComposer(app, controller, initialRestore)
            rule.waitUntil("the mounted composer read the stored draft", WAIT_MS) { initialRestore.get() }
            rule.onNodeWithTag(ATTACHMENT_TAG).assertDoesNotExist()

            runBlocking { withContext(Dispatchers.Main.immediate) { controller.cancelCollection(operation.id) } }
            rule.onNodeWithTag(ATTACHMENT_TAG).assertDoesNotExist()
            assertEquals(listOf(document), gateway.current?.mediaAttachments)
            rule.runOnUiThread {
                registry.update(operation.id) {
                    it.withChunkState(
                        it.chunks.single().id,
                        CollectionChunkState.CANCELLED,
                        CollectionItemState.CANCELLED,
                        registry.now(),
                    )
                }
            }

            rule.waitUntil("settlement returned the file to the already-open composer", WAIT_MS) {
                rule.onAllNodesWithTag(ATTACHMENT_TAG).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithTag(ATTACHMENT_TAG).assertIsDisplayed()
            assertFileStartsAfterResizeStrip()

            rule.onNodeWithTag("conversation.composer.remove.target", useUnmergedTree = true).performClick()
            rule.waitUntil("removal deleted the last persisted attachment", WAIT_MS) { gateway.current == null }
            rule.onNodeWithTag(ATTACHMENT_TAG).assertDoesNotExist()
        } finally {
            runBlocking { withTimeout(WAIT_MS) { app.mutationsScope.coroutineContext[Job]?.cancelAndJoin() } }
            draftPresentationFile(rule.activity, document, createDirectory = false)?.delete()
        }
    }

    /** Keeps one composer mounted while its persisted draft revision changes. */
    private fun mountComposer(
        app: WhiteNoiseAppState,
        controller: ConversationController,
        initialRestore: AtomicBoolean,
    ) {
        rule.setContent {
            val scope = rememberCoroutineScope()
            val context = LocalContext.current
            val owner =
                remember {
                    ConversationMediaDraftState(app, controller, context, scope, PhotoEditorMessages("", "", "", ""))
                }
            var documents by remember { mutableStateOf(emptyList<Uri>()) }
            val revision = app.nativeComposerCleanupRevision(ACCOUNT, controller.group.groupIdHex)
            LaunchedEffect(owner, revision) {
                owner.updateInputs(emptyList(), documents, ACCOUNT)
                val restored = owner.restorePersistedAttachments()
                if (restored != null) {
                    documents = restored.documentUris
                    owner.updateInputs(emptyList(), documents, ACCOUNT)
                }
                initialRestore.set(true)
            }
            WhiteNoiseTheme {
                Surface {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { _, _ -> },
                        hasPendingAttachments = documents.isNotEmpty(),
                        attachmentContent = {
                            ComposerAttachmentShelf(
                                mediaSlots = emptyList(),
                                documentUris = documents,
                                prepared = emptyMap(),
                                onPreview = {},
                                onRemoveMedia = {},
                                onRemoveDocument = { index ->
                                    val removed = documents[index]
                                    owner.releasePreparedDocument(removed)
                                    documents = documents - removed
                                },
                                preparedDocuments = owner.preparedDocuments,
                            )
                        },
                    )
                }
            }
        }
    }

    /** Checks the card against the full-height resize target at device density. */
    private fun assertFileStartsAfterResizeStrip() {
        val surface = rule.onNodeWithTag(COMPOSER_PILL_SURFACE_TAG).getUnclippedBoundsInRoot()
        val strip = rule.onNodeWithTag(COMPOSER_RESIZE_GESTURE_TAG).getUnclippedBoundsInRoot()
        val card = rule.onNodeWithTag(ATTACHMENT_TAG).getUnclippedBoundsInRoot()
        val expectedHeight = with(rule.density) { ComposerResizeStripHeight.roundToPx() }
        val actualHeight = with(rule.density) { (strip.bottom - strip.top).roundToPx() }
        assertEquals(surface.top, strip.top)
        assertEquals(expectedHeight, actualHeight)
        assertEquals(strip.bottom, card.top)
    }

    /** Creates a send that still owns the stored original while its upload is in flight. */
    private fun uploadingDocument(
        groupId: String,
        documentId: String,
        byteCount: Long,
        now: Long,
    ): AttachmentCollectionOperation {
        val id = "return-native-document"
        val item = PlannedCollectionItem("pick", CollectionItemKind.DOCUMENT, byteCount)
        val chunks = planAttachmentChunks(id, listOf(item))
        val stored = CollectionStoredDraft(documentId, byteCount, "application/pdf", fileBacked = false)
        return AttachmentCollectionOperation(
            id = id,
            accountRef = ACCOUNT,
            groupIdHex = groupId,
            items =
                listOf(
                    CollectionItem(item.id, "content://collection.test/notes.pdf", item.kind, storedDraft = stored),
                ),
            chunks = chunks,
            createdAtMs = now,
            updatedAtMs = now,
        ).withChunkState(chunks.single().id, CollectionChunkState.UPLOADING, CollectionItemState.UPLOADING, now)
    }

    private companion object {
        const val ACCOUNT = "account"
        const val ATTACHMENT_TAG = "conversation.composer.attachment.0"
        const val WAIT_MS = 15_000L
    }
}
