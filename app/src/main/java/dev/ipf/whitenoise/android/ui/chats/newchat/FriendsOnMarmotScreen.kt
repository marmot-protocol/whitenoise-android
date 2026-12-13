package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.InlineErrorBanner
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import java.text.Collator

/**
 * Shows the active account's follows who are ready to chat. The check runs while the page is started and the runtime
 * is ready (see [FriendsOnMarmotVisit]); Back is ignored while a tapped person's chat is being created, as on New
 * message.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotRoute(
    appState: WhiteNoiseAppState,
    discovery: FriendsOnMarmotDiscovery,
    creatingHex: String?,
    error: StartChatErrorUiState?,
    actions: NewMessageActions,
) {
    FriendsOnMarmotVisit(discovery, ready = appState.phase == AppPhase.Ready, creatingHex, actions.back)
    val state by discovery.state.collectAsState()
    LaunchedEffect(state.readyIds) { if (state.readyIds.isNotEmpty()) appState.requestProfiles(state.readyIds) }
    FriendsOnMarmotContent(
        state = state,
        people = friendsOnMarmotPeople(appState, state.readyIds),
        creatingHex = creatingHex,
        error = error,
        actions =
            FriendsOnMarmotActions(
                back = actions.back,
                chat = actions.person,
                profile = actions.profile,
                invite = actions.invite,
                retry = { if (appState.phase == AppPhase.Ready) discovery.start() },
                retryChat = actions.retryChat,
                copyError = actions.copyError,
            ),
        topBarActions = { ContactsFileTopBarAction(appState, enabled = creatingHex == null) },
    )
}

/**
 * Runs a visit while the page is at least started and [ready]: leaving the page, the app going to the background or
 * the runtime stopping ends it and cancels MDK's refresh, and returning starts a fresh one. Back goes to New message
 * unless a tapped person's chat is being created.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotVisit(
    discovery: FriendsOnMarmotDiscovery,
    ready: Boolean,
    creatingHex: String?,
    back: () -> Unit,
) {
    LifecycleStartEffect(discovery, ready) {
        if (ready) discovery.start()
        onStopOrDispose { discovery.stop() }
    }
    BackHandler { if (creatingHex == null) back() }
}

/**
 * Ready follows as picker rows, alphabetical by the name the app shows for them. Rebuilt only when the ready list,
 * profiles or locale change, not on every progress tick.
 */
@Composable
private fun friendsOnMarmotPeople(
    appState: WhiteNoiseAppState,
    readyIds: List<String>,
): List<NewMessagePerson> {
    val revision = appState.profileRevisionForCompose
    val locale = LocalConfiguration.current.locales[0]
    return remember(appState, readyIds, revision, locale) {
        val collator = Collator.getInstance(locale)
        readyIds
            .map { hex ->
                NewMessagePerson(
                    candidate =
                        RecipientSearch.Candidate(
                            accountIdHex = hex,
                            displayName = appState.displayName(hex),
                            npub = appState.npubForDisplay(hex).ifBlank { appState.npub(hex) },
                            isFollowing = true,
                        ),
                    subtitle = appState.shortNpub(hex).takeIf { it.isNotBlank() },
                    avatarUrl = appState.contactAvatarSource(hex),
                )
            }.sortedWith(compareBy(collator) { it.candidate.displayName })
    }
}

/**
 * Renders MDK's rows: empty states when nobody is followed or a complete check found no one ready, else a Try again
 * callout for follows left unanswered, the ready list under a heading that carries the check's progress, and an
 * explainer. A check or chat error always shows
 * the list so its recovery stays reachable.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotContent(
    state: FriendsOnMarmotState,
    people: List<NewMessagePerson>,
    creatingHex: String?,
    error: StartChatErrorUiState?,
    actions: FriendsOnMarmotActions,
    topBarActions: @Composable RowScope.() -> Unit = {},
) {
    val busy = creatingHex != null
    SettingsScaffold(
        title = stringResource(R.string.friends_on_marmot_title),
        onBack = { if (!busy) actions.back() },
        modifier = Modifier.testTag("friends_on_marmot.screen"),
        topBarActions = topBarActions,
    ) {
        val quiet = state.error == null && error == null && people.isEmpty()
        val complete = state.phase == FriendsOnMarmotPhase.Done && state.missing == 0
        when {
            quiet && state.loaded && state.total == 0 -> FriendsOnMarmotNoFollows(actions.invite)
            quiet && complete -> FriendsOnMarmotNoneReady(actions.invite)
            else -> FriendsOnMarmotList(state, people, creatingHex, error, actions)
        }
    }
}

/** Any error or Try again callout, then the ready heading with its progress, the ready rows and the explainer. */
@Composable
@Suppress("FunctionNaming")
private fun FriendsOnMarmotList(
    state: FriendsOnMarmotState,
    people: List<NewMessagePerson>,
    creatingHex: String?,
    error: StartChatErrorUiState?,
    actions: FriendsOnMarmotActions,
) {
    val busy = creatingHex != null
    WhiteNoiseLazyColumn(
        modifier = Modifier.fillMaxSize().testTag("friends_on_marmot.list"),
        contentPadding = PaddingValues(bottom = WhiteNoiseSpacing.Section),
    ) {
        state.error?.let { item { InlineErrorBanner(it, actions.retry) } }
        if (state.phase == FriendsOnMarmotPhase.Done && state.missing > 0) {
            item { FriendsOnMarmotPartialCallout(state.missing, actions.retry, busy) }
        }
        error?.let { item { StartChatErrorCard(it, actions.retryChat, actions.invite, actions.copyError) } }
        item { FriendsOnMarmotHeader(state, readyCount = people.size) }
        itemsIndexed(people, key = { _, row -> row.candidate.accountIdHex }) { index, row ->
            FriendsOnMarmotPersonRow(
                person = row,
                index = index,
                count = people.size,
                creatingHex = creatingHex,
                actions = actions,
            )
        }
        if (state.total > 0) item { SettingsExplainer(stringResource(R.string.friends_on_marmot_footer)) }
    }
}
