@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.nostr

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.LocalMarkdownInlineMedia
import dev.ipf.whitenoise.android.ui.MarkdownInlineMedia
import dev.ipf.whitenoise.android.ui.WebLinkConfirmation
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.nativePageBody
import dev.ipf.whitenoise.android.ui.common.nativePageHeader
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentViewerChrome
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentViewerChromeDefaults
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationEmbedActionIconSize
import dev.ipf.whitenoise.android.ui.openMarkdownLink

/** Parses a verified event body and presents it without starting another event-resolution layer. */
@Composable
internal fun NostrEventReaderDialog(
    card: NostrEventCardModel,
    authoredReference: String?,
    authorDisplayName: (String) -> String,
    mentionDisplayName: (String) -> String?,
    onNostrProfileTap: (String) -> Unit,
    parseMarkdown: suspend (String) -> MarkdownDocumentFfi,
    onDismiss: () -> Unit,
    origin: Rect? = null,
) {
    val clipboard = rememberClipboardCopier()
    val copyUri = card.shareReference ?: authoredReference?.let(::nostrEventUri)
    val prepared = rememberNostrReaderPreparation(card, parseMarkdown)
    var playing by remember(card.eventIdHex) { mutableStateOf<Pair<String, Rect?>?>(null) }
    var linkedImage by remember(card.eventIdHex) { mutableStateOf<String?>(null) }
    MeasuredPlaybackDialog(
        origin = origin,
        ownerKey = card.eventIdHex,
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = true,
                dismissOnClickOutside = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        val externalOpen = rememberNostrEventExternalOpen()
        NostrEventReaderScreen(
            card = card,
            document = prepared.document,
            parsing = prepared.parsing,
            authorDisplayName = authorDisplayName,
            mentionDisplayName = mentionDisplayName,
            onNostrProfileTap = onNostrProfileTap,
            onCopyReference =
                copyUri?.let { uri ->
                    {
                        clipboard.copy(uri, "Nostr event")
                    }
                },
            onOpenExternal = authoredReference?.let { reference -> { externalOpen.request(reference) } },
            onDismiss = dismiss,
            onPlayVideo = { url -> playing = url to null },
            onPlayVideoMeasured = { url, bounds -> playing = url to bounds },
            onViewImage = { url -> linkedImage = url },
            preparation = prepared,
        )
        playing?.let { (url, bounds) ->
            NostrVideoPlayerDialog(
                mediaUrl = url,
                origin = bounds,
                onDismiss = { playing = null },
            )
        }
        linkedImage?.let { url -> NostrLinkedImageDialog(url, onDismiss = { linkedImage = null }) }
    }
}

/** Renders the complete verified note or article with its immutable event context. */
@Composable
internal fun NostrEventReaderScreen(
    card: NostrEventCardModel,
    document: MarkdownDocumentFfi?,
    parsing: Boolean,
    authorDisplayName: (String) -> String,
    mentionDisplayName: (String) -> String?,
    onNostrProfileTap: (String) -> Unit,
    onCopyReference: (() -> Unit)? = null,
    onOpenExternal: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onPlayVideo: ((String) -> Unit)? = null,
    onPlayVideoMeasured: ((String, Rect?) -> Unit)? = null,
    onViewImage: ((String) -> Unit)? = null,
    preparation: NostrReaderPreparation? = null,
) {
    val rawEventData = card.rawEventData
    val clipboard = rememberClipboardCopier()
    val readerListState = remember(card.eventIdHex) { LazyListState() }
    val imageRequested = rememberNostrReaderImageRequest(card.eventIdHex)
    var showingEventData by remember(card.eventIdHex, rawEventData) { mutableStateOf(false) }
    BackHandler(enabled = showingEventData) { showingEventData = false }
    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        if (showingEventData && rawEventData != null) {
            NostrEventRawDataView(
                rawData = rawEventData,
                onBack = { showingEventData = false },
                onCopyJson = { clipboard.copy(rawEventData.rawJson, "Nostr event JSON") },
                modifier = Modifier.systemBarsPadding().nativePageBody(),
            )
        } else {
            Column(Modifier.fillMaxSize().systemBarsPadding().nativePageBody()) {
                NostrEventReaderHeader(
                    card = card,
                    onDismiss = onDismiss,
                    onCopyReference = onCopyReference,
                    onOpenExternal = onOpenExternal,
                    onViewEventData = rawEventData?.let { { showingEventData = true } },
                )
                AppDivider()
                NostrEventReaderBody(
                    card = card,
                    document = document,
                    listState = readerListState,
                    imageRequested = imageRequested,
                    parsing = parsing,
                    authorDisplayName = authorDisplayName,
                    mentionDisplayName = mentionDisplayName,
                    onNostrProfileTap = onNostrProfileTap,
                    onPlayVideo = onPlayVideo,
                    onPlayVideoMeasured = onPlayVideoMeasured,
                    preparation = preparation,
                    onViewImage = onViewImage,
                )
            }
        }
    }
}

/**
 * The reader's viewer chrome keeps Close, copy, and external-open controls distinct from links in the reader body.
 * The reader returns to the message it opened from, so it leads with an X labelled Close, like the media viewers.
 */
@Composable
private fun NostrEventReaderHeader(
    card: NostrEventCardModel,
    onDismiss: () -> Unit,
    onCopyReference: (() -> Unit)?,
    onOpenExternal: (() -> Unit)?,
    onViewEventData: (() -> Unit)? = null,
) {
    AttachmentViewerChrome(
        title = card.kind.label(card.eventKind),
        onClose = onDismiss,
        modifier = Modifier.nativePageHeader(),
        // The parent pads the system bars; this adds only a side or top cutout it leaves uncovered.
        windowInsets = AttachmentViewerChromeDefaults.topInsets(),
        actions = {
            if (onViewEventData != null) {
                IconButton(
                    onClick = onViewEventData,
                    modifier = Modifier.size(48.dp).testTag(NOSTR_EVENT_VIEW_DATA_TAG),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_data_object),
                        contentDescription = stringResource(R.string.nostr_event_view_data),
                        modifier = Modifier.size(ConversationEmbedActionIconSize),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                    )
                }
            }
            if (onCopyReference != null && onOpenExternal != null) {
                EventCardActions(
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    copyDescription = stringResource(R.string.nostr_event_copy),
                    openDescription = stringResource(R.string.nostr_event_open),
                    onCopy = onCopyReference,
                    onOpen = onOpenExternal,
                )
            }
        },
    )
}

/** Renders event metadata and the bounded full Markdown body. */
@Composable
private fun NostrEventReaderBody(
    card: NostrEventCardModel,
    document: MarkdownDocumentFfi?,
    listState: LazyListState,
    imageRequested: MutableState<Boolean>,
    parsing: Boolean,
    authorDisplayName: (String) -> String,
    mentionDisplayName: (String) -> String?,
    onNostrProfileTap: (String) -> Unit,
    onPlayVideo: ((String) -> Unit)?,
    onPlayVideoMeasured: ((String, Rect?) -> Unit)?,
    preparation: NostrReaderPreparation?,
    onViewImage: ((String) -> Unit)?,
) {
    val blocks =
        preparation?.blocks ?: remember(document) {
            document
                ?.takeUnless { card.literalReaderBody }
                ?.takeIf(::nostrReaderCanFormat)
                ?.let(::nostrReaderBlockItems)
                .orEmpty()
        }
    val textChunks =
        preparation?.textChunks ?: remember(card.readerBody, card.summary) {
            nostrReaderTextChunks(card.readerBody ?: card.summary.orEmpty())
        }
    val media =
        preparation?.media ?: remember(card.imageUrls, card.mediaUrl, document) {
            nostrEventMediaCandidates(card.imageUrls, listOfNotNull(card.mediaUrl), document)
        }
    val images = rememberNostrReaderImagePlacement(card, document, blocks, preparation, media, parsing)
    val viewport = remember { LayoutBoundsHolder() }
    val inlineMedia =
        if (card.kind == NostrEventCardKind.Article) {
            rememberNostrReaderImages(imageRequested, images.inline, viewport)
        } else {
            null
        }
    val onMediaLink: (String) -> Boolean =
        remember(media, onViewImage, onPlayVideo) {
            { raw -> activateNostrMediaLink(raw, media, onViewImage, onPlayVideo) }
        }
    WhiteNoiseLazyColumn(
        modifier = Modifier.fillMaxSize().layoutBounds(viewport).testTag(NOSTR_EVENT_READER_BODY_TAG),
        state = listState,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item("event-context") {
            NostrEventReaderContext(card, authorDisplayName, onPlayVideo, media.videoUrls, onPlayVideoMeasured)
        }
        val highlight = card.highlight?.takeIf { card.kind == NostrEventCardKind.Highlight }
        if (highlight != null) {
            nostrHighlightReaderItems(highlight, authorDisplayName, mentionDisplayName)
        } else {
            nostrEventReaderStandardItems(
                card = card,
                parsing = parsing,
                blocks = blocks,
                textChunks = textChunks,
                coverUrls = images.covers,
                inlineMedia = inlineMedia,
                hasInlineImages = images.inline.isNotEmpty(),
                onMediaLink = onMediaLink,
                mentionDisplayName = mentionDisplayName,
                onNostrProfileTap = onNostrProfileTap,
            )
        }
    }
}

/** Places event-tagged covers before the article and delegates body image placement to Markdown. */
@Suppress("LongParameterList")
private fun LazyListScope.nostrEventReaderStandardItems(
    card: NostrEventCardModel,
    parsing: Boolean,
    blocks: List<NostrReaderBlockItem>,
    textChunks: List<String>,
    coverUrls: List<String>,
    inlineMedia: MarkdownInlineMedia?,
    hasInlineImages: Boolean,
    onMediaLink: (String) -> Boolean,
    mentionDisplayName: (String) -> String?,
    onNostrProfileTap: (String) -> Unit,
) {
    itemsIndexed(coverUrls, key = { _, url -> "image:$url" }) { _, url ->
        if (inlineMedia == null) NostrEventImagePane(url = url) else inlineMedia.render(url, null)
    }
    if (parsing) {
        item("parsing") { CircularProgressIndicator(Modifier.testTag(NOSTR_EVENT_READER_LOADING_TAG)) }
    } else if (blocks.isNotEmpty()) {
        itemsIndexed(blocks, key = { index, _ -> "body:$index" }) { _, item ->
            CompositionLocalProvider(LocalMarkdownInlineMedia provides inlineMedia?.takeIf { hasInlineImages }) {
                NostrEventReaderBlock(
                    block = item.block,
                    onWebLinkActivated = onMediaLink,
                    mentionDisplayName = mentionDisplayName,
                    onNostrProfileTap = onNostrProfileTap,
                    allowDisplayMathTypesetting = item.allowDisplayMathTypesetting,
                )
            }
        }
    } else {
        itemsIndexed(textChunks) { _, chunk ->
            val style = MaterialTheme.typography.bodyLarge
            EmojiLabel(
                chunk,
                style = if (card.literalReaderBody) style.copy(fontFamily = FontFamily.Monospace) else style,
            )
        }
    }
}

/**
 * Keeps the signed event context and explicit media actions above the complete body. The reader stands for its
 * event, so the encoded reference is not printed here (#3317); its Copy reference action keeps the full value.
 */
@Composable
private fun NostrEventReaderContext(
    card: NostrEventCardModel,
    authorDisplayName: (String) -> String,
    onPlayVideo: ((String) -> Unit)?,
    videoUrls: List<String>,
    onPlayVideoMeasured: ((String, Rect?) -> Unit)?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        card.title?.takeIf(String::isNotBlank)?.let { title ->
            EmojiLabel(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        }
        EmojiLabel(
            eventByline(card, authorDisplayName),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        card.renderedMetadata().forEach { detail -> EmojiLabel(detail, style = MaterialTheme.typography.bodyMedium) }
        if (card.gitLinks.isNotEmpty()) {
            val clipboard = rememberClipboardCopier()
            val context = LocalContext.current
            var pendingOpenLink by remember { mutableStateOf<String?>(null) }
            pendingOpenLink?.let { link ->
                WebLinkConfirmation(
                    url = link,
                    onDismiss = { pendingOpenLink = null },
                    onConfirm = {
                        pendingOpenLink = null
                        openMarkdownLink(context, link)
                    },
                )
            }
            card.gitLinks.forEach { link ->
                // An address a shell would expand is never copied; an https one can still be opened below.
                if (isShellSafeGitLink(link)) {
                    TextButton(
                        onClick = { clipboard.copy(link, link) },
                    ) {
                        Text(stringResource(R.string.nostr_git_copy_url, link))
                    }
                }
                if (isOpenableGitLink(link)) {
                    TextButton(onClick = { pendingOpenLink = link }) {
                        Text(stringResource(R.string.nostr_git_open_url, link))
                    }
                }
            }
        }
        if (onPlayVideo != null) {
            videoUrls.forEach { url ->
                val (playModifier, play) =
                    rememberMeasuredControlClick { bounds ->
                        if (onPlayVideoMeasured != null) onPlayVideoMeasured(url, bounds) else onPlayVideo(url)
                    }
                TextButton(
                    onClick = play,
                    modifier = playModifier,
                ) { Text(stringResource(R.string.nostr_event_play_video)) }
            }
        }
    }
}

internal const val NOSTR_EVENT_READER_BODY_TAG = "nostr-event-reader-body"

internal const val NOSTR_EVENT_READER_LOADING_TAG = "nostr-event-reader-loading"
