package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.share.presentOutboundShareFailure
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentsFor
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Exact parent-owned source actions, revoked when their file row is replaced or detached. */
internal class TextAttachmentNativeActions(
    private val sourceIsCurrent: () -> Boolean,
    val playbackSource: dev.ipf.whitenoise.android.audio.AttachmentSpeechOwner? = null,
    private val shareSource: (suspend () -> Unit)? = {},
    private val saveSource: (suspend () -> Unit)?,
) {
    val canShare: Boolean get() = shareSource != null
    val canSave: Boolean get() = saveSource != null

    @Volatile
    private var attached = true
    private var saving = false

    /** True while a share is being prepared, so the reader offers no second one meanwhile. */
    var sharing by mutableStateOf(false)
        private set

    /** True while the actions are attached and their source message is still current. */
    fun isCurrent(): Boolean = attached && sourceIsCurrent()

    /** Serializes explicit saves and keeps cancellation separate from native export failures. */
    suspend fun save() {
        if (!isCurrent() || saving || saveSource == null) return
        saving = true
        try {
            saveSource()
        } finally {
            saving = false
        }
    }

    /** Serializes explicit shares: repeated taps while one is being prepared open a single share sheet. */
    suspend fun share() {
        if (!isCurrent() || sharing || shareSource == null) return
        sharing = true
        try {
            shareSource()
        } finally {
            sharing = false
        }
    }

    /** Invalidates captured save/read-aloud callbacks without touching another source's native transfer. */
    fun release() {
        attached = false
    }
}

/**
 * Prevents a suspended native download from publishing after its reader owner has changed. [publish] receives the
 * same owner check to run at the platform finalize boundary, so a save already writing cannot complete after the
 * owner changes.
 */
internal suspend fun <T> saveOwnedTextAttachment(
    isCurrent: () -> Boolean,
    materialize: suspend () -> T,
    publish: suspend (source: T, beforePublish: () -> Unit) -> Unit,
) {
    val publishContext = currentCoroutineContext()
    val requireOwner = {
        publishContext.ensureActive()
        if (!isCurrent()) throw CancellationException("text reader owner changed")
    }
    requireOwner()
    val source = materialize()
    requireOwner()
    publish(source, requireOwner)
}

/** Reuses the native Downloads publisher and cancellation-aware SAF fallback for this exact attachment index. */
@Composable
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
internal fun rememberTextAttachmentNativeActions(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
): TextAttachmentNativeActions {
    val context = LocalContext.current
    val fallback = rememberDocumentSaveFallback(appState, controller.group.groupIdHex)
    val shareTitle = stringResource(R.string.shared_media_share)
    val actions =
        remember(controller, messageIdHex, attachmentIndex, reference, mine, fallback, shareTitle) {
            val account = controller.boundAccountRef
            val runtime = appState.runtimeGeneration
            val group = controller.group.groupIdHex
            lateinit var owned: TextAttachmentNativeActions

            /** Whether the source message still exists and has not expired. */
            fun sourceIsCurrent(): Boolean {
                val item = controller.timeline.firstOrNull { it.record.messageIdHex == messageIdHex }
                val expiry = item?.record?.retentionExpiresAt?.takeIf { it > 0uL }
                val now = (System.currentTimeMillis().coerceAtLeast(0L) / 1_000L).toULong()
                val recordEpoch = item?.record?.sourceEpoch?.takeIf { it > 0uL }
                return account != null &&
                    appState.activeAccountRef == account &&
                    appState.runtimeGeneration == runtime &&
                    controller.boundAccountRef == account &&
                    controller.group.groupIdHex == group &&
                    item != null &&
                    messageIdHex !in controller.deletedMessageIds &&
                    messageIdHex !in controller.pendingTimelineRemovedMessageIds &&
                    item.projected?.deleted != true &&
                    item.projected?.invalidationStatus == null &&
                    (expiry == null || expiry > now) &&
                    (recordEpoch == null || recordEpoch == reference.sourceEpoch) &&
                    controller.isMessageMine(item.record) == mine &&
                    controller.attachmentsFor(item).firstOrNull { it.index == attachmentIndex }?.value == reference
            }
            owned =
                TextAttachmentNativeActions(
                    sourceIsCurrent = ::sourceIsCurrent,
                    playbackSource =
                        account?.let {
                            dev.ipf.whitenoise.android.audio
                                .AttachmentSpeechOwner(it, group, messageIdHex, attachmentIndex)
                        },
                    shareSource = {
                        shareOwnedTextAttachment(
                            context = context,
                            controller = controller,
                            messageIdHex = messageIdHex,
                            attachmentIndex = attachmentIndex,
                            reference = reference,
                            mine = mine,
                            shareTitle = shareTitle,
                            isCurrent = owned::isCurrent,
                        )
                    },
                ) {
                    val outcome =
                        saveTextAttachmentOutcome(
                            context = context,
                            controller = controller,
                            account = account,
                            messageIdHex = messageIdHex,
                            attachmentIndex = attachmentIndex,
                            reference = reference,
                            mine = mine,
                            fallback = fallback,
                            isCurrent = owned::isCurrent,
                        )
                    if (owned.isCurrent()) {
                        appState.presentMediaSaveOutcome(
                            outcome,
                            R.string.shared_media_saved,
                            R.string.shared_media_save_failed,
                            "TEXT_READER_SAVE",
                        )
                    }
                }
            owned
        }
    DisposableEffect(actions) { onDispose { actions.release() } }
    return actions
}

@Suppress("LongParameterList")
private suspend fun saveTextAttachmentOutcome(
    context: Context,
    controller: ConversationController,
    account: String?,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    fallback: DocumentSaveFallback,
    isCurrent: () -> Boolean,
): Result<Unit> =
    try {
        runCatchingCancellable {
            trackAttachmentSave(account) {
                saveOwnedTextAttachment(
                    isCurrent = isCurrent,
                    // Streams the original file, as the message Save does, so a document of any
                    // size is never read into one array; a pending own send uses its retained bytes.
                    materialize = {
                        val retained = retainedMediaFileBytes(controller, messageIdHex, attachmentIndex, mine)
                        materializeDocumentFile(
                            context = context,
                            controller = controller,
                            messageIdHex = messageIdHex,
                            attachmentIndex = attachmentIndex,
                            reference = reference,
                            retained = retained,
                            requireVerification = false,
                        )
                    },
                    publish = { file, beforePublish ->
                        val saved =
                            saveDocumentWithFallback(
                                context,
                                file,
                                reference.fileName,
                                reference.mediaType,
                                fallback,
                                beforePublish = beforePublish,
                            )
                        check(saved) { "MediaStore save returned false" }
                    },
                )
            }
        }
    } catch (cancelled: DocumentDestinationCancelledException) {
        Result.failure(cancelled)
    }

/** Shares the original attachment file for the text reader while the reader still owns it. */
@Suppress("LongParameterList")
private suspend fun shareOwnedTextAttachment(
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    shareTitle: String,
    isCurrent: () -> Boolean,
) {
    runCatchingCancellable {
        shareAttachmentExternally(
            context = context,
            accountRef = checkNotNull(controller.boundAccountRef),
            attachmentIndex = attachmentIndex,
            reference = reference,
            chooserTitle = shareTitle,
            isCurrent = isCurrent,
            messageIdHex = messageIdHex,
            acquireHandoff = {
                acquireAttachmentHandoffForShare(controller, messageIdHex, attachmentIndex, reference, mine)
            },
            ownership = controller.sharedAttachmentOwnership(messageIdHex),
        ) { attachmentSource(controller, messageIdHex, attachmentIndex, reference, mine) }
    }.onFailure { failure ->
        if (isCurrent()) controller.appState.presentOutboundShareFailure("TEXT_READER_SHARE", failure)
    }
}

/** Toggle only this native attachment source; another message's queue must never be stopped by this reader. */
internal fun textAttachmentOwnsSpeech(
    state: TtsState,
    messageIdHex: String,
    attachmentIndex: Int,
): Boolean =
    (state is TtsState.Speaking || state is TtsState.Paused) &&
        state.passage?.messageIdHex == "attachment:$messageIdHex:$attachmentIndex"

/** Selected visible text enters native speech projection without including unselected Markdown. */
internal fun textAttachmentSelectedPreview(
    preview: TextAttachmentPreview,
    selectedText: String,
): TextAttachmentPreview {
    if (selectedText == preview.text) return preview
    return preview.copy(text = selectedText, markdownDocument = null)
}
