package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ContentResolver
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentFilesIn
import dev.ipf.whitenoise.android.media.DocumentImageSniff
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentAttachmentLimit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** An informational notice on the staged shelf. Attachment admission and Send use their normal gates. */
@Composable
@Suppress("FunctionNaming")
internal fun AgentAttachmentNotice(
    limits: List<AgentAttachmentLimit>,
    items: List<StagedPreviewItem>,
    metadata: Map<Uri, LocalPreviewMetadata>,
    preparedDocuments: Map<Uri, DraftPreparedPhoto>,
    preparedMedia: Map<String, DraftPreparedPhoto> = emptyMap(),
) {
    if (limits.isEmpty() || items.isEmpty()) return
    val hasNonImage =
        limits.any { it.filesIn == AgentFilesIn.Images } &&
            (
                items.any { item ->
                    if (item !is StagedPreviewItem.Media) return@any false
                    val mime = preparedMedia[item.slot.id]?.attachment?.mediaType
                    mime?.let(::isVideoMediaType) ?: (metadata[item.uri]?.isVideo == true)
                } ||
                    hasNonImageDocument(items, preparedDocuments)
            )
    val affected = agentsUnableToReadAttachments(limits, items.size, hasNonImage)
    if (affected.isNotEmpty()) {
        val agent = affected.singleOrNull()
        val message =
            when {
                agent == null -> stringResource(R.string.agent_attachment_some_agents_cant_read)
                items.size == 1 -> stringResource(R.string.agent_attachment_cant_read_one, agent.agentName)
                else -> stringResource(R.string.agent_attachment_cant_read_all, agent.agentName)
            }
        AttachmentNoticeLine(message)
    }
}

/** Agents that cannot read the staged files; images-only agents count only when [hasNonImage]. */
internal fun agentsUnableToReadAttachments(
    limits: List<AgentAttachmentLimit>,
    attachmentCount: Int,
    hasNonImage: Boolean,
): List<AgentAttachmentLimit> =
    if (attachmentCount == 0) {
        emptyList()
    } else {
        limits.filter { it.filesIn == AgentFilesIn.None || (it.filesIn == AgentFilesIn.Images && hasNonImage) }
    }

/**
 * Whether any staged document is not an image. The prepared MIME wins over the provider sniff,
 * and an unreadable sniff stays unclassified.
 */
@Composable
private fun hasNonImageDocument(
    items: List<StagedPreviewItem>,
    prepared: Map<Uri, DraftPreparedPhoto>,
): Boolean {
    val documents = items.filterIsInstance<StagedPreviewItem.Document>()
    val pending = documents.map { it.uri }.filterNot(prepared::containsKey).distinct()
    val unpreparedNonImages = rememberUnpreparedNonImages(pending)
    return documents.any { document ->
        val mediaType = prepared[document.uri]?.attachment?.mediaType
        if (mediaType == null) document.uri in unpreparedNonImages else !mediaType.startsWith("image/")
    }
}

/** Reuse the send path's document sniff for unprepared picks. A provider may label an image as a generic file. */
@Composable
private fun rememberUnpreparedNonImages(pending: List<Uri>): Set<Uri> {
    val resolver = LocalContext.current.contentResolver
    if (pending.isEmpty()) return emptySet()
    val nonImages by produceState<Set<Uri>>(emptySet(), pending, resolver) {
        value = unpreparedNonImages(resolver, pending)
    }
    return nonImages
}

/**
 * The [pending] documents that the send path's sniff routes as plain files. Each type lookup and header read runs
 * behind the provider watchdog, so a stalled provider leaves its document unclassified instead of keeping a worker
 * thread for good (#6385).
 */
internal suspend fun unpreparedNonImages(
    resolver: ContentResolver,
    pending: List<Uri>,
    timeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
): Set<Uri> =
    pending.filterTo(mutableSetOf()) { uri ->
        currentCoroutineContext().ensureActive()
        val read =
            runBoundedProviderRead(timeoutMs, authority = uri.authority) {
                val mime = normalizeDocumentMime(safeGetType(resolver, uri))
                DocumentImageSniff.route(mime, resolver, uri) == DocumentImageSniff.Route.RAW
            }
        read == ProviderReadResult.Completed(true)
    }

/** One polite live-region row with the info icon and the notice text. */
@Composable
@Suppress("FunctionNaming")
private fun AttachmentNoticeLine(message: String) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .testTag("conversation.attachments.agent_notice")
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_info),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = message,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
