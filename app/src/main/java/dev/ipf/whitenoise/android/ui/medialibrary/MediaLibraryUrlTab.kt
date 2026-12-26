@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.MediaInventory
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.WebLinkConfirmation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.media.presentMediaLaunchFailure
import dev.ipf.whitenoise.android.ui.markdownSafeDisplayText
import dev.ipf.whitenoise.android.ui.openMarkdownLink
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink
import dev.ipf.whitenoise.android.ui.settings.rememberSettingsNativeSurface
import dev.ipf.whitenoise.android.ui.settings.settingsCardMorph
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.amoledSurfaceBorder
import dev.ipf.whitenoise.android.ui.theme.amoledSurfaceBorderStroke
import java.net.URI
import java.time.ZoneId

/** Links tab of the library. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun UrlLibraryTab(
    tiles: SharedMediaTiles,
    listState: androidx.compose.foundation.lazy.LazyListState,
    appState: WhiteNoiseAppState,
    onJumpToMessage: (String) -> Unit,
) {
    if (tiles.urlSections.isEmpty()) {
        SharedLinksEmptyState(tiles.linkStatus?.retry)
        return
    }
    val context = LocalContext.current
    val clipboard = rememberClipboardCopier()
    val openLink =
        rememberLibraryLinkOpener(tiles.urls) { url ->
            runCatchingCancellable { openMarkdownLink(context, url) }.onFailure { error ->
                appState.presentMediaLaunchFailure(R.string.media_couldnt_open, "MEDIA_LIBRARY_URL_OPEN", error)
            }
        }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            MonthSectionedColumn(
                sections = tiles.urlSections,
                listState = listState,
                emptyLabel = stringResource(R.string.shared_media_empty_urls),
                keyOf = { "${it.index}#${it.value.messageIdHex}#${it.value.url}" },
                messageIdOf = { row -> row.value.messageIdHex.takeIf { row.value.hasTranscriptDestination } },
                onJumpToMessage = onJumpToMessage,
            ) { indexed, zone ->
                val entry = indexed.value
                UrlLibraryRow(
                    entry = entry,
                    zone = zone,
                    appState = appState,
                    onOpen = { openLink(entry) },
                    onCopy = {
                        clipboard.copy(entry.url)
                    },
                )
            }
        }
        if (tiles.linkStatus?.loading == true) SharedLinksLoadingStatus()
    }
}

/** Keeps the loading status visible when links fill the scrolling viewport. */
@Composable
private fun SharedLinksLoadingStatus() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(16.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        contentAlignment = Alignment.Center,
    ) {
        Text(stringResource(R.string.shared_content_loading))
    }
}

/** Reports a failed history read without calling the chat empty. */
@Composable
private fun SharedLinksEmptyState(retry: (() -> Unit)?) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val titleRes = if (retry == null) R.string.shared_media_empty_urls else R.string.shared_content_page_failed
            WhiteNoiseEmptyState(title = stringResource(titleRes))
            if (retry != null) TextButton(onClick = retry) { Text(stringResource(R.string.retry)) }
        }
    }
}

/**
 * Owns confirmation above the scrolling list and closes it when the tapped message loses that exact link.
 */
@Composable
private fun rememberLibraryLinkOpener(
    entries: List<MediaInventory.UrlEntry>,
    launch: (String) -> Unit,
): (MediaInventory.UrlEntry) -> Unit {
    var pending by remember { mutableStateOf<Pair<String, String>?>(null) }
    val currentEntries by rememberUpdatedState(entries)
    pending?.let { link ->
        val entry = remember(entries, link) { entries.findLibraryLink(link) }
        if (entry != null) {
            WebLinkConfirmation(
                url = link.second,
                onDismiss = { if (pending == link) pending = null },
                onConfirm = {
                    if (pending == link) {
                        pending = null
                        if (currentEntries.findLibraryLink(link) == entry) launch(link.second)
                    }
                },
                showWholeDestination = true,
                verdict = entry.verdict,
            )
        } else {
            LaunchedEffect(link) { if (pending == link) pending = null }
        }
    }
    return remember {
        { entry -> if (parsedOpenableMarkdownLink(entry.url) != null) pending = entry.messageIdHex to entry.url }
    }
}

/** A matching URL on another message does not keep a withdrawn row's confirmation open. */
private fun List<MediaInventory.UrlEntry>.findLibraryLink(link: Pair<String, String>): MediaInventory.UrlEntry? =
    firstOrNull { it.messageIdHex == link.first && it.url == link.second }

/** One link row, dated in [zone]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UrlLibraryRow(
    entry: MediaInventory.UrlEntry,
    zone: ZoneId,
    appState: WhiteNoiseAppState,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
) {
    // No OpenGraph / link-preview cache exists in the app today, so this is the
    // URL-only v1: the host stands in for the title, with a globe glyph for the
    // favicon and no description. follow-up: when an in-conversation link-preview
    // cache lands, render the row immediately and populate title/desc/favicon
    // from it opportunistically; any Android-owned favicon/metadata fetch must
    // use SafeHttpsGet so safety is enforced at the network boundary.
    val host = remember(entry.url) { libraryUrlTitle(entry.url) }
    val recordedAtLabel = rememberRelativeTimestamp(entry.recordedAt, zone)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .then(rememberMediaLibraryRowSurface())
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .amoledSurfaceBorder(MaterialTheme.shapes.large)
                .combinedClickable(onClick = onOpen, onLongClick = onCopy)
                .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(Radii.sm))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .amoledSurfaceBorder(RoundedCornerShape(Radii.sm)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(R.drawable.ic_language),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                host,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                markdownSafeDisplayText(entry.url),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            EmojiLabel(
                "${appState.displayName(entry.sender)} · $recordedAtLabel",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Links the chat's link check refuses have no row, so the Links tab lists only what it can open. */
internal fun openableLibraryUrls(entries: List<MediaInventory.UrlEntry>): List<MediaInventory.UrlEntry> =
    entries.filter { parsedOpenableMarkdownLink(it.url) != null }

// Host of an accepted URL for the URL-row title, in the ASCII form the open
// confirmation shows. The library only lists links the chat's link check accepts.
internal fun libraryUrlTitle(url: String): String {
    val destination = parsedOpenableMarkdownLink(url)?.destination ?: return ""
    return runCatching { URI(destination).host }.getOrNull()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
        ?: markdownSafeDisplayText(destination)
}

/** Registers the same measured outline for link and voice rows. */
@Composable
internal fun rememberMediaLibraryRowSurface(): Modifier =
    rememberSettingsNativeSurface(
        destination = null,
        fill = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.large,
        strokeColor =
            amoledSurfaceBorderStroke()?.let { MaterialTheme.colorScheme.outlineVariant }
                ?: Color.Unspecified,
    ).first.settingsCardMorph()
