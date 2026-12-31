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
internal fun nostrReaderBlockItems(document: MarkdownDocumentFfi): List<NostrReaderBlockItem> =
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
            nostrReaderBlocks(document.copy(blocks = listOf(block))).map(::NostrReaderBlockItem)
        }
    }

internal data class NostrReaderPreparation(
    val document: MarkdownDocumentFfi? = null,
    val blocks: List<NostrReaderBlockItem> = emptyList(),
    val textChunks: List<String> = emptyList(),
    val parsing: Boolean = true,
    val media: NostrEventMediaCandidates? = null,
    val inlineImages: Map<MarkdownInlineFfi, String> = emptyMap(),
)

/** Prepares the complete body off the main thread and discards cancelled reader work. */
@Composable
internal fun rememberNostrReaderPreparation(
    card: NostrEventCardModel,
    parseMarkdown: suspend (String) -> MarkdownDocumentFfi,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): NostrReaderPreparation {
    var prepared by remember(card.eventIdHex, card.readerBody) { mutableStateOf(NostrReaderPreparation()) }
    LaunchedEffect(card.eventIdHex, card.readerBody) {
        prepared =
            withContext(dispatcher) {
                val body = card.readerBody ?: card.summary.orEmpty()
                val textChunks = nostrReaderTextChunks(body)
                try {
                    val document = if (card.literalReaderBody) null else parseMarkdown(body)
                    val blocks = document?.takeIf(::nostrReaderCanFormat)?.let(::nostrReaderBlockItems).orEmpty()
                    val selectedVideo = safeNostrMediaUrl(card.mediaUrl)?.let(::nostrMediaComparisonUri)
                    NostrReaderPreparation(
                        document = document,
                        blocks = blocks,
                        textChunks = textChunks,
                        parsing = false,
                        media = nostrReaderMediaCandidates(card, document),
                        inlineImages =
                            nostrReaderInlineImages(
                                card,
                                document,
                                blocks,
                                card.articleCoverUrl(selectedVideo),
                                selectedVideo,
                            ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    NostrReaderPreparation(
                        textChunks = textChunks,
                        parsing = false,
                        media = nostrReaderMediaCandidates(card, null),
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
): NostrEventMediaCandidates {
    val selectedVideo = safeNostrMediaUrl(card.mediaUrl)
    val excludedVideo = selectedVideo?.let(::nostrMediaComparisonUri)
    val discovered = nostrEventMediaCandidates(card.imageUrls, emptyList(), document, excludedVideo)
    if (selectedVideo == null) return discovered
    return discovered.copy(videoUrls = (listOf(selectedVideo) + discovered.videoUrls).take(MAX_READER_IMAGES))
}

/** Only articles replace their body links. Notes keep their direct media actions. */
internal fun nostrReaderInlineImages(
    card: NostrEventCardModel,
    document: MarkdownDocumentFfi?,
    blocks: List<NostrReaderBlockItem>,
    cover: String?,
    selectedVideo: URI?,
): Map<MarkdownInlineFfi, String> {
    if (card.kind != NostrEventCardKind.Article || blocks.isEmpty()) return emptyMap()
    return nostrEventInlineImageCandidates(document, cover, selectedVideo, card.imageUrls)
}

internal data class NostrReaderImagePlacement(
    val covers: List<String>,
    val inline: Map<MarkdownInlineFfi, String>,
)

/** Places article images after parsing and keeps the ordinary note gallery unchanged. */
@Composable
internal fun rememberNostrReaderImagePlacement(
    card: NostrEventCardModel,
    document: MarkdownDocumentFfi?,
    blocks: List<NostrReaderBlockItem>,
    preparation: NostrReaderPreparation?,
    media: NostrEventMediaCandidates,
    parsing: Boolean,
): NostrReaderImagePlacement {
    val selectedVideo = remember(card.mediaUrl) { safeNostrMediaUrl(card.mediaUrl)?.let(::nostrMediaComparisonUri) }
    val cover = remember(card.rawEventData, selectedVideo) { card.articleCoverUrl(selectedVideo) }
    val inlineImages =
        preparation?.inlineImages ?: remember(card.kind, card.imageUrls, document, blocks, cover, selectedVideo) {
            nostrReaderInlineImages(card, document, blocks, cover, selectedVideo)
        }
    return remember(card.kind, card.imageUrls, cover, inlineImages, media, blocks.isEmpty(), parsing, selectedVideo) {
        when {
            card.kind != NostrEventCardKind.Article -> NostrReaderImagePlacement(media.imageUrls, emptyMap())
            parsing -> NostrReaderImagePlacement(emptyList(), emptyMap())
            blocks.isEmpty() -> NostrReaderImagePlacement(articleFallbackImages(cover, media), emptyMap())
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
        ?.let { nostrEventImageCandidates(listOf(it), null, selectedVideo).firstOrNull() }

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

/** Keeps at most one cover above the article and suppresses it when already placed in the body. */
private fun nostrReaderImagePlacement(
    explicitCover: String?,
    tagged: List<String>,
    inline: Map<MarkdownInlineFfi, String>,
    selectedVideo: URI?,
): NostrReaderImagePlacement {
    val inlineUrls = inline.values.mapTo(hashSetOf(), ::nostrMediaComparisonUri)
    val cover =
        if (explicitCover != null) {
            explicitCover.takeUnless { nostrMediaComparisonUri(it) in inlineUrls }
        } else {
            nostrEventImageCandidates(tagged, null, selectedVideo)
                .firstOrNull { nostrMediaComparisonUri(it) !in inlineUrls }
        }
    return NostrReaderImagePlacement(listOfNotNull(cover), inline)
}
