package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilityRefreshStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeopleSource
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext

/** Reads [accountRef]'s follow availability through the app's MDK runtime, off the main thread. */
internal class AppStateFollowAvailabilityReader(
    private val appState: WhiteNoiseAppState,
    private val accountRef: String,
) : FollowAvailabilityReader {
    override suspend fun page(
        after: String?,
        limit: UInt,
    ): FollowAvailabilityPageFfi = io { followAvailabilityPage(accountRef, after, limit) }

    override suspend fun status(): FollowAvailabilityRefreshStatusFfi = io { followAvailabilityStatus(accountRef) }

    override suspend fun refresh(): FollowAvailabilityRefreshStatusFfi = io { refreshFollowAvailability(accountRef) }

    override suspend fun cancel(operationId: ULong): Boolean = io { cancelFollowAvailability(accountRef, operationId) }

    /** Runs one binding call on the runtime's IO dispatcher, never on the main thread. */
    private suspend fun <T> io(call: suspend MarmotInterface.() -> T): T = appState.marmotIo(call)
}

/**
 * Remembers the People you follow check for the New message screen's pinned [accountRef], or null without one. The
 * cached rows are reread, network-free, once the runtime is ready and whenever the account's follows change; a running
 * MDK refresh is cancelled on the app's lifetime scope when the screen leaves. Its reads also update the same account's
 * [LocalReadyPeopleSource], so rows elsewhere show what the check found.
 */
@Composable
internal fun rememberFriendsOnMarmot(
    appState: WhiteNoiseAppState,
    accountRef: String?,
): FriendsOnMarmotDiscovery? {
    accountRef ?: return null
    val scope = rememberCoroutineScope()
    val readyPeople = LocalReadyPeopleSource.current?.takeIf { it.accountRef == accountRef }
    val discovery =
        remember(accountRef, scope, readyPeople) {
            FriendsOnMarmotDiscovery(
                reader = AppStateFollowAvailabilityReader(appState, accountRef),
                scope = scope,
                cleanup = FollowAvailabilityCleanup(appState.mutationsScope, accountRef),
                readyPeople = readyPeople,
            )
        }
    DisposableEffect(discovery) { onDispose { discovery.stop() } }
    val ready = appState.phase == AppPhase.Ready
    val follows = LocalFollowedPeople.current
    LaunchedEffect(discovery, ready, appState.relationshipRevision, follows, readyPeople) {
        if (ready && readyPeople?.isWarmForCurrentRevision() != true) {
            discovery.load()
        }
    }
    return discovery
}

/** The New message row: shown while the account follows anyone, with the last known ready count once read. */
@Immutable
internal data class FriendsOnMarmotEntry(
    val readyCount: Int?,
)

/**
 * The New message row for [discovery], or null without an account or while it follows nobody.
 * Seeds the ready badge count from a warm [LocalReadyPeopleSource] for the current relationship revision
 * so an older [discovery] snapshot cannot mask a newer warm count.
 */
@Composable
internal fun friendsOnMarmotEntry(discovery: FriendsOnMarmotDiscovery?): FriendsOnMarmotEntry? {
    discovery ?: return null
    val state by discovery.state.collectAsState()
    val readyPeople = discovery.readyPeople ?: LocalReadyPeopleSource.current
    val currentRevision = readyPeople?.currentRevision
    val stateCurrent = state.loaded && (currentRevision == null || state.loadedRevision == currentRevision)
    val readyCount =
        when {
            readyPeople?.isWarmForCurrentRevision() == true -> readyPeople.people.size
            stateCurrent -> state.readyIds.size
            readyPeople?.hasPublished == true -> readyPeople.people.size
            state.loaded -> state.readyIds.size
            else -> 0
        }
    val followsSomeone =
        if (stateCurrent) state.total > 0 else LocalFollowedPeople.current != FollowedPeople.None
    return if (followsSomeone) FriendsOnMarmotEntry(readyCount.takeIf { it > 0 }) else null
}

/** The People you follow row of the New message action group. */
@Composable
@Suppress("FunctionNaming")
internal fun FriendsOnMarmotEntryLink(
    context: SettingsRowContext,
    entry: FriendsOnMarmotEntry,
    onClick: () -> Unit,
    enabled: Boolean,
) {
    val count = entry.readyCount
    SettingsLink(
        context,
        stringResource(R.string.friends_on_marmot_title),
        onClick,
        modifier = Modifier.testTag("new_message.friends"),
        subtitle =
            if (count != null) {
                pluralStringResource(R.plurals.friends_on_marmot_entry_ready_count, count, count)
            } else {
                stringResource(R.string.friends_on_marmot_entry_subtitle)
            },
        enabled = enabled,
        leading = { SettingsLeadingIcon(R.drawable.ic_how_to_reg) },
    )
}
