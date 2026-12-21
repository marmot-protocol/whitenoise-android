@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.core.GlobalAttachmentItem
import dev.ipf.whitenoise.android.core.GlobalAttachmentPresentation
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.globalAttachmentPresentation
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.voicePlaybackSource
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentDispatchGuard
import dev.ipf.whitenoise.android.ui.conversation.media.AttachmentOpener
import dev.ipf.whitenoise.android.ui.conversation.media.FullScreenMediaViewer
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerGallery
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.conversation.media.acquireMediaFileForExternalOpen
import dev.ipf.whitenoise.android.ui.conversation.media.captureAttachmentRemovalFence
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVoiceAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.releaseHandoffIfUndispatched
import dev.ipf.whitenoise.android.ui.conversation.media.rememberInstallWarningAttachmentOpener
import dev.ipf.whitenoise.android.ui.conversation.media.voicePlaybackKey
import dev.ipf.whitenoise.android.ui.medialibrary.AccountAttachmentPager
import dev.ipf.whitenoise.android.ui.medialibrary.downloadLibraryFile
import dev.ipf.whitenoise.android.ui.medialibrary.presentLibraryFileOpenOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The viewer gallery for a tap on [tapped]: every listed photo and video with a reference, in result order
 * and across chats, except items of chats [knowsChat] rejects. Null when the tapped item is not among them.
 */
internal fun libraryViewerGallery(
    items: List<GlobalAttachmentItem>,
    tapped: GlobalAttachmentItem,
    knowsChat: (String) -> Boolean,
    page: (GlobalAttachmentItem) -> MediaViewerPage,
): MediaViewerGallery? {
    val visual =
        items.filter {
            it.reference != null &&
                globalAttachmentPresentation(it.mediaType) == GlobalAttachmentPresentation.VISUAL &&
                knowsChat(it.groupIdHex)
        }
    val start = visual.indexOfFirst { it.slotKey() == tapped.slotKey() }
    return if (start >= 0) MediaViewerGallery(visual.map(page), start) else null
}

/** The open viewer's pages whose item the library still lists, in their original order. */
internal fun libraryViewerLivePages(
    pages: List<MediaViewerPage>,
    items: List<GlobalAttachmentItem>,
): List<MediaViewerPage> {
    val listed = items.mapTo(HashSet()) { it.slotKey() }
    return pages.filter { "${it.groupIdHex}/${it.messageIdHex}/${it.attachmentIndex}" in listed }
}

/** An item's identity across the account: its chat, message and slot. */
private fun GlobalAttachmentItem.slotKey(): String = "$groupIdHex/$messageIdHex/$attachmentIndex"

/**
 * One open full-screen viewer: every listed photo and video the library can open, across chats, and where
 * to start. [controller] is the tapped item's chat, which owns the viewer's actions.
 */
internal class GlobalAttachmentViewerRequest(
    val controller: ConversationController,
    val pages: List<MediaViewerPage>,
    val startIndex: Int,
)

/**
 * Opens library items through the conversation pipelines a chat already uses (#2000). Each chat gets one
 * non-started conversation controller, created on first use and released with the library session, so a
 * tap downloads only the item it names: photos and videos open the viewer over the listed visual items of
 * every chat, files download on the first tap and open on the next, and audio plays through the shared player.
 */
internal class GlobalAttachmentOpener(
    private val appState: WhiteNoiseAppState,
    private val account: String,
    private val context: Context,
    private val scope: CoroutineScope,
    private val openFile: AttachmentOpener,
    private val titleCopy: GroupTitleCopy,
) : AutoCloseable {
    var viewer by mutableStateOf<GlobalAttachmentViewerRequest?>(null)
        private set

    /** Chats the library can name; an item from a chat missing here falls back to opening its message. */
    var chats: List<ChatListItem> = emptyList()

    /** The current results, in display order, so the viewer pages through what the user is looking at. */
    var items: List<GlobalAttachmentItem> = emptyList()

    /** Opens the item's message instead, when no controller can own the item. */
    var onViewInChat: (GlobalAttachmentItem) -> Unit = {}

    /**
     * Set by callers that open only copies already on the device: a file whose copy is gone by the time it opens is
     * reported here instead of being downloaded. Null keeps the library's download-on-first-tap.
     */
    var onMissingFile: ((GlobalAttachmentItem) -> Unit)? = null

    private val controllers = mutableMapOf<String, ConversationController>()
    private var loadingKeys by mutableStateOf(emptySet<String>())
    private var closed = false

    /** True while [item] is actively downloading or materializing after a tap. */
    fun isLoading(item: GlobalAttachmentItem): Boolean = globalAttachmentLoadingKey(item) in loadingKeys

    /** Returns true for a media open and false when the tap is handed to the source message action. */
    fun open(item: GlobalAttachmentItem): Boolean {
        val reference = item.reference
        val controller = controllerFor(item.groupIdHex)
        if (reference == null || controller == null) {
            onViewInChat(item)
            return false
        }
        when (globalAttachmentPresentation(item.mediaType)) {
            GlobalAttachmentPresentation.VISUAL -> showViewer(item, controller)
            GlobalAttachmentPresentation.FILE -> launchItemAction(item) { openDocument(item, controller) }
            GlobalAttachmentPresentation.AUDIO -> launchItemAction(item) { playAudio(item, controller) }
        }
        return true
    }

    private fun launchItemAction(
        item: GlobalAttachmentItem,
        action: suspend () -> Unit,
    ) {
        val key = globalAttachmentLoadingKey(item)
        if (key in loadingKeys) return
        loadingKeys = loadingKeys + key
        scope.launch {
            try {
                action()
            } finally {
                loadingKeys = loadingKeys - key
            }
        }
    }

    /** Closes the viewer without releasing the chat's controller, which later taps reuse. */
    fun dismissViewer() {
        viewer = null
    }

    /**
     * Pages through the listed photos and videos in result order, across chats, starting at the tapped one.
     * Items from a chat the library cannot name are left out, since no controller can read them.
     */
    private fun showViewer(
        item: GlobalAttachmentItem,
        controller: ConversationController,
    ) {
        val gallery = libraryViewerGallery(items, item, ::knowsChat) { it.toViewerPage(appState) }
        if (gallery != null) viewer = GlobalAttachmentViewerRequest(controller, gallery.pages, gallery.startIndex)
    }

    /** The page's own chat controller, or the tapped chat's once the opener has closed. */
    fun pageController(
        page: MediaViewerPage,
        fallback: ConversationController,
    ): ConversationController = page.groupIdHex?.let(::controllerFor) ?: fallback

    /** True when the chat list names the chat, so a controller can be created for it. */
    private fun knowsChat(groupIdHex: String): Boolean =
        controllers.containsKey(groupIdHex) || chats.any { it.group.groupIdHex.equals(groupIdHex, ignoreCase = true) }

    /** A file not on the device yet is downloaded by the first tap and opened by the next, as in a chat. */
    @Suppress("ReturnCount") // A missing reference, a first-tap download and a failed open each end the tap.
    private suspend fun openDocument(
        item: GlobalAttachmentItem,
        controller: ConversationController,
    ) {
        val reference = item.reference ?: return
        val message = item.messageIdHex
        val index = item.attachmentIndex
        val removalFence = captureAttachmentRemovalFence(message, reference.ciphertextSha256)
        if (!controller.hasCachedAttachmentAfterHydration(item.messageIdHex, item.attachmentIndex)) {
            val missing = onMissingFile
            if (missing != null) {
                missing(item)
            } else {
                downloadLibraryFile(context, controller, message, index, reference)
            }
            return
        }
        val file =
            runCatchingCancellable {
                acquireMediaFileForExternalOpen(
                    context = context,
                    controller = controller,
                    messageIdHex = message,
                    attachmentIndex = index,
                    reference = reference,
                    mine = item.isOwnedBy(appState),
                    removalFence = removalFence,
                )
            }.getOrElse { error ->
                appState.presentFailure(R.string.media_couldnt_open, "GLOBAL_LIBRARY_FILE_OPEN", error)
                return
            }
        try {
            // A closed opener or expired disappearing message must never reach another app.
            if (closed || !removalFence.isCurrent()) return
            // Rechecked at dispatch: confirmation or an install warning can stay open while the source expires.
            val guard = AttachmentDispatchGuard(canDispatch = { !closed }, removalFence = removalFence)
            val outcome =
                runCatchingCancellable { openFile(file, reference.mediaType, reference.fileName, null, guard) }
                    .getOrElse { error ->
                        appState.presentFailure(R.string.media_couldnt_open, "GLOBAL_LIBRARY_FILE_OPEN", error)
                        return
                    }
            if (!closed && removalFence.isCurrent()) appState.presentLibraryFileOpenOutcome(outcome)
        } finally {
            file.releaseHandoffIfUndispatched()
        }
    }

    /** Downloads the clip if needed, then plays it through the app's one voice player. */
    @Suppress("ReturnCount") // Each suspension can lose the reference, the clip, the opener or the chat's owner.
    private suspend fun playAudio(
        item: GlobalAttachmentItem,
        controller: ConversationController,
    ) {
        val reference = item.reference ?: return
        val file =
            runCatchingCancellable {
                val mine = item.isOwnedBy(appState)
                val index = item.attachmentIndex
                materializeVoiceAttachment(context, controller, item.messageIdHex, index, reference, mine)
            }.getOrElse { error ->
                appState.presentFailure(R.string.shared_media_voice_failed, "GLOBAL_LIBRARY_VOICE_LOAD", error)
                return
            }
        if (closed) {
            EphemeralPlaybackStore.retireIfTracked(file)
            return
        }
        val source =
            controller.voicePlaybackSource(appState, item.messageIdHex, titleCopy)
                ?: run {
                    EphemeralPlaybackStore.retireIfTracked(file)
                    return
                }
        val key = voicePlaybackKey(item.messageIdHex, item.attachmentIndex, reference.sourceEpoch)
        VoicePlaybackController.play(key, file, source = source)
    }

    /** The chat's controller, created once per chat while the active account is still the library's. */
    private fun controllerFor(groupIdHex: String): ConversationController? {
        if (closed || appState.activeAccountRef != account) return null
        return controllers[groupIdHex] ?: chats
            .firstOrNull { it.group.groupIdHex.equals(groupIdHex, ignoreCase = true) }
            ?.let { ConversationController(appState = appState, initialGroup = it.group, accountRefOverride = account) }
            ?.also { controllers[groupIdHex] = it }
    }

    /** Releases every per-chat controller; a closed opener ignores later taps and late results. */
    override fun close() {
        closed = true
        viewer = null
        controllers.values.forEach { it.onCleared() }
        controllers.clear()
    }
}

private fun globalAttachmentLoadingKey(item: GlobalAttachmentItem): String =
    buildString {
        append(item.groupIdHex)
        append('|')
        append(item.messageIdHex)
        append('|')
        append(item.attachmentIndex)
    }

/** True for the active account's own attachment. */
private fun GlobalAttachmentItem.isOwnedBy(appState: WhiteNoiseAppState): Boolean {
    val own = appState.activeAccount?.accountIdHex
    return sender.equals(own, ignoreCase = true)
}

/** The viewer's page for a listed visual item. */
private fun GlobalAttachmentItem.toViewerPage(appState: WhiteNoiseAppState): MediaViewerPage =
    MediaViewerPage(
        messageIdHex = messageIdHex,
        attachmentIndex = attachmentIndex,
        reference = checkNotNull(reference),
        mine = isOwnedBy(appState),
        sender = sender,
        recordedAt = timelineAt,
        groupIdHex = groupIdHex,
    )

/** One opener per account and runtime, closed when the library leaves composition. */
@Composable
internal fun rememberGlobalAttachmentOpener(
    appState: WhiteNoiseAppState,
    account: String?,
    chats: List<ChatListItem>,
    items: List<GlobalAttachmentItem>,
    onViewInChat: (GlobalAttachmentItem) -> Unit,
): GlobalAttachmentOpener? {
    val active = account?.takeIf { it == appState.activeAccountRef } ?: return null
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val openFile = rememberInstallWarningAttachmentOpener()
    val titleCopy = rememberGroupTitleCopy()
    val currentViewInChat by rememberUpdatedState(onViewInChat)
    val opener =
        remember(active, appState.runtimeGeneration) {
            GlobalAttachmentOpener(appState, active, context, scope, openFile, titleCopy)
        }
    opener.chats = chats
    opener.items = items
    opener.onViewInChat = { currentViewInChat(it) }
    DisposableEffect(opener) { onDispose { opener.close() } }
    return opener
}

/** The current viewer listing and the browser's shared pagination action, when it has one. */
internal class LibraryViewerContent(
    val items: List<GlobalAttachmentItem>,
    val loading: Boolean,
    val pager: AccountAttachmentPager? = null,
    val loadMore: () -> Unit = {},
) {
    /** Reads within the browser's sparse-page limit until the newest-first listing passes the source time. */
    fun canReadSource(recordedAt: ULong): Boolean {
        val state = pager?.state ?: return false
        val oldestTime = items.lastOrNull()?.timelineAt ?: ULong.MAX_VALUE
        val canPage = state.hasMore && state.failure == null && state.emptyBatches < LIBRARY_AUTO_EMPTY_BATCHES
        return canPage && oldestTime >= recordedAt
    }
}

/**
 * Presents the photos and videos still listed by the library. While a reread or a source tap is pending,
 * keep the last pages so a temporarily incomplete library does not close the viewer.
 */
@Composable
internal fun GlobalAttachmentViewerHost(
    opener: GlobalAttachmentOpener,
    appState: WhiteNoiseAppState,
    content: LibraryViewerContent,
    navigation: LibraryViewerNavigation?,
) {
    val request = opener.viewer ?: return
    val sourceTap = remember(request) { mutableStateOf<LibraryViewerSourceTap?>(null) }
    var dismissing by remember(request) { mutableStateOf(false) }
    val sourceAction =
        navigation?.let { opener.rememberLibraryViewerSourceAction(request, appState, content, sourceTap, it) }
    // A plain holder, since revalidating the pages never has to schedule another composition.
    val retained = remember(request) { arrayOf(request.pages) }
    val pages =
        if (content.loading || sourceTap.value != null || dismissing) {
            retained[0]
        } else {
            libraryViewerLivePages(request.pages, content.items).also { retained[0] = it }
        }
    if (pages.isEmpty()) {
        LaunchedEffect(request) {
            if (opener.viewer === request) {
                appState.present(R.string.toast_original_message_unavailable)
                opener.dismissViewer()
            }
        }
        return
    }
    FullScreenMediaViewer(
        controller = request.controller,
        appState = appState,
        pages = pages,
        startIndex = request.startIndex.coerceAtMost(pages.lastIndex),
        onDismiss = opener::dismissViewer,
        onDismissStarted = {
            dismissing = true
            sourceTap.value = null
        },
        onGoToMessage = sourceAction,
        pageController = { page -> opener.pageController(page, request.controller) },
    )
}

/** Opens a source only while its search presentation owns navigation. */
internal class LibraryViewerNavigation(
    val currentOwner: () -> SearchNavigationOwner?,
    val open: (GlobalSearchSelectedResult) -> Unit,
)

private data class LibraryViewerSourceTap(
    val result: GlobalSearchSelectedResult,
    val owner: SearchNavigationOwner,
    val recordedAt: ULong,
)

private fun List<GlobalAttachmentItem>.lists(result: GlobalSearchSelectedResult): Boolean =
    any { result.matches(it.groupIdHex, it.messageIdHex, it.attachmentIndex) }

private fun GlobalAttachmentOpener.dispatchLibraryViewerSource(
    request: GlobalAttachmentViewerRequest,
    appState: WhiteNoiseAppState,
    tap: LibraryViewerSourceTap,
    listed: Boolean,
    navigation: LibraryViewerNavigation,
) {
    if (viewer !== request || navigation.currentOwner() != tap.owner) return
    if (listed) {
        dismissViewer()
        navigation.open(tap.result)
    } else {
        appState.present(R.string.toast_original_message_unavailable)
    }
}

/** Retains a tap against the visible viewer until a refreshing library can verify that exact slot. */
@Composable
private fun GlobalAttachmentOpener.rememberLibraryViewerSourceAction(
    request: GlobalAttachmentViewerRequest,
    appState: WhiteNoiseAppState,
    content: LibraryViewerContent,
    sourceTap: MutableState<LibraryViewerSourceTap?>,
    navigation: LibraryViewerNavigation,
): (MediaViewerPage) -> Unit {
    val pending = sourceTap.value
    if (pending != null) {
        val listed = content.items.lists(pending.result)
        val canReadMore = content.canReadSource(pending.recordedAt)
        LaunchedEffect(pending, content.loading, listed, content.pager?.state?.batches, canReadMore) {
            if (sourceTap.value !== pending) return@LaunchedEffect
            when {
                viewer !== request || navigation.currentOwner() != pending.owner -> sourceTap.value = null
                listed || (!content.loading && !canReadMore) -> {
                    sourceTap.value = null
                    dispatchLibraryViewerSource(request, appState, pending, listed, navigation)
                }
                !content.loading -> content.loadMore()
            }
        }
    }
    return { page ->
        navigation.currentOwner()?.let { owner ->
            val result =
                GlobalSearchSelectedResult(
                    page.groupIdHex ?: request.controller.group.groupIdHex,
                    page.messageIdHex,
                    page.attachmentIndex,
                )
            val tap = LibraryViewerSourceTap(result, owner, page.recordedAt)
            val listed = content.items.lists(result)
            sourceTap.value = tap.takeIf { content.loading && !listed }
            if (sourceTap.value == null) dispatchLibraryViewerSource(request, appState, tap, listed, navigation)
        }
    }
}
