package dev.ipf.whitenoise.android.ui.conversation.nostr

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.core.classifiedWebDestination
import dev.ipf.whitenoise.android.core.webDestinationOrNull
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_BLOCK_DEPTH
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_CONTAINER_SIBLINGS
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_INLINE_DEPTH
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_TABLE_COLUMNS
import dev.ipf.whitenoise.android.ui.markdownInlinePlainText
import dev.ipf.whitenoise.android.ui.shouldConfirmMarkdownLink
import java.net.URI
import java.util.IdentityHashMap
import java.util.Locale

/** UI destinations from native-parsed structure; discovery never qualifies or fetches a payload. */
internal fun nostrEventImageCandidates(
    metadata: List<String>,
    document: MarkdownDocumentFfi?,
    excludedVideo: URI? = null,
): List<String> = nostrEventMediaCandidates(metadata, emptyList(), document, excludedVideo).imageUrls

internal enum class NostrLinkedMediaKind { Image, Video }

internal data class NostrEventMediaCandidates(
    val imageUrls: List<String>,
    val videoUrls: List<String>,
)

/** Discovers bounded media actions, omitting a video the reader already offers separately. */
internal fun nostrEventMediaCandidates(
    images: List<String>,
    videos: List<String>,
    document: MarkdownDocumentFfi?,
    excludedVideo: URI? = null,
): NostrEventMediaCandidates = NostrBodyImageCollector(excludedVideo = excludedVideo).collect(images, videos, document)

/** Lists the bounded image occurrences that the formatted body can render in place. */
internal fun nostrEventInlineImageCandidates(
    document: MarkdownDocumentFfi?,
    cover: String?,
    excludedVideo: URI?,
    tagged: List<String>,
): Map<MarkdownInlineFfi, String> =
    IdentityHashMap<MarkdownInlineFfi, String>().also { candidates ->
        val taggedImages =
            tagged.take(MAX_READER_IMAGES).mapNotNullTo(hashSetOf()) {
                safeNostrMediaUrl(it)?.let(::nostrImageComparisonUri)
            }
        val coverUri = cover?.let(::nostrImageComparisonUri)
        coverUri?.let(taggedImages::add)
        NostrBodyImageCollector(candidates, coverUri, excludedVideo, taggedImages)
            .collect(emptyList(), emptyList(), document)
    }

/** A literal URL can become a pane without replacing any authored label or confirmation. */
internal fun nostrLiteralMediaLink(link: MarkdownInlineFfi.Link): String? =
    link.webDestinationOrNull()?.let(::safeNostrMediaUrl)?.takeIf {
        it.length <= IMAGE_DESTINATION_MAX_CHARS &&
            markdownInlinePlainText(link.children) == it &&
            !shouldConfirmMarkdownLink(it, it)
    }

/** Untagged URLs need an image path hint; typed image metadata can identify extensionless URLs. */
private fun nostrInlineImageDestination(
    inline: MarkdownInlineFfi,
    taggedImages: Set<URI>,
): String? {
    val url =
        when (inline) {
            is MarkdownInlineFfi.Link -> nostrLiteralMediaLink(inline)
            is MarkdownInlineFfi.Image, is MarkdownInlineFfi.Autolink ->
                inline.webDestinationOrNull()?.let(::safeNostrMediaUrl)
            else -> null
        } ?: return null
    return url.takeIf {
        inline is MarkdownInlineFfi.Image ||
            nostrLinkedMediaKind(it) == NostrLinkedMediaKind.Image ||
            nostrImageComparisonUri(it) in taggedImages
    }
}

/** A display hint for an explicit action, never payload qualification or acquisition. */
internal fun nostrLinkedMediaKind(raw: String): NostrLinkedMediaKind? {
    if (raw.length > IMAGE_DESTINATION_MAX_CHARS) return null
    val safe = safeNostrMediaUrl(raw)
    val extension =
        runCatching {
            URI(safe)
                .path
                .orEmpty()
                .substringAfterLast('.')
                .lowercase(Locale.ROOT)
        }.getOrNull()
    return when (extension) {
        in IMAGE_PATH_HINTS -> NostrLinkedMediaKind.Image
        in VIDEO_PATH_HINTS -> NostrLinkedMediaKind.Video
        else -> null
    }
}

private class NostrBodyImageCollector(
    private val inlineImages: MutableMap<MarkdownInlineFfi, String>? = null,
    private val cover: URI? = null,
    private val excludedVideo: URI? = null,
    private val taggedImages: Set<URI> = emptySet(),
) {
    private val excludedImage = excludedVideo?.let { nostrImageComparisonUri(it.toString()) }
    private val urls = LinkedHashMap<String, NostrLinkedMediaKind>()
    private val labeledImages = LinkedHashMap<URI, Pair<MarkdownInlineFfi, String>>()
    private var placedCover = false
    private var lastOrdinaryImage: MarkdownInlineFfi? = null
    private var remainingNodes = IMAGE_SCAN_NODE_BUDGET

    /** Collects tagged and body media in order while preserving their first classification. */
    fun collect(
        metadata: List<String>,
        videos: List<String>,
        document: MarkdownDocumentFfi?,
    ): NostrEventMediaCandidates {
        videos.take(MAX_READER_IMAGES).forEach { add(it, kind = NostrLinkedMediaKind.Video, metadata = true) }
        metadata.take(MAX_READER_IMAGES * 2).forEach { add(it, kind = NostrLinkedMediaKind.Image, metadata = true) }
        document?.let { blocks(it.blocks, 0) }
        inlineImages?.let { images ->
            val placed = images.values.mapTo(hashSetOf(), ::nostrImageComparisonUri)
            for ((uri, destination) in labeledImages) {
                if (uri !in placed) placeImage(images, destination.first, destination.second, uri)
            }
        }
        return NostrEventMediaCandidates(
            urls.filterValues { it == NostrLinkedMediaKind.Image }.keys.toList(),
            urls.filterValues { it == NostrLinkedMediaKind.Video }.keys.toList(),
        )
    }

    /** Admits validated media in discovery order and preserves the first classification for a URL. */
    private fun add(
        raw: String,
        kind: NostrLinkedMediaKind? = null,
        metadata: Boolean = false,
    ) {
        // Preserve the existing native metadata locator contract, including signed
        // CDN URLs; the short locator bound applies to additional body discovery.
        if (urls.size >= MAX_READER_IMAGES || (!metadata && raw.length > IMAGE_DESTINATION_MAX_CHARS)) return
        val safe = safeNostrMediaUrl(raw) ?: return
        if (excludedVideo != null && nostrMediaComparisonUri(safe) == excludedVideo) return
        val resolved = kind ?: nostrLinkedMediaKind(safe)
        val matchesVideo = resolved == NostrLinkedMediaKind.Image && nostrImageComparisonUri(safe) == excludedImage
        if (resolved != null && !matchesVideo) urls.putIfAbsent(safe, resolved)
    }

    /** Bounds both the traversal work and the number of retained media entries. */
    private fun visit(): Boolean {
        val atLimit = (inlineImages?.size ?: urls.size) >= MAX_READER_IMAGES
        val needsCover = cover != null && !placedCover
        if (remainingNodes == 0 || (atLimit && !needsCover)) return false
        remainingNodes--
        return true
    }

    /** Top-level reader items share the node budget; nested containers also have a sibling limit. */
    private fun blocks(
        values: List<MarkdownBlockFfi>,
        depth: Int,
    ) {
        if (depth >= MARKDOWN_MAX_BLOCK_DEPTH) return
        val siblings = if (depth == 0) values else values.take(MARKDOWN_MAX_CONTAINER_SIBLINGS)
        for (block in siblings) {
            if (!visit()) return
            block(block, depth)
        }
    }

    private fun block(
        value: MarkdownBlockFfi,
        depth: Int,
    ) {
        when (value) {
            is MarkdownBlockFfi.Paragraph -> inlines(value.inlines, 0, limitSiblings = depth != 0)
            is MarkdownBlockFfi.Heading -> inlines(value.inlines, 0, limitSiblings = depth != 0)
            is MarkdownBlockFfi.BlockQuote -> blocks(value.blocks, depth + 1)
            is MarkdownBlockFfi.Details -> {
                inlines(value.summary, 0)
                blocks(value.body, depth + 1)
            }
            is MarkdownBlockFfi.ListBlock -> listItems(value, depth)
            is MarkdownBlockFfi.Table -> table(value)
            else -> Unit
        }
    }

    private fun listItems(
        block: MarkdownBlockFfi.ListBlock,
        depth: Int,
    ) {
        for (item in block.items.take(MARKDOWN_MAX_CONTAINER_SIBLINGS)) {
            if (!visit()) return
            blocks(item.blocks, depth + 1)
        }
    }

    /** Scans retained table cells in display order using the shared node budget. */
    private fun table(block: MarkdownBlockFfi.Table) {
        for (cell in block.header.take(MARKDOWN_MAX_TABLE_COLUMNS)) {
            if (!visit()) return
            inlines(cell.inlines, 0)
        }
        for (row in block.rows.take(MARKDOWN_MAX_CONTAINER_SIBLINGS)) {
            for (cell in row.take(MARKDOWN_MAX_TABLE_COLUMNS)) {
                if (!visit()) return
                inlines(cell.inlines, 0)
            }
        }
    }

    /** Scans the retained subtree up to the inline depth limit, sharing the node budget with blocks. */
    private fun inlines(
        values: List<MarkdownInlineFfi>,
        depth: Int,
        insideLink: Boolean = false,
        limitSiblings: Boolean = true,
    ) {
        if (depth >= MARKDOWN_MAX_INLINE_DEPTH) return
        val siblings = if (limitSiblings) values.take(MARKDOWN_MAX_CONTAINER_SIBLINGS) else values
        for (inline in siblings) {
            if (!visit()) return
            if (placeInlineImage(inline, insideLink)) continue
            when (inline) {
                // Only destinations MDK labels `Web` may become a media request.
                is MarkdownInlineFfi.Image ->
                    addDiscoveredLink(inline, NostrLinkedMediaKind.Image)
                is MarkdownInlineFfi.Link -> {
                    addDiscoveredLink(inline)
                    inlines(inline.children, depth + 1, insideLink = true)
                }
                is MarkdownInlineFfi.Autolink -> addDiscoveredLink(inline)
                is MarkdownInlineFfi.Emph -> inlines(inline.children, depth + 1, insideLink)
                is MarkdownInlineFfi.Strong -> inlines(inline.children, depth + 1, insideLink)
                is MarkdownInlineFfi.Strikethrough -> inlines(inline.children, depth + 1, insideLink)
                else -> Unit
            }
        }
    }

    /** Defers named links until the scan has placed actual images and bare image URLs. */
    private fun placeInlineImage(
        inline: MarkdownInlineFfi,
        insideLink: Boolean,
    ): Boolean {
        val images = inlineImages ?: return false
        if (insideLink && inline !is MarkdownInlineFfi.Image) return false
        val url = nostrInlineImageDestination(inline, taggedImages)
        if (url == null) {
            (inline as? MarkdownInlineFfi.Link)?.let { link ->
                labeledImageDestination(link, taggedImages)?.let { (uri, destination) ->
                    labeledImages.putIfAbsent(uri, link to destination)
                }
            }
        } else if (url.length <= IMAGE_DESTINATION_MAX_CHARS) {
            placeImage(images, inline, url, nostrImageComparisonUri(url))
        }
        return url != null
    }

    /** Counts every placed image against the budget and renders a tagged cover only once. */
    private fun placeImage(
        images: MutableMap<MarkdownInlineFfi, String>,
        inline: MarkdownInlineFfi,
        url: String,
        imageUri: URI,
    ) {
        val isCover = imageUri == cover
        val atLimit = images.size >= MAX_READER_IMAGES
        val slotAvailable = if (isCover) !placedCover else !atLimit
        if (imageUri == excludedImage || !slotAvailable) return
        if (isCover) {
            if (atLimit) lastOrdinaryImage?.let(images::remove)
            placedCover = true
        } else {
            lastOrdinaryImage = inline
        }
        images[inline] = url
    }

    /** Preview discovery can keep labelled links as separate media actions. */
    private fun addDiscoveredLink(
        inline: MarkdownInlineFfi,
        kind: NostrLinkedMediaKind? = null,
    ) {
        if (inlineImages == null) inline.webDestinationOrNull()?.let { add(it, kind) }
    }
}

/** A signed image can accompany a named link without changing the action on the label. */
private fun labeledImageDestination(
    link: MarkdownInlineFfi.Link,
    taggedImages: Set<URI>,
): Pair<URI, String>? {
    if (taggedImages.isEmpty()) return null
    val url = link.classifiedWebDestination()?.let(::safeNostrMediaUrl) ?: return null
    val uri = nostrImageComparisonUri(url)
    if (url.length > IMAGE_DESTINATION_MAX_CHARS || uri !in taggedImages) return null
    val hasLabel = readerMediaLabelFitsItem(link) && markdownInlinePlainText(link.children).isNotBlank()
    return (uri to url).takeIf { hasLabel }
}

private const val IMAGE_SCAN_NODE_BUDGET = 1024
private const val IMAGE_DESTINATION_MAX_CHARS = 2048
private val IMAGE_PATH_HINTS = setOf("jpg", "jpeg", "png", "webp", "gif")
private val VIDEO_PATH_HINTS = setOf("mp4", "m4v", "mov", "webm")

/** A large body remains readable; extra card image discovery simply declines another parse. */
internal fun boundedNostrImageBody(body: String?): String? =
    body?.takeIf {
        it.length <= IMAGE_BODY_PARSE_BYTES && it.toByteArray(Charsets.UTF_8).size <= IMAGE_BODY_PARSE_BYTES
    }

private const val IMAGE_BODY_PARSE_BYTES = 128 * 1024
