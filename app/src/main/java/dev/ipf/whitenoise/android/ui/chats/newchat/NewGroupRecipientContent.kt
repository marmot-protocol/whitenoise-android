// The file names its primary composable; its row/action model stays colocated.
@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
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
import dev.ipf.whitenoise.android.ui.common.LocalInvitePictureHold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.rememberSelectedFilterState
import dev.ipf.whitenoise.android.ui.common.selectionConfirmLabel
import dev.ipf.whitenoise.android.ui.settings.SettingsNativeViewport
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import java.util.Locale

private const val NEW_GROUP_BROWSE_HEADER_COUNT = 2

/** Existing picker capabilities, including profile long-press. */
internal data class NewGroupRecipientActions(
    val back: () -> Unit,
    val confirm: () -> Unit,
    val scan: () -> Unit,
    val pasteRejected: () -> Unit,
    val lookup: RecipientLookupActions,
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
    lookup: RecipientLookupFeedback,
    actions: NewGroupRecipientActions,
    isValidNpub: (String) -> Boolean,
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
            Column(Modifier.fillMaxSize().then(viewport)) {
                RecipientSearchField(
                    state = query,
                    placeholder = stringResource(R.string.search_people_hint),
                    onPasteRejected = actions.pasteRejected,
                    isValidNpub = isValidNpub,
                    onScanQr = actions.scan,
                    nativeDestination = "new-group-search",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("new_group.search"),
                )
                WhiteNoiseLazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth().testTag("new_group.list"),
                    state = listState,
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    pickerSelectionFilter(selected.size, showingSelected, "new_group.filter") { show ->
                        query.switchSelectedFilter(show) { showSelectedFilter = it }
                    }
                    item { SettingsSection(stringResource(R.string.new_message_people)) }
                    if (showingSelected) {
                        newGroupPersonRows(selected, selectedIds, actions)
                        return@WhiteNoiseLazyColumn
                    }
                    newGroupPersonRows(
                        browseRows,
                        selectedIds,
                        actions,
                        nameSearch = query.text.isNotBlank() && recipientAddressDomain(query.text.toString()) == null,
                    )
                    if (query.text.isNotBlank()) {
                        item { RecipientLookupSection(lookup, actions.lookup, browseRows.isEmpty(), enabled = true) }
                    } else if (browseRows.isEmpty()) {
                        item {
                            WhiteNoiseEmptyState(
                                stringResource(R.string.no_matches),
                                stringResource(R.string.recipient_search_empty_hint),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Index after the filter and heading, with the newest picks ahead of the remaining directory. */
internal fun newGroupBrowseIndex(
    accountHex: String,
    picks: List<RecipientSearch.Candidate>,
    directory: List<RecipientSearch.Candidate>,
): Int {
    val selectedIds = picks.mapTo(HashSet(picks.size)) { it.accountIdHex.lowercase(Locale.ROOT) }
    val pickedIndex = picks.indexOfFirst { it.accountIdHex == accountHex }
    if (pickedIndex >= 0) return NEW_GROUP_BROWSE_HEADER_COUNT + pickedIndex
    val remainingIndex =
        directory
            .asSequence()
            .filterNot { it.accountIdHex.lowercase(Locale.ROOT) in selectedIds }
            .indexOfFirst { it.accountIdHex == accountHex }
    return if (remainingIndex < 0) -1 else NEW_GROUP_BROWSE_HEADER_COUNT + picks.size + remainingIndex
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

/**
 * One checked-or-unchecked row per person; a tap toggles them and a long press opens their profile. On a page started
 * from an unanswered invitation, its person's profile still belongs to that invitation (#6279).
 */
private fun LazyListScope.newGroupPersonRows(
    people: List<NewMessagePerson>,
    selectedIds: Set<String>,
    actions: NewGroupRecipientActions,
    nameSearch: Boolean = false,
) {
    itemsIndexed(people, key = { _, person -> person.candidate.accountIdHex }) { index, person ->
        val hold = LocalInvitePictureHold.current
        val checked = person.candidate.accountIdHex.lowercase(Locale.ROOT) in selectedIds
        GroupCreationPersonRow(
            person.withCheckedSearchSubtitle(checked && nameSearch),
            index,
            people.size,
            selected = checked,
            onClick = { actions.toggle(person.candidate) },
            onLongClick = { origin ->
                val open = { actions.profile(person.candidate, origin) }
                hold?.openingProfile(person.candidate.accountIdHex, open) ?: open()
            },
        )
    }
}
