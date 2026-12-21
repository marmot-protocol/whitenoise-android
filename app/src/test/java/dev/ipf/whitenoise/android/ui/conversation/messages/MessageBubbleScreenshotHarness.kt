package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.TimelineReplyPreviewFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.conversation.media.MediaFileBubbleContent
import dev.ipf.whitenoise.android.ui.conversation.media.resolveAttachmentPresentation
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.compose.ui.test.junit4.v2.createComposeRule as createV2ComposeRule

/** Owns deterministic message, account, roster, and media fixtures shared by message-bubble tests. */
open class MessageBubbleScreenshotFixtures {
    protected fun fixtureController(appState: WhiteNoiseAppState) =
        ConversationController(
            appState = appState,
            initialGroup = group(),
            initialMemberSnapshot = memberSnapshot(),
            groupRosterReader = { _, _ -> authoritativeRoster() },
        )

    /** The production bubble for [item] with inert row callbacks; [selected] also enters selection mode. */
    @Composable
    protected fun InertMessageBubble(
        item: TimelineMessage,
        controller: ConversationController,
        appState: WhiteNoiseAppState,
        showSenderAvatar: Boolean = false,
        selected: Boolean = false,
        textSelectionMode: Boolean = false,
        isActionMenuOpen: Boolean = false,
        showSenderName: Boolean = false,
        parseMarkdown: suspend (String) -> MarkdownDocumentFfi = ::markdown,
    ) = MessageBubble(
        item = item,
        controller = controller,
        appState = appState,
        highlighted = false,
        selectionMode = selected,
        textSelectionMode = textSelectionMode,
        onTextSelectionModeChange = {},
        onTextSelectionBoundsChange = {},
        batchSelectable = true,
        selected = selected,
        onToggleSelection = {},
        rangeDragActive = false,
        onDragSelectionStart = {},
        onDragSelection = { false },
        onDragSelectionEnd = {},
        onDragSelectionCancel = {},
        quickReactionEmojis = emptyList(),
        recentEmojis = emptyList(),
        onEmojiUsed = {},
        isActionMenuOpen = isActionMenuOpen,
        onActionMenuOpenChange = {},
        onReplyPreviewClick = {},
        showSenderAvatar = showSenderAvatar,
        showSenderName = showSenderName,
        parseMarkdown = parseMarkdown,
    )

    /** Creates a single-account app state without persistent draft side effects. */
    protected fun fileFooterAppState(
        context: Context,
        marmot: MarmotInterface? = null,
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(ShotsFixtures.NoDrafts),
        accountIdHexResolver = { null },
        initialMarmotRuntime = marmot?.let { AppMarmotRuntime(context.cacheDir.resolve("file-footer").path, it) },
        accounts = listOf(ShotsFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
        activeAccountRef = ACCOUNT_REF,
    ).also { state ->
        // The block list is known and empty, as the file-footer suites rendered at base.
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
    }

    /** Builds a deterministic confirmed-message fixture with a canonical protocol id. */
    protected fun fileTimelineMessage(
        index: Int,
        fileName: String,
        mine: Boolean = false,
        caption: String = "",
        hasReply: Boolean = false,
        fileNames: List<String> = listOf(fileName),
        mediaType: String = "application/pdf",
        attachments: List<Pair<String, String>> = fileNames.map { it to mediaType },
        invalidationStatus: String? = null,
        status: MessageStatus = if (mine) MessageStatus.Sent else MessageStatus.Received,
        retentionSeconds: ULong? = null,
        retentionExpiresAt: ULong? = null,
        // MarmotKit 0.10 projects attachments as outcomes and echoes no imeta tags; false builds that shape
        // and derives the app record the way the controller does, through TimelineProjector.
        engineEchoesTags: Boolean = true,
        sticker: StickerRefFfi? = null,
    ): TimelineMessage {
        val messageId = index.toString(16).padStart(2, '0') + "00".repeat(31)
        val (sender, direction) = if (mine) ACCOUNT_ID to "sent" else SENDER_ID to "received"
        val timestamp = (ONE_AM_UTC_EPOCH_SECONDS + index).toULong()
        val tokens = markdown(caption)
        val mediaTags = attachments.map { (name, type) -> MessageTagFfi(listOf("imeta", "m $type", "filename $name")) }
        val record =
            AppMessageRecordFfi(
                invalidated = false,
                messageIdHex = messageId,
                direction = direction,
                groupIdHex = GROUP_ID,
                sender = sender,
                plaintext = caption,
                contentTokens = tokens,
                kind = 9uL,
                tags = mediaTags,
                sourceEpoch = 1uL,
                retentionSeconds = retentionSeconds,
                retentionExpiresAt = retentionExpiresAt,
                recordedAt = timestamp,
                receivedAt = timestamp,
                sticker = sticker,
            )
        val projected =
            projectedTimelineRecord(
                record = record,
                tags = if (engineEchoesTags) mediaTags else emptyList(),
                attachments = attachments,
                hasReply = hasReply,
                invalidationStatus = invalidationStatus,
            )
        return TimelineMessage(
            id = "msg:$messageId",
            record = if (engineEchoesTags) record else TimelineProjector.toAppMessageRecord(projected),
            status = status,
            projected = projected,
        )
    }

    private fun projectedTimelineRecord(
        record: AppMessageRecordFfi,
        tags: List<MessageTagFfi>,
        attachments: List<Pair<String, String>>,
        hasReply: Boolean,
        invalidationStatus: String?,
    ) = TimelineMessageRecordFfi(
        agentItem = null,
        agentItemFirstEventMissing = false,
        clientToken = null,
        messageIdHex = record.messageIdHex,
        sourceMessageIdHex = record.messageIdHex,
        direction = record.direction,
        groupIdHex = record.groupIdHex,
        sender = record.sender,
        plaintext = record.plaintext,
        contentTokens = record.contentTokens,
        kind = record.kind,
        tags = tags,
        timelineAt = record.recordedAt,
        receivedAt = record.receivedAt,
        replyToMessageIdHex = PARENT_MESSAGE_ID.takeIf { hasReply },
        replyPreview = replyPreview().takeIf { hasReply },
        mediaJson = null,
        media = MessageAttachments.acceptedOutcomes(attachments.map { (name, type) -> fileReference(name, type) }),
        thread = null,
        poll = null,
        groupSystem = null,
        hasReports = false,
        edit = null,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = invalidationStatus,
        sourceEpoch = record.sourceEpoch,
        retentionSeconds = record.retentionSeconds,
        retentionExpiresAt = record.retentionExpiresAt,
        sticker = record.sticker,
        importedFrom = null,
        recipientConfirmed = false,
        historyImportProvenance = null,
    )

    /** Builds a text or sticker message with no file attachments. */
    protected fun textTimelineMessage(
        index: Int,
        body: String = "",
        mine: Boolean = false,
        hasReply: Boolean = false,
        status: MessageStatus = if (mine) MessageStatus.Sent else MessageStatus.Received,
        invalidationStatus: String? = null,
        sticker: StickerRefFfi? = null,
    ): TimelineMessage =
        fileTimelineMessage(
            index = index,
            fileName = "",
            mine = mine,
            caption = body,
            hasReply = hasReply,
            attachments = emptyList(),
            invalidationStatus = invalidationStatus,
            status = status,
            sticker = sticker,
        )

    /** Queues a real optimistic attachment and normalizes only its clock for stable assertions. */
    protected fun ConversationController.pendingFileTimelineMessage(
        index: Int,
        fileName: String = PENDING_GENERIC_FILE,
        failed: Boolean = false,
    ): TimelineMessage =
        runBlocking {
            retryMembers()
            val queued =
                requireNotNull(
                    queueAttachments(
                        attachments = listOf(PendingAttachment(byteArrayOf(1, 2, 3, 4), "application/zip", fileName)),
                        caption = null,
                    ),
                )
            val deterministicTimestamp = (ONE_AM_UTC_EPOCH_SECONDS + index).toULong()
            TimelineMessage(
                id = queued.key,
                record =
                    queued.optimistic.copy(
                        recordedAt = deterministicTimestamp,
                        receivedAt = deterministicTimestamp,
                    ),
                status = if (failed) MessageStatus.Failed else MessageStatus.Pending,
                timelineOrder = queued.optimisticOrder,
            )
        }

    /** Creates a canonical encrypted-media reference without network access. */
    protected fun fileReference(
        fileName: String,
        mediaType: String,
    ) = MediaAttachmentReferenceFfi(
        locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/$fileName")),
        ciphertextSha256 = "a".repeat(64),
        plaintextSha256 = "b".repeat(64),
        nonceHex = "c".repeat(24),
        fileName = fileName,
        mediaType = mediaType,
        version = EncryptedMediaVersionFfi.V1,
        sourceEpoch = 1uL,
        dim = null,
        thumbhash = null,
    )

    /** Provides a deterministic parent projection for the captioned reply case. */
    protected fun replyPreview() =
        TimelineReplyPreviewFfi(
            retentionSeconds = null,
            retentionExpiresAt = null,
            messageIdHex = PARENT_MESSAGE_ID,
            sender = SENDER_ID,
            plaintext = "Parent message",
            contentTokens = markdown("Parent message"),
            kind = 9uL,
            mediaJson = null,
            media = emptyList(),
            replyToMessageIdHex = null,
            thread = null,
            deleted = false,
            deletionSource = DeletionSourceFfi.UNKNOWN,
            invalidationStatus = null,
            sticker = null,
        )

    /** Seeds the matching local member used before authoritative roster hydration. */
    protected fun memberSnapshot() =
        GroupMemberSnapshot(
            listOf(AppGroupMemberRecordFfi(ACCOUNT_ID, ACCOUNT_REF, local = true)),
        )

    /** Returns the stable authoritative self roster required by optimistic attachment queuing. */
    protected fun authoritativeRoster() =
        GroupRosterFfi(
            groupIdHex = GROUP_ID,
            members =
                listOf(
                    GroupMemberDetailsFfi(
                        memberIdHex = ACCOUNT_ID,
                        account = ACCOUNT_REF,
                        local = true,
                        isAdmin = true,
                        isSelf = true,
                        npub = "npub-$ACCOUNT_ID",
                        displayName = null,
                    ),
                ),
            epoch = 1uL,
            rosterRevision = 1uL,
            selfMembership = SelfMembershipFfi.MEMBER,
            memberCount = 1u,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )

    /** Builds the deterministic encrypted-media group shared across renderer cases. */
    protected fun group() =
        ShotsFixtures
            .group(
                groupIdHex = GROUP_ID,
                name = "File width group",
                admins = listOf(ACCOUNT_ID),
                nostrGroupIdHex = "03".repeat(32),
            ).copy(profilePresent = true)

    /** Projects fixture captions through the same Markdown document shape consumed by the bubble. */
    protected fun markdown(text: String) =
        MarkdownDocumentFfi(
            truncated = false,
            blocks =
                text
                    .takeIf(String::isNotBlank)
                    ?.let { listOf(MarkdownBlockFfi.Paragraph(inlines = listOf(MarkdownInlineFfi.Text(it)))) }
                    .orEmpty(),
            blankLinesBefore = byteArrayOf(),
        )

    /** Mirrors the successful native handoff that caches every own attachment before canonical projection. */
    protected fun WhiteNoiseAppState.cacheCanonicalOwnFiles(item: TimelineMessage) {
        repeat(requireNotNull(item.projected).media.size) { attachmentIndex ->
            assertTrue(
                "canonical own file must be retained before projection",
                cacheMediaPlaintext(
                    mediaCacheKey(ACCOUNT_REF, item.record.groupIdHex, item.record.messageIdHex, attachmentIndex),
                    byteArrayOf(1, 2, 3, 4),
                ),
            )
        }
    }

    /** Renders a remote [MediaFileBubbleContent] inside the standard padded card surface. */
    @Composable
    protected fun ReceivedFileCardSurface(
        reference: MediaAttachmentReferenceFfi,
        cardModifier: Modifier = Modifier,
    ) {
        WhiteNoiseTheme {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp)) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(Radii.md),
                    modifier = Modifier.fillMaxWidth().then(cardModifier),
                ) {
                    MediaFileBubbleContent(
                        reference = reference,
                        presentation = resolveAttachmentPresentation(reference.mediaType, reference.fileName),
                        transferState = AttachmentTransferState.Remote,
                    )
                }
            }
        }
    }

    /** Verifies a caption-owned text element sits under the file card rather than inside it. */
    protected fun ComposeContentTestRule.assertNodeBelowCard(
        cardTag: String,
        text: String,
    ) {
        val cardBounds = onNodeWithTag(cardTag, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val nodeBounds = onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("'$text' must sit below the file card", nodeBounds.top >= cardBounds.bottom)
    }

    /** Verifies a caption-owned glyph sits under the file card rather than inside it. */
    protected fun ComposeContentTestRule.assertDescriptionBelowCard(
        cardTag: String,
        description: String,
    ) {
        val cardBounds = onNodeWithTag(cardTag, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val nodeBounds = onNodeWithContentDescription(description, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("'$description' must sit below the file card", nodeBounds.top >= cardBounds.bottom)
    }

    /** Verifies [inner] is completely enclosed within [outer]. */
    protected fun assertBoundsInside(
        outer: DpRect,
        inner: DpRect,
    ) {
        assertTrue(inner.left >= outer.left)
        assertTrue(inner.top >= outer.top)
        assertTrue(inner.right <= outer.right)
        assertTrue(inner.bottom <= outer.bottom)
    }

    protected companion object {
        const val ONE_AM_UTC_EPOCH_SECONDS = 3_600
        const val ACCOUNT_REF = "personal"
        const val ACCOUNT_ID = "0100000000000000000000000000000000000000000000000000000000000000"
        const val SENDER_ID = "0200000000000000000000000000000000000000000000000000000000000000"
        const val GROUP_ID = "0400000000000000000000000000000000000000000000000000000000000000"
        const val PARENT_MESSAGE_ID = "0600000000000000000000000000000000000000000000000000000000000000"
        const val PENDING_GENERIC_FILE = "pending-generic-archive.zip"
    }
}

/** Native-graphics Robolectric host for message-bubble screenshot tests; subclasses add `@Config(qualifiers = ...)`. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
abstract class MessageBubbleRobolectricScreenshotTest : MessageBubbleScreenshotFixtures()

/** Message-bubble screenshot host using the v2 Compose rule with [UnconfinedTestDispatcher]. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class MessageBubbleV2ScreenshotTest : MessageBubbleRobolectricScreenshotTest() {
    @get:Rule val composeRule = createV2ComposeRule(effectContext = UnconfinedTestDispatcher())
}

/** Message-bubble screenshot host owning a shared context, app state, controller, and teardown lifecycle. */
abstract class MessageBubbleControllerScreenshotTest(
    marmot: MarmotInterface? = null,
) : MessageBubbleRobolectricScreenshotTest() {
    protected val context: Context = ApplicationProvider.getApplicationContext()
    protected val appState: WhiteNoiseAppState = fileFooterAppState(context, marmot = marmot)
    protected val controller: ConversationController = fixtureController(appState)

    /** Runs in a `finally` block after [controller] is cleared. */
    protected open fun onTearDown() = Unit

    @After fun releaseController() {
        try {
            controller.onCleared()
        } finally {
            onTearDown()
        }
    }

    /** Composes the real message bubble bound to this suite's [controller] and [appState]. */
    @Composable
    protected fun Bubble(
        item: TimelineMessage,
        showSenderAvatar: Boolean = false,
        selected: Boolean = false,
        textSelectionMode: Boolean = false,
        isActionMenuOpen: Boolean = false,
        showSenderName: Boolean = false,
        parseMarkdown: suspend (String) -> MarkdownDocumentFfi = ::markdown,
    ) = InertMessageBubble(
        item = item,
        controller = controller,
        appState = appState,
        showSenderAvatar = showSenderAvatar,
        selected = selected,
        textSelectionMode = textSelectionMode,
        isActionMenuOpen = isActionMenuOpen,
        showSenderName = showSenderName,
        parseMarkdown = parseMarkdown,
    )
}

/** Controller-backed message-bubble screenshot host using the v2 Compose rule with [UnconfinedTestDispatcher]. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class MessageBubbleV2ControllerScreenshotTest(
    marmot: MarmotInterface? = null,
) : MessageBubbleControllerScreenshotTest(marmot) {
    @get:Rule val composeRule = createV2ComposeRule(effectContext = UnconfinedTestDispatcher())

    /** Renders [items] inside a light [Surface] column with 12 dp padding and 12 dp vertical spacing. */
    protected fun setSurfaceBubbleColumn(vararg items: TimelineMessage) {
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        items.forEach { Bubble(it) }
                    }
                }
            }
        }
    }

    /** Renders [rows] in a themed 12 dp padded column, mirrored at 200% text when [rtlLarge] is set. */
    protected fun setThemedBubbleRows(
        rows: List<TimelineMessage>,
        mode: AppThemeMode,
        rtlLarge: Boolean = false,
        spacing: Dp = 8.dp,
    ) {
        appState.updateThemeMode(mode)
        composeRule.setContent {
            ShotsTheme(
                darkTheme = mode != AppThemeMode.Light,
                amoled = mode == AppThemeMode.Amoled,
                fontScale = if (rtlLarge) 2f else 1f,
                rtl = rtlLarge,
            ) {
                Column(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(12.dp),
                    verticalArrangement = if (spacing > 0.dp) Arrangement.spacedBy(spacing) else Arrangement.Top,
                ) {
                    rows.forEach { Bubble(it) }
                }
            }
        }
    }
}

/** Controller-backed v2 message-bubble screenshot host pinned to a 12-hour UTC clock. */
abstract class MessageBubbleV2ClockedScreenshotTest(
    marmot: MarmotInterface? = null,
) : MessageBubbleV2ControllerScreenshotTest(marmot) {
    @get:Rule val clock = ShotsClockRule(timeFormat = "12")
}

/** Controller-backed v1 message-bubble screenshot host pinned to a 12-hour UTC clock. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class MessageBubbleV1ClockedScreenshotTest : MessageBubbleControllerScreenshotTest() {
    @get:Rule val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    @get:Rule val clock = ShotsClockRule(timeFormat = "12")
}
