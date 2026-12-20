// The file names its primary composable; its row/action model stays colocated.
@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.account.StartingAccount
import dev.ipf.whitenoise.android.ui.account.StartingAccountIndicator
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectedFilter
import dev.ipf.whitenoise.android.ui.common.rememberSelectedFilterState
import dev.ipf.whitenoise.android.ui.common.selectionConfirmLabel
import dev.ipf.whitenoise.android.ui.settings.SettingsNativeViewport
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import java.util.Locale

/** Existing picker capabilities, including profile long-press. */
internal data class NewGroupRecipientActions(
    val back: () -> Unit,
    val confirm: () -> Unit,
    val scan: () -> Unit,
    val pasteRejected: () -> Unit,
    val retry: () -> Unit,
    val toggle: (RecipientSearch.Candidate) -> Unit,
    val profile: (RecipientSearch.Candidate, Rect?) -> Unit,
)

/** Search-first member selection, with a pinned action including explicit solo-group creation. */
@Composable
@Suppress("FunctionNaming", "LongMethod") // Compose naming follows the framework convention.
internal fun NewGroupRecipientContent(
    query: TextFieldState,
    people: List<NewMessagePerson>,
    selected: List<NewMessagePerson>,
    searching: Boolean,
    failed: Boolean,
    incomplete: Boolean,
    actions: NewGroupRecipientActions,
    isValidNpub: (String) -> Boolean,
    addressLookupFailed: Boolean = false,
    startingAs: StartingAccount? = null,
    listState: LazyListState = rememberLazyListState(),
    selectedFilter: MutableState<Boolean> =
        rememberSelectedFilterState(selectedCount = selected.size, query = query.text.toString()),
) {
    // Selected (N) narrows the list to the picked people; an emptied selection returns to the whole list.
    var showSelectedFilter by selectedFilter
    val showingSelected = showSelectedFilter && selected.isNotEmpty()
    val (selectedIds, browseRows) = rememberNewGroupBrowseRows(query.text.isBlank(), selected, people)
    SettingsScaffold(
        topBarActions = { StartingAccountIndicator(startingAs) },
        title = stringResource(R.string.new_group),
        onBack = actions.back,
        modifier = Modifier.imePadding().testTag("new_group.screen"),
        bottomBar = {
            GroupCreationBottomAction(
                if (selected.isEmpty()) {
                    stringResource(R.string.group_create_solo)
                } else {
                    selectionConfirmLabel(stringResource(R.string.group_continue), selected.size)
                },
                enabled = true,
                onClick = actions.confirm,
                tag = "new_group.continue",
            )
        },
    ) {
        SettingsNativeViewport { viewport ->
            WhiteNoiseLazyColumn(
                modifier = Modifier.fillMaxSize().then(viewport).testTag("new_group.list"),
                state = listState,
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                item {
                    RecipientSearchField(
                        state = query,
                        placeholder = stringResource(R.string.search_people_hint),
                        onPasteRejected = actions.pasteRejected,
                        isValidNpub = isValidNpub,
                        onScanQr = actions.scan,
                        nativeDestination = "new-group-search",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("new_group.search"),
                    )
                }
                item {
                    WhiteNoiseSelectedFilter(
                        selectedCount = selected.size,
                        showingSelected = showingSelected,
                        onShowSelected = { query.switchSelectedFilter(it) { show -> showSelectedFilter = show } },
                        tagPrefix = "new_group.filter",
                    )
                }
                item { SettingsSection(stringResource(R.string.new_message_people)) }
                if (showingSelected) {
                    newGroupPersonRows(selected, selectedIds, actions)
                    return@WhiteNoiseLazyColumn
                }
                newGroupSearchFeedback(addressLookupFailed, searching, failed, incomplete, actions.retry)
                val searchComplete = !searching && !failed && !incomplete
                if (browseRows.isEmpty() && searchComplete) {
                    item {
                        WhiteNoiseEmptyState(
                            stringResource(R.string.no_matches),
                            stringResource(
                                if (query.text.isBlank()) {
                                    R.string.recipient_search_empty_hint
                                } else {
                                    R.string.search_people_hint
                                },
                            ),
                        )
                    }
                }
                newGroupPersonRows(browseRows, selectedIds, actions)
            }
        }
    }
}

/** Memoizes selected ID lookups and pinned-selection browse ordering for [NewGroupRecipientContent]. */
@Composable
private fun rememberNewGroupBrowseRows(
    blankQuery: Boolean,
    selected: List<NewMessagePerson>,
    people: List<NewMessagePerson>,
): Pair<Set<String>, List<NewMessagePerson>> {
    val selectedIds =
        remember(selected) {
            selected.mapTo(HashSet(selected.size)) { it.candidate.accountIdHex.lowercase(Locale.ROOT) }
        }
    val browseRows =
        remember(blankQuery, selected, people, selectedIds) {
            if (blankQuery && selected.isNotEmpty()) {
                selected + people.filterNot { it.candidate.accountIdHex.lowercase(Locale.ROOT) in selectedIds }
            } else {
                people
            }
        }
    return selectedIds to browseRows
}

/** Both kinds of search failures keep the existing retry actions above the results. */
private fun LazyListScope.newGroupSearchFeedback(
    addressLookupFailed: Boolean,
    searching: Boolean,
    failed: Boolean,
    incomplete: Boolean,
    retry: () -> Unit,
) {
    if (addressLookupFailed) item { RecipientAddressLookupFeedback(false, retry) }
    if (searching) item { UserSearchStatusRow(R.string.user_search_searching, showProgress = true) }
    if (failed || incomplete) {
        item {
            UserSearchStatusRow(
                if (failed) R.string.user_search_failed else R.string.user_search_incomplete,
            )
            TextButton(retry, Modifier.padding(horizontal = 16.dp).testTag("new_group.retry")) {
                Text(stringResource(R.string.retry))
            }
        }
    }
}

/** One checked-or-unchecked row per person; a tap toggles them and a long press opens their profile. */
private fun LazyListScope.newGroupPersonRows(
    people: List<NewMessagePerson>,
    selectedIds: Set<String>,
    actions: NewGroupRecipientActions,
) {
    itemsIndexed(people, key = { _, person -> person.candidate.accountIdHex }) { index, person ->
        GroupCreationPersonRow(
            person,
            index,
            people.size,
            selected = person.candidate.accountIdHex.lowercase(Locale.ROOT) in selectedIds,
            onClick = { actions.toggle(person.candidate) },
            onLongClick = { origin -> actions.profile(person.candidate, origin) },
        )
    }
}
