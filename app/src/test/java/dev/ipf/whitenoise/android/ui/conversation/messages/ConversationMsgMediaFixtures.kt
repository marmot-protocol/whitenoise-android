package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.EditVersion
import dev.ipf.whitenoise.android.media.MediaPipeline.THUMBNAIL_MAX_EDGE_PX
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.parseMarkdownOrEmpty
import dev.ipf.whitenoise.android.ui.SpeakableTextProjection
import dev.ipf.whitenoise.android.ui.conversation.TimelineRowMessageBubble
import dev.ipf.whitenoise.android.ui.conversation.composer.MessageActionPolicy
import dev.ipf.whitenoise.android.ui.conversation.media.decodeMessageAttachmentImage
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdEmph
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import java.io.ByteArrayOutputStream
import java.util.Locale

/** Shared setup for the conversation message and media UI tests. */
internal object ConversationMsgMediaFixtures {
    /** Sets [content] inside [WhiteNoiseTheme]; a null [darkTheme] follows the system like the theme's own default. */
    fun ComposeContentTestRule.setThemed(
        darkTheme: Boolean? = null,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        content: @Composable () -> Unit,
    ) = setContent {
        WhiteNoiseTheme(
            darkTheme = darkTheme ?: isSystemInDarkTheme(),
            amoled = amoled,
            fontScale = fontScale,
            content = content,
        )
    }

    object NoDrafts : DraftPersistence by NoOpDraftPersistence

    fun runningLocalAccount(
        label: String,
        accountIdHex: String,
    ) = StateRecords.accountSummary(label = label, accountIdHex = accountIdHex)

    /** An app state without drafts; [accountIdHex] adds [activeAccountRef] as a running local-signing account. */
    fun conversationAppState(
        activeAccountRef: String = "",
        accountIdHex: String? = null,
        context: Context = ApplicationProvider.getApplicationContext(),
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(NoDrafts),
        accountIdHexResolver = { null },
        accounts = listOfNotNull(accountIdHex?.let { runningLocalAccount(activeAccountRef, it) }),
        activeAccountRef = activeAccountRef,
    )

    fun emptyMarkdownDocument() = StateRecords.markdown()

    /** A complete markdown document holding [blocks] with no leading blank lines. */
    fun markdownDocumentOf(vararg blocks: MarkdownBlockFfi) = mdDoc(*blocks)

    /** A chat record whose optional fields default to a plain received message with no media or retention. */
    fun appMessageRecord(
        messageIdHex: String,
        groupIdHex: String,
        sender: String,
        plaintext: String,
        direction: String = "received",
        contentTokens: MarkdownDocumentFfi = emptyMarkdownDocument(),
        kind: ULong = 9uL,
        tags: List<MessageTagFfi> = emptyList(),
        sticker: StickerRefFfi? = null,
        sourceEpoch: ULong? = null,
        retentionSeconds: ULong? = null,
        retentionExpiresAt: ULong? = null,
        recordedAt: ULong = 1uL,
        receivedAt: ULong = 1uL,
        invalidated: Boolean = false,
    ) = StateRecords.messageRecord(
        messageIdHex = messageIdHex,
        direction = direction,
        groupIdHex = groupIdHex,
        sender = sender,
        plaintext = plaintext,
        contentTokens = contentTokens,
        kind = kind,
        tags = tags,
        sticker = sticker,
        sourceEpoch = sourceEpoch,
        retentionSeconds = retentionSeconds,
        retentionExpiresAt = retentionExpiresAt,
        recordedAt = recordedAt,
        receivedAt = receivedAt,
        invalidated = invalidated,
    )

    /** An encrypted attachment reference; optional fields default to a V1, epoch-1 reference without locators. */
    fun attachmentReference(
        fileName: String,
        mediaType: String,
        ciphertextSha256: String,
        plaintextSha256: String,
        nonceHex: String,
        locators: List<MediaLocatorFfi> = emptyList(),
        version: EncryptedMediaVersionFfi = EncryptedMediaVersionFfi.V1,
        sourceEpoch: ULong = 1uL,
        sourceEpochIdentity: String? = null,
        dim: String? = null,
        thumbhash: String? = null,
    ) = StateRecords.attachmentReference(
        fileName = fileName,
        mediaType = mediaType,
        ciphertextSha256 = ciphertextSha256,
        plaintextSha256 = plaintextSha256,
        nonceHex = nonceHex,
        locators = locators,
        version = version,
        sourceEpoch = sourceEpoch,
        sourceEpochIdentity = sourceEpochIdentity,
        dim = dim,
        thumbhash = thumbhash,
    )

    /** The timeline test group as [groupIdHex] named [name] with nostr group `03…`, optionally without endpoints. */
    fun msgMediaGroup(
        groupIdHex: String,
        name: String,
        admins: List<String>,
        blobEndpoints: Boolean = true,
    ): AppGroupRecordFfi {
        val group = conversationTimelineTestGroup()
        val media = group.encryptedMedia
        val noEndpoints = media.copy(allowedLocatorKinds = emptyList(), defaultBlobEndpoints = emptyList())
        return group.copy(
            groupIdHex = groupIdHex,
            name = name,
            admins = admins,
            nostrGroupIdHex = "03".repeat(32),
            encryptedMedia = if (blobEndpoints) media else noEndpoints,
        )
    }

    /** A 16 px PNG painted by [paint]; with [verifyDecodes] the attachment decoder must accept it first. */
    fun msgMediaPng(
        verifyDecodes: Boolean = true,
        paint: (Bitmap) -> Unit = {},
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val bytes =
            try {
                paint(bitmap)
                ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        if (verifyDecodes) {
            val decoded = runBlocking { decodeMessageAttachmentImage(bytes, "image/png", THUMBNAIL_MAX_EDGE_PX) }
            assertNotNull("Synthetic PNG must decode before exercising the UI", decoded)
        }
        return bytes
    }

    fun appString(id: Int): String = ApplicationProvider.getApplicationContext<Context>().getString(id)

    /** Opens a conversation on the media download fixture's group. */
    fun MediaDownloadIntegrationFixture.groupController() =
        ConversationController(
            appState = state,
            initialGroup = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
        )

    /** Selects validated Wi-Fi and refreshes native automatic permission so images download automatically. */
    fun MediaDownloadIntegrationFixture.enableAutomaticImages() {
        if (!state.accountListLoaded && state.accounts.isEmpty()) {
            state.publishRefreshedAccountList(
                Result.success(
                    listOf(
                        StateRecords.accountSummary(
                            label = MediaDownloadIntegrationFixture.ACCOUNT,
                            accountIdHex = "synthetic-account-id",
                        ),
                    ),
                ),
            )
        }
        state.network.hasActiveNetworkSnapshot = true
        state.network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
        state.network.validatedInternetNetworks.update(1L, available = true)
        state.network.noteUsableValidatedInternetSnapshot()
        state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi, true)
        state.refreshNativeAttachmentPermissions()
        assertTrue(state.shouldAutoDownloadMedia(MediaAutoDownloadType.Image))
    }

    /** Moves from Wi-Fi to metered mobile data, where the default settings load images only after a tap. */
    fun MediaDownloadIntegrationFixture.holdAutomaticImages() {
        val mobileData = setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered)
        state.network.activeNetworkTypesSnapshot = mobileData
        state.refreshNativeAttachmentPermissions()
        assertFalse(state.shouldAutoDownloadMedia(MediaAutoDownloadType.Image))
    }

    fun editedMarkdownState(
        messageIdHex: String,
        text: String,
    ) = EditState(
        latestText = text,
        count = 1,
        versions = listOf(EditVersion(messageIdHex = messageIdHex, text = text, recordedAt = 2uL)),
    )

    /** The parsed form of `Edited *[word]*`. */
    fun editedMarkdownDocument(word: String) = mdParagraphDoc(mdText("Edited "), mdEmph(word))

    /** A received record whose original body is `Original **value**`. */
    fun editedMarkdownRecord(
        messageIdHex: String,
        groupIdHex: String,
        sender: String,
    ) = appMessageRecord(
        messageIdHex = messageIdHex,
        groupIdHex = groupIdHex,
        sender = sender,
        plaintext = "Original **value**",
        contentTokens = mdParagraphDoc(mdText("Original "), mdStrong("value")),
    )

    /** Renders the body and footer of an edited bubble with the production TTS leaf highlight resolver. */
    @Composable
    fun EditedMarkdownBodyHarness(
        item: TimelineMessage,
        controller: ConversationController,
        appState: WhiteNoiseAppState,
        bodyText: String,
        bodyMarkdownDocument: MarkdownDocumentFfi,
        effectivePassage: TtsPassage?,
        projection: SpeakableTextProjection,
        textSelectionMode: Boolean = false,
        modifier: Modifier = Modifier,
    ) {
        val resolver =
            rememberTtsLeafHighlightResolver(
                passage = effectivePassage,
                messageIdHex = item.record.messageIdHex,
                projection = projection,
                prepared = preparedHighlightSpeech(projection),
            )
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.width(320.dp).then(modifier)) {
            Column {
                BubbleBodyFooterAndRetry(
                    item = item,
                    record = item.record,
                    controller = controller,
                    appState = appState,
                    bodyText = bodyText,
                    bodyMarkdownDocument = bodyMarkdownDocument,
                    deleted = false,
                    persistedFailure = false,
                    textSelectionMode = textSelectionMode,
                    customBubbleColorActive = false,
                    selectableTextLayoutReporter = { _, _, _ -> },
                    markdownLinkLayoutReporter = { _, _, _, _ -> },
                    onCopyMarkdownLink = {},
                    plainTextSelectionModifier = Modifier,
                    onPlainTextLayout = {},
                    ttsLeafHighlightResolver = resolver,
                    ttsReadAloudProgress = null,
                    selectionWrapper = { content -> content() },
                    collapsible = false,
                    replyPreviewPresent = false,
                    hasMedia = false,
                    bubbleBackgroundColor = MaterialTheme.colorScheme.surface,
                    bubbleContentColor = MaterialTheme.colorScheme.onSurface,
                    timestampColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    showStatus = false,
                    editedLabel = null,
                    onEditedClick = null,
                    invalidationWarning = null,
                    mine = false,
                    onExpand = {},
                )
            }
        }
    }

    /** A read-aloud passage for [messageIdHex] that addresses [projection], with an optional visible word. */
    fun ttsPassage(
        projection: SpeakableTextProjection,
        sentenceIndex: Int = 0,
        word: TtsVisibleTextSpan? = null,
        messageIdHex: String = "m1",
    ) = TtsPassage(messageIdHex, sentenceIndex, projection.projectionId, visibleWord = listOfNotNull(word))

    /** [resolveTtsRenderedHighlight] for message `m1` in the US locale. */
    fun TtsPassage.renderedHighlight(
        projection: SpeakableTextProjection,
        leafId: String,
        text: String,
    ) = resolveTtsRenderedHighlight(this, "m1", projection, leafId, text, Locale.US)

    /** [MessageBubble] inputs with batch selection enabled and inert reaction, reply and selection callbacks. */
    data class MsgMediaBubble(
        val item: TimelineMessage,
        val controller: ConversationController,
        val appState: WhiteNoiseAppState,
        val selectionMode: Boolean = false,
        val selected: Boolean = false,
        val textSelectionMode: Boolean = false,
        val onTextSelectionModeChange: (Boolean) -> Unit = {},
        val rangeDragActive: Boolean = false,
        val onDragSelectionStart: (Float) -> Unit = {},
        val onDragSelection: (Float) -> Boolean = { false },
        val onDragSelectionEnd: () -> Unit = {},
        val onDragSelectionCancel: () -> Unit = {},
        val isActionMenuOpen: Boolean = false,
        val onActionMenuOpenChange: (Boolean) -> Unit = {},
        val showSenderAvatar: Boolean = false,
        val collapseLongMessages: Boolean = true,
        val readOnly: Boolean = false,
        val restrictLocalActions: Boolean = readOnly,
        val ttsHighlightPassage: TtsPassage? = null,
        val ttsReadAloudProgress: TtsReadAloudProgress? = null,
        val quickReactionEmojis: List<String> = emptyList(),
    ) {
        @Composable
        fun Content() =
            MessageBubble(
                item = item,
                controller = controller,
                appState = appState,
                highlighted = false,
                selectionMode = selectionMode,
                textSelectionMode = textSelectionMode,
                onTextSelectionModeChange = onTextSelectionModeChange,
                onTextSelectionBoundsChange = {},
                batchSelectable = true,
                selected = selected,
                onToggleSelection = {},
                rangeDragActive = rangeDragActive,
                onDragSelectionStart = onDragSelectionStart,
                onDragSelection = onDragSelection,
                onDragSelectionEnd = onDragSelectionEnd,
                onDragSelectionCancel = onDragSelectionCancel,
                quickReactionEmojis = quickReactionEmojis,
                recentEmojis = emptyList(),
                onEmojiUsed = {},
                isActionMenuOpen = isActionMenuOpen,
                onActionMenuOpenChange = onActionMenuOpenChange,
                onReplyPreviewClick = {},
                showSenderAvatar = showSenderAvatar,
                collapseLongMessages = collapseLongMessages,
                actionPolicy = MessageActionPolicy(readOnly, restrictLocalActions),
                ttsHighlightPassage = ttsHighlightPassage,
                ttsReadAloudProgress = ttsReadAloudProgress,
            )
    }

    /** [TimelineRowMessageBubble] inputs with inert range drag, reaction and reply callbacks. */
    data class MsgMediaTimelineRow(
        val item: TimelineMessage,
        val controller: ConversationController,
        val appState: WhiteNoiseAppState,
        val messageIdHex: String = item.record.messageIdHex,
        val selectionMode: Boolean = false,
        val selected: Boolean = false,
        val batchSelectable: Boolean = false,
        val onToggleSelection: () -> Unit = {},
        val textSelectionMode: Boolean = false,
        val onTextSelectionModeChange: (Boolean) -> Unit = {},
        val onDragSelectionStart: (Float) -> Unit = {},
        val quickReactionEmojis: List<String> = emptyList(),
        val isActionMenuOpen: Boolean = false,
        val onActionMenuOpenChange: (Boolean) -> Unit = {},
        val onForwardMenuHandoff: () -> Unit = {},
        val collapseLongMessages: Boolean = false,
        val readOnly: Boolean = false,
        val restrictLocalActions: Boolean = readOnly,
        val parseMarkdown: suspend (String) -> MarkdownDocumentFfi = { appState.parseMarkdownOrEmpty(it) },
    ) {
        @Composable
        fun Content() =
            TimelineRowMessageBubble(
                messageIdHex = messageIdHex,
                item = item,
                controller = controller,
                appState = appState,
                highlighted = false,
                selectionMode = selectionMode,
                textSelectionMode = textSelectionMode,
                onTextSelectionModeChange = onTextSelectionModeChange,
                onTextSelectionBoundsChange = {},
                batchSelectable = batchSelectable,
                selected = selected,
                onToggleSelection = onToggleSelection,
                rangeDragActive = false,
                onDragSelectionStart = onDragSelectionStart,
                onDragSelection = { false },
                onDragSelectionEnd = {},
                onDragSelectionCancel = {},
                quickReactionEmojis = quickReactionEmojis,
                recentEmojis = emptyList(),
                onEmojiUsed = {},
                isActionMenuOpen = isActionMenuOpen,
                onActionMenuOpenChange = onActionMenuOpenChange,
                onForwardMenuHandoff = onForwardMenuHandoff,
                onReplyPreviewClick = {},
                showSenderName = false,
                showSenderAvatar = false,
                collapseLongMessages = collapseLongMessages,
                actionPolicy = MessageActionPolicy(readOnly, restrictLocalActions),
                parseMarkdown = parseMarkdown,
            )
    }
}
