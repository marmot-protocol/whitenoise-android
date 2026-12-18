package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntRect
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerFrame
import dev.ipf.whitenoise.android.ui.conversation.messages.BubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageActionMenu
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleFrame
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

/** Capabilities enabled on a [ShotsActionMenu] fixture; everything defaults to disabled or empty. */
internal data class ShotsActionMenuSpec(
    val anchorBoundsInWindow: IntRect? = null,
    val anchorWindowYPx: Float? = 8f,
    val canReply: Boolean = false,
    val canReact: Boolean = false,
    val canDelete: Boolean = false,
    val canEdit: Boolean = false,
    val canForward: Boolean = false,
    val forwardBlockedReason: ForwardBlockedReason? = null,
    val canSelect: Boolean = false,
    val canCopyText: Boolean = false,
    val canSpeak: Boolean = false,
    val canSpeakCodeLiterally: Boolean = false,
    val canTranslate: Boolean = false,
    val canSelectText: Boolean = false,
    val canKeepOnScreen: Boolean = false,
    val canShare: Boolean = false,
    val canSave: Boolean = false,
    val canInfo: Boolean = true,
    val quickReactionEmojis: List<String> = emptyList(),
    val previewDescription: String = "",
    val onTranslate: () -> Unit = {},
)

/** Inert [MessageActionMenu] for visual baselines driven by [spec]. */
@Composable
internal fun ShotsActionMenu(
    spec: ShotsActionMenuSpec = ShotsActionMenuSpec(),
    preview: (@Composable () -> Unit)? = null,
) {
    MessageActionMenu(
        expanded = true,
        anchorBoundsInWindow = spec.anchorBoundsInWindow,
        anchorWindowYPx = spec.anchorWindowYPx,
        canReply = spec.canReply,
        canReact = spec.canReact,
        canDelete = spec.canDelete,
        canEdit = spec.canEdit,
        canForward = spec.canForward,
        forwardBlockedReason = spec.forwardBlockedReason,
        canSelect = spec.canSelect,
        canCopyText = spec.canCopyText,
        canSpeak = spec.canSpeak,
        canSpeakCodeLiterally = spec.canSpeakCodeLiterally,
        canTranslate = spec.canTranslate,
        canSelectText = spec.canSelectText,
        canKeepOnScreen = spec.canKeepOnScreen,
        canShare = spec.canShare,
        canSave = spec.canSave,
        canInfo = spec.canInfo,
        quickReactionEmojis = spec.quickReactionEmojis,
        onDismissRequest = {},
        onReact = {},
        onOpenEmojiPicker = {},
        onReply = {},
        onEdit = {},
        onForward = {},
        onSelect = {},
        onSelectText = {},
        onCopyText = {},
        onSpeak = {},
        onTranslate = spec.onTranslate,
        onSave = {},
        onInfo = {},
        onDelete = {},
        previewDescription = spec.previewDescription,
        preview = preview,
    )
}

/** [MessageBubbleFrame] with inert mention defaults for chrome and reply baselines. */
@Composable
internal fun ShotsBubbleFrame(
    mine: Boolean,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    presentation: BubblePresentation = messageBubblePresentation(deleted = false, mine = mine),
    content: @Composable ColumnScope.() -> Unit,
) = MessageBubbleFrame(
    presentation = presentation,
    highlighted = highlighted,
    mine = mine,
    mentionedSelf = false,
    mentionedYouLabel = "Mentioned you",
    modifier = modifier,
    content = content,
)

/** Configuration for [ShotsMediaViewerFrame]; callbacks default to no-ops. */
internal data class ShotsMediaViewerSpec(
    val senderLabel: String = "Alex",
    val recordedAtLabel: String = "Jul 16, 2026, 3:45 PM",
    val currentPosition: Int = 1,
    val pageCount: Int = 1,
    val actionOwner: Any? = null,
    val chromeVisible: Boolean = true,
    val contentWindowInsets: WindowInsets? = null,
    val modifier: Modifier = Modifier.fillMaxSize(),
    val onSave: (() -> Unit)? = {},
    val onShare: (() -> Unit)? = {},
    val onForwardMessage: (() -> Unit)? = null,
    val onGoToMessage: (() -> Unit)? = null,
    val onSetGroupPicture: (() -> Unit)? = null,
    val groupPictureBusy: Boolean = false,
)

/** Production [MediaViewerFrame] with inert defaults and a remembered snackbar host. */
@Composable
internal fun ShotsMediaViewerFrame(
    spec: ShotsMediaViewerSpec = ShotsMediaViewerSpec(),
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    body: @Composable BoxScope.() -> Unit = {},
) = MediaViewerFrame(
    senderLabel = spec.senderLabel,
    recordedAtLabel = spec.recordedAtLabel,
    onDismiss = {},
    onSave = spec.onSave,
    onShare = spec.onShare,
    snackbarHostState = snackbarHostState,
    contentWindowInsets = spec.contentWindowInsets ?: WindowInsets.safeDrawing,
    modifier = spec.modifier,
    currentPosition = spec.currentPosition,
    pageCount = spec.pageCount,
    actionOwner = spec.actionOwner,
    onGoToMessage = spec.onGoToMessage,
    onForwardMessage = spec.onForwardMessage,
    chromeVisible = spec.chromeVisible,
    onSetGroupPicture = spec.onSetGroupPicture,
    groupPictureBusy = spec.groupPictureBusy,
    body = body,
)

/** Deterministic [ConversationDictationPlatform] capturing its recognition listener and readiness callback. */
internal class ShotsFakeDictationPlatform(
    private val microphonePermission: Boolean = true,
    private val deferReadinessCheck: Boolean = false,
) : ConversationDictationPlatform {
    private lateinit var readinessCallback: (Boolean) -> Unit
    lateinit var listener: ConversationDictationRecognitionListener

    override fun hasRecordAudioPermission() = microphonePermission

    override fun recognitionAvailable() = true

    override fun checkRecognitionActivity(callback: (Boolean) -> Unit): ConversationDictationTimeoutHandle {
        readinessCallback = callback
        if (!deferReadinessCheck) callback(recognitionActivityAvailable())
        return ConversationDictationTimeoutHandle {}
    }

    fun completeReadinessCheck(available: Boolean) = readinessCallback(available)

    override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession {
        this.listener = listener
        return object : RecognitionSession {
            override fun start() = Unit

            override fun stop() = Unit

            override fun cancel() = Unit

            override fun destroy() = Unit
        }
    }
}

/** Builds a [ConversationDictationController] backed by [platform] with an inert draft/timeout bridge. */
internal fun shotsDictationController(
    platform: ConversationDictationPlatform,
    draft: TextFieldValue,
    elapsedRealtime: (() -> Long)? = null,
): ConversationDictationController =
    if (elapsedRealtime != null) {
        ConversationDictationController(
            platform = platform,
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, 0L) },
            writeDraft = { _, _, _, _ -> 0L },
            providerDisclosureAccepted = { true },
            markProviderDisclosureAccepted = {},
            scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
            elapsedRealtime = elapsedRealtime,
        )
    } else {
        ConversationDictationController(
            platform = platform,
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, 0L) },
            writeDraft = { _, _, _, _ -> 0L },
            providerDisclosureAccepted = { true },
            markProviderDisclosureAccepted = {},
            scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
        )
    }
