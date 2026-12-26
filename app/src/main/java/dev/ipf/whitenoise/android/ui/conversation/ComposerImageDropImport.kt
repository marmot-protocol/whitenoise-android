package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerImageOffer
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.materializeReceiveContentImageUri
import dev.ipf.whitenoise.android.ui.conversation.media.receiveContentMimeIsImage
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import dev.ipf.whitenoise.android.ui.conversation.media.safeGetType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What one dropped batch staged: [admission] counts every image offered, [localUris] the copies that fit and were
 * read, and [unreadableCount] the admitted images that could not be read, a stalled provider's included.
 */
internal data class ComposerImageDropResult(
    val admission: ComposerAttachmentAdmission<Uri>,
    val localUris: List<Uri>,
    val unreadableCount: Int,
)

/**
 * Imports images pasted, inserted by a keyboard or dropped on the composer for one account and chat, without provider
 * IPC on the main thread (#3715).
 *
 * The receive-content callback only claims the URIs. Here every MIME lookup and every copy into app cache runs behind
 * the provider watchdog, on its worker pool, under the source provider's worker limit and the default idle limit,
 * while the main thread admits the images under the combined attachment limit and stages the copies. A read that
 * stalls past the idle limit, or that the provider's worker limit refuses, counts as an unreadable image, and that
 * provider is not asked again in the batch, so a hung keyboard or cloud provider cannot hold Send (#6385). Images
 * admitted by a batch still copying stay reserved, so concurrent drops cannot overfill the shelf.
 *
 * A paste's or drop's read grant is requested by Compose for the hosting activity and is never released by it, so it
 * outlives the callback; a grant lost with the activity surfaces as an unreadable image. A keyboard's grant is held
 * by the composer and given back through the offer's release, once nothing is read any more. A result is staged only
 * while the import is still the conversation's owner. A [cancel], an owner change or a failed delivery deletes its
 * copies, and a copy that finishes after its read was given up is deleted when it arrives.
 */
@Stable
internal class ComposerImageDropImport(
    scope: CoroutineScope,
    private val resolveMime: (Uri) -> String,
    private val materialize: (uri: Uri, resolvedMime: String) -> Uri?,
    private val discard: (Uri) -> Unit,
    private val providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
) {
    private val importScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private var activeImports by mutableIntStateOf(0)
    private var reservedSlots = 0

    /** True while any dropped batch is resolving or copying; staged sends wait so a caption cannot leave without it. */
    val isImporting: Boolean get() = activeImports > 0

    /**
     * Resolves MIME types until [capacity] images are found; returns them and how many URIs were never examined. An
     * image whose lookup got no answer has a null type: it still counts, is never opened and is reported unreadable.
     */
    private suspend fun classifyImages(
        offer: ComposerImageOffer,
        capacity: Int,
        stalled: MutableSet<String?>,
    ): Pair<List<Pair<Uri, String?>>, Int> {
        val uris = offer.uris
        val found = mutableListOf<Pair<Uri, String?>>()
        var examined = 0
        while (examined < uris.size && found.size < capacity) {
            currentCoroutineContext().ensureActive()
            val uri = uris[examined++]
            val mime = readBounded(uri, stalled) { resolveMime(uri) }?.orDeclared(offer.declaredMime)
            // The drop's clip declared an image type, so a silent or stalled resolver still counts as an image.
            if (mime == null || receiveContentMimeIsImage(mime, clipDeclaresImage = true)) found += uri to mime
        }
        return found to uris.size - examined
    }

    /**
     * Runs [read] for [uri] behind the provider watchdog at the idle limit. Returns null, and adds the provider to
     * [stalled], when the read timed out or the provider's worker limit refused it. A provider already in [stalled] is
     * not asked again. [onAbandoned] receives a value that arrives after the read was given up.
     */
    private suspend fun <T : Any> readBounded(
        uri: Uri,
        stalled: MutableSet<String?>,
        onAbandoned: (T?) -> Unit = {},
        read: () -> T?,
    ): T? {
        val authority = uri.authority
        if (authority in stalled) return null
        val result =
            runBoundedProviderRead(providerReadTimeoutMs, authority = authority, onAbandoned = onAbandoned) { read() }
        return when (result) {
            is ProviderReadResult.Completed -> result.value
            ProviderReadResult.TimedOut, ProviderReadResult.Saturated -> {
                stalled += authority
                null
            }
        }
    }

    /** Uses [declared] when the provider only knows its file as unnamed bytes. Any other type it names is kept. */
    private fun String.orDeclared(declared: String?): String =
        if (declared != null && (isBlank() || equals("application/octet-stream", ignoreCase = true))) declared else this

    /** Deletes a copy that finished after its read was given up, so nothing is left in the paste cache. */
    private fun discardLate(copy: Uri?) {
        if (copy != null) runCatching { discard(copy) }
    }

    /**
     * Imports the images of an [offer] that the composer already claimed. Call on the main thread. [stagedCount] is the
     * shelf's current media and document count, [isCurrent] whether this conversation still owns the composer and
     * [deliver] stages a result; all three run on the main thread. The offer is released once, however the import ends.
     */
    fun import(
        offer: ComposerImageOffer,
        maxItems: Int,
        stagedCount: () -> Int,
        isCurrent: () -> Boolean,
        deliver: (ComposerImageDropResult) -> Unit,
    ) {
        activeImports += 1
        // Undispatched, so the finally block runs even when the screen scope is already cancelled.
        importScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var reservation = 0
            val copies = mutableListOf<Uri>()
            var staged = emptySet<Uri>()
            try {
                // Providers that stopped answering during this batch; their other images are not asked for.
                val stalled = mutableSetOf<String?>()
                // Only ask the provider about as many items as could still fit; the rest are reported over the limit.
                val capacity = (maxItems - stagedCount() - reservedSlots).coerceAtLeast(0)
                val (images, unexamined) = classifyImages(offer, capacity, stalled)
                if ((images.isEmpty() && unexamined == 0) || !isCurrent()) return@launch
                val admitted = admitComposerAttachments(images, stagedCount() + reservedSlots, 0, maxItems)
                val admission = admitted.copy(droppedCount = admitted.droppedCount + unexamined)
                reservation = admission.accepted.size
                reservedSlots += reservation
                admission.accepted.forEach { (uri, mime) ->
                    ensureActive()
                    if (mime == null) return@forEach
                    readBounded(uri, stalled, ::discardLate) { materialize(uri, mime) }?.let { copies += it }
                }
                if (!isCurrent()) return@launch
                reservedSlots -= reservation
                reservation = 0
                // Another path may have filled the shelf while this batch copied; never exceed the limit.
                val fit = copies.take((maxItems - stagedCount() - reservedSlots).coerceAtLeast(0))
                val lateDropped = copies.size - fit.size
                val result =
                    ComposerImageDropResult(
                        admission =
                            ComposerAttachmentAdmission(
                                accepted = admission.accepted.dropLast(lateDropped).map { it.first },
                                droppedCount = admission.droppedCount + lateDropped,
                            ),
                        localUris = fit,
                        unreadableCount = admission.accepted.size - copies.size,
                    )
                deliver(result)
                staged = fit.toSet()
            } finally {
                // A failing release must not skip the cleanup below, which frees Send.
                runCatching(offer.release)
                reservedSlots -= reservation
                // The import stays active until its unstaged copies are gone, so nothing observes it half-cleaned.
                try {
                    val undelivered = copies.filterNot { it in staged }
                    if (undelivered.isNotEmpty()) {
                        withContext(NonCancellable + Dispatchers.IO) { undelivered.forEach { discardLate(it) } }
                    }
                } finally {
                    activeImports -= 1
                }
            }
        }
    }

    /** Cancels every import; their copies are deleted and nothing they read is staged. */
    fun cancel() {
        importScope.cancel()
    }
}

/** One drop importer per account and chat, cancelled with the screen scope, on dispose and when either key changes. */
@Composable
internal fun rememberComposerImageDropImport(
    scope: CoroutineScope,
    accountRef: String?,
    chatId: String,
): ComposerImageDropImport {
    val context = LocalContext.current.applicationContext
    val dropImport =
        remember(scope, accountRef, chatId) {
            ComposerImageDropImport(
                scope = scope,
                resolveMime = { uri -> safeGetType(context.contentResolver, uri) },
                materialize = { uri, mime -> materializeReceiveContentImageUri(context, uri, mime) },
                discard = { copy -> context.contentResolver.delete(copy, null, null) },
            )
        }
    DisposableEffect(dropImport) { onDispose { dropImport.cancel() } }
    return dropImport
}
