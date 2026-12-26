@file:Suppress("TooManyFunctions") // Cohesive sticker browser and pack detail page composables.

package dev.ipf.whitenoise.android.ui.conversation.stickers

import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.StickerAssetCache
import dev.ipf.whitenoise.android.state.StickerLibrary
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.sonarStickerLink
import dev.ipf.whitenoise.android.ui.common.ExactTextKeyboard
import dev.ipf.whitenoise.android.ui.common.SearchTypingPause
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactSearchField
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.conversation.stickers.StickerPresentation.DiscoveryState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

private const val SEARCH_LONGEST_PAUSE_MS = 250L

/** The browser's last discovery read: its packs, the query they answer and whether the latest read failed. */
internal class DiscoveryResults(
    clock: TimeSource = TimeSource.Monotonic,
) {
    var packs by mutableStateOf<List<StickerPackFfi>>(emptyList())
        private set
    var failed by mutableStateOf(false)
        private set
    private var search by mutableStateOf<String?>(null)
    private var capped = false
    private val typingPause = SearchTypingPause(clock, firstTextSettles = false)

    /** Whether the last successful read was of a blank query, so an empty [packs] means there are none at all. */
    val answersBlankQuery: Boolean get() = search?.isBlank() == true

    /** Reads [query] once typing pauses; without a query it reads at once. */
    suspend fun readAfterPause(
        library: StickerLibrary,
        query: String,
    ) {
        delay(typingPause.millisBefore(query, if (query.isBlank()) 0L else SEARCH_LONGEST_PAUSE_MS))
        // A failed read ends early, and one cut off at the native limit can be quicker than the next, so neither
        // shortens the wait. A cut-off read still sets an unknown one.
        typingPause.measure({ !failed && (!capped || !typingPause.knowsReadTime) }) { read(library, query) }
    }

    /**
     * Reads [query]; a failed read keeps this query's last results, minus packs installed since, but never shows
     * another query's.
     */
    suspend fun read(
        library: StickerLibrary,
        query: String,
    ) {
        val failure =
            attemptSticker {
                packs = library.discover(query) { capped = it }
                search = query
            }
        failed = failure != null
        if (failure != null) {
            // A pack installed since the last good read moves to the installed list instead of staying discoverable.
            packs = if (search != query) emptyList() else packs.filterNot { library.isInstalled(it.coordinate) }
        }
    }
}

/** The browser's top bar with its add-by-link toggle and relay refresh. */
@Suppress("FunctionNaming")
@Composable
private fun StickerBrowserTopBar(
    linkOpen: Boolean,
    onLinkOpenChange: (Boolean) -> Unit,
    refreshEnabled: Boolean,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit,
) {
    WhiteNoiseSheetHeader(stringResource(R.string.sticker_packs_title), onBack = onBack, onClose = onClose) {
        IconToggleButton(
            checked = linkOpen,
            onCheckedChange = onLinkOpenChange,
            modifier = Modifier.testTag("sticker.link.toggle"),
        ) {
            Icon(painterResource(R.drawable.ic_link), stringResource(R.string.sticker_packs_add_by_link))
        }
        IconButton(onClick = onRefresh, enabled = refreshEnabled) {
            Icon(painterResource(R.drawable.ic_refresh), stringResource(R.string.refresh))
        }
    }
}

/** Lists White Noise's own packs and packs to discover, with search and an optional add-by-link field. */
@Suppress("FunctionNaming")
@Composable
internal fun StickerBrowserPage(
    library: StickerLibrary,
    onFailure: StickerFailureReporter,
    onOpen: (StickerPackFfi) -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit,
    clock: TimeSource = TimeSource.Monotonic,
) {
    var linkOpen by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var syncing by remember { mutableStateOf(true) }
    var syncFailed by remember { mutableStateOf(false) }
    var refreshRequests by remember { mutableIntStateOf(0) }
    // Advances when a relay sync settles and when a failed read is retried; each advance re-reads the store.
    var discoveryReads by remember { mutableIntStateOf(0) }
    val discovery = remember(clock) { DiscoveryResults(clock) }
    val whiteNoise = rememberWhiteNoisePacks(library, refreshRequests)
    val discoverable = remember(discovery.packs, whiteNoise) { filterDiscoverablePacks(discovery.packs, whiteNoise) }
    LaunchedEffect(refreshRequests) {
        syncing = true
        syncFailed = attemptSticker { library.sync(force = refreshRequests > 0) } != null
        syncing = false
        discoveryReads++
    }
    LaunchedEffect(search, library.installed, discoveryReads) {
        discovery.readAfterPause(library, search)
    }
    StickerBrowserTopBar(
        linkOpen = linkOpen,
        onLinkOpenChange = { linkOpen = it },
        refreshEnabled = !syncing,
        onRefresh = { refreshRequests++ },
        onBack = onBack,
        onClose = onClose,
    )
    WhiteNoiseLazyColumn(
        contentPadding =
            PaddingValues(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = WhiteNoiseSpacing.Related),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        modifier = Modifier.fillMaxWidth().testTag("sticker.browser"),
    ) {
        stickerLinkSection(linkOpen, library, onFailure, onDismiss = { linkOpen = false }, onOpen = onOpen)
        whiteNoiseSection(whiteNoise, onOpen)
        installedPacksSection(library.installed, onOpen)
        item { StickerSectionTitle(stringResource(R.string.sticker_packs_discover)) }
        item { StickerSearchField(search) { search = it } }
        discoveryResults(
            state =
                StickerPresentation.discoveryState(
                    syncing,
                    discoverable.size,
                    search,
                    syncFailed,
                    discovery.failed,
                    discovery.answersBlankQuery,
                ),
            packs = discoverable,
            onOpen = onOpen,
            onRetry = { refreshRequests++ },
            onReload = { discoveryReads++ },
        )
        item { StickerDisclosure(stringResource(R.string.sticker_packs_public_footer)) }
    }
}

/** Shows the paste-a-link input when [open] is true. */
private fun LazyListScope.stickerLinkSection(
    open: Boolean,
    library: StickerLibrary,
    onFailure: StickerFailureReporter,
    onDismiss: () -> Unit,
    onOpen: (StickerPackFfi) -> Unit,
) {
    if (!open) return
    item {
        StickerLinkField(library, onFailure) { pack ->
            onDismiss()
            onOpen(pack)
        }
    }
}

/** Shows the packs the account already installed. */
private fun LazyListScope.installedPacksSection(
    installed: List<StickerPackFfi>,
    onOpen: (StickerPackFfi) -> Unit,
) {
    if (installed.isEmpty()) return
    item { StickerSectionTitle(stringResource(R.string.sticker_packs_installed)) }
    items(installed, key = { "installed:${it.coordinate}" }) { pack -> PackRow(pack) { onOpen(pack) } }
}

/** Opens the pack behind a pasted link or address. */
@Suppress("FunctionNaming")
@Composable
private fun StickerLinkField(
    library: StickerLibrary,
    onFailure: StickerFailureReporter,
    onOpened: (StickerPackFfi) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var link by rememberSaveable { mutableStateOf("") }
    var opening by remember { mutableStateOf(false) }
    val onOpen: () -> Unit = {
        StickerPresentation.lookupInput(link)?.takeUnless { opening }?.let { input ->
            opening = true
            scope.launch {
                attemptSticker { onOpened(library.lookUp(input)) }
                    ?.let { onFailure(R.string.sticker_pack_open_failed, "STICKER_PACK_OPEN", it) }
                opening = false
            }
        }
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        WhiteNoiseCompactSearchField(
            value = link,
            onValueChange = { link = it },
            placeholder = stringResource(R.string.sticker_pack_link),
            keyboardOptions = ExactTextKeyboard.copy(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { onOpen() }),
            leadingIcon = { Icon(painterResource(R.drawable.ic_link), contentDescription = null) },
            containerColor = Color.Transparent,
            outlined = true,
            modifier = Modifier.weight(1f).focusRequester(focus).testTag("sticker.link"),
        )
        WhiteNoiseButton(
            onClick = onOpen,
            enabled = StickerPresentation.lookupInput(link) != null,
            loading = opening,
            loadingLabel = stringResource(R.string.sticker_pack_opening),
        ) { Text(stringResource(R.string.sticker_pack_open_link)) }
    }
}

/** Filters discovered packs by name. */
@Suppress("FunctionNaming")
@Composable
private fun StickerSearchField(
    search: String,
    onSearchChange: (String) -> Unit,
) {
    WhiteNoiseCompactSearchField(
        value = search,
        onValueChange = onSearchChange,
        placeholder = stringResource(R.string.sticker_packs_search),
        containerColor = Color.Transparent,
        outlined = true,
        modifier = Modifier.fillMaxWidth().testTag("sticker.search"),
    )
}

/**
 * Adds the discovered packs, or a loading, empty or unreachable-with-retry state, to the list. [onRetry] syncs the
 * relays again; [onReload] re-reads the local store after a failed read, without waiting on the relays.
 */
private fun LazyListScope.discoveryResults(
    state: DiscoveryState,
    packs: List<StickerPackFfi>,
    onOpen: (StickerPackFfi) -> Unit,
    onRetry: () -> Unit,
    onReload: () -> Unit,
) {
    when (state) {
        DiscoveryState.Packs ->
            items(packs, key = { "discover:${it.coordinate}" }) { pack -> PackRow(pack) { onOpen(pack) } }
        DiscoveryState.Loading -> item { StickerProgress() }
        DiscoveryState.NoneOnRelays -> item { StickerDisclosure(stringResource(R.string.sticker_packs_none_on_relays)) }
        DiscoveryState.NoMatches -> item { StickerDisclosure(stringResource(R.string.sticker_packs_no_matches)) }
        DiscoveryState.Unreachable -> item { DiscoveryRetry(R.string.sticker_packs_unreachable, onRetry) }
        DiscoveryState.LoadFailed -> item { DiscoveryRetry(R.string.sticker_packs_load_failed, onReload) }
    }
}

/** Why Discover is empty, with a retry. */
@Suppress("FunctionNaming")
@Composable
private fun DiscoveryRetry(
    @StringRes message: Int,
    onRetry: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        StickerDisclosure(stringResource(message))
        WhiteNoiseOutlinedButton(onClick = onRetry) { Text(stringResource(R.string.sticker_packs_try_again)) }
    }
}

/** One discovered pack with its title and sticker count; opens the pack. */
@Suppress("FunctionNaming")
@Composable
internal fun PackRow(
    pack: StickerPackFfi,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(StickerTileShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = WhiteNoiseSpacing.Related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stickerPackTitle(pack),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                pluralStringResource(R.plurals.sticker_pack_count, pack.stickers.size, pack.stickers.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Shows one pack: its stickers to send, its author, and controls to share or add it. [launchChange] runs an add or
 * remove beyond this page, so leaving it doesn't cancel the change.
 */
@Suppress("FunctionNaming")
@Composable
internal fun StickerPackDetailPage(
    pack: StickerPackFfi,
    library: StickerLibrary,
    cache: StickerAssetCache<ImageBitmap>,
    authorName: String,
    onOpenAuthor: () -> Unit,
    onSend: (StickerFfi) -> Unit,
    launchChange: (suspend () -> Unit) -> Unit,
    onFailure: StickerFailureReporter,
    onBack: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // A tap waits for MDK's link, so further taps meanwhile must not open a second share sheet.
    var sharing by remember(pack.coordinate) { mutableStateOf(false) }
    WhiteNoiseSheetHeader(stickerPackTitle(pack), onBack = onBack, onClose = onClose, titleMaxLines = 2) {
        IconButton(
            enabled = !sharing,
            onClick = {
                if (!sharing) {
                    sharing = true
                    scope.launch {
                        try {
                            // MDK's link names the relays the pack was found on; the local link is the fallback.
                            val shared = runCatchingCancellable { library.shareLink(pack) }.getOrNull()
                            context.startActivity(stickerPackShareIntent(shared ?: stickerPackShareLink(pack)))
                        } finally {
                            sharing = false
                        }
                    }
                }
            },
            modifier = Modifier.testTag("sticker.pack.share"),
        ) {
            Icon(painterResource(R.drawable.ic_share), stringResource(R.string.share))
        }
        StickerPackToggle(pack, library, launchChange, onFailure)
    }
    StickerGrid(
        stickers = pack.stickers,
        cache = cache,
        onPick = onSend,
        header = {
            fullWidth {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(R.string.sticker_pack_by, authorName),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier =
                            Modifier
                                .clickable(role = Role.Button, onClick = onOpenAuthor)
                                .heightIn(min = 32.dp)
                                .wrapContentHeight()
                                .testTag("sticker.pack.author"),
                    )
                    StickerPresentation.description(pack)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    StickerDisclosure(stringResource(R.string.sticker_pack_tap_to_send))
                }
            }
            // Shown above the stickers here, since opening a pack loads them all.
            serverDisclosure()
        },
    )
}

/** Adds or removes [pack] from the account's packs through [launchChange], showing progress until it is done. */
@Suppress("FunctionNaming")
@Composable
private fun StickerPackToggle(
    pack: StickerPackFfi,
    library: StickerLibrary,
    launchChange: (suspend () -> Unit) -> Unit,
    onFailure: StickerFailureReporter,
) {
    val working = library.changes.isChanging(pack.coordinate)
    val installed = library.isInstalled(pack.coordinate)
    TextButton(
        enabled = !working,
        onClick = {
            launchChange {
                library.changes.changeOnce(pack.coordinate) {
                    attemptSticker { if (installed) library.uninstall(pack) else library.install(pack) }?.let {
                        onFailure(
                            if (installed) R.string.sticker_pack_remove_failed else R.string.sticker_pack_add_failed,
                            if (installed) "STICKER_PACK_REMOVE" else "STICKER_PACK_ADD",
                            it,
                        )
                    }
                }
            }
        },
        modifier = Modifier.testTag("sticker.pack.toggle"),
    ) {
        if (working) {
            CircularProgressIndicator(
                Modifier.size(WhiteNoiseSizes.ProgressInline),
                strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
            )
        } else {
            Text(stringResource(if (installed) R.string.remove else R.string.sticker_pack_add))
        }
    }
}

/**
 * Shares a pack's Sonar viewer [link]: it opens in a browser for people without the app, and MDK reads it back,
 * relay hints included, when pasted into "Add by link". The system sheet offers Copy as well.
 */
private fun stickerPackShareIntent(link: String): Intent =
    Intent.createChooser(
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, link)
        },
        null,
    )

/** A link to [pack] that opens on the web and that MDK reads back when pasted into "Add by link". */
internal fun stickerPackShareLink(pack: StickerPackFfi): String = sonarStickerLink(pack.coordinate)
