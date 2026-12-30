package dev.ipf.whitenoise.android.ui.conversation.nostr

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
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
    val inlineImageUrls: Set<String> = emptySet(),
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
                    NostrReaderPreparation(
                        document = document,
                        blocks = blocks,
                        textChunks = textChunks,
                        parsing = false,
                        media = nostrEventMediaCandidates(card.imageUrls, listOfNotNull(card.mediaUrl), document),
                        inlineImageUrls = nostrReaderInlineImageUrls(card.kind, document, blocks),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    NostrReaderPreparation(
                        textChunks = textChunks,
                        parsing = false,
                        media = nostrEventMediaCandidates(card.imageUrls, listOfNotNull(card.mediaUrl), null),
                    )
                }
            }
    }
    return prepared
}

/** Only articles replace their body links. Notes keep their direct media actions. */
internal fun nostrReaderInlineImageUrls(
    kind: NostrEventCardKind,
    document: MarkdownDocumentFfi?,
    blocks: List<NostrReaderBlockItem>,
): Set<String> {
    if (kind != NostrEventCardKind.Article || blocks.isEmpty()) return emptySet()
    return nostrEventInlineImageCandidates(document)
}

internal data class NostrReaderImagePlacement(
    val covers: List<String>,
    val inline: Set<URI>,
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
    val inlineImageUrls =
        preparation?.inlineImageUrls ?: remember(card.kind, document, blocks) {
            nostrReaderInlineImageUrls(card.kind, document, blocks)
        }
    return remember(card.kind, card.imageUrls, inlineImageUrls, media.imageUrls, blocks.isEmpty(), parsing) {
        when {
            card.kind != NostrEventCardKind.Article -> NostrReaderImagePlacement(media.imageUrls, emptySet())
            parsing -> NostrReaderImagePlacement(emptyList(), emptySet())
            blocks.isEmpty() -> NostrReaderImagePlacement(media.imageUrls, emptySet())
            else -> nostrReaderImagePlacement(card.imageUrls, inlineImageUrls)
        }
    }
}

/** Keeps the bounded inline images and at most one tagged cover that does not repeat a body image. */
internal fun nostrReaderImagePlacement(
    tagged: List<String>,
    inlineUrls: Set<String>,
): NostrReaderImagePlacement {
    val inline = inlineUrls.mapTo(linkedSetOf(), ::URI)
    val cover = nostrEventImageCandidates(tagged, null).firstOrNull { URI(it) !in inline }
    return NostrReaderImagePlacement(listOfNotNull(cover), inline)
}
