package dev.ipf.whitenoise.android.ui.conversation.nostr

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.ui.markdownSafeDisplayText
import dev.ipf.whitenoise.android.ui.parseDisplayMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

/** One bounded reader block plus whether display-math typesetting was approved on its unsplit source. */
internal data class NostrReaderBlockItem(
    val block: MarkdownBlockFfi,
    val allowDisplayMathTypesetting: Boolean = true,
)

/** Decides display-math typesetting eligibility on each original block before splitting into bounded reader chunks. */
internal fun nostrReaderBlockItems(
    document: MarkdownDocumentFfi,
    inlineImages: Map<MarkdownInlineFfi, String> = emptyMap(),
): List<NostrReaderBlockItem> =
    document.blocks.flatMap { block ->
        if (block is MarkdownBlockFfi.MathBlock) {
            val sanitized = markdownSafeDisplayText(block.content, Int.MAX_VALUE).trimEnd('\n')
            val canTypesetWholeBlock = parseDisplayMath(sanitized)?.hasTypesetStructure == true
            val chunks = nostrReaderTextChunks(block.content, keepSlashWithFollowingText = true)
            val allowTypesetting = canTypesetWholeBlock && chunks.size == 1
            chunks.map { chunk ->
                NostrReaderBlockItem(
                    block = block.copy(content = chunk),
                    allowDisplayMathTypesetting = allowTypesetting,
                )
            }
        } else {
            nostrReaderBlocks(document.copy(blocks = listOf(block)), inlineImages::get).map(::NostrReaderBlockItem)
        }
    }

internal data class NostrReaderPreparation(
    val document: MarkdownDocumentFfi? = null,
    val formattedBody: NostrReaderFormattedBody = NostrReaderFormattedBody(),
    val textChunks: List<String> = emptyList(),
    val parsing: Boolean = true,
    val media: NostrEventMediaCandidates? = null,
)

/** Prepares the complete body off the main thread and discards cancelled reader work. */
@Composable
internal fun rememberNostrReaderPreparation(
    card: NostrEventCardModel,
    parseMarkdown: suspend (String) -> MarkdownDocumentFfi,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): NostrReaderPreparation {
    var prepared by remember(card) { mutableStateOf(NostrReaderPreparation()) }
    LaunchedEffect(card) {
        prepared =
            withContext(dispatcher) {
                val body = card.readerBody ?: card.summary.orEmpty()
                val textChunks = nostrReaderTextChunks(body)
                try {
                    val document = if (card.literalReaderBody) null else parseMarkdown(body)
                    val formattedBody = nostrReaderFormattedBody(card, document)
                    NostrReaderPreparation(
                        document = document,
                        formattedBody = formattedBody,
                        textChunks = textChunks,
                        parsing = false,
                        media = nostrReaderMediaCandidates(card, document, formattedBody.blocks.isNotEmpty()),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    NostrReaderPreparation(
                        textChunks = textChunks,
                        parsing = false,
                        media = nostrReaderMediaCandidates(card, null, hasFormattedBody = false),
                    )
                }
            }
    }
    return prepared
}

/** Keeps the card's playable control alongside the reader's bounded media discovery. */
internal fun nostrReaderMediaCandidates(
    card: NostrEventCardModel,
    document: MarkdownDocumentFfi?,
    hasFormattedBody: Boolean,
): NostrEventMediaCandidates {
    val selectedVideo = safeNostrMediaUrl(card.mediaUrl)
    val excludedVideo = selectedVideo?.let(::nostrMediaComparisonUri)
    val images = if (hasFormattedBody) card.imageUrls else (card.imageUrls + card.readerFallbackImageUrls).distinct()
    val discovered = nostrEventMediaCandidates(images, emptyList(), document, excludedVideo)
    if (selectedVideo == null) return discovered
    return discovered.copy(videoUrls = (listOf(selectedVideo) + discovered.videoUrls).take(MAX_READER_IMAGES))
}

/** Pairs the bounded body with the image nodes the article can display inline. */
internal data class NostrReaderFormattedBody(
    val blocks: List<NostrReaderBlockItem> = emptyList(),
    val inlineImages: Map<MarkdownInlineFfi, String> = emptyMap(),
)

/** Finds the original image nodes before chunking the reader text around them. */
internal fun nostrReaderFormattedBody(
    card: NostrEventCardModel,
    document: MarkdownDocumentFfi?,
): NostrReaderFormattedBody {
    val formatted =
        document?.takeUnless { card.literalReaderBody }?.takeIf(::nostrReaderCanFormat)
            ?: return NostrReaderFormattedBody()
    val selectedVideo = safeNostrMediaUrl(card.mediaUrl)?.let(::nostrMediaComparisonUri)
    val inlineImages =
        if (card.kind == NostrEventCardKind.Article) {
            nostrEventInlineImageCandidates(
                formatted,
                card.articleCoverUrl(selectedVideo),
                selectedVideo,
                card.imageUrls,
            )
        } else {
            emptyMap()
        }
    return NostrReaderFormattedBody(nostrReaderBlockItems(formatted, inlineImages), inlineImages)
}

internal data class NostrReaderImagePlacement(
    val covers: List<String>,
    val inline: Map<MarkdownInlineFfi, String>,
    val attachments: List<String> = emptyList(),
)

/** Places article images after parsing and keeps the ordinary note gallery unchanged. */
@Composable
internal fun rememberNostrReaderImagePlacement(
    card: NostrEventCardModel,
    body: NostrReaderFormattedBody,
    media: NostrEventMediaCandidates,
    parsing: Boolean,
): NostrReaderImagePlacement {
    val selectedVideo = remember(card.mediaUrl) { safeNostrMediaUrl(card.mediaUrl)?.let(::nostrMediaComparisonUri) }
    val cover = remember(card.rawEventData, selectedVideo) { card.articleCoverUrl(selectedVideo) }
    val inlineImages = body.inlineImages
    val hasFormattedBody = body.blocks.isNotEmpty()
    return remember(card.kind, card.imageUrls, cover, inlineImages, media, hasFormattedBody, parsing, selectedVideo) {
        when {
            card.kind != NostrEventCardKind.Article -> NostrReaderImagePlacement(media.imageUrls, emptyMap())
            parsing -> NostrReaderImagePlacement(emptyList(), emptyMap())
            !hasFormattedBody -> NostrReaderImagePlacement(articleFallbackImages(cover, media), emptyMap())
            else -> nostrReaderImagePlacement(cover, card.imageUrls, inlineImages, selectedVideo)
        }
    }
}

/** An article's explicit cover outranks other image tags, even when it lies beyond the attachment budget. */
private fun NostrEventCardModel.articleCoverUrl(selectedVideo: URI?): String? =
    rawEventData
        ?.tags
        ?.firstOrNull { it.firstOrNull() == "image" }
        ?.getOrNull(1)
        ?.let(::safeNostrImageMetadataUrl)
        ?.takeUnless { selectedVideo != null && nostrMediaComparisonUri(it) == selectedVideo }

/** Reserves room for the cover when the reader falls back to text and a bounded gallery. */
private fun articleFallbackImages(
    cover: String?,
    media: NostrEventMediaCandidates,
): List<String> {
    if (cover == null) return media.imageUrls
    val coverUri = nostrMediaComparisonUri(cover)
    val otherImages = media.imageUrls.filterNot { nostrMediaComparisonUri(it) == coverUri }
    return (listOf(cover) + otherImages).take(MAX_READER_IMAGES)
}

/** Places one cover and puts remaining tagged photos below the article, within the media budget. */
private fun nostrReaderImagePlacement(
    explicitCover: String?,
    tagged: List<String>,
    inline: Map<MarkdownInlineFfi, String>,
    selectedVideo: URI?,
): NostrReaderImagePlacement {
    val inlineUrls = inline.values.mapTo(hashSetOf(), ::nostrMediaComparisonUri)
    val remaining =
        nostrEventImageCandidates(tagged, null, selectedVideo)
            .distinctBy(::nostrMediaComparisonUri)
            .filterNot { nostrMediaComparisonUri(it) in inlineUrls }
    val cover =
        explicitCover?.takeUnless { nostrMediaComparisonUri(it) in inlineUrls }
            ?: remaining.firstOrNull().takeIf { explicitCover == null }
    val coverUri = cover?.let(::nostrMediaComparisonUri)
    val attachments =
        remaining.filterNot { nostrMediaComparisonUri(it) == coverUri }.take(MAX_READER_IMAGES - inline.size)
    return NostrReaderImagePlacement(listOfNotNull(cover), inline, attachments)
}
