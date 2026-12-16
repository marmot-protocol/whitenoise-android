package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataRefusal
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionOperationPhase
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.LONG_MESSAGE_COLLAPSE_SETTING
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.awaitAttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.conversation.reconcileDraftSends
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/** Covers the transcript's resumed PDF consent with a disposable native account and an in-process relay. */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class AttachmentCollectionPdfConsentAndroidTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun cancelFromTranscriptLeavesRestoredPdfCollectionPaused() =
        runBlocking {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(target)
            val root = Files.createTempDirectory(target.cacheDir.toPath(), "collection-pdf-consent-").toFile()
            val context =
                object : ContextWrapper(target) {
                    override fun getApplicationContext(): Context = this

                    override fun getCacheDir(): File = root.resolve("cache").apply { mkdirs() }

                    override fun getNoBackupFilesDir(): File = root.resolve("no-backup").apply { mkdirs() }
                }
            try {
                LoopbackNostrRelay().use { relay ->
                    val relays = listOf(relay.url)
                    val storage = root.resolve("marmot")
                    val native =
                        Marmot.newWithConfiguration(
                            storage.path,
                            relays,
                            MarmotOptions(
                                relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                                deployment = marmotDeploymentWhiteNoise(),
                            ),
                        )
                    try {
                        withTimeout(90_000) {
                            native.start()
                            verifyRestoredConsent(context, storage, native, relays)
                        }
                    } finally {
                        withContext(NonCancellable) { native.shutdownAndClose() }
                    }
                }
            } finally {
                target.deleteSharedPreferences(root.name)
                check(root.deleteRecursively())
            }
        }

    /** Opens the production screen with a native transcript and an isolated attachment journal. */
    private suspend fun verifyRestoredConsent(
        context: Context,
        storage: File,
        native: Marmot,
        relays: List<String>,
    ) {
        val account = native.createIdentity(relays, relays)
        val group =
            native
                .createGroup(account.label, "PDF collection fixture", emptyList(), null)
                .requireCreatedGroupId()
        val text = List(64) { "Previous transcript line" }.joinToString("\n")
        val messageId = native.sendText(account.label, group, text).messageIds.single()
        val operation = pausedPdfCollectionOperation(context.cacheDir, account.label, group)
        val groupRecord = native.groupDetails(account.label, group).group
        val members = GroupMemberSnapshot(native.groupMembers(account.label, group))
        val state =
            withContext(Dispatchers.Main.immediate) {
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                    accounts = listOf(account),
                    activeAccountRef = account.label,
                    accountIdHexResolver = { account.accountIdHex },
                    preferences =
                        context.getSharedPreferences(checkNotNull(storage.parentFile).name, Context.MODE_PRIVATE),
                    initialMarmotRuntime = AppMarmotRuntime(storage.path, native),
                )
            }
        val chat = SettingScope.Chat(checkNotNull(state.settingOwner()), group)
        state.saveSetting(LONG_MESSAGE_COLLAPSE_SETTING, chat, false).getOrThrow()
        try {
            val chat = state.loadNotificationChatListItem(account.label, group)
            val row = checkNotNull(chat.projection) { "the transcript fixture requires the native chat-list row" }
            val controller =
                withContext(Dispatchers.Main.immediate) {
                    ConversationController(
                        state,
                        groupRecord,
                        members,
                        initialChatListRow = row,
                        startOnConstruction = true,
                    )
                }
            try {
                verifyMountedConsent(state, controller, chat, operation, messageId)
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) { controller.onCleared() }
            }
        } finally {
            withContext(NonCancellable) { state.mutationsScope.coroutineContext[Job]?.cancelAndJoin() }
        }
    }

    /** Cancels the visible PDF prompt and verifies the live operation and its durable record still agree. */
    private suspend fun verifyMountedConsent(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        chat: ChatListItem,
        operation: AttachmentCollectionOperation,
        messageId: String,
    ) {
        val journal = AttachmentCollectionJournal(state.appContext.noBackupFilesDir)
        val mounted = mutableStateOf(true)
        composeRule.setContent {
            if (mounted.value) {
                WhiteNoiseTheme { ConversationScreen(state, chat, controller, onBack = { mounted.value = false }) }
            }
        }
        try {
            val operations = state.attachmentCollections.operations
            val message = composeRule.onNodeWithTag(messageBubbleRowTestTag(messageId), useUnmergedTree = true)
            val viewport = composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
            composeRule.waitUntil(30_000) {
                controller.hasPublishedAuthoritativeTimeline && viewport.isDisplayed() && message.isDisplayed()
            }
            assertTrue(
                "the native row must overflow the transcript",
                message.fetchSemanticsNode().size.height > viewport.fetchSemanticsNode().size.height,
            )
            assertFalse(operations.value.containsKey(operation.id))
            assertTrue(withContext(Dispatchers.IO) { journal.write(operation) })
            // Release the on-disk recovery after the list has measured its initial keyed message.
            withContext(Dispatchers.Main.immediate) { state.reconcileDraftSends(operation.accountRef, controller) }
            val details = composeRule.onNodeWithTag("conversation.attachment.collection.details")
            composeRule.waitUntil(30_000) {
                operations.value[operation.id] != null && details.isDisplayed()
            }
            val restored = checkNotNull(operations.value[operation.id])
            assertEquals(CollectionOperationPhase.PAUSED, restored.phase)
            assertEquals(1, restored.published)
            assertEquals(operation.nextChunk, restored.nextChunk)

            openAndCancelPausedPdfConsent(composeRule, state.appContext)
            composeRule.onNodeWithTag("conversation.attachment.collection.details").assertIsDisplayed()
            assertEquals(restored, operations.value[operation.id])
            withContext(Dispatchers.IO) {
                awaitAttachmentCollectionJournal()
                assertEquals(operation, journal.read(operation.accountRef, operation.groupIdHex).single())
            }
        } finally {
            composeRule.runOnIdle { mounted.value = false }
            composeRule.waitForIdle()
        }
    }
}

/** Builds the metadata record after the first chunk was accepted and an encrypted PDF remains paused. */
internal fun pausedPdfCollectionOperation(
    root: File,
    accountRef: String,
    groupIdHex: String,
): AttachmentCollectionOperation {
    val id = "paused-pdf-consent-$groupIdHex"
    val pdf =
        File(root, "metadata-consent.pdf").apply {
            writeText(
                "%PDF-1.7\n1 0 obj << /Type /Catalog >> endobj\n" +
                    "trailer << /Root 1 0 R /Encrypt 9 0 R >>\n%%EOF\n",
            )
        }
    assertEquals(PdfMetadataResult.Refused(PdfMetadataRefusal.Encrypted), PdfMetadataScrubber.inspect(pdf))
    val items =
        listOf(
            CollectionItem("sent-photo", "", CollectionItemKind.MEDIA),
            CollectionItem("paused-pdf", Uri.fromFile(pdf).toString(), CollectionItemKind.DOCUMENT),
        )
    val chunks = planAttachmentChunks(id, items.map { PlannedCollectionItem(it.id, it.kind, null) })
    val now = System.currentTimeMillis()
    return AttachmentCollectionOperation(
        id = id,
        accountRef = accountRef,
        groupIdHex = groupIdHex,
        items = items,
        chunks = chunks,
        createdAtMs = now,
        updatedAtMs = now,
        paused = true,
    ).withChunkState(chunks.first().id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
}

/** Enters consent through the timeline's Details card and cancels in the composition hosting the dialog. */
internal fun openAndCancelPausedPdfConsent(
    rule: ComposeContentTestRule,
    context: Context,
) {
    val details = rule.onNodeWithTag("conversation.attachment.collection.details")
    rule.waitUntil(30_000) { details.isDisplayed() }
    details.performClick()
    rule.onNodeWithText(context.getString(R.string.attachment_collection_resume)).performClick()
    rule.waitUntil(30_000) {
        rule.onAllNodesWithTag(COMPOSER_PDF_METADATA_DIALOG_TAG).fetchSemanticsNodes().isNotEmpty()
    }
    rule.onNodeWithTag(COMPOSER_PDF_METADATA_DIALOG_TAG).assertIsDisplayed()
    rule.onNodeWithTag("conversation.attachment.collection.panel").assertDoesNotExist()
    rule.onNodeWithText(context.getString(R.string.cancel)).performClick()
    rule.onNodeWithTag(COMPOSER_PDF_METADATA_DIALOG_TAG).assertDoesNotExist()
}
