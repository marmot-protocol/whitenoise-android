@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.webDestinationOrNull
import dev.ipf.whitenoise.android.media.publicJpegDigest
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isSignedInSigningAccount
import dev.ipf.whitenoise.android.ui.MarkdownRenderGroup
import dev.ipf.whitenoise.android.ui.conversation.media.automaticAttachmentDownloadsPaused
import dev.ipf.whitenoise.android.ui.groupMarkdownDetailsBlocks
import dev.ipf.whitenoise.android.ui.markdownDetailsSection
import dev.ipf.whitenoise.android.ui.markdownVisibleSiblings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

private const val MAX_PREVIEW_DEPTH = 8
private const val MAX_PREVIEW_INLINES = 512
private val previewWidth = 280.dp
private val previewHeight = 240.dp

/** Account references may be reused; both the signing identity and runtime must still match. */
internal fun publicJpegPreviewOwnerCurrent(
    appState: WhiteNoiseAppState,
    accountRef: String,
    accountId: String,
    generation: Int,
): Boolean =
    appState.activeAccountRef == accountRef &&
        appState.runtimeGeneration == generation &&
        appState.accounts.any {
            it.label == accountRef && it.accountIdHex == accountId && it.isSignedInSigningAccount()
        }

/** The previews of [urls] already decoded in memory, behind the same consent, owner and network gate as a load. */
private fun cachedPublicJpegPreviews(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    accountId: String,
    urls: List<String>,
    automaticDownloadsPaused: Boolean,
): List<Bitmap> {
    if (accountRef == null || automaticDownloadsPaused) return emptyList()
    val generation = appState.runtimeGeneration
    val allowed = {
        appState.publicJpegPreviewPreferences.enabled(accountId) &&
            publicJpegPreviewOwnerCurrent(appState, accountRef, accountId, generation) &&
            appState.publicJpegPreviewNetworkAllowed()
    }
    return urls.mapNotNull { url -> appState.publicJpegPreviewLoader.cached("$generation:$accountId", url, allowed) }
}

/**
 * Only visible top-level prose destinations; quotes, code, collapsed disclosures, and siblings beyond the
 * renderer's visible window never initiate automatic requests.
 */
@Suppress("CyclomaticComplexMethod") // Bounded typed-inline traversal; quotes/code/spoilers are never visited.
internal fun publicJpegPreviewUrls(document: MarkdownDocumentFfi?): List<String> {
    val urls = linkedSetOf<String>()
    var inspected = 0

    /** Records up to two eligible public JPEG destinations while rejecting non-public URLs. */
    fun add(url: String) {
        if (urls.size < 2 && publicJpegDigest(url) != null) urls.add(url)
    }

    /** Recursively visits visible inline prose up to [MAX_PREVIEW_DEPTH] and [MAX_PREVIEW_INLINES]. */
    fun walk(
        nodes: List<MarkdownInlineFfi>,
        depth: Int,
    ) {
        if (depth > MAX_PREVIEW_DEPTH) return
        for (inline in markdownVisibleSiblings(nodes)) {
            if (urls.size == 2 || inspected++ >= MAX_PREVIEW_INLINES) return
            when (inline) {
                // MDK must label a destination `Web` before a sender-chosen URL is fetched.
                is MarkdownInlineFfi.Autolink,
                is MarkdownInlineFfi.Image,
                is MarkdownInlineFfi.Link,
                -> inline.webDestinationOrNull()?.let { add(it) }
                is MarkdownInlineFfi.Emph -> walk(inline.children, depth + 1)
                is MarkdownInlineFfi.Strong -> walk(inline.children, depth + 1)
                is MarkdownInlineFfi.Strikethrough -> walk(inline.children, depth + 1)
                else -> Unit
            }
        }
    }
    val visibleBlocks = markdownVisibleSiblings(document?.blocks.orEmpty())
    groupMarkdownDetailsBlocks(visibleBlocks)
        .asSequence()
        .filterIsInstance<MarkdownRenderGroup.Plain>()
        .map { it.block }
        .filterIsInstance<MarkdownBlockFfi.Paragraph>()
        .filter { markdownDetailsSection(it.inlines) == null }
        .forEach { walk(it.inlines, 0) }
    return urls.toList()
}

/**
 * Original Markdown links remain visible and usable whether this optional decoration succeeds or fails. The
 * linked images decode in a worker serving only [domain], the message's conversation.
 */
@Composable
@Suppress("LongParameterList")
internal fun PublicJpegMessagePreviews(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    messageId: String,
    document: MarkdownDocumentFfi?,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
        dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique,
    controller: ConversationController? = null,
    senderPubkeyHex: String? = null,
) {
    // Most bubbles link no JPEG: they skip the preference and connectivity subscriptions entirely.
    val urls = remember(document) { publicJpegPreviewUrls(document) }
    if (urls.isNotEmpty()) {
        PublicJpegLinkedPreviews(appState, accountRef, messageId, urls, domain, controller, senderPubkeyHex)
    }
}

/** Checks conversation-aware download pause when a controller is present, else falls back to account pause state. */
private fun publicJpegAutomaticDownloadsPaused(
    appState: WhiteNoiseAppState,
    controller: ConversationController?,
    senderPubkeyHex: String?,
): Boolean =
    controller?.automaticAttachmentDownloadsPaused(senderPubkeyHex)
        ?: appState.automaticAttachmentDownloadsPaused()

/** Evaluates live consent, owner currency, network allowance, and conversation/sender pause before fetching. */
@Suppress("LongParameterList")
private fun canFetchPublicJpegPreview(
    active: Boolean,
    appState: WhiteNoiseAppState,
    controller: ConversationController?,
    senderPubkeyHex: String?,
    accountRef: String,
    accountId: String,
    generation: Int,
): Boolean {
    if (!active || publicJpegAutomaticDownloadsPaused(appState, controller, senderPubkeyHex)) return false
    return appState.publicJpegPreviewPreferences.enabled(accountId) &&
        publicJpegPreviewOwnerCurrent(appState, accountRef, accountId, generation) &&
        appState.publicJpegPreviewNetworkAllowed()
}

@Suppress("LongMethod", "LongParameterList") // One lifecycle-owned acquisition and render pass.
@Composable
private fun PublicJpegLinkedPreviews(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    messageId: String,
    urls: List<String>,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
    controller: ConversationController?,
    senderPubkeyHex: String?,
) {
    val choices by appState.publicJpegPreviewPreferences.state.collectAsStateWithLifecycle()
    val saverRestricted by appState.network.systemSaverRestrictedFlow.collectAsStateWithLifecycle()
    val automaticDownloadsPaused = publicJpegAutomaticDownloadsPaused(appState, controller, senderPubkeyHex)
    val policy = previewPolicy(appState, automaticDownloadsPaused)
    val accountId = appState.accounts.firstOrNull { it.label == accountRef && !it.signedOut }?.accountIdHex
    val enabled = accountId != null && choices[accountId] == true
    val generation = appState.runtimeGeneration
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // A preview already decoded in memory is in the first frame, behind the same gate the loader applies; only
    // a miss waits for the effect below.
    var images by remember(accountRef, messageId, senderPubkeyHex, urls, enabled, generation, accountId, policy) {
        val initial =
            if (enabled) {
                cachedPublicJpegPreviews(appState, accountRef, accountId, urls, automaticDownloadsPaused)
            } else {
                emptyList()
            }
        mutableStateOf(initial)
    }
    // Stop new loads during a saver hold without evicting images already displayed in this row.
    val canLoad = enabled && !automaticDownloadsPaused && !saverRestricted && urls.isNotEmpty()
    LaunchedEffect(accountRef, messageId, senderPubkeyHex, urls, canLoad, generation, accountId, lifecycle, policy) {
        if (!canLoad || accountRef == null) return@LaunchedEffect
        val sender = senderPubkeyHex?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val jobContext = currentCoroutineContext()
            val allowed = {
                canFetchPublicJpegPreview(
                    active = jobContext.isActive,
                    appState = appState,
                    controller = controller,
                    senderPubkeyHex = senderPubkeyHex,
                    accountRef = accountRef,
                    accountId = accountId,
                    generation = generation,
                )
            }
            if (allowed()) {
                val loaded =
                    urls.mapNotNull { url ->
                        appState.publicJpegPreviewLoader
                            .load(
                                owner = "$generation:$accountId",
                                url = url,
                                allowed = allowed,
                                domain = domain,
                                fetch = { target, maxBytes ->
                                    appState.marmot().downloadProfileImage(accountRef, sender, target, maxBytes)
                                },
                            )
                    }
                // The same cached bitmaps compare equal, so a fully seeded bubble does not recompose here.
                if (allowed()) images = loaded
            }
        }
    }
    images.forEach { bitmap -> PublicJpegPreviewImage(remember(bitmap) { bitmap.asImageBitmap() }) }
}

/** Inputs that can invalidate even a cached preview when consent or network policy changes. */
@Composable
private fun previewPolicy(
    appState: WhiteNoiseAppState,
    paused: Boolean,
): List<Any> {
    val networks by appState.publicJpegPreviewNetworkTypes.collectAsStateWithLifecycle()
    val connectivity by appState.connectivitySignals.collectAsStateWithLifecycle()
    return listOf(networks, connectivity.hasValidatedInternet, appState.mediaAutoDownloadMatrix, paused)
}

@Composable
internal fun PublicJpegPreviewImage(image: ImageBitmap) {
    Image(
        bitmap = image,
        contentDescription = stringResource(R.string.public_jpeg_preview_image),
        contentScale = ContentScale.Fit,
        modifier =
            Modifier
                .widthIn(max = previewWidth)
                .heightIn(max = previewHeight)
                .clip(MaterialTheme.shapes.medium)
                .testTag("message-public-jpeg-preview"),
    )
}
