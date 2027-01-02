package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.account.StartingAccount
import dev.ipf.whitenoise.android.ui.account.StartingAccountIndicator
import dev.ipf.whitenoise.android.ui.chats.NewMessageFlowLaunch
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.conversation.LocalMeasuredPenDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Display-only projection; the candidate retains native identity and direct-chat provenance. */
internal data class NewMessagePerson(
    val candidate: RecipientSearch.Candidate,
    val subtitle: String?,
    val avatarUrl: String?,
    val suggestionPictures: PicturePermission? = null,
    val selectedRecipient: RecipientSearch.Candidate? = null,
    val selectedPublishedProfile: UserProfileMetadataFfi? = null,
    val selectedPictureRemoved: Boolean = false,
)

/** Screen callbacks stay with the existing flow owner, including QR and platform sharing. */
internal data class NewMessageActions(
    val back: () -> Unit,
    val newGroup: () -> Unit,
    val scanQr: () -> Unit,
    val invite: () -> Unit,
    val lookup: RecipientLookupActions,
    val retryChat: () -> Unit,
    val pasteRejected: () -> Unit,
    val person: (RecipientSearch.Candidate, Rect?) -> Unit,
    val profile: (RecipientSearch.Candidate, Rect?) -> Unit,
    val copyError: (String) -> Unit,
    val agentSettings: () -> Unit = {},
    val friends: () -> Unit = {},
)

/** Set when New Message opens from a search field; its own search field takes focus the first time it appears. */
internal class NewMessageSearchFocus(
    private var pending: Boolean,
) {
    /** Returns true the first time only, so search is focused once per launch. */
    fun take(): Boolean = pending.also { pending = false }
}

internal val LocalNewMessageLaunch = staticCompositionLocalOf<NewMessageFlowLaunch?> { null }

/** Prototype discovery hierarchy driven exclusively by the caller's current native result state. */
@Composable
@Suppress("FunctionNaming", "LongParameterList", "LongMethod") // Declarative discovery sections and rows.
internal fun NewMessageContent(
    queryState: TextFieldState,
    people: List<NewMessagePerson>,
    lookup: RecipientLookupFeedback,
    connectQrEnabled: Boolean,
    creatingHex: String?,
    error: StartChatErrorUiState?,
    actions: NewMessageActions,
    isValidNpub: (String) -> Boolean,
    startingAs: StartingAccount? = null,
    inviteShareInProgress: Boolean = false,
    friendsEntry: FriendsOnMarmotEntry? = null,
) {
    val query = queryState.text.toString()
    val busy = creatingHex != null
    val focusSearch = LocalNewMessageLaunch.current?.searchFocus
    val searchFocus = remember { FocusRequester() }
    SettingsScaffold(
        topBarActions = { StartingAccountIndicator(startingAs) },
        title = stringResource(R.string.new_message),
        onBack = actions.back,
        modifier = Modifier.imePadding().testTag("new_message.screen"),
    ) {
        WhiteNoiseLazyColumn(
            modifier = Modifier.fillMaxSize().testTag("new_message.list"),
            contentPadding = PaddingValues(bottom = WhiteNoiseSpacing.Section),
        ) {
            item {
                RecipientSearchField(
                    state = queryState,
                    placeholder = stringResource(R.string.new_message_name_or_npub),
                    onPasteRejected = actions.pasteRejected,
                    isValidNpub = isValidNpub,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("new_message.searchField"),
                    focusRequester = searchFocus,
                    enabled = !busy,
                )
                LaunchedEffect(focusSearch) { if (focusSearch?.take() == true) searchFocus.requestFocus() }
            }
            if (query.isBlank()) {
                item { NewMessageActionGroup(actions, connectQrEnabled, busy, inviteShareInProgress, friendsEntry) }
            }
            error?.let { item { StartChatErrorCard(it, actions.retryChat, actions.invite, actions.copyError) } }
            if (people.isNotEmpty()) item { SettingsSection(stringResource(R.string.new_message_people)) }
            itemsIndexed(people, key = { _, row -> row.candidate.accountIdHex }) { index, row ->
                NewMessagePersonRow(
                    person = row,
                    index = index,
                    count = people.size,
                    enabled = !busy,
                    creating = creatingHex == row.candidate.accountIdHex,
                    onClick = { origin -> actions.person(row.candidate, origin) },
                    onLongClick = { origin -> actions.profile(row.candidate, origin) },
                )
            }
            if (query.isNotBlank()) {
                item { RecipientLookupSection(lookup, actions.lookup, people.isEmpty(), !busy, actions.invite) }
            }
        }
    }
}

/** Prototype quick links open People you follow, group creation, the shared QR connection route and invitation. */
@Composable
private fun NewMessageActionGroup(
    actions: NewMessageActions,
    connectQrEnabled: Boolean,
    busy: Boolean,
    inviteShareInProgress: Boolean,
    friendsEntry: FriendsOnMarmotEntry?,
) {
    val pen = LocalMeasuredPenDialog.current
    val reportLanding = remember(pen) { pen?.let { it::reportLanding } }
    SettingsGroup(
        modifier = Modifier.padding(top = WhiteNoiseSpacing.Related),
        onMeasured = reportLanding,
    ) {
        if (friendsEntry != null) {
            row("friends") { context -> FriendsOnMarmotEntryLink(context, friendsEntry, actions.friends, !busy) }
        }
        linkRow(
            "new_group",
            R.string.new_group,
            actions.newGroup,
            iconRes = R.drawable.ic_group_add,
            modifier = Modifier.performanceTestTag(PerformanceTestTags.NEW_GROUP),
            enabled = !busy,
        )
        linkRow(
            "scan_qr",
            R.string.new_message_connect_qr,
            actions.scanQr,
            iconRes = R.drawable.ic_qr_code_scanner,
            enabled = !busy && connectQrEnabled,
        )
        linkRow(
            "invite",
            R.string.new_message_invite_friend,
            actions.invite,
            iconRes = R.drawable.ic_share,
            enabled = !busy,
        )
        linkRow(
            "agent_settings",
            R.string.new_message_talk_to_agent,
            actions.agentSettings,
            iconRes = R.drawable.ic_ai_agents,
            explanationRes = R.string.explanation_new_message_talk_to_agent,
            modifier = Modifier.testTag("new_message.agentSettings"),
            enabled = !busy && !inviteShareInProgress,
        )
    }
}

/** Native interactive row with prototype segmented surfaces and the existing followed state. */
@Composable
@Suppress("LongMethod")
internal fun NewMessagePersonRow(
    person: NewMessagePerson,
    index: Int,
    count: Int,
    enabled: Boolean,
    creating: Boolean,
    onClick: (Rect?) -> Unit,
    onLongClick: (Rect?) -> Unit,
) {
    val (personModifier, personClick) = rememberMeasuredControlClick(onClick)
    val (profileModifier, profileClick) = rememberMeasuredControlClick(onLongClick)
    val candidate = person.candidate
    RecipientPersonRow(
        person = person,
        modifier =
            personModifier
                .then(profileModifier)
                .testTag("creation.person.${candidate.accountIdHex}"),
        index = index,
        count = count,
        readyAccount = candidate.accountIdHex,
        enabled = enabled,
        onClick = personClick,
        onLongClick = profileClick,
        trailing =
            if (creating) {
                {
                    CircularProgressIndicator(
                        Modifier.size(WhiteNoiseSizes.ProgressInline),
                        strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
                    )
                }
            } else {
                null
            },
    )
}
