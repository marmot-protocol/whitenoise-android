package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentIndices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Remembers a viewer-scoped native-retained forward availability cache bound to [controller]. */
@Composable
internal fun rememberMediaViewerForwardNativeCache(controller: ConversationController): MediaViewerForwardNativeCache {
    val scope = rememberCoroutineScope()
    val cache = remember(controller, scope) { MediaViewerForwardNativeCache(controller, scope) }
    DisposableEffect(cache) {
        onDispose { cache.clear() }
    }
    return cache
}

/** Identifies one native-probe query by media cache revision and the host-missing attachment indices. */
private data class NativeProbeKey(
    val revision: Long,
    val missing: List<Int>,
)

/** Snapshot of one settled native probe for a viewer message. */
private data class NativeProbeEntry(
    val key: NativeProbeKey,
    val available: Set<Int>,
)

/** Tracks an in-flight probe job together with the query key it was launched for. */
private data class ActiveNativeProbe(
    val key: NativeProbeKey,
    val job: Job,
)

/**
 * Caches off-main MarmotKit retained-attachment probes per viewer message at a specific media cache revision.
 * Reading [cachedIndicesFor] subscribes only the calling viewer or request scope to that message's entry and
 * stays fail-closed until the current revision's probe finishes.
 */
internal class MediaViewerForwardNativeCache(
    private val controller: ConversationController,
    private val scope: CoroutineScope,
) {
    private val resolvedByMessage = mutableStateMapOf<String, NativeProbeEntry>()
    private val inFlight = mutableMapOf<String, ActiveNativeProbe>()

    /**
     * Returns host-cached plus revision-matched native-retained indices for [candidateIndices], scheduling one
     * off-main probe per `(messageIdHex, revision, missing)` whenever a locator-less slot is absent from host cache.
     */
    fun cachedIndicesFor(
        messageIdHex: String,
        candidateIndices: List<Int>,
        revision: Long,
    ): Set<Int> {
        if (candidateIndices.isEmpty()) return emptySet()
        val hostCached =
            candidateIndices.filterTo(mutableSetOf()) { index ->
                controller.hasCachedAttachment(messageIdHex, index)
            }
        val missing = candidateIndices.filterNot(hostCached::contains)
        val key = NativeProbeKey(revision, missing)
        val probed = if (missing.isNotEmpty()) resolvedByMessage[messageIdHex] else null
        return when {
            missing.isEmpty() -> hostCached
            probed != null && probed.key == key -> hostCached + probed.available
            else -> {
                scheduleProbe(messageIdHex, key)
                hostCached
            }
        }
    }

    /** True while [page]'s message has missing host slots whose native probe at [revision] has not settled yet. */
    fun isProbePendingForPage(
        page: MediaViewerPage?,
        revision: Long,
    ): Boolean {
        val messageId = page?.messageIdHex
        val item = messageId?.let { id -> controller.timeline.firstOrNull { it.record.messageIdHex == id } }
        val missing =
            item
                ?.let { row ->
                    controller.forwardLocalCandidateIndices(row).filterNot { index ->
                        controller.hasCachedAttachment(row.record.messageIdHex, index)
                    }
                }.orEmpty()
        if (messageId == null || missing.isEmpty()) return false
        return resolvedByMessage[messageId]?.key != NativeProbeKey(revision, missing)
    }

    /** Cancels in-flight probes and clears cached verdicts when the viewer's controller leaves composition. */
    fun clear() {
        inFlight.values.forEach { it.job.cancel() }
        inFlight.clear()
        resolvedByMessage.clear()
    }

    /** Runs at most one native probe per `(messageIdHex, revision, missing)` off the main thread. */
    private fun scheduleProbe(
        messageIdHex: String,
        key: NativeProbeKey,
    ) {
        val current = inFlight[messageIdHex]
        if (current?.key == key && current.job.isActive) return
        current?.job?.cancel()
        val job =
            scope.launch {
                val resolved = controller.resolveLocalForwardAttachmentIndices(messageIdHex, key.missing)
                if (inFlight[messageIdHex]?.key == key) {
                    resolvedByMessage[messageIdHex] = NativeProbeEntry(key, resolved)
                    inFlight.remove(messageIdHex)
                }
            }
        inFlight[messageIdHex] = ActiveNativeProbe(key, job)
    }
}
