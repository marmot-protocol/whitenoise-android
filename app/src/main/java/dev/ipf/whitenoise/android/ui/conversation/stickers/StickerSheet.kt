package dev.ipf.whitenoise.android.ui.conversation.stickers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.openingProfile
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.resolveNpubForDisplay
import dev.ipf.whitenoise.android.state.rethrowIfCancellation
import dev.ipf.whitenoise.android.state.stickerFailureDetail
import dev.ipf.whitenoise.android.ui.common.SectionHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.launch

private const val SHEET_HEIGHT_SHARE = 0.88f

/** Shows a failed sticker or pack operation: its title, its diagnostic code and the cause. */
internal typealias StickerFailureReporter = (title: Int, code: String, throwable: Throwable) -> Unit

private sealed interface StickerSheetPage {
    data object Picker : StickerSheetPage

    data object Browser : StickerSheetPage

    data class Detail(
        val pack: StickerPackFfi,
    ) : StickerSheetPage
}

/** Sticker picker with the pack browser and pack detail as pages of the same sheet. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming", "LongMethod")
@Composable
// Picker, pack browser, and detail share this sheet navigation and terminal-exit owner.
internal fun StickerSheet(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    onSend: (StickerFfi) -> Unit,
    onDismiss: () -> Unit,
) {
    var page by remember { mutableStateOf<StickerSheetPage>(StickerSheetPage.Picker) }
    val back = { page = if (page is StickerSheetPage.Detail) StickerSheetPage.Browser else StickerSheetPage.Picker }
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val maxHeight = with(LocalDensity.current) { (windowHeight * SHEET_HEIGHT_SHARE).toDp() }
    val library = controller.stickerLibrary
    val cache = controller.stickerAssets
    val reportFailure = stickerFailureReporter(appState, controller.conversationAccountRef)
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal =
        rememberSheetTerminalMotion(sheet, Triple(controller, appState.activeAccountRef, appState.runtimeGeneration))
    val close = { terminal.close(onDismiss) }
    // Closing refuses further input, so a second tap never sends a second sticker.
    val send: (StickerFfi) -> Unit = { sticker ->
        if (terminal.acceptsInput) {
            onSend(sticker)
            close()
        }
    }
    WhiteNoiseModalBottomSheet(
        onDismissRequest = close,
        sheetState = sheet,
        interactionEnabled = terminal.acceptsInput,
    ) {
        // Declared inside the sheet because Back goes to the sheet's own window.
        BackHandler(enabled = page != StickerSheetPage.Picker && terminal.acceptsInput, onBack = back)
        Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).testTag("sticker.sheet")) {
            when (val current = page) {
                StickerSheetPage.Picker ->
                    StickerPickerPage(
                        library = library,
                        cache = cache,
                        onBrowse = { page = StickerSheetPage.Browser },
                        onSend = send,
                        onClose = close,
                    )
                StickerSheetPage.Browser ->
                    StickerBrowserPage(
                        library = library,
                        onFailure = reportFailure,
                        onOpen = { if (terminal.opensPackFrom(page)) page = StickerSheetPage.Detail(it) },
                        onBack = back,
                        onClose = close,
                    )
                is StickerSheetPage.Detail ->
                    StickerPackDetailPage(
                        pack = current.pack,
                        library = library,
                        cache = cache,
                        authorName = appState.networkDisplayName(current.pack.authorPubkeyHex),
                        onOpenAuthor = packAuthorOpener(controller, current, terminal, onDismiss) { page === current },
                        onSend = send,
                        launchChange = appState::launchMutation,
                        onFailure = reportFailure,
                        onBack = back,
                        onClose = close,
                    )
            }
        }
    }
}

/** Whether a pack may still open. The lookup of a pasted link can end after Back or Close, before [page] is gone. */
private fun dev.ipf.whitenoise.android.ui.common.SheetTerminalMotion.opensPackFrom(page: StickerSheetPage): Boolean =
    acceptsPendingResult && page == StickerSheetPage.Browser

/**
 * Reports sticker failures for [account]. A pack change can outlive its sheet, so one that fails after the
 * account signed out is not reported.
 */
private fun stickerFailureReporter(
    appState: WhiteNoiseAppState,
    account: String?,
): StickerFailureReporter =
    { title, code, throwable ->
        if (account == null || appState.accounts.any { it.label == account && !it.signedOut }) {
            appState.presentFailure(title, code, throwable, stickerFailureDetail(throwable))
        }
    }

/**
 * Opens the author of the pack on [detail]. A lookup still running ends with that page. [onPage] says at once
 * whether Back has left it, before the page itself is gone.
 */
@Composable
private fun packAuthorOpener(
    controller: ConversationController,
    detail: StickerSheetPage.Detail,
    terminal: dev.ipf.whitenoise.android.ui.common.SheetTerminalMotion,
    onDismiss: () -> Unit,
    onPage: () -> Boolean,
): () -> Unit {
    val scope = rememberCoroutineScope()
    return { openStickerPackAuthor(controller, detail.pack.authorPubkeyHex, scope, terminal, onDismiss, onPage) }
}

/** Opens the sticker pack author's profile, resolving an uncached npub off-main before dismissing the sheet. */
private fun openStickerPackAuthor(
    controller: ConversationController,
    authorHex: String,
    scope: kotlinx.coroutines.CoroutineScope,
    terminal: dev.ipf.whitenoise.android.ui.common.SheetTerminalMotion,
    onDismiss: () -> Unit,
    onPage: () -> Boolean,
) {
    val appState = controller.appState
    val cached = appState.npubForDisplay(authorHex)
    if (cached.isNotBlank()) {
        terminal.close(cached) {
            onDismiss()
            controller.openingProfile { appState.presentProfile(it) }
        }
        return
    }
    scope.launch {
        val npub = appState.resolveNpubForDisplay(authorHex)
        if (npub.isNotBlank() && terminal.acceptsPendingResult && onPage()) {
            terminal.close(npub) {
                onDismiss()
                controller.openingProfile { appState.presentProfile(it) }
            }
        }
    }
}

/** The pack's display title, or a generic label when it has none. */
@Composable
internal fun stickerPackTitle(pack: StickerPackFfi): String {
    val fallback = stringResource(R.string.sticker_pack)
    return StickerPresentation.title(pack) ?: fallback
}

/** A heading inside a sticker page. */
@Suppress("FunctionNaming")
@Composable
internal fun StickerSectionTitle(text: String) {
    SectionHeader(text, contentPadding = PaddingValues(top = WhiteNoiseSpacing.Related))
}

/** Secondary explanatory text inside a sticker page. */
@Suppress("FunctionNaming")
@Composable
internal fun StickerDisclosure(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A centered spinner while sticker data loads. */
@Suppress("FunctionNaming")
@Composable
internal fun StickerProgress() {
    Box(Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.Section), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
    }
}

/** Sticker packs couldn't be read; [onRetry] tries again. */
@Suppress("FunctionNaming")
@Composable
internal fun StickerLoadFailed(onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.Section).testTag("sticker.load.failed"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        StickerDisclosure(stringResource(R.string.sticker_packs_load_failed))
        WhiteNoiseOutlinedButton(onClick = onRetry) { Text(stringResource(R.string.sticker_packs_try_again)) }
    }
}

/** Runs [block], returning its failure; cancellation still propagates. */
@Suppress("TooGenericExceptionCaught")
internal suspend fun attemptSticker(block: suspend () -> Unit): Throwable? =
    try {
        block()
        null
    } catch (throwable: Throwable) {
        rethrowIfCancellation(throwable)
        throwable
    }
