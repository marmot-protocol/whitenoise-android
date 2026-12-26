package dev.ipf.whitenoise.android.media.editor

import android.content.ContentResolver
import android.net.Uri
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.state.runCatchingException
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.openBoundedInputStream
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

// Stall-bounded provider reads and the draft commit PhotoDraftStager.stage runs around its lock (#5847).

/** Commits one rendered attachment under [NonCancellable] so cancellation cannot drop a committed lease handoff. */
@Suppress("LongParameterList") // Draft repo, owner identity, attachment payload, session, and locked result callbacks.
internal suspend fun commitStagedAttachment(
    drafts: MessageDraftRepository,
    accountRef: String,
    groupIdHex: String,
    attachment: MessageDraftAttachmentFfi,
    pending: EditorAttachmentSession,
    onSuccess: () -> PhotoDraftStageResult,
    onRecoverDuplicate: suspend (MessageDraftAttachmentFfi) -> DraftBackedPhoto?,
): PhotoDraftStageResult =
    withContext(NonCancellable) {
        when (drafts.addAttachment(accountRef, groupIdHex, attachment, pending)) {
            is MessageDraftMutationResult.Success -> onSuccess()
            MessageDraftMutationResult.DuplicateAttachment -> {
                val reread =
                    drafts
                        .draftWithBodiesOf(accountRef, groupIdHex, setOf(attachment.id))
                        .getOrNull()
                        ?.mediaAttachments
                        ?.firstOrNull { it.id == attachment.id }
                val recovered = reread?.let { onRecoverDuplicate(it) }
                when {
                    recovered != null -> PhotoDraftStageResult.Success(recovered)
                    reread != null ->
                        PhotoDraftStageResult.PreparedOnly(
                            DraftPreparedPhoto(
                                attachment = reread,
                                attachmentDigest = reread.editorDigest(),
                                restoredFromNative = true,
                            ),
                        )
                    else -> PhotoDraftStageResult.DraftUnavailable
                }
            }
            else -> PhotoDraftStageResult.DraftUnavailable
        }
    }

/**
 * Looks up an entry the draft already holds under this commit lock, reporting it to [onLockedResult] in the same
 * critical section. Returns [PhotoDraftStageResult.SourceUnavailable] once [canCommit] says the pick is gone.
 */
internal suspend fun Mutex?.findExistingLocked(
    canCommit: () -> Boolean,
    onLockedResult: (suspend (PhotoDraftStageResult) -> Unit)?,
    lookup: suspend () -> PhotoDraftStageResult?,
): PhotoDraftStageResult? =
    withOptionalLock {
        if (!canCommit()) {
            PhotoDraftStageResult.SourceUnavailable
        } else {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { lookup()?.also { onLockedResult?.invoke(it) } }
        }
    }

/** Runs [block] under this [Mutex] when non-null, or directly when unguarded. */
internal suspend inline fun <T> Mutex?.withOptionalLock(block: () -> T): T {
    val mutex = this
    return if (mutex == null) block() else mutex.withLock { block() }
}

/** A photo read's idle limit once bytes flow, [idleMs], and its wait for the open and first byte, [firstByteMs]. */
internal data class ProviderReadLimits(
    val idleMs: Long,
    val firstByteMs: Long,
)

/**
 * Gates one photo's provider read. A composer gate holds a lane permit only for the read, and keeps a byte reservation
 * sized to the source until the photo commits, so photos waiting for their commit turn cannot fill the heap.
 */
internal fun interface PhotoSourceReadGate {
    /** Runs [read] once under the gate and returns its result. */
    suspend fun read(read: suspend () -> PhotoSourceRead): PhotoSourceRead
}

/** One photo source read: the staged source, null when unreadable, or a timeout. */
internal typealias PhotoSourceRead = ProviderReadResult<EditorSourceStageResult.Success?>

/** Acquires a bounded URI source, running the untrusted provider read inside [readGate] when one is given. */
@Suppress("LongParameterList") // Resolver, store, URI, timeout, ownership ref, and optional lane gate.
internal suspend fun acquirePermittedUriSource(
    contentResolver: ContentResolver,
    sources: EditorSourceStore,
    uri: Uri,
    limits: ProviderReadLimits,
    owned: AtomicReference<String?>,
    readGate: PhotoSourceReadGate?,
): ProviderReadResult<EditorSourceStageResult.Success?> =
    if (readGate != null) {
        readGate.read { acquireBoundedUriSource(contentResolver, sources, uri, limits, owned) }
    } else {
        acquireBoundedUriSource(contentResolver, sources, uri, limits, owned)
    }

/** Reads [uri] behind a stall watchdog, recording its lease in [owned] or releasing late abandoned leases. */
@Suppress("MissingUseCall") // EditorSourceStore.stageUri closes the returned stream via use; handle closes on abort.
private suspend fun acquireBoundedUriSource(
    contentResolver: ContentResolver,
    sources: EditorSourceStore,
    uri: Uri,
    limits: ProviderReadLimits,
    owned: AtomicReference<String?>,
): ProviderReadResult<EditorSourceStageResult.Success?> =
    runCatchingException {
        runBoundedProviderRead(
            timeoutMs = limits.idleMs,
            authority = uri.authority,
            firstByteTimeoutMs = limits.firstByteMs,
            onAbandoned = { late ->
                if (late is EditorSourceStageResult.Success) {
                    runCatching { sources.release(late.lease.id) }
                    runCatching { sources.unpinInFlight(late.lease.id) }
                }
            },
        ) { handle ->
            sources.stageUri(contentResolver, uri, pinInFlight = true) { resolver, source ->
                resolver.openBoundedInputStream(source, handle)
            }
        }
    }.fold(
        onSuccess = { read ->
            when (read) {
                ProviderReadResult.TimedOut -> ProviderReadResult.TimedOut
                ProviderReadResult.Saturated -> ProviderReadResult.Saturated
                is ProviderReadResult.Completed -> {
                    val success = (read.value as? EditorSourceStageResult.Success)?.also { owned.set(it.lease.id) }
                    ProviderReadResult.Completed(success)
                }
            }
        },
        onFailure = { ProviderReadResult.Completed(null) },
    )
