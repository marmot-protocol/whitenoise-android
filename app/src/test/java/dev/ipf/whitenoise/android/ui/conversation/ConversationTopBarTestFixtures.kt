package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Builds an app state with [accountRef] active and signed in locally, backed by an empty draft store. */
internal fun topBarTestAppState(
    context: Context,
    accountRef: String,
    accountId: String,
): WhiteNoiseAppState =
    WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(NoOpDraftPersistence),
        accountIdHexResolver = { accountId },
        accounts =
            listOf(
                AccountSummaryFfi(
                    label = accountRef,
                    accountIdHex = accountId,
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                ),
            ),
        activeAccountRef = accountRef,
    )

/** Builds the "Benchmark group" record [groupId], member and joined, with [adminId] as its only admin. */
internal fun topBarTestGroup(
    groupId: String,
    adminId: String,
): AppGroupRecordFfi = conversationTestGroup(groupId = groupId, name = "Benchmark group", adminId = adminId)

/** The production top bar with inert search, selection and navigation, opening details through [onOpenDetails]. */
@Composable
@Suppress("LongParameterList")
internal fun TopBarUnderTest(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    openDetailsDescription: String,
    compactHeight: Boolean = false,
    frozen: Boolean = false,
    selectionMode: Boolean = false,
    openedAsDmHint: Boolean = false,
    onOpenDetails: () -> Unit = {},
    actions: @Composable RowScope.(capacity: Int) -> Unit = {},
) {
    ConversationTopBar(
        selectionMode = selectionMode,
        selectedCount = if (selectionMode) 1 else 0,
        onCloseSelection = {},
        searchOpen = false,
        searchQuery = "",
        onSearchQueryChange = {},
        onClearSearch = {},
        onCloseSearch = {},
        onSearchAction = {},
        searchFocusRequester = remember { FocusRequester() },
        appState = appState,
        controller = controller,
        groupTitleCopy = GroupTitleCopy.Default,
        openedAsDmHint = openedAsDmHint,
        freezeRoutePresentation = frozen,
        openDetailsDescription = openDetailsDescription,
        onOpenDetails = onOpenDetails,
        onBack = {},
        compactHeight = compactHeight,
        performanceSelectorsEnabled = true,
        actions = actions,
    )
}
