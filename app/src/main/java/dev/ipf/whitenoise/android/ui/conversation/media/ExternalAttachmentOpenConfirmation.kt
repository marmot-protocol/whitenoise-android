@file:Suppress("MatchingDeclarationName") // The confirmation owns its small prompt data type.

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.verifiedMime
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Message-removal fence captured before materialization so expiry cancels open prompts and blocks dispatch. */
internal data class AttachmentRemovalFence(
    val generation: Long,
    val messageIdHex: String?,
    val ciphertextSha256: String?,
) {
    /** True while neither [messageIdHex] nor [ciphertextSha256] has been fenced since [generation]. */
    fun isCurrent(): Boolean =
        AttachmentCachePublication.isMessageFenceCurrent(
            generation,
            messageIdHex,
            ciphertextSha256,
        )
}

/** Captures the current message-removal fence before materializing an attachment for external handoff. */
internal fun captureAttachmentRemovalFence(
    messageIdHex: String?,
    ciphertextSha256: String?,
): AttachmentRemovalFence =
    AttachmentRemovalFence(
        AttachmentCachePublication.captureMessageFence(),
        messageIdHex,
        ciphertextSha256,
    )

internal const val EXTERNAL_OPEN_CONFIRM_TAG = "external-attachment.open.confirm"
internal const val EXTERNAL_OPEN_CANCEL_TAG = "external-attachment.open.cancel"

internal typealias ExternalAttachmentOpenConfirmer =
    suspend (File, String, String, AttachmentDispatchGuard?) -> Boolean

/**
 * Details shown before handing a non-installable file to another app: the sanitized name and the byte-verified
 * MIME type (with an optional localized category label) that Android will pass to `ACTION_VIEW`.
 */
@Immutable
internal data class ExternalAttachmentOpenPrompt(
    val fileName: String,
    val verifiedMime: String,
    @param:StringRes val categoryLabelRes: Int?,
)

private val SPREADSHEET_MIMES =
    setOf(
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.oasis.opendocument.spreadsheet",
    )
private val PRESENTATION_MIMES =
    setOf(
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.oasis.opendocument.presentation",
    )
private val DOCUMENT_MIMES =
    setOf(
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.oasis.opendocument.text",
        "application/epub+zip",
    )

/** Maps the canonical open MIME to an existing localized category label when one applies. */
@StringRes
internal fun externalOpenCategoryLabelRes(verifiedMime: String): Int? {
    val normalized = normalizeDocumentMime(verifiedMime)
    return when {
        normalized == "application/pdf" -> R.string.attachment_type_pdf_description
        normalized == "text/plain" || normalized.startsWith("text/") -> R.string.attachment_type_text
        normalized.startsWith("image/") -> R.string.attachment_type_image
        normalized.startsWith("video/") -> R.string.attachment_type_video
        normalized.startsWith("audio/") -> R.string.attachment_type_audio
        normalized in SPREADSHEET_MIMES -> R.string.attachment_type_spreadsheet
        normalized in PRESENTATION_MIMES -> R.string.attachment_type_presentation
        normalized in DOCUMENT_MIMES -> R.string.attachment_type_document
        else -> null
    }
}

/**
 * Resolves the confirmation prompt for an ordinary external attachment open, or returns `null` when the file is an
 * Android package candidate (handled by the dedicated install warning), refused (`SaveOnly` / `InstallUnsupported`),
 * or missing from cache.
 */
@VisibleForTesting
internal suspend fun resolveExternalOpenConfirmationPrompt(
    source: File,
    mediaType: String,
    fileName: String,
    selfUpdateEnabled: Boolean = BuildConfig.SELF_UPDATE_ENABLED,
): ExternalAttachmentOpenPrompt? {
    val verification = source.documentVerification
    val skipPrompt =
        isAndroidPackageOpenCandidate(mediaType, fileName) ||
            verification?.kind == AttachmentKindFfi.APK ||
            isSplitAndroidPackageFileName(fileName) ||
            verification?.canOpenDocument(requestedInstaller = false) == false
    val completeSource =
        if (skipPrompt) null else withContext(Dispatchers.IO) { validatedAttachmentCacheFile(source) }
    return completeSource?.let { validated ->
        val resolvedName = verification?.fileName ?: fileName
        val resolvedMime = verification?.verifiedMime ?: mediaType
        val classification =
            withContext(Dispatchers.IO) {
                classifyAttachmentOpen(
                    mediaType = resolvedMime,
                    fileName = resolvedName,
                    selfUpdateEnabled = selfUpdateEnabled,
                    isValidAndroidPackage = { false },
                )
            }
        (classification as? AttachmentOpenClassification.Ready)
            ?.takeIf { it.mediaType != ANDROID_PACKAGE_MIME && validated.exists() }
            ?.let { ready ->
                ExternalAttachmentOpenPrompt(
                    fileName = safeDocumentDisplayName(resolvedName),
                    verifiedMime = ready.mediaType,
                    categoryLabelRes = externalOpenCategoryLabelRes(ready.mediaType),
                )
            }
    }
}

/**
 * Confirms every non-installable external attachment open before Android dispatches `ACTION_VIEW`. Keeps the
 * materialized file protected in cache while the dialog is visible, declines any unanswered earlier prompt if a
 * second open arrives, and returns `false` when cancelled or when the originating surface is no longer visible.
 */
@Composable
internal fun rememberExternalAttachmentOpenConfirmation(): ExternalAttachmentOpenConfirmer {
    var pending by remember {
        mutableStateOf<Pair<ExternalAttachmentOpenPrompt, CompletableDeferred<Boolean>>?>(null)
    }
    DisposableEffect(Unit) {
        onDispose {
            pending?.second?.complete(false)
            pending = null
        }
    }
    pending?.let { (prompt, answer) ->
        ExternalAttachmentOpenDialog(
            ownerKey = "${prompt.fileName}#${System.identityHashCode(answer)}",
            prompt = prompt,
            onConfirm = { answer.complete(true) },
            onDismiss = { answer.complete(false) },
        )
    }
    return remember {
        { source, mediaType, fileName, dispatchGuard ->
            if (dispatchGuard?.allowsDispatch() == false) {
                false
            } else {
                val prompt = resolveExternalOpenConfirmationPrompt(source, mediaType, fileName)
                if (prompt == null) {
                    dispatchGuard?.allowsDispatch() != false
                } else {
                    confirmProtectedExternalOpen(
                        source = source,
                        prompt = prompt,
                        dispatchGuard = dispatchGuard,
                        onShow = { next ->
                            pending?.second?.complete(false)
                            pending = next
                        },
                        onClear = { answer -> if (pending?.second === answer) pending = null },
                    )
                }
            }
        }
    }
}

private suspend fun confirmProtectedExternalOpen(
    source: File,
    prompt: ExternalAttachmentOpenPrompt,
    dispatchGuard: AttachmentDispatchGuard?,
    onShow: (Pair<ExternalAttachmentOpenPrompt, CompletableDeferred<Boolean>>) -> Unit,
    onClear: (CompletableDeferred<Boolean>) -> Unit,
): Boolean {
    AttachmentPlaintextCache.protectPublicationFile(source)
    val answer = CompletableDeferred<Boolean>()
    val removeFenceListener =
        dispatchGuard?.removalFence?.let { fence ->
            AttachmentCachePublication.addMessageFenceListener {
                if (!fence.isCurrent()) answer.complete(false)
            }
        }
    return try {
        if (dispatchGuard?.allowsDispatch() == false) {
            false
        } else {
            withContext(Dispatchers.Main.immediate) {
                if (dispatchGuard?.allowsDispatch() == false) {
                    false
                } else {
                    onShow(prompt to answer)
                    try {
                        answer.await() && dispatchGuard?.allowsDispatch() != false
                    } finally {
                        onClear(answer)
                    }
                }
            }
        }
    } finally {
        removeFenceListener?.invoke()
        AttachmentPlaintextCache.unprotectPublicationFile(source)
    }
}

/** Confirmation dialog naming the sanitized file name and the byte-verified type before handing off to Android. */
@Suppress("FunctionNaming")
@Composable
internal fun ExternalAttachmentOpenDialog(
    ownerKey: String,
    prompt: ExternalAttachmentOpenPrompt,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val typeLine =
        prompt.categoryLabelRes?.let { labelRes ->
            stringResource(
                R.string.media_external_open_confirm_type_with_mime,
                stringResource(labelRes),
                prompt.verifiedMime,
            )
        } ?: stringResource(R.string.media_external_open_confirm_type, prompt.verifiedMime)
    ConfirmDialog(
        ownerKey = ownerKey,
        icon = { Icon(painterResource(R.drawable.ic_open_in_new), contentDescription = null) },
        title = stringResource(R.string.media_external_open_confirm_title),
        message = stringResource(R.string.media_external_open_confirm_message),
        identity = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    prompt.fileName,
                    style = MaterialTheme.typography.titleSmall.copy(textDirection = TextDirection.Content),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    typeLine,
                    style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmLabel = stringResource(R.string.media_external_open_confirm_action),
        confirmTag = EXTERNAL_OPEN_CONFIRM_TAG,
        cancelTag = EXTERNAL_OPEN_CANCEL_TAG,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}
